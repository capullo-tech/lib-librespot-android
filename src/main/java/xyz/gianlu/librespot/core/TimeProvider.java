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

package xyz.gianlu.librespot.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * @author Gianlu
 */
public final class TimeProvider {
    private static final AtomicLong offset = new AtomicLong(0);
    private static final Logger LOGGER = LoggerFactory.getLogger(TimeProvider.class);
    private static Method method = Method.NTP;

    private TimeProvider() {
    }

    public static void init(@NotNull Session.Configuration conf) {
        switch (method = conf.timeSynchronizationMethod) {
            case NTP:
                try {
                    updateWithNtp();
                } catch (IOException ex) {
                    LOGGER.warn("Failed updating time!", ex);
                }
                break;
            case MANUAL:
                synchronized (offset) {
                    offset.set(conf.timeManualCorrection);
                }
                break;
            default:
            case PING:
            case MELODY:
                break;
        }
    }

    public static void init(@NotNull Session session) {
        if (method != Method.MELODY) return;

        updateMelody(session);
    }

    public static long currentTimeMillis() {
        synchronized (offset) {
            return System.currentTimeMillis() + offset.get();
        }
    }

    private static final long NTP_UNIX_EPOCH_DIFF_SEC = 2_208_988_800L;
    private static final int NTP_PORT = 123;
    private static final int NTP_PACKET_SIZE = 48;
    private static final int NTP_MAX_ATTEMPTS = 2;

    private static void updateWithNtp() throws IOException {
        synchronized (offset) {
            InetAddress address = InetAddress.getByName("time.google.com");
            IOException lastEx = null;
            for (int attempt = 0; attempt < NTP_MAX_ATTEMPTS; attempt++) {
                try (DatagramSocket socket = new DatagramSocket()) {
                    socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(3));
                    byte[] buffer = new byte[NTP_PACKET_SIZE];
                    buffer[0] = 0x1B; // LI=0, VN=3, Mode=3 (client)

                    DatagramPacket request = new DatagramPacket(buffer, buffer.length, address, NTP_PORT);
                    DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                    long t0 = System.currentTimeMillis();
                    socket.send(request);
                    socket.receive(response);
                    long t1 = System.currentTimeMillis();

                    long seconds = readUnsigned32(buffer, 40);
                    long fraction = readUnsigned32(buffer, 44);
                    long serverTimeMs = (seconds - NTP_UNIX_EPOCH_DIFF_SEC) * 1000L + (fraction * 1000L) / 0x100000000L;
                    long offsetValue = serverTimeMs - (t0 + (t1 - t0) / 2);
                    LOGGER.debug("Loaded time offset from NTP: {}ms", offsetValue);
                    offset.set(offsetValue);
                    return;
                } catch (SocketTimeoutException ex) {
                    lastEx = ex;
                }
            }
            if (lastEx != null) throw lastEx;
        }
    }

    private static long readUnsigned32(byte[] buf, int off) {
        return ((buf[off] & 0xFFL) << 24)
                | ((buf[off + 1] & 0xFFL) << 16)
                | ((buf[off + 2] & 0xFFL) << 8)
                | (buf[off + 3] & 0xFFL);
    }

    private static void updateMelody(@NotNull Session session) {
        try (Response resp = session.api().send("OPTIONS", "/melody/v1/time", null, null)) {
            if (resp.code() != 200) {
                LOGGER.error("Failed notifying server of time request! {code: {}, msg: {}}", resp.code(), resp.message());
                return;
            }
        } catch (IOException | TokenProvider.TokenException ex) {
            LOGGER.error("Failed notifying server of time request!", ex);
            return;
        }

        try (Response resp = session.api().send("GET", "/melody/v1/time", null, null)) {
            if (resp.code() != 200) {
                LOGGER.error("Failed requesting time! {code: {}, msg: {}}", resp.code(), resp.message());
                return;
            }

            ResponseBody body = resp.body();
            if (body == null) throw new IllegalStateException();

            JsonObject obj = JsonParser.parseString(body.string()).getAsJsonObject();
            long diff = obj.get("timestamp").getAsLong() - System.currentTimeMillis();
            synchronized (offset) {
                offset.set(diff);
            }

            LOGGER.info("Loaded time offset from melody: {}ms", diff);
        } catch (IOException | TokenProvider.TokenException ex) {
            LOGGER.error("Failed requesting time!", ex);
        }
    }

    public static void updateWithPing(byte[] pingPayload) {
        if (method != Method.PING) return;

        synchronized (offset) {
            long diff = ByteBuffer.wrap(pingPayload).getInt() * 1000L - System.currentTimeMillis();
            offset.set(diff);

            LOGGER.debug("Loaded time offset from ping: {}ms", diff);
        }
    }

    public enum Method {
        NTP, PING, MELODY, MANUAL
    }
}
