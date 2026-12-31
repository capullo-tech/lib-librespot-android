package xyz.gianlu.librespot.crypto;

import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.common.Base62;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Bit-exact parity tests and A/B hardware benchmarks for:
 *  1) 128-bit/160-bit Base62 rewrite vs legacy ByteArrayOutputStream implementation
 *  2) Native Shannon stream cipher vs pure-Java Shannon
 *  3) Native fused CipherPair vs pure-Java CipherPair
 */
@RunWith(AndroidJUnit4.class)
public class Base62AndShannonBenchmarkTest {
    private static final String TAG = "Base62ShannonBench";

    private static final byte[] GMP_ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] INV_ALPHABET =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.US_ASCII);

    // Legacy ByteArrayOutputStream Base62 reference for bit-exact parity & A/B benchmarking
    private static byte[] legacyConvert(byte[] message, int sourceBase, int targetBase, int length) {
        int estimatedLength = length == -1
                ? (int) Math.ceil((Math.log(sourceBase) / Math.log(targetBase)) * message.length)
                : length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(estimatedLength);
        byte[] source = message;
        while (source.length > 0) {
            ByteArrayOutputStream quotient = new ByteArrayOutputStream(source.length);
            int remainder = 0;
            for (byte b : source) {
                int accumulator = (b & 0xFF) + remainder * sourceBase;
                int digit = (accumulator - (accumulator % targetBase)) / targetBase;
                remainder = accumulator % targetBase;
                if (quotient.size() > 0 || digit > 0) quotient.write(digit);
            }
            out.write(remainder);
            source = quotient.toByteArray();
        }
        byte[] raw;
        if (out.size() < estimatedLength) {
            int size = out.size();
            for (int i = 0; i < estimatedLength - size; i++) out.write(0);
            raw = out.toByteArray();
        } else if (out.size() > estimatedLength) {
            raw = Arrays.copyOfRange(out.toByteArray(), 0, estimatedLength);
        } else {
            raw = out.toByteArray();
        }
        byte[] rev = new byte[raw.length];
        for (int i = 0; i < raw.length; i++) rev[raw.length - 1 - i] = raw[i];
        return rev;
    }

    private static byte[] legacyEncode(byte[] message, int length, byte[] alphabet) {
        byte[] idx = legacyConvert(message, 256, 62, length);
        byte[] out = new byte[idx.length];
        for (int i = 0; i < idx.length; i++) out[i] = alphabet[idx[i]];
        return out;
    }

    private static byte[] legacyDecode(byte[] encoded, int length, byte[] alphabet) {
        byte[] lut = new byte[256];
        for (int i = 0; i < alphabet.length; i++) lut[alphabet[i]] = (byte) i;
        byte[] prepared = new byte[encoded.length];
        for (int i = 0; i < encoded.length; i++) prepared[i] = lut[encoded[i]];
        return legacyConvert(prepared, 62, 256, length);
    }

    @Test
    public void verifyBase62BitExactParityAndBenchmark() {
        Base62 gmp = Base62.createInstanceWithGmpCharacterSet();
        Base62 inv = Base62.createInstanceWithInvertedCharacterSet();
        Random rng = new Random(0xB62BEEFL);

        // Edge cases: empty, zero, max, short, Spotify 16B GID, >16B general fallback, truncation & padding
        byte[][] edgeInputs = new byte[][]{
                new byte[0],
                new byte[]{0},
                new byte[]{1},
                new byte[]{(byte) 0xFF},
                new byte[16],
                new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1},
                new byte[]{-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1},
                new byte[24],
                new byte[32],
        };
        rng.nextBytes(edgeInputs[7]);
        rng.nextBytes(edgeInputs[8]);

        for (byte[] in : edgeInputs) {
            for (int len : new int[]{-1, 0, 8, 16, 22, 32}) {
                assertArrayEquals("GMP encode len=" + len + " inLen=" + in.length,
                        legacyEncode(in, len, GMP_ALPHABET), gmp.encode(in, len));
                assertArrayEquals("INV encode len=" + len + " inLen=" + in.length,
                        legacyEncode(in, len, INV_ALPHABET), inv.encode(in, len));
            }
            byte[] encGmp = gmp.encode(in);
            byte[] encInv = inv.encode(in);
            for (int len : new int[]{-1, 0, 8, 16, 24}) {
                assertArrayEquals("GMP decode len=" + len + " encLen=" + encGmp.length,
                        legacyDecode(encGmp, len, GMP_ALPHABET), gmp.decode(encGmp, len));
                assertArrayEquals("INV decode len=" + len + " encLen=" + encInv.length,
                        legacyDecode(encInv, len, INV_ALPHABET), inv.decode(encInv, len));
            }
        }

        // 500 random 1..40 byte inputs
        for (int i = 0; i < 500; i++) {
            int n = (i % 40) + 1;
            byte[] msg = new byte[n];
            rng.nextBytes(msg);
            byte[] encNew = inv.encode(msg, n == 16 ? 22 : -1);
            byte[] encOld = legacyEncode(msg, n == 16 ? 22 : -1, INV_ALPHABET);
            assertArrayEquals("random encode i=" + i, encOld, encNew);

            byte[] decNew = inv.decode(encNew, n);
            byte[] decOld = legacyDecode(encNew, n, INV_ALPHABET);
            assertArrayEquals("random decode i=" + i, decOld, decNew);
            assertArrayEquals("roundtrip i=" + i, msg, decNew);
        }

        // Benchmark: 10,000 Spotify 16-byte GID encode+decode pairs (Legacy vs Optimized)
        final int N = 10_000;
        byte[][] gids = new byte[N][16];
        for (int i = 0; i < N; i++) rng.nextBytes(gids[i]);

        // Warmup
        for (int i = 0; i < 500; i++) {
            byte[] e = inv.encode(gids[i], 22);
            inv.decode(e, 16);
            byte[] e2 = legacyEncode(gids[i], 22, INV_ALPHABET);
            legacyDecode(e2, 16, INV_ALPHABET);
        }

        // Measure Legacy
        Runtime.getRuntime().gc();
        Debug.startAllocCounting();
        long legAlloc0 = Debug.getThreadAllocSize();
        long legGc0 = Debug.getGlobalGcInvocationCount();
        long t0 = System.nanoTime();
        int legSink = 0;
        for (int i = 0; i < N; i++) {
            byte[] e = legacyEncode(gids[i], 22, INV_ALPHABET);
            byte[] d = legacyDecode(e, 16, INV_ALPHABET);
            legSink ^= d[0];
        }
        double legMs = (System.nanoTime() - t0) / 1e6;
        long legAlloc = Debug.getThreadAllocSize() - legAlloc0;
        long legGc = Debug.getGlobalGcInvocationCount() - legGc0;
        Debug.stopAllocCounting();

        // Measure Optimized 128-bit Base62
        Runtime.getRuntime().gc();
        Debug.startAllocCounting();
        long optAlloc0 = Debug.getThreadAllocSize();
        long optGc0 = Debug.getGlobalGcInvocationCount();
        long t1 = System.nanoTime();
        int optSink = 0;
        for (int i = 0; i < N; i++) {
            byte[] e = inv.encode(gids[i], 22);
            byte[] d = inv.decode(e, 16);
            optSink ^= d[0];
        }
        double optMs = (System.nanoTime() - t1) / 1e6;
        long optAlloc = Debug.getThreadAllocSize() - optAlloc0;
        long optGc = Debug.getGlobalGcInvocationCount() - optGc0;
        Debug.stopAllocCounting();

        assertEquals(legSink, optSink);
        Log.i(TAG, String.format(Locale.US,
                "Base62 10k GID encode+decode | Legacy: %.2f ms (%.2f MB alloc, %d GCs) | 128-bit: %.2f ms (%.2f MB alloc, %d GCs) | Speedup: %.1fx (%.1fx less alloc)",
                legMs, legAlloc / (1024.0 * 1024.0), legGc,
                optMs, optAlloc / (1024.0 * 1024.0), optGc,
                legMs / Math.max(optMs, 0.001),
                (double) legAlloc / Math.max(optAlloc, 1L)));
    }

    @Test
    public void verifyShannonAndCipherPairParityAndBenchmark() throws Exception {
        assertTrue("NativeDecoders must be available", NativeDecoders.isAvailable());
        Random rng = new Random(0x54A9909L);

        // 1. Standalone Shannon parity across unaligned lengths, split encrypt/decrypt, stream(), macOnly()
        byte[] key = new byte[32];
        rng.nextBytes(key);
        Shannon jSh = new Shannon(false);
        Shannon nSh = new Shannon(true);
        assertTrue(nSh.isNative());
        jSh.key(key);
        nSh.key(key);

        int[] testLengths = {0, 1, 2, 3, 4, 5, 7, 15, 16, 17, 63, 64, 255, 256, 1024, 5000};
        for (int idx = 0; idx < testLengths.length; idx++) {
            int len = testLengths[idx];
            byte[] nonce = new byte[]{0, 0, (byte) (idx >> 8), (byte) idx};
            byte[] pt = new byte[len];
            rng.nextBytes(pt);

            byte[] jBuf = Arrays.copyOf(pt, len);
            byte[] nBuf = Arrays.copyOf(pt, len);
            jSh.nonce(nonce);
            nSh.nonce(nonce);
            jSh.encrypt(jBuf);
            nSh.encrypt(nBuf);
            assertArrayEquals("Shannon encrypt len=" + len, jBuf, nBuf);

            byte[] jMac = new byte[4];
            byte[] nMac = new byte[4];
            jSh.finish(jMac);
            nSh.finish(nMac);
            assertArrayEquals("Shannon encrypt MAC len=" + len, jMac, nMac);

            // Split decrypt: 3-byte header + remaining payload (exact CipherPair pattern!)
            jSh.nonce(nonce);
            nSh.nonce(nonce);
            if (len >= 3) {
                byte[] jH = Arrays.copyOfRange(jBuf, 0, 3);
                byte[] nH = Arrays.copyOfRange(nBuf, 0, 3);
                byte[] jP = Arrays.copyOfRange(jBuf, 3, len);
                byte[] nP = Arrays.copyOfRange(nBuf, 3, len);
                jSh.decrypt(jH);
                nSh.decrypt(nH);
                jSh.decrypt(jP);
                nSh.decrypt(nP);
                assertArrayEquals("split decrypt header len=" + len, jH, nH);
                assertArrayEquals("split decrypt payload len=" + len, jP, nP);
                byte[] jMac2 = new byte[4];
                byte[] nMac2 = new byte[4];
                jSh.finish(jMac2);
                nSh.finish(nMac2);
                assertArrayEquals("split decrypt MAC len=" + len, jMac, nMac2);
                assertArrayEquals("split decrypt MAC parity len=" + len, jMac2, nMac2);
            } else {
                jSh.decrypt(jBuf);
                nSh.decrypt(nBuf);
                assertArrayEquals("decrypt plaintext len=" + len, pt, nBuf);
                assertArrayEquals("decrypt parity len=" + len, jBuf, nBuf);
            }

            // stream() parity
            byte[] jStr = Arrays.copyOf(pt, len);
            byte[] nStr = Arrays.copyOf(pt, len);
            jSh.nonce(nonce);
            nSh.nonce(nonce);
            jSh.stream(jStr);
            nSh.stream(nStr);
            assertArrayEquals("stream len=" + len, jStr, nStr);
        }

        // 2. Cross-interop CipherPair parity: Java send -> Native recv AND Native send -> Java recv
        byte[] sendKey = new byte[32];
        byte[] recvKey = new byte[32];
        rng.nextBytes(sendKey);
        rng.nextBytes(recvKey);

        CipherPair javaSender = new CipherPair(sendKey, recvKey, false);
        CipherPair nativeReceiver = new CipherPair(recvKey, sendKey, true);
        CipherPair nativeSender = new CipherPair(sendKey, recvKey, true);
        CipherPair javaReceiver = new CipherPair(recvKey, sendKey, false);
        assertTrue(nativeSender.isNative());
        assertTrue(nativeReceiver.isNative());

        ByteArrayOutputStream wireJavaToNative = new ByteArrayOutputStream();
        ByteArrayOutputStream wireNativeToJava = new ByteArrayOutputStream();
        int[] pktSizes = {0, 1, 2, 3, 4, 5, 13, 64, 256, 1024, 4096, 8192};
        byte[][] payloads = new byte[pktSizes.length][];
        for (int i = 0; i < pktSizes.length; i++) {
            payloads[i] = new byte[pktSizes[i]];
            rng.nextBytes(payloads[i]);
            byte cmd = (byte) (0x10 + i);
            javaSender.sendEncoded(wireJavaToNative, cmd, payloads[i]);
            nativeSender.sendEncoded(wireNativeToJava, cmd, payloads[i]);
        }

        // Wire bytes MUST be 100% identical!
        assertArrayEquals("CipherPair wire bytes Java vs Native",
                wireJavaToNative.toByteArray(), wireNativeToJava.toByteArray());

        DataInputStream inForNative = new DataInputStream(new ByteArrayInputStream(wireJavaToNative.toByteArray()));
        DataInputStream inForJava = new DataInputStream(new ByteArrayInputStream(wireNativeToJava.toByteArray()));
        for (int i = 0; i < pktSizes.length; i++) {
            Packet pN = nativeReceiver.receiveEncoded(inForNative);
            Packet pJ = javaReceiver.receiveEncoded(inForJava);
            assertEquals((byte) (0x10 + i), pN.cmd);
            assertEquals((byte) (0x10 + i), pJ.cmd);
            assertArrayEquals("Native recv payload " + i, payloads[i], pN.payload);
            assertArrayEquals("Java recv payload " + i, payloads[i], pJ.payload);
        }

        // Verify tampered MAC throws GeneralSecurityException in native CipherPair
        byte[] corrupted = wireNativeToJava.toByteArray();
        corrupted[3 + pktSizes[0] + 2] ^= 0x01; // flip 1 bit in first packet's MAC
        CipherPair tamperRecv = new CipherPair(recvKey, sendKey, true);
        try {
            tamperRecv.receiveEncoded(new DataInputStream(new ByteArrayInputStream(corrupted)));
            fail("Expected GeneralSecurityException on bad MAC");
        } catch (GeneralSecurityException expected) {
            // expected
        }

        // 3. A/B Benchmark: 2,000 x 256B packets (send + receive) Java vs Native CipherPair
        final int PKTS = 2000;
        final int PAYLOAD_LEN = 256;
        byte[] benchPayload = new byte[PAYLOAD_LEN];
        rng.nextBytes(benchPayload);

        // Warmup
        benchmarkCipherPair(sendKey, recvKey, false, 200, benchPayload);
        benchmarkCipherPair(sendKey, recvKey, true, 200, benchPayload);

        double[] javaRes = benchmarkCipherPair(sendKey, recvKey, false, PKTS, benchPayload);
        double[] nativeRes = benchmarkCipherPair(sendKey, recvKey, true, PKTS, benchPayload);

        double totalMB = (PKTS * (double) (PAYLOAD_LEN + 7) * 2.0) / (1024.0 * 1024.0);
        Log.i(TAG, String.format(Locale.US,
                "CipherPair %dx%dB (enc+dec) | Java: %.2f ms (%.1f MB/s, %.0f KB alloc, %.0f GCs) | Native: %.2f ms (%.1f MB/s, %.0f KB alloc, %.0f GCs) | Speedup: %.2fx",
                PKTS, PAYLOAD_LEN,
                javaRes[0], totalMB / (javaRes[0] / 1000.0), javaRes[1] / 1024.0, javaRes[2],
                nativeRes[0], totalMB / (nativeRes[0] / 1000.0), nativeRes[1] / 1024.0, nativeRes[2],
                javaRes[0] / Math.max(nativeRes[0], 0.001)));
    }

    private static double[] benchmarkCipherPair(byte[] sendKey, byte[] recvKey, boolean useNative,
                                                int pkts, byte[] payload) throws Exception {
        CipherPair tx = new CipherPair(sendKey, recvKey, useNative);
        CipherPair rx = new CipherPair(recvKey, sendKey, useNative);
        ByteArrayOutputStream wire = new ByteArrayOutputStream(pkts * (payload.length + 16));

        Runtime.getRuntime().gc();
        Debug.startAllocCounting();
        long alloc0 = Debug.getThreadAllocSize();
        long gc0 = Debug.getGlobalGcInvocationCount();
        long t0 = System.nanoTime();

        for (int i = 0; i < pkts; i++) {
            tx.sendEncoded(wire, (byte) 0x42, payload);
        }
        byte[] allWire = wire.toByteArray();
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(allWire));
        int sink = 0;
        for (int i = 0; i < pkts; i++) {
            Packet p = rx.receiveEncoded(dis);
            sink ^= p.payload[0];
        }

        double ms = (System.nanoTime() - t0) / 1e6;
        long alloc = Debug.getThreadAllocSize() - alloc0;
        long gcs = Debug.getGlobalGcInvocationCount() - gc0;
        Debug.stopAllocCounting();

        if (sink == 0x7FFFFFFF) Log.v(TAG, "sink=" + sink);
        return new double[]{ms, (double) alloc, (double) gcs};
    }
}
