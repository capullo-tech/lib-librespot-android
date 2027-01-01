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

package xyz.gianlu.librespot.crypto;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.common.Utils;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Gianlu
 */
public class CipherPair {
    private static final int INITIAL_SEND_BUF_SIZE = 512;

    private final Object sendLock = new Object();
    private final Object recvLock = new Object();
    private final ByteBuffer nativeState;
    private final Shannon sendCipher;
    private final Shannon recvCipher;
    private int sendNonce;
    private int recvNonce;

    private byte[] sendFrameBuf;
    private final byte[] recvHeaderBuf = new byte[3];
    private final byte[] recvMacBuf = new byte[4];
    private final byte[] sendNonceBuf = new byte[4];
    private final byte[] recvNonceBuf = new byte[4];
    private final byte[] expectedMacBuf = new byte[4];

    public CipherPair(byte[] sendKey, byte[] recvKey) {
        this(sendKey, recvKey, NativeDecoders.isAvailable());
    }

    /**
     * Package-private constructor allowing parity tests/benchmarks to force pure-Java or native mode.
     */
    CipherPair(byte[] sendKey, byte[] recvKey, boolean useNative) {
        sendNonce = 0;
        recvNonce = 0;

        if (useNative && NativeDecoders.isAvailable()) {
            nativeState = ByteBuffer.allocateDirect(NativeDecoders.SHANNON_STATE_STRIDE * 2);
            NativeDecoders.nativeShannonKey(nativeState, 0, sendKey);
            NativeDecoders.nativeShannonKey(nativeState, NativeDecoders.SHANNON_STATE_STRIDE, recvKey);
            sendCipher = null;
            recvCipher = null;
            sendFrameBuf = new byte[INITIAL_SEND_BUF_SIZE];
        } else {
            nativeState = null;
            sendCipher = new Shannon(false);
            sendCipher.key(sendKey);
            recvCipher = new Shannon(false);
            recvCipher.key(recvKey);
            sendFrameBuf = new byte[INITIAL_SEND_BUF_SIZE];
        }
    }

    private static void writeIntBe(byte[] dst, int value) {
        dst[0] = (byte) (value >>> 24);
        dst[1] = (byte) (value >>> 16);
        dst[2] = (byte) (value >>> 8);
        dst[3] = (byte) value;
    }

    boolean isNative() {
        return nativeState != null;
    }

    public void sendEncoded(OutputStream out, byte cmd, byte[] payload) throws IOException {
        if (nativeState != null) {
            synchronized (sendLock) {
                int payloadLen = payload.length;
                int frameLen = 3 + payloadLen + 4;
                if (sendFrameBuf.length < frameLen) {
                    sendFrameBuf = new byte[Math.max(frameLen, sendFrameBuf.length * 2)];
                }
                if (!NativeDecoders.nativeCipherPairEncryptPacket(
                        nativeState, sendNonce++, cmd, payload, payloadLen, sendFrameBuf)) {
                    throw new IOException("Native Shannon packet encryption failed");
                }
                out.write(sendFrameBuf, 0, frameLen);
                out.flush();
            }
            return;
        }

        synchronized (sendLock) {
            writeIntBe(sendNonceBuf, sendNonce++);
            sendCipher.nonce(sendNonceBuf);

            int payloadLen = payload.length;
            int bodyLen = 3 + payloadLen;
            int frameLen = bodyLen + 4;
            if (sendFrameBuf.length < frameLen) {
                sendFrameBuf = new byte[Math.max(frameLen, sendFrameBuf.length * 2)];
            }
            sendFrameBuf[0] = cmd;
            sendFrameBuf[1] = (byte) (payloadLen >>> 8);
            sendFrameBuf[2] = (byte) payloadLen;
            if (payloadLen > 0) {
                System.arraycopy(payload, 0, sendFrameBuf, 3, payloadLen);
            }

            sendCipher.encrypt(sendFrameBuf, bodyLen);
            sendCipher.finish(expectedMacBuf);
            System.arraycopy(expectedMacBuf, 0, sendFrameBuf, bodyLen, 4);

            out.write(sendFrameBuf, 0, frameLen);
            out.flush();
        }
    }

    @NotNull
    public Packet receiveEncoded(DataInputStream in) throws IOException, GeneralSecurityException {
        if (nativeState != null) {
            synchronized (recvLock) {
                in.readFully(recvHeaderBuf, 0, 3);
                int hdr = NativeDecoders.nativeCipherPairDecryptHeader(
                        nativeState, recvNonce++, recvHeaderBuf);
                if (hdr < 0) {
                    throw new IOException("Native Shannon header decryption failed");
                }

                byte cmd = (byte) ((hdr >>> 16) & 0xFF);
                int payloadLength = hdr & 0xFFFF;

                byte[] payloadBytes = new byte[payloadLength];
                if (payloadLength > 0) {
                    in.readFully(payloadBytes);
                }

                in.readFully(recvMacBuf, 0, 4);
                if (!NativeDecoders.nativeCipherPairDecryptPayloadAndVerifyMac(
                        nativeState, payloadBytes, payloadLength, recvMacBuf)) {
                    throw new GeneralSecurityException("MACs don't match!");
                }

                return new Packet(cmd, payloadBytes);
            }
        }

        synchronized (recvLock) {
            writeIntBe(recvNonceBuf, recvNonce++);
            recvCipher.nonce(recvNonceBuf);

            in.readFully(recvHeaderBuf, 0, 3);
            recvCipher.decrypt(recvHeaderBuf, 3);

            byte cmd = recvHeaderBuf[0];
            int payloadLength = ((recvHeaderBuf[1] & 0xFF) << 8) | (recvHeaderBuf[2] & 0xFF);

            byte[] payloadBytes = new byte[payloadLength];
            if (payloadLength > 0) {
                in.readFully(payloadBytes);
                recvCipher.decrypt(payloadBytes, payloadLength);
            }

            in.readFully(recvMacBuf, 0, 4);
            recvCipher.finish(expectedMacBuf);
            if (!Arrays.equals(recvMacBuf, expectedMacBuf)) throw new GeneralSecurityException("MACs don't match!");

            return new Packet(cmd, payloadBytes);
        }
    }
}
