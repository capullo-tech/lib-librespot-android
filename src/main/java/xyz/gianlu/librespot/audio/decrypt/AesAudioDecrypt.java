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

package xyz.gianlu.librespot.audio.decrypt;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.crypto.NativeCrypto;

import javax.crypto.Cipher;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

/**
 * Single-pass AES-128-CTR chunk decryptor.
 * <p>
 * Computes the 128-bit big-endian counter IV directly in 64-bit arithmetic (zero {@code BigInteger}
 * allocations) and decrypts the entire chunk in one {@link Cipher#doFinal} call using a reusable
 * thread-local {@link Cipher} instance (zero cross-thread lock contention and automatic hardware
 * AES acceleration via Conscrypt/BoringSSL across ARM64, ARMv7, x86, and x86_64).
 * <p>
 * Supports direct off-heap {@link ByteBuffer} decryption ({@link #decryptChunkDirect}) for
 * zero-heap-allocation native chunk slabs.
 *
 * @author Gianlu
 */
public final class AesAudioDecrypt implements AudioDecrypt {
    private static final byte[] AUDIO_AES_IV = new byte[]{
            (byte) 0x72, (byte) 0xe0, (byte) 0x67, (byte) 0xfb,
            (byte) 0xdd, (byte) 0xcb, (byte) 0xcf, (byte) 0x77,
            (byte) 0xeb, (byte) 0xe8, (byte) 0xbc, (byte) 0x64,
            (byte) 0x3f, (byte) 0x63, (byte) 0x0d, (byte) 0x93
    };
    private static final long IV_HI = readBigEndianLong(AUDIO_AES_IV, 0);
    private static final long IV_LO = readBigEndianLong(AUDIO_AES_IV, 8);
    private static final long BLOCKS_PER_CHUNK = CHUNK_SIZE / 16L;

    private static final ThreadLocal<CipherState> THREAD_CIPHER = ThreadLocal.withInitial(CipherState::new);

    private final SecretKeySpec secretKeySpec;
    @SuppressWarnings("FieldCanBeLocal")
    private final ByteBuffer nativeKeyBuf;
    private final long nativeKeyAddr;
    private final boolean useNative;
    private final AtomicInteger decryptCount = new AtomicInteger(0);
    private final AtomicLong decryptTotalTime = new AtomicLong(0);

    public AesAudioDecrypt(byte[] key) {
        this(key, NativeCrypto.hasHardwareAes());
    }

    public AesAudioDecrypt(byte[] key, boolean preferNative) {
        if (preferNative && NativeCrypto.isAvailable() && key != null && key.length == 16) {
            ByteBuffer kb = ByteBuffer.allocateDirect(NativeCrypto.AES128_KEY_BYTES);
            long addr = NativeCrypto.nativeDirectAddress(kb, NativeCrypto.AES128_KEY_BYTES);
            if (addr != 0 && NativeCrypto.nativeAesExpandKey(addr, key)) {
                this.nativeKeyBuf = kb;
                this.nativeKeyAddr = addr;
                this.useNative = true;
                this.secretKeySpec = null;
                return;
            }
        }
        this.nativeKeyBuf = null;
        this.nativeKeyAddr = 0;
        this.useNative = false;
        this.secretKeySpec = new SecretKeySpec(key, "AES");
        THREAD_CIPHER.get();
    }

    public boolean isUsingNative() {
        return useNative;
    }

