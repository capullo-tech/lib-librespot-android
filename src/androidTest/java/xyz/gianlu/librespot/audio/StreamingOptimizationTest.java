package xyz.gianlu.librespot.audio;

import android.os.Build;
import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import xyz.gianlu.librespot.audio.decrypt.AesAudioDecrypt;
import xyz.gianlu.librespot.common.Utils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

@RunWith(AndroidJUnit4.class)
public class StreamingOptimizationTest {
    private static final String TAG = "StreamOptBench";
    private static final byte[] AUDIO_AES_IV = new byte[]{
            (byte) 0x72, (byte) 0xe0, (byte) 0x67, (byte) 0xfb,
            (byte) 0xdd, (byte) 0xcb, (byte) 0xcf, (byte) 0x77,
            (byte) 0xeb, (byte) 0xe8, (byte) 0xbc, (byte) 0x64,
            (byte) 0x3f, (byte) 0x63, (byte) 0x0d, (byte) 0x93
    };
    private static final BigInteger IV_INT = new BigInteger(1, AUDIO_AES_IV);
    private static final BigInteger IV_DIFF = BigInteger.valueOf(0x100);

    /**
     * Exact legacy implementation (32 x 4 KB BigInteger + synchronized cipher.init/doFinal)
     * kept here solely as the bit-exact reference and benchmark baseline.
     */
    private static final class LegacyAesAudioDecrypt {
        private final SecretKeySpec secretKeySpec;
        private final Cipher cipher;

        LegacyAesAudioDecrypt(byte[] key) throws Exception {
            this.secretKeySpec = new SecretKeySpec(key, "AES");
            this.cipher = Cipher.getInstance("AES/CTR/NoPadding");
        }

