/*
 * Copyright 2022 devgianlu
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package xyz.gianlu.librespot.mercury;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.spotify.Mercury;
import com.spotify.Pubsub;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.common.BytesArrayList;
import xyz.gianlu.librespot.common.NameThreadFactory;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.PacketsReceiver;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.crypto.Packet;
import xyz.gianlu.librespot.json.JsonWrapper;

import java.io.Closeable;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Gianlu
 */
public final class MercuryClient implements PacketsReceiver, Closeable {
    private static final Logger LOGGER = LoggerFactory.getLogger(MercuryClient.class);
    private static final int MERCURY_REQUEST_TIMEOUT = 3000;
    private static final byte[][] EMPTY_BODY = new byte[0][];
    private final AtomicInteger seqHolder = new AtomicInteger(1);
    private final ConcurrentHashMap<Long, Callback> callbacks = new ConcurrentHashMap<>();
    private final Object removeCallbackLock = new Object();
    private final CopyOnWriteArrayList<InternalSubListener> subscriptions = new CopyOnWriteArrayList<>();
    private final Map<Long, BytesArrayList> partials = new HashMap<>();
    private final ThreadPoolExecutor dispatchExecutor;
    private final Session session;
    private volatile boolean closing = false;

    public MercuryClient(@NotNull Session session) {
        this.session = session;
        this.dispatchExecutor = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NameThreadFactory(r -> "mercury-dispatch-" + r.hashCode())
        );
        this.dispatchExecutor.allowCoreThreadTimeOut(true);
    }

    public void subscribe(@NotNull String uri, @NotNull SubListener listener) throws IOException, PubSubException {
        Response response = sendSync(RawMercuryRequest.sub(uri));
        if (response.statusCode != 200) throw new PubSubException(response);

        if (response.payload.size() > 0) {
            for (byte[] payload : response.payload) {
                Pubsub.Subscription sub = Pubsub.Subscription.parseFrom(payload);
                subscriptions.add(new InternalSubListener(sub.getUri(), listener, true));
            }
        } else {
            subscriptions.add(new InternalSubListener(uri, listener, true));
        }

        LOGGER.trace("Subscribed successfully to {}!", uri);
    }

    public void unsubscribe(@NotNull String uri) throws IOException, PubSubException {
        Response response = sendSync(RawMercuryRequest.unsub(uri));
        if (response.statusCode != 200) throw new PubSubException(response);

        subscriptions.removeIf(l -> l.matches(uri));
        LOGGER.trace("Unsubscribed successfully from {}!", uri);
    }

    @NotNull
    public Response sendSync(@NotNull RawMercuryRequest request) throws IOException {
        SyncCallback callback = new SyncCallback();
        int seq = send(request, callback);

        try {
            Response resp = callback.waitResponse();
            if (resp == null)
                throw new IOException("Request timed out after " + MERCURY_REQUEST_TIMEOUT + "ms. {seq: " + seq + "}");

            return resp;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex); // Wrapping to avoid having to dispatch yet another exception down the call stack
        } finally {
            callbacks.remove((long) seq, callback);
        }
    }

    @NotNull
    public <W extends JsonWrapper> W sendSync(@NotNull JsonMercuryRequest<W> request) throws IOException, MercuryException {
        Response resp = sendSync(request.request);
        if (resp.statusCode >= 200 && resp.statusCode < 300) return request.instantiate(resp);
        else throw new MercuryException(resp);
    }

    public <W extends JsonWrapper> void send(@NotNull JsonMercuryRequest<W> request, @NotNull JsonCallback<W> callback) {
        try {
            send(request.request, resp -> {
                if (resp.statusCode >= 200 && resp.statusCode < 300) callback.response(request.instantiate(resp));
                else callback.exception(new MercuryException(resp));
            });
        } catch (IOException ex) {
            callback.exception(ex);
        }
    }

    public int send(@NotNull RawMercuryRequest request, @NotNull Callback callback) throws IOException {
        int seq = seqHolder.getAndIncrement();

        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("Send Mercury request, seq: {}, uri: {}, method: {}", seq, request.header.getUri(), request.header.getMethod());
        }

        int headerSize = request.header.getSerializedSize();
        int totalSize = 2 + 4 + 1 + 2 + 2 + headerSize;
        for (byte[] part : request.payload) {
            totalSize += 2 + part.length;
        }

        byte[] frame = new byte[totalSize];
        int off = 0;
        // Seq length (4)
        frame[off++] = 0;
        frame[off++] = 4;
        // Seq (4 bytes BE)
        frame[off++] = (byte) (seq >>> 24);
        frame[off++] = (byte) (seq >>> 16);
        frame[off++] = (byte) (seq >>> 8);
        frame[off++] = (byte) seq;
        // Flags (1)
        frame[off++] = 1;
        // Parts count
        int partsCount = 1 + request.payload.length;
        frame[off++] = (byte) (partsCount >>> 8);
        frame[off++] = (byte) partsCount;
        // Header length + serialized header directly into frame
        frame[off++] = (byte) (headerSize >>> 8);
        frame[off++] = (byte) headerSize;
        CodedOutputStream cos = CodedOutputStream.newInstance(frame, off, headerSize);
        request.header.writeTo(cos);
        off += headerSize;

        for (byte[] part : request.payload) {
            int pLen = part.length;
            frame[off++] = (byte) (pLen >>> 8);
            frame[off++] = (byte) pLen;
            System.arraycopy(part, 0, frame, off, pLen);
            off += pLen;
        }

        Long seqKey = (long) seq;
        callbacks.put(seqKey, callback);
        try {
            Packet.Type cmd = Packet.Type.forMethod(request.header.getMethod());
            session.send(cmd, frame);
        } catch (IOException | RuntimeException ex) {
            callbacks.remove(seqKey, callback);
            throw ex;
        }
        return seq;
    }

    private static int readU16Be(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long readLongBe(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 56) | ((b[off + 1] & 0xFFL) << 48)
                | ((b[off + 2] & 0xFFL) << 40) | ((b[off + 3] & 0xFFL) << 32)
                | ((b[off + 4] & 0xFFL) << 24) | ((b[off + 5] & 0xFFL) << 16)
                | ((b[off + 6] & 0xFFL) << 8) | (b[off + 7] & 0xFFL);
    }

    @Override
    public void dispatch(@NotNull Packet packet) {
        byte[] raw = packet.payload;
        int off = 0;
        int seqLength = readU16Be(raw, off);
        off += 2;
        long seq;
        if (seqLength == 2) {
            seq = (short) readU16Be(raw, off);
            off += 2;
        } else if (seqLength == 4) {
            seq = ((raw[off] & 0xFF) << 24) | ((raw[off + 1] & 0xFF) << 16)
                    | ((raw[off + 2] & 0xFF) << 8) | (raw[off + 3] & 0xFF);
            off += 4;
        } else if (seqLength == 8) {
            seq = readLongBe(raw, off);
            off += 8;
        } else {
            throw new IllegalArgumentException("Unknown seq length: " + seqLength);
        }

        byte flags = raw[off++];
        int parts = readU16Be(raw, off);
        off += 2;

        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("Handling packet, cmd: {}, seq: {}, flags: {}, parts: {}", packet.type(), seq, flags, parts);
        }

        Mercury.Header header;
        BytesArrayList bodyPayload;

        // Fast path for the common single-frame packet (flags == 1, no prior partial fragments):
        // zero partials HashMap ops, zero Long boxing for partials, zero header byte[] copy, zero copyOfRange.
        if (flags == 1 && (partials.isEmpty() || !partials.containsKey(seq))) {
            if (parts <= 0) return;
            int headerLen = readU16Be(raw, off);
            off += 2;
            try {
                header = Mercury.Header.parseFrom(CodedInputStream.newInstance(raw, off, headerLen));
            } catch (IOException ex) {
                if (LOGGER.isErrorEnabled()) {
                    LOGGER.error("Couldn't parse header! {bytes: {}}", Utils.bytesToHex(raw, off, headerLen, false, -1));
                }
                return;
            }
            off += headerLen;

            int bodyPartsCount = parts - 1;
            if (bodyPartsCount == 0) {
                bodyPayload = BytesArrayList.wrap(EMPTY_BODY);
            } else {
                byte[][] bodyParts = new byte[bodyPartsCount][];
                for (int i = 0; i < bodyPartsCount; i++) {
                    int size = readU16Be(raw, off);
                    off += 2;
                    byte[] buf = new byte[size];
                    System.arraycopy(raw, off, buf, 0, size);
                    off += size;
                    bodyParts[i] = buf;
                }
                bodyPayload = BytesArrayList.wrap(bodyParts);
            }
        } else {
            Long seqKey = seq;
            BytesArrayList partial = partials.get(seqKey);
            if (partial == null || flags == 0) {
                partial = new BytesArrayList();
                partials.put(seqKey, partial);
            }

            for (int i = 0; i < parts; i++) {
                int size = readU16Be(raw, off);
                off += 2;
                byte[] buffer = new byte[size];
                System.arraycopy(raw, off, buffer, 0, size);
                off += size;
                partial.add(buffer);
            }

            if (flags != 1) return;

            partials.remove(seqKey);

            try {
                header = Mercury.Header.parseFrom(partial.get(0));
            } catch (InvalidProtocolBufferException ex) {
                if (LOGGER.isErrorEnabled()) {
                    LOGGER.error("Couldn't parse header! {bytes: {}}", Utils.bytesToHex(partial.get(0)));
                }
                return;
            }
            bodyPayload = partial.copyOfRange(1, partial.size());
        }

        Response resp = new Response(header, bodyPayload);

        if (packet.is(Packet.Type.MercuryEvent)) {
            String uri = header.getUri();
            boolean dispatched = false;
            for (InternalSubListener sub : subscriptions) {
                if (sub.matches(uri)) {
                    dispatched = true;
                    dispatchOffReceiver(() -> sub.dispatch(resp));
                }
            }

            if (!dispatched && LOGGER.isDebugEnabled())
                LOGGER.debug("Couldn't dispatch Mercury event {seq: {}, uri: {}, code: {}, payload: {}}", seq, uri, header.getStatusCode(), resp.payload.toHex());
        } else if (packet.is(Packet.Type.MercuryReq) || packet.is(Packet.Type.MercurySub) || packet.is(Packet.Type.MercuryUnsub)) {
            Callback callback = callbacks.remove(seq);
            if (callback != null) {
                if (callback instanceof SyncCallback) {
                    // O(1) non-blocking CompletableFuture.complete: run inline to avoid extra thread hop latency.
                    callback.response(resp);
                } else {
                    dispatchOffReceiver(() -> callback.response(resp));
                }
            } else {
                LOGGER.warn("Skipped Mercury response, seq: {}, uri: {}, code: {}", seq, header.getUri(), header.getStatusCode());
            }

            if (closing && callbacks.isEmpty()) {
                synchronized (removeCallbackLock) {
                    removeCallbackLock.notifyAll();
                }
            }
        } else {
            LOGGER.warn("Couldn't handle packet, seq: {}, uri: {}, code: {}", seq, header.getUri(), header.getStatusCode());
        }
    }

    private void dispatchOffReceiver(@NotNull Runnable task) {
        try {
            dispatchExecutor.execute(task);
        } catch (RejectedExecutionException ex) {
            if (!closing) {
                LOGGER.warn("Mercury dispatch executor rejected task", ex);
            }
        }
    }

    public void interestedIn(@NotNull SubListener listener, @NotNull String uri) {
        subscriptions.add(new InternalSubListener(uri, listener, false));
    }

    public void notInterested(@NotNull SubListener listener) {
        subscriptions.removeIf(internalSubListener -> internalSubListener.listener == listener);
    }

    @Override
    public void close() {
        closing = true;
        if (!subscriptions.isEmpty()) {
            for (InternalSubListener listener : new ArrayList<>(subscriptions)) {
                try {
                    if (listener.isSub) unsubscribe(listener.uri);
                    else notInterested(listener.listener);
                } catch (IOException | MercuryException ex) {
                    LOGGER.debug("Failed unsubscribing.", ex);
                }
            }
        }

        if (!callbacks.isEmpty()) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MERCURY_REQUEST_TIMEOUT + 100);
            synchronized (removeCallbackLock) {
                while (!callbacks.isEmpty()) {
                    long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remMs <= 0) break;
                    try {
                        removeCallbackLock.wait(remMs);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }

        callbacks.clear();
        partials.clear();
        dispatchExecutor.shutdown();
    }

    public interface JsonCallback<W extends JsonWrapper> {
        void response(@NotNull W json);

        void exception(@NotNull Exception ex);
    }

    public interface Callback {
        void response(@NotNull Response response);
    }

    private static final class SyncCallback implements Callback {
        private final CompletableFuture<Response> future = new CompletableFuture<>();

        @Override
        public void response(@NotNull Response response) {
            future.complete(response);
        }

        @Nullable
        Response waitResponse() throws InterruptedException {
            try {
                return future.get(MERCURY_REQUEST_TIMEOUT, TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException ex) {
                return null;
            }
        }
    }

    public static class PubSubException extends MercuryException {
        private PubSubException(Response response) {
            super(response);
        }
    }

    private static class InternalSubListener {
        private final String uri;
        private final SubListener listener;
        private final boolean isSub;

        InternalSubListener(@NotNull String uri, @NotNull SubListener listener, boolean isSub) {
            this.uri = uri;
            this.listener = listener;
            this.isSub = isSub;
        }

        boolean matches(String uri) {
            return uri.startsWith(this.uri);
        }

        void dispatch(@NotNull Response resp) {
            listener.event(resp);
        }
    }

    public static class MercuryException extends Exception {
        public final int code;

        private MercuryException(@NotNull Response response) {
            super("status: " + response.statusCode);
            this.code = response.statusCode;
        }
    }

    public static class Response {
        public final String uri;
        public final BytesArrayList payload;
        public final int statusCode;

        private Response(@NotNull Mercury.Header header, @NotNull BytesArrayList payload) {
            this.uri = header.getUri();
            this.statusCode = header.getStatusCode();
            this.payload = payload;
        }
    }
}
