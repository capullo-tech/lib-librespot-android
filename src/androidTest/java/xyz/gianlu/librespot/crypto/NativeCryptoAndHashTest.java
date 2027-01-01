package xyz.gianlu.librespot.crypto;

import android.os.Build;
import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

import xyz.gianlu.librespot.audio.decrypt.AesAudioDecrypt;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.Login5Api;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

@RunWith(AndroidJUnit4.class)
public class NativeCryptoAndHashTest {
    private static final String TAG = "NativeCryptoTest";

    @Test
    public void verifyAesCtrDirectHashcashAndPbkdf2Parity() throws Exception {
        assertTrue("NativeCrypto must be available", NativeCrypto.isAvailable());
        Random rng = new Random(0x5A17BEEFL);

        // 1. AES-128-CTR byte[] and direct ByteBuffer (in-place & out-of-place) parity
        byte[] key16 = new byte[16];
        rng.nextBytes(key16);
        AesAudioDecrypt javaAes = new AesAudioDecrypt(key16, false);
        AesAudioDecrypt nativeAes = new AesAudioDecrypt(key16, true);
        assertTrue("Native AES should initialize when explicitly requested", nativeAes.isUsingNative());

        int[] testLens = {1, 15, 16, 17, 63, 64, 65, 1024, CHUNK_SIZE};
        int[] chunkIndices = {0, 1, 7, 1023, 50000};
        for (int idx = 0; idx < testLens.length; idx++) {
            int len = testLens[idx];
            int chunkIndex = chunkIndices[idx % chunkIndices.length];
            byte[] cipher = new byte[len];
            rng.nextBytes(cipher);

            byte[] jOut = new byte[len];
            byte[] nOut = new byte[len];
            javaAes.decryptChunk(chunkIndex, cipher, jOut);
            nativeAes.decryptChunk(chunkIndex, cipher, nOut);
            assertArrayEquals("AES byte[] out-of-place mismatch len=" + len, jOut, nOut);

            byte[] nInPlace = Arrays.copyOf(cipher, len);
            nativeAes.decryptChunk(chunkIndex, nInPlace);
            assertArrayEquals("AES byte[] in-place mismatch len=" + len, jOut, nInPlace);

            ByteBuffer dSrc = ByteBuffer.allocateDirect(len);
            ByteBuffer dDst = ByteBuffer.allocateDirect(len);
            dSrc.put(cipher);
            dSrc.flip();
            nativeAes.decryptChunkDirect(chunkIndex, dSrc, dDst, len);
            byte[] directOut = new byte[len];
            dDst.position(0);
            dDst.get(directOut);
            assertArrayEquals("AES direct out-of-place mismatch len=" + len, jOut, directOut);

            // Direct in-place decrypt (zero scratch copy!)
            nativeAes.decryptChunkDirect(chunkIndex, dSrc, dSrc, len);
            byte[] directInPlace = new byte[len];
            dSrc.position(0);
            dSrc.get(directInPlace);
            assertArrayEquals("AES direct in-place mismatch len=" + len, jOut, directInPlace);
        }

        // 2. Login5 Hashcash bit-exact parity across 1-block, boundary, and 2-block prefixes
        Method solveNative = Login5Api.class.getDeclaredMethod("solveHashCash", byte[].class, int.class, byte[].class);
        Method solveJava = Login5Api.class.getDeclaredMethod("solveHashCashJava", byte[].class, int.class, byte[].class);
        solveNative.setAccessible(true);
        solveJava.setAccessible(true);

        int[] prefixLens = {0, 1, 16, 39, 40, 48, 63, 64, 65, 100};
        Field suffixField = null;
        Field ctrField = null;
        for (int pLen : prefixLens) {
            byte[] prefix = new byte[pLen];
            byte[] seed = new byte[8];
            rng.nextBytes(prefix);
            rng.nextBytes(seed);

            Object jRes = solveJava.invoke(null, prefix, 10, seed);
            Object nRes = solveNative.invoke(null, prefix, 10, seed);
            if (suffixField == null) {
                suffixField = jRes.getClass().getDeclaredField("suffix");
                suffixField.setAccessible(true);
                ctrField = jRes.getClass().getDeclaredField("ctr");
                ctrField.setAccessible(true);
            }
            assertArrayEquals("Hashcash suffix mismatch prefixLen=" + pLen,
                    (byte[]) suffixField.get(jRes), (byte[]) suffixField.get(nRes));
            assertEquals("Hashcash ctr mismatch prefixLen=" + pLen,
                    ctrField.getInt(jRes), ctrField.getInt(nRes));
        }

        // 3. PBKDF2-HMAC-SHA1 & SHA256 RFC 6070 + boundary parity
        assertEquals("0C60C80F961F0E71F3A9B524AF6012062FE037A6",
                Utils.bytesToHex(PBKDF2.HmacSHA1("password".getBytes(StandardCharsets.UTF_8),
                        "salt".getBytes(StandardCharsets.UTF_8), 1, 20)));
        assertEquals("4B007901B765489ABEAD49D926F721D065A429C1",
                Utils.bytesToHex(PBKDF2.HmacSHA1("password".getBytes(StandardCharsets.UTF_8),
                        "salt".getBytes(StandardCharsets.UTF_8), 4096, 20)));

        int[] passLens = {1, 20, 64, 65, 128};
        int[] saltLens = {0, 1, 20, 52, 56, 60, 64, 100};
        int[] dkLens = {1, 19, 20, 21, 32, 33, 64};
        for (int pLen : passLens) {
            byte[] pass = new byte[pLen];
            rng.nextBytes(pass);
            for (int sLen : saltLens) {
                byte[] salt = new byte[sLen];
                rng.nextBytes(salt);
                int dkLen = dkLens[(pLen + sLen) % dkLens.length];
                int c = (pLen == 20 && sLen == 20) ? 256 : 7;

                assertArrayEquals("PBKDF2-SHA1 mismatch p=" + pLen + " s=" + sLen + " dk=" + dkLen,
                        PBKDF2.hmacSha1Java(pass, salt, c, dkLen),
                        PBKDF2.HmacSHA1(pass, salt, c, dkLen));
                assertArrayEquals("PBKDF2-SHA256 mismatch p=" + pLen + " s=" + sLen + " dk=" + dkLen,
                        PBKDF2.hmacSha256Java(pass, salt, c, dkLen),
                        PBKDF2.HmacSHA256(pass, salt, c, dkLen));
            }
        }

        // 4. Direct AES-128-CTR benchmark log (80 chunks = 10 MB)
        ByteBuffer dBuf = ByteBuffer.allocateDirect(CHUNK_SIZE);
        for (int i = 0; i < 4; i++) {
            javaAes.decryptChunkDirect(i, dBuf, dBuf, CHUNK_SIZE);
            nativeAes.decryptChunkDirect(i, dBuf, dBuf, CHUNK_SIZE);
        }
        long t0 = System.nanoTime();
        for (int i = 0; i < 80; i++) javaAes.decryptChunkDirect(i, dBuf, dBuf, CHUNK_SIZE);
        long jNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < 80; i++) nativeAes.decryptChunkDirect(i, dBuf, dBuf, CHUNK_SIZE);
        long nNs = System.nanoTime() - t1;

        Log.i(TAG, String.format(Locale.US,
                "DEVICE=%s | AES-CTR Direct 10MB: Conscrypt=%.2fms (%.0f MB/s) vs Native=%.2fms (%.0f MB/s, %.2fx)",
                Build.MODEL, jNs / 1e6, 10.0 / (jNs / 1e9), nNs / 1e6, 10.0 / (nNs / 1e9), (double) jNs / Math.max(1L, nNs)));
    }
}