        synchronized void decryptChunk(int chunkIndex, byte[] buffer) throws Exception {
            BigInteger iv = IV_INT.add(BigInteger.valueOf((long) CHUNK_SIZE * chunkIndex / 16));
            for (int i = 0; i < buffer.length; i += 4096) {
                cipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, new IvParameterSpec(Utils.toByteArray(iv)));
                int count = Math.min(4096, buffer.length - i);
                int processed = cipher.doFinal(buffer, i, count, buffer, i);
                if (count != processed) throw new IOException("Short decrypt: " + processed);
                iv = iv.add(IV_DIFF);
            }
        }
    }

    private static long parseLongStat(String key) {
        String val = Debug.getRuntimeStat(key);
        if (val == null || val.isEmpty()) return -1L;
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    @Test
    public void verifyAesAudioDecryptBitExactAndThreadSafe() throws Exception {
        Random rng = new Random(42);
        byte[] key = new byte[16];
        rng.nextBytes(key);

        LegacyAesAudioDecrypt legacy = new LegacyAesAudioDecrypt(key);
        AesAudioDecrypt fast = new AesAudioDecrypt(key);

        int[] chunkIndices = {0, 1, 2, 7, 100, 10_000};
        int[] lengths = {CHUNK_SIZE, 50_000, 4096, 13, 0};

        for (int idx : chunkIndices) {
            for (int len : lengths) {
                byte[] original = new byte[len];
                rng.nextBytes(original);

                byte[] ref = Arrays.copyOf(original, len);
                legacy.decryptChunk(idx, ref);

                // In-place
                byte[] inPlace = Arrays.copyOf(original, len);
                fast.decryptChunk(idx, inPlace);
                assertArrayEquals("In-place mismatch idx=" + idx + " len=" + len, ref, inPlace);

                // Out-of-place (verifies src untouched for async cache write!)
                byte[] srcCopy = Arrays.copyOf(original, len);
                byte[] dst = new byte[len];
                fast.decryptChunk(idx, srcCopy, dst);
                assertArrayEquals("Out-of-place mismatch idx=" + idx + " len=" + len, ref, dst);
                assertArrayEquals("Out-of-place mutated src idx=" + idx, original, srcCopy);
            }
        }

        // Concurrent 4-thread decrypt parity check on a single shared AesAudioDecrypt
        int numChunks = 32;
        byte[][] originals = new byte[numChunks][CHUNK_SIZE];
        byte[][] expected = new byte[numChunks][];
        for (int i = 0; i < numChunks; i++) {
            rng.nextBytes(originals[i]);
            expected[i] = Arrays.copyOf(originals[i], CHUNK_SIZE);
            legacy.decryptChunk(i, expected[i]);
        }

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < numChunks; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    byte[] out = new byte[CHUNK_SIZE];
                    fast.decryptChunk(idx, originals[idx], out);
                    assertArrayEquals("Concurrent mismatch idx=" + idx, expected[idx], out);
                    return null;
                }));
            }
            for (Future<Void> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void benchmarkAesAudioDecrypt() throws Exception {
        Log.i(TAG, String.format(Locale.US, "DEVICE | model=%s | abi=%s | sdk=%d",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT));

        final int chunks = 80; // 10 MB (80 x 128 KB)
        final long totalBytes = (long) chunks * CHUNK_SIZE;
        final int warmups = 2;
        final int runs = 5;

        Random rng = new Random(1337);
        byte[] key = new byte[16];
        rng.nextBytes(key);
        byte[][] srcChunks = new byte[chunks][CHUNK_SIZE];
        for (int i = 0; i < chunks; i++) rng.nextBytes(srcChunks[i]);
        byte[] scratch = new byte[CHUNK_SIZE];

        LegacyAesAudioDecrypt legacy = new LegacyAesAudioDecrypt(key);
        AesAudioDecrypt fast = new AesAudioDecrypt(key);

        measure("Legacy AES 1T (10MB)", totalBytes, warmups, runs, () -> {
            for (int i = 0; i < chunks; i++) {
                System.arraycopy(srcChunks[i], 0, scratch, 0, CHUNK_SIZE);
                legacy.decryptChunk(i, scratch);
            }
            return null;
        });

        measure("Optimized AES 1T (10MB)", totalBytes, warmups, runs, () -> {
            for (int i = 0; i < chunks; i++) {
                fast.decryptChunk(i, srcChunks[i], scratch);
            }
            return null;
        });

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            byte[][] dst4 = new byte[4][CHUNK_SIZE];
            measure("Legacy AES 4T (10MB)", totalBytes, warmups, runs, () -> {
                List<Future<Void>> futs = new ArrayList<>(4);
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    futs.add(pool.submit(() -> {
                        byte[] buf = dst4[tid];
                        for (int i = tid; i < chunks; i += 4) {
                            System.arraycopy(srcChunks[i], 0, buf, 0, CHUNK_SIZE);
                            legacy.decryptChunk(i, buf);
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : futs) f.get();
                return null;
            });

            measure("Optimized AES 4T (10MB)", totalBytes, warmups, runs, () -> {
                List<Future<Void>> futs = new ArrayList<>(4);
                for (int t = 0; t < 4; t++) {
                    final int tid = t;
                    futs.add(pool.submit(() -> {
                        byte[] buf = dst4[tid];
                        for (int i = tid; i < chunks; i += 4) {
                            fast.decryptChunk(i, srcChunks[i], buf);
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : futs) f.get();
                return null;
            });
        } finally {
            pool.shutdownNow();
        }
    }

    private static void measure(String label, long bytes, int warmups, int runs, Callable<Void> body) throws Exception {
        for (int i = 0; i < warmups; i++) body.call();

        double[] wallMs = new double[runs];
        long[] allocB = new long[runs];
        long[] gcs = new long[runs];

        for (int i = 0; i < runs; i++) {
            System.gc();
            long g0 = parseLongStat("art.gc.gc-count");
            long a0 = parseLongStat("art.gc.bytes-allocated");
            long t0 = System.nanoTime();
            body.call();
            long t1 = System.nanoTime();
            long a1 = parseLongStat("art.gc.bytes-allocated");
            long g1 = parseLongStat("art.gc.gc-count");

            wallMs[i] = (t1 - t0) / 1_000_000.0;
            allocB[i] = (a0 >= 0 && a1 >= 0) ? (a1 - a0) : -1;
            gcs[i] = (g0 >= 0 && g1 >= 0) ? (g1 - g0) : -1;
        }

        Arrays.sort(wallMs);
        Arrays.sort(allocB);
        double medMs = wallMs[runs / 2];
        long medAlloc = allocB[runs / 2];
        long totalGcs = 0;
        for (long g : gcs) if (g > 0) totalGcs += g;
        double mbps = (bytes / (1024.0 * 1024.0)) / (medMs / 1000.0);

        Log.i(TAG, String.format(Locale.US,
                "BENCH | %-26s | wall=%6.2fms | %7.1f MB/s | alloc=%7.1fKB | gcs=%d",
                label, medMs, mbps, medAlloc / 1024.0, totalGcs));
    }

    @Test
    public void verifyAbsChunkedInputStreamRaceEvictionAndClose() throws Exception {
        final int numChunks = 40;
        final int totalSize = numChunks * CHUNK_SIZE;
        final byte[][] backing = new byte[numChunks][CHUNK_SIZE];
        Random rng = new Random(99);
        for (int i = 0; i < numChunks; i++) rng.nextBytes(backing[i]);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            final byte[][] buf = new byte[numChunks][];
            final boolean[] avail = new boolean[numChunks];
            final boolean[] req = new boolean[numChunks];
            final AtomicInteger fetchCount = new AtomicInteger(0);

            AbsChunkedInputStream stream = new AbsChunkedInputStream(true) {
                @Override protected byte[][] buffer() { return buf; }
                @Override public int size() { return totalSize; }
                @Override protected boolean[] requestedChunks() { return req; }
                @Override protected boolean[] availableChunks() { return avail; }
                @Override protected int chunks() { return numChunks; }
                @Override protected void requestChunkFromStream(int index) {
                    fetchCount.incrementAndGet();
                    pool.execute(() -> {
                        // Zero-delay delivery to maximize race overlap with checkAvailability()
                        publishChunk(index, Arrays.copyOf(backing[index], CHUNK_SIZE));
                    });
                }
                @Override public void streamReadHalted(int chunk, long time) {}
                @Override public void streamReadResumed(int chunk, long time) {}
            };

            // 1. Sequential read across all 40 chunks with eviction of earlier chunks
            byte[] readBuf = new byte[8192];
            int offset = 0;
            while (offset < totalSize) {
                int n = stream.read(readBuf, 0, readBuf.length);
                assertTrue("Expected positive read at offset=" + offset, n > 0);
                int chunkIdx = offset / CHUNK_SIZE;
                int chunkOff = offset % CHUNK_SIZE;
                for (int k = 0; k < n; k++) {
                    assertEquals(backing[chunkIdx][chunkOff + k], readBuf[k]);
                }
                offset += n;
                if (chunkIdx >= 4) {
                    stream.evictChunk(chunkIdx - 4);
                }
            }
            assertEquals(-1, stream.read(readBuf, 0, 16));

            // 2. Seek back into an evicted chunk and confirm transparent re-fetch + bit-exact read
            int beforeRefetch = fetchCount.get();
            stream.seek(CHUNK_SIZE * 2 + 123);
            byte[] seekBuf = new byte[4096];
            int got = stream.read(seekBuf, 0, seekBuf.length);
            assertEquals(4096, got);
            assertTrue("Evicted chunk should have been re-fetched", fetchCount.get() > beforeRefetch);
            assertArrayEquals(Arrays.copyOfRange(backing[2], 123, 123 + 4096), seekBuf);

            stream.close();

            // 3. Verify close() immediately unblocks a waiting read()
            final byte[][] buf2 = new byte[2][];
            final boolean[] avail2 = new boolean[2];
            final boolean[] req2 = new boolean[2];
            AbsChunkedInputStream blockingStream = new AbsChunkedInputStream(true) {
                @Override protected byte[][] buffer() { return buf2; }
                @Override public int size() { return 2 * CHUNK_SIZE; }
                @Override protected boolean[] requestedChunks() { return req2; }
                @Override protected boolean[] availableChunks() { return avail2; }
                @Override protected int chunks() { return 2; }
                @Override protected void requestChunkFromStream(int index) {
                    // Never delivers, simulating stalled network
                }
                @Override public void streamReadHalted(int chunk, long time) {}
                @Override public void streamReadResumed(int chunk, long time) {}
            };

            CountDownLatch exited = new CountDownLatch(1);
            AtomicReference<Throwable> readErr = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    blockingStream.read(new byte[64], 0, 64);
                    fail("Expected IOException on closed stream");
                } catch (IOException expected) {
                    readErr.set(expected);
                } finally {
                    exited.countDown();
                }
            });
            reader.start();
            Thread.sleep(50);
            blockingStream.close();
            assertTrue("close() must unblock waiting read()", exited.await(2, TimeUnit.SECONDS));
            assertTrue("Expected IOException", readErr.get() instanceof IOException);
        } finally {
            pool.shutdownNow();
        }
    }
}
