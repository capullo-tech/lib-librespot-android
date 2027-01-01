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

package xyz.gianlu.librespot.audio;

import com.google.protobuf.ByteString;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.PacketsReceiver;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.crypto.Packet;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Gianlu
 */
public final class AudioKeyManager implements PacketsReceiver {
    private static final Logger LOGGER = LoggerFactory.getLogger(AudioKeyManager.class);
    private static final long AUDIO_KEY_REQUEST_TIMEOUT = 2000;
    private final AtomicInteger seqHolder = new AtomicInteger(0);
    private final ConcurrentHashMap<Integer, CompletableFuture<byte[]>> callbacks = new ConcurrentHashMap<>();
    private final Session session;

    public AudioKeyManager(@NotNull Session session) {
        this.session = session;
    }

    @NotNull
    public byte[] getAudioKey(@NotNull ByteString gid, @NotNull ByteString fileId) throws IOException {
        return getAudioKey(gid, fileId, true);
    }

    @NotNull
    private byte[] getAudioKey(@NotNull ByteString gid, @NotNull ByteString fileId, boolean retry) throws IOException {
        int seq = seqHolder.getAndIncrement();

        int fileIdLen = fileId.size();
        int gidLen = gid.size();
        byte[] packet = new byte[fileIdLen + gidLen + 6];
        fileId.copyTo(packet, 0);
        gid.copyTo(packet, fileIdLen);
        int off = fileIdLen + gidLen;
        packet[off] = (byte) (seq >>> 24);
        packet[off + 1] = (byte) (seq >>> 16);
        packet[off + 2] = (byte) (seq >>> 8);
        packet[off + 3] = (byte) seq;
        // packet[off + 4] and packet[off + 5] are already 0 (ZERO_SHORT)

        CompletableFuture<byte[]> future = new CompletableFuture<>();
        callbacks.put(seq, future);
        try {
            session.send(Packet.Type.RequestKey, packet);
            byte[] key = future.get(AUDIO_KEY_REQUEST_TIMEOUT, TimeUnit.MILLISECONDS);
            if (key == null) {
                if (retry) return getAudioKey(gid, fileId, false);
                else throw new AesKeyException(String.format("Failed fetching audio key! {gid: %s, fileId: %s}",
                        Utils.bytesToHex(gid), Utils.bytesToHex(fileId)));
            }
            return key;
        } catch (TimeoutException ex) {
            if (retry) return getAudioKey(gid, fileId, false);
            throw new AesKeyException(String.format("Failed fetching audio key! {gid: %s, fileId: %s}",
                    Utils.bytesToHex(gid), Utils.bytesToHex(fileId)));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException(cause);
        } finally {
            callbacks.remove(seq, future);
        }
    }

    @Override
    public void dispatch(@NotNull Packet packet) {
        byte[] p = packet.payload;
        if (p.length < 4) return;
        int seq = ((p[0] & 0xFF) << 24) | ((p[1] & 0xFF) << 16) | ((p[2] & 0xFF) << 8) | (p[3] & 0xFF);

        CompletableFuture<byte[]> future = callbacks.remove(seq);
        if (future == null) {
            LOGGER.warn("Couldn't find callback for seq: {}", seq);
            return;
        }

        if (packet.is(Packet.Type.AesKey)) {
            byte[] key = new byte[16];
            System.arraycopy(p, 4, key, 0, 16);
            future.complete(key);
        } else if (packet.is(Packet.Type.AesKeyError)) {
            short code = (short) (((p[4] & 0xFF) << 8) | (p[5] & 0xFF));
            LOGGER.error("Audio key error, code: {}", code);
            future.complete(null);
        } else {
            LOGGER.warn("Couldn't handle packet, cmd: {}, length: {}", packet.type(), p.length);
            future.complete(null);
        }
    }

    public static class AesKeyException extends IOException {
        AesKeyException(String message) {
            super(message);
        }
    }
}
