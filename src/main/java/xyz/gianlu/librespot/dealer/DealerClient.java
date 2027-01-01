/*
 * Copyright 2021 devgianlu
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

package xyz.gianlu.librespot.dealer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.common.AsyncWorker;
import xyz.gianlu.librespot.common.BytesArrayList;
import xyz.gianlu.librespot.common.NameThreadFactory;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.core.TokenProvider;
import xyz.gianlu.librespot.crypto.NativeCrypto;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * @author Gianlu
 */
public class DealerClient implements Closeable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DealerClient.class);
    private static final byte[] EMPTY_BYTES = new byte[0];
    private final ThreadPoolExecutor workerExecutor;
    private final Session session;
    private final Map<String, RequestListener> reqListeners = new HashMap<>();
    private final Map<MessageListener, List<String>> msgListeners = new HashMap<>();
    private volatile boolean hasMsgListeners = false;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(new NameThreadFactory((r) -> "dealer-scheduler-" + r.hashCode()));
    private volatile ConnectionHolder conn = null;
    private ScheduledFuture<?> lastScheduledReconnection;

    public DealerClient(@NotNull Session session) {
        this.session = session;
        this.workerExecutor = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NameThreadFactory(r -> "dealer-worker-" + r.hashCode())
        );
        this.workerExecutor.allowCoreThreadTimeOut(true);
    }

    private void dispatchWorker(@NotNull Runnable task) {
        try {
            workerExecutor.execute(task);
        } catch (RejectedExecutionException ex) {
            LOGGER.debug("Dealer worker executor rejected task", ex);
        }
    }

    @NotNull
    private static Map<String, String> getHeaders(@NotNull JsonObject obj) {
        JsonObject headers = obj.getAsJsonObject("headers");
        if (headers == null || headers.size() == 0) return Collections.emptyMap();

        if (headers.size() == 1) {
            Map.Entry<String, com.google.gson.JsonElement> e = headers.entrySet().iterator().next();
            return Collections.singletonMap(e.getKey(), e.getValue().getAsString());
        }

        Map<String, String> map = new HashMap<>((int) (headers.size() / 0.75f) + 1);
        for (Map.Entry<String, com.google.gson.JsonElement> e : headers.entrySet()) {
            map.put(e.getKey(), e.getValue().getAsString());
        }
        return map;
    }

    /**
     * Creates a new WebSocket client. <b>Intended for internal use only!</b>
     */
    public synchronized void connect() throws IOException, TokenProvider.TokenException {
        conn = new ConnectionHolder(session, new Request.Builder()
                .url("wss://" + session.apResolver().getRandomDealer() + "/?access_token=" + session.tokens().get())
                .build());
    }

    private void waitForListeners() {
        if (hasMsgListeners) return;
        synchronized (msgListeners) {
            while (msgListeners.isEmpty() && !workerExecutor.isShutdown()) {
                try {
                    msgListeners.wait();
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }

    private void handleRequest(@NotNull JsonObject obj) {
        String mid = obj.get("message_ident").getAsString();
        String key = obj.get("key").getAsString();

        // Match request listeners FIRST before decoding/gunzipping payload
        List<RequestListener> matched = null;
        synchronized (reqListeners) {
            for (Map.Entry<String, RequestListener> entry : reqListeners.entrySet()) {
                if (mid.startsWith(entry.getKey())) {
                    if (matched == null) matched = new ArrayList<>(2);
                    matched.add(entry.getValue());
                }
            }
        }
        if (matched == null) {
            LOGGER.debug("Couldn't dispatch request: {}", mid);
            return;
        }

        final List<RequestListener> finalMatched = matched;
        dispatchWorker(() -> {
            Map<String, String> headers = getHeaders(obj);
            JsonObject payload = obj.getAsJsonObject("payload");
            if ("gzip".equals(headers.get("Transfer-Encoding"))) {
                String compressed = payload.get("compressed").getAsString();
                byte[] nativeRaw = NativeCrypto.isAvailable()
                        ? NativeCrypto.nativeBase64Gunzip(new String[]{compressed})
                        : null;
                if (nativeRaw != null) {
                    payload = JsonParser.parseString(new String(nativeRaw, StandardCharsets.UTF_8)).getAsJsonObject();
                } else {
                    byte[] gzip = Utils.fromBase64(compressed);
                    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip));
                         Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                        payload = JsonParser.parseReader(reader).getAsJsonObject();
                    } catch (IOException ex) {
                        LOGGER.warn("Failed decompressing request! {mid: {}, key: {}}", mid, key, ex);
                        return;
                    }
                }
            }

            int pid = payload.get("message_id").getAsInt();
            String sender = payload.get("sent_by_device_id").getAsString();
            JsonObject command = payload.getAsJsonObject("command");
            LOGGER.trace("Received request. {mid: {}, key: {}, pid: {}, sender: {}, command: {}}", mid, key, pid, sender, command);

            for (RequestListener listener : finalMatched) {
                try {
                    RequestResult result = listener.onRequest(mid, pid, sender, command);
                    ConnectionHolder c = conn;
                    if (c != null) c.sendReply(key, result);
                    LOGGER.debug("Handled request. {key: {}, result: {}}", key, result);
                } catch (Exception ex) {
                    ConnectionHolder c = conn;
                    if (c != null) c.sendReply(key, RequestResult.UPSTREAM_ERROR);
                    LOGGER.error("Failed handling request. {key: {}}", key, ex);
                }
            }
        });
    }

    private void handleMessage(@NotNull JsonObject obj) {
        String uri = obj.get("uri").getAsString();

        // Match message listeners FIRST before parsing headers, Base64 decoding, or gunzipping!
        List<MessageListener> matched = null;
        synchronized (msgListeners) {
            for (Map.Entry<MessageListener, List<String>> entry : msgListeners.entrySet()) {
                for (String key : entry.getValue()) {
                    if (uri.startsWith(key)) {
                        if (matched == null) matched = new ArrayList<>(2);
                        matched.add(entry.getKey());
                        break;
                    }
                }
            }
        }

        if (matched == null) {
            LOGGER.debug("Couldn't dispatch message: {}", uri);
            return;
        }

        final List<MessageListener> finalMatched = matched;
        dispatchWorker(() -> {
            Map<String, String> headers = getHeaders(obj);
            JsonArray payloads = obj.getAsJsonArray("payloads");
            byte[] decodedPayload;
            if (payloads != null && payloads.size() > 0) {
                String contentType = headers.get("Content-Type");
                if ("application/json".equals(contentType)) {
                    if (payloads.size() > 1) throw new UnsupportedOperationException();
                    decodedPayload = payloads.get(0).getAsJsonObject().toString().getBytes(StandardCharsets.UTF_8);
                } else if ("text/plain".equals(contentType)) {
                    if (payloads.size() > 1) throw new UnsupportedOperationException();
                    decodedPayload = payloads.get(0).getAsString().getBytes(StandardCharsets.UTF_8);
                } else {
                    int n = payloads.size();
                    boolean isGzip = "gzip".equals(headers.get("Transfer-Encoding"));
                    if (!isGzip) {
                        if (n == 1) {
                            decodedPayload = Utils.fromBase64(payloads.get(0).getAsString());
                        } else {
                            byte[][] parts = new byte[n][];
                            int total = 0;
                            for (int i = 0; i < n; i++) {
                                parts[i] = Utils.fromBase64(payloads.get(i).getAsString());
                                total += parts[i].length;
                            }
                            decodedPayload = new byte[total];
                            int pos = 0;
                            for (byte[] p : parts) {
                                System.arraycopy(p, 0, decodedPayload, pos, p.length);
                                pos += p.length;
                            }
                        }
                    } else {
                        String[] payloadsStr = new String[n];
                        for (int i = 0; i < n; i++) payloadsStr[i] = payloads.get(i).getAsString();

                        byte[] nativeRaw = NativeCrypto.isAvailable()
                                ? NativeCrypto.nativeBase64Gunzip(payloadsStr)
                                : null;
                        if (nativeRaw != null) {
                            decodedPayload = nativeRaw;
                        } else {
                            byte[] gzBytes;
                            if (n == 1) {
                                gzBytes = Utils.fromBase64(payloadsStr[0]);
                            } else {
                                ByteArrayOutputStream joined = new ByteArrayOutputStream(n * 1024);
                                for (String s : payloadsStr) {
                                    byte[] d = Utils.fromBase64(s);
                                    joined.write(d, 0, d.length);
                                }
                                gzBytes = joined.toByteArray();
                            }
                            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzBytes))) {
                                ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(4096, gzBytes.length * 3));
                                byte[] buffer = new byte[8192];
                                int read;
                                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                                decodedPayload = out.toByteArray();
                            } catch (IOException ex) {
                                LOGGER.warn("Failed decompressing message! {uri: {}}", uri, ex);
                                return;
                            }
                        }
                    }
                }
            } else {
                decodedPayload = EMPTY_BYTES;
            }

            for (MessageListener listener : finalMatched) {
                try {
                    listener.onMessage(uri, headers, decodedPayload);
                } catch (IOException ex) {
                    LOGGER.error("Failed dispatching message! {uri: {}}", uri, ex);
                } catch (Exception ex) {
                    LOGGER.error("Failed handling message! {uri: {}}", uri, ex);
                }
            }
        });
    }

    public void addMessageListener(@NotNull MessageListener listener, @NotNull String... uris) {
        synchronized (msgListeners) {
            if (msgListeners.containsKey(listener))
                throw new IllegalArgumentException(String.format("A listener for %s has already been added.", Arrays.toString(uris)));

            msgListeners.put(listener, Arrays.asList(uris));
            hasMsgListeners = true;
            msgListeners.notifyAll();
        }
    }

    public void removeMessageListener(@NotNull MessageListener listener) {
        synchronized (msgListeners) {
            msgListeners.remove(listener);
            hasMsgListeners = !msgListeners.isEmpty();
        }
    }

    public void addRequestListener(@NotNull RequestListener listener, @NotNull String uri) {
        synchronized (reqListeners) {
            if (reqListeners.containsKey(uri))
                throw new IllegalArgumentException(String.format("A listener for '%s' has already been added.", uri));

            reqListeners.put(uri, listener);
            reqListeners.notifyAll();
        }
    }

    public void removeRequestListener(@NotNull RequestListener listener) {
        synchronized (reqListeners) {
            reqListeners.values().remove(listener);
        }
    }

    @Override
    public void close() {
        workerExecutor.shutdown();
        scheduler.shutdown();

        if (conn != null) {
            ConnectionHolder tmp = conn; // Do not trigger connectionInvalided()
            conn = null;
            tmp.close();
        }

        if (lastScheduledReconnection != null) {
            lastScheduledReconnection.cancel(true);
            lastScheduledReconnection = null;
        }

        synchronized (msgListeners) {
            msgListeners.clear();
            hasMsgListeners = false;
            msgListeners.notifyAll();
        }
        synchronized (reqListeners) {
            reqListeners.clear();
        }
    }

    /**
     * Called when the {@link ConnectionHolder} has been closed and cannot be used no more for a connection.
     */
    private synchronized void connectionInvalided() {
        if (lastScheduledReconnection != null && !lastScheduledReconnection.isDone())
            throw new IllegalStateException();

        conn = null;

        LOGGER.trace("Scheduled reconnection attempt in 10 seconds...");
        lastScheduledReconnection = scheduler.schedule(() -> {
            lastScheduledReconnection = null;

            try {
                connect();
            } catch (IOException | TokenProvider.TokenException ex) {
                LOGGER.error("Failed reconnecting, retrying...", ex);
                connectionInvalided();
            }
        }, 10, TimeUnit.SECONDS);
    }

    public enum RequestResult {
        UNKNOWN_SEND_COMMAND_RESULT, SUCCESS,
        DEVICE_NOT_FOUND, CONTEXT_PLAYER_ERROR,
        DEVICE_DISAPPEARED, UPSTREAM_ERROR,
        DEVICE_DOES_NOT_SUPPORT_COMMAND, RATE_LIMITED
    }

    public interface RequestListener {
        @NotNull
        RequestResult onRequest(@NotNull String mid, int pid, @NotNull String sender, @NotNull JsonObject command);
    }

    public interface MessageListener {
        void onMessage(@NotNull String uri, @NotNull Map<String, String> headers, @NotNull byte[] payload) throws IOException;
    }

    private class ConnectionHolder implements Closeable {
        private final WebSocket ws;
        private volatile boolean closed = false;
        private volatile boolean receivedPong = false;
        private volatile ScheduledFuture<?> lastScheduledPing;
        private volatile ScheduledFuture<?> pendingPongTimeout;

        ConnectionHolder(@NotNull Session session, @NotNull Request request) {
            ws = session.client().newWebSocket(request, new WebSocketListenerImpl());
        }

        private void sendPing() {
            ws.send("{\"type\":\"ping\"}");
        }

        void sendReply(@NotNull String key, @NotNull RequestResult result) {
            boolean success = result == RequestResult.SUCCESS;
            ws.send("{\"type\":\"reply\", \"key\": \"" + key + "\", \"payload\": {\"success\": " + success + "}}");
        }

        private void cancelPendingPongTimeout() {
            ScheduledFuture<?> timeout = pendingPongTimeout;
            if (timeout != null) {
                pendingPongTimeout = null;
                timeout.cancel(false);
            }
        }

        @Override
        public void close() {
            if (closed) {
                ws.cancel();
            } else {
                closed = true;
                ws.close(1000, null);
            }

            cancelPendingPongTimeout();
            ScheduledFuture<?> ping = lastScheduledPing;
            if (ping != null) {
                lastScheduledPing = null;
                ping.cancel(false);
            }

            if (conn == ConnectionHolder.this)
                connectionInvalided();
            else
                LOGGER.debug("Did not dispatch connection invalidated: {} != {}", conn, ConnectionHolder.this);
        }

        private class WebSocketListenerImpl extends WebSocketListener {

            @Override
            public void onOpen(@NotNull WebSocket ws, @NotNull Response response) {
                if (closed || scheduler.isShutdown()) {
                    LOGGER.error("I wonder what happened here... Terminating. {closed: {}}", closed);
                    return;
                }

                LOGGER.debug("Dealer connected! {host: {}}", response.request().url().host());
                lastScheduledPing = scheduler.scheduleAtFixedRate(() -> {
                    if (closed) return;
                    // Clear receivedPong BEFORE sendPing() to avoid fast-pong race!
                    receivedPong = false;
                    sendPing();

                    cancelPendingPongTimeout();
                    if (!scheduler.isShutdown()) {
                        pendingPongTimeout = scheduler.schedule(() -> {
                            ScheduledFuture<?> ping = lastScheduledPing;
                            if (closed || ping == null || ping.isCancelled()) return;

                            if (!receivedPong) {
                                LOGGER.warn("Did not receive ping in 3 seconds. Reconnecting...");
                                ConnectionHolder.this.close();
                            }
                        }, 3, TimeUnit.SECONDS);
                    }
                }, 0, 30, TimeUnit.SECONDS);
            }

            @Override
            public void onMessage(@NotNull WebSocket ws, @NotNull String text) {
                // Zero-DOM fast path for 30s heartbeat pongs
                if ("{\"type\":\"pong\"}".equals(text)) {
                    receivedPong = true;
                    cancelPendingPongTimeout();
                    return;
                }

                JsonObject obj = JsonParser.parseString(text).getAsJsonObject();

                MessageType type = MessageType.parse(obj.get("type").getAsString());
                switch (type) {
                    case MESSAGE:
                        waitForListeners();
                        try {
                            handleMessage(obj);
                        } catch (Exception ex) {
                            LOGGER.warn("Failed handling message: {}", obj, ex);
                        }
                        break;
                    case REQUEST:
                        try {
                            handleRequest(obj);
                        } catch (Exception ex) {
                            LOGGER.warn("Failed handling request: {}", obj, ex);
                        }
                        break;
                    case PONG:
                        receivedPong = true;
                        cancelPendingPongTimeout();
                        break;
                    case PING:
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown message type for " + type);
                }
            }

            @Override
            public void onFailure(@NotNull WebSocket ws, @NotNull Throwable t, @Nullable Response response) {
                if (closed) return;

                LOGGER.warn("An exception occurred. Reconnecting...", t);
                ConnectionHolder.this.close();
            }
        }
    }
}