    private static long readBigEndianLong(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56)
                | ((long) (b[off + 1] & 0xFF) << 48)
                | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32)
                | ((long) (b[off + 4] & 0xFF) << 24)
                | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8)
                | ((long) (b[off + 7] & 0xFF));
    }

    private static void writeBigEndianLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    private static void computeChunkIv(int chunkIndex, byte[] outIv) {
        long blockOffset = BLOCKS_PER_CHUNK * chunkIndex;
        long newLo = IV_LO + blockOffset;
        boolean carry = (newLo ^ Long.MIN_VALUE) < (IV_LO ^ Long.MIN_VALUE);
        long newHi = IV_HI + (carry ? 1L : 0L);
        writeBigEndianLong(outIv, 0, newHi);
        writeBigEndianLong(outIv, 8, newLo);
    }

    @Override
    public void decryptChunk(int chunkIndex, @NotNull byte[] buffer) throws IOException {
        decryptChunk(chunkIndex, buffer, buffer);
    }

    @Override
    public void decryptChunk(int chunkIndex, @NotNull byte[] src, @NotNull byte[] dst) throws IOException {
        if (src.length == 0) return;
        if (dst.length < src.length) {
            throw new IllegalArgumentException("Destination buffer too small: " + dst.length + " < " + src.length);
        }

        if (useNative) {
            long start = System.nanoTime();
            if (!NativeCrypto.nativeAesCtrDecryptChunk(nativeKeyAddr, chunkIndex, src, dst, src.length)) {
                throw new IOException("Native AES-CTR chunk decrypt failed");
            }
            decryptTotalTime.addAndGet(System.nanoTime() - start);
            decryptCount.incrementAndGet();
            return;
        }

        CipherState state = THREAD_CIPHER.get();
        computeChunkIv(chunkIndex, state.iv);
        try {
            long start = System.nanoTime();
            state.cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, new IvParameterSpec(state.iv));
            int processed = state.cipher.doFinal(src, 0, src.length, dst, 0);
            if (processed != src.length) {
                throw new IOException(String.format("Couldn't process all data, actual: %d, expected: %d", processed, src.length));
            }
            decryptTotalTime.addAndGet(System.nanoTime() - start);
            decryptCount.incrementAndGet();
        } catch (GeneralSecurityException ex) {
            throw new IOException(ex);
        }
    }

    @Override
    public void decryptChunkDirect(int chunkIndex, @NotNull ByteBuffer src, @NotNull ByteBuffer dst, int len) throws IOException {
        if (len <= 0) return;
        if (src.capacity() < len || dst.capacity() < len) {
            throw new IllegalArgumentException("Direct buffer capacity smaller than len: " + len);
        }

        if (useNative && src.isDirect() && dst.isDirect()) {
            long start = System.nanoTime();
            if (!NativeCrypto.nativeAesCtrDecryptDirect(nativeKeyAddr, chunkIndex, src, dst, len)) {
                throw new IOException("Native AES-CTR direct chunk decrypt failed");
            }
            decryptTotalTime.addAndGet(System.nanoTime() - start);
            decryptCount.incrementAndGet();
            return;
        }

        CipherState state = THREAD_CIPHER.get();
        computeChunkIv(chunkIndex, state.iv);

        ByteBuffer inView = src.duplicate();
        inView.position(0);
        inView.limit(len);

        ByteBuffer outView = dst.duplicate();
        outView.position(0);
        outView.limit(len);

        try {
            long start = System.nanoTime();
            state.cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, new IvParameterSpec(state.iv));
            int processed;
            if (src == dst && state.directOverlapUnsupported) {
                processed = decryptInPlaceViaScratch(state, inView, outView, len);
            } else {
                try {
                    processed = state.cipher.doFinal(inView, outView);
                } catch (IllegalArgumentException overlapEx) {
                    if (src != dst) throw overlapEx;
                    // Fallback for JCA providers that disallow overlapping direct input/output buffers.
                    state.directOverlapUnsupported = true;
                    state.cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, new IvParameterSpec(state.iv));
                    inView.position(0);
                    inView.limit(len);
                    outView.position(0);
                    outView.limit(len);
                    processed = decryptInPlaceViaScratch(state, inView, outView, len);
                }
            }
            if (processed != len) {
                throw new IOException(String.format("Couldn't process all direct data, actual: %d, expected: %d", processed, len));
            }
            decryptTotalTime.addAndGet(System.nanoTime() - start);
            decryptCount.incrementAndGet();
        } catch (GeneralSecurityException ex) {
            throw new IOException(ex);
        }
    }

    private static int decryptInPlaceViaScratch(
            CipherState state, ByteBuffer inView, ByteBuffer outView, int len) throws GeneralSecurityException {
        ByteBuffer scratch = state.ensureDirectScratch(len);
        scratch.position(0);
        scratch.limit(len);
        int processed = state.cipher.doFinal(inView, scratch);
        scratch.position(0);
        scratch.limit(processed);
        outView.position(0);
        outView.limit(processed);
        outView.put(scratch);
        return processed;
    }

    /**
     * Average decrypt time for {@link xyz.gianlu.librespot.audio.storage.ChannelManager#CHUNK_SIZE} bytes of data.
     *
     * @return The average decrypt time in milliseconds
     */
    @Override
    public int decryptTimeMs() {
        int count = decryptCount.get();
        return count == 0 ? 0 : (int) (((float) decryptTotalTime.get() / count) / 1_000_000f);
    }

    private static final class CipherState {
        final Cipher cipher;
        final byte[] iv = new byte[16];
        boolean directOverlapUnsupported = false;
        ByteBuffer directScratch = null;

        CipherState() {
            try {
                this.cipher = Cipher.getInstance("AES/CTR/NoPadding");
            } catch (NoSuchAlgorithmException | NoSuchPaddingException ex) {
                throw new IllegalStateException(ex); // This should never happen
            }
        }

        ByteBuffer ensureDirectScratch(int minCap) {
            if (directScratch == null || directScratch.capacity() < minCap) {
                directScratch = ByteBuffer.allocateDirect(Math.max(CHUNK_SIZE, minCap));
            }
            return directScratch;
        }
    }
}
