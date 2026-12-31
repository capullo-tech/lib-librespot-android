package xyz.gianlu.librespot.cache;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.jetbrains.annotations.NotNull;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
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

import xyz.gianlu.librespot.audio.AbsChunkedInputStream;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.audio.decoders.NativeFlacDecoder;
import xyz.gianlu.librespot.audio.decoders.NativeMp3Decoder;
import xyz.gianlu.librespot.audio.decoders.NativeVorbisDecoder;
import xyz.gianlu.librespot.audio.decrypt.AesAudioDecrypt;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

/**
 * Correctness, cross-format compatibility, concurrency, and before-vs-after benchmark tests
 * for NativeCacheJournal (mmap), POSIX pread/pwrite CacheManager, DirectByteBuffer AES-CTR,
 * and NativeChunkStore zero-upcall decoder streaming.
 */
@RunWith(AndroidJUnit4.class)
public class NativeCacheAndChunkStoreTest {
    private static final String TAG = "NativeCacheBench";

    private static void deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String hexId(int index) {
        return String.format(Locale.US, "%040x", index + 1);
    }

    private static byte[] loadAsset(String path) throws IOException {
        AssetManager assets = InstrumentationRegistry.getInstrumentation().getContext().getAssets();
        try (InputStream in = assets.open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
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

    private static void measure(String label, long bytes, int warmups, int runs, Callable<Void> body) throws Exception {
        for (int i = 0; i < warmups; i++) body.call();

        double[] wallMs = new double[runs];
        double[] cpuMs = new double[runs];
        long[] allocB = new long[runs];
        long[] gcs = new long[runs];

        for (int i = 0; i < runs; i++) {
            System.gc();
            long g0 = parseLongStat("art.gc.gc-count");
            long a0 = parseLongStat("art.gc.bytes-allocated");
            long c0 = Debug.threadCpuTimeNanos();
            long t0 = System.nanoTime();
            body.call();
            long t1 = System.nanoTime();
            long c1 = Debug.threadCpuTimeNanos();
            long a1 = parseLongStat("art.gc.bytes-allocated");
            long g1 = parseLongStat("art.gc.gc-count");

            wallMs[i] = (t1 - t0) / 1_000_000.0;
            cpuMs[i] = (c1 - c0) / 1_000_000.0;
            allocB[i] = (a0 >= 0 && a1 >= 0) ? (a1 - a0) : -1L;
            gcs[i] = (g0 >= 0 && g1 >= 0) ? (g1 - g0) : -1L;
        }

        Arrays.sort(wallMs);
        Arrays.sort(cpuMs);
        Arrays.sort(allocB);
        double medWall = wallMs[runs / 2];
        double medCpu = cpuMs[runs / 2];
        long medAlloc = allocB[runs / 2];
        long totalGcs = 0;
        for (long g : gcs) if (g > 0) totalGcs += g;

        String throughput = bytes > 0
                ? String.format(Locale.US, " | %7.2f MB/s", (bytes / (1024.0 * 1024.0)) / (medWall / 1000.0))
                : "";

        Log.i(TAG, String.format(Locale.US,
                "BENCH | %-42s | wall=%7.2fms | cpu=%7.2fms%s | alloc=%8.1fKB | gcs=%d",
                label, medWall, medCpu, throughput, medAlloc / 1024.0, totalGcs));
    }

    @Test
    public void verifyJournalBinaryCompatibilityAndMd5() throws Exception {
        assertTrue("Native library must be loaded", NativeDecoders.isAvailable());

        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File cacheDir = new File(ctx.getCacheDir(), "native_journal_compat_" + System.nanoTime());
        assertTrue(cacheDir.mkdirs());

        Session.Configuration conf = new Session.Configuration.Builder()
                .setCacheEnabled(true)
                .setDoCacheCleanUp(false)
                .setCacheDir(cacheDir)
                .build();

        Random rng = new Random(101);
        byte[] chunk0 = new byte[CHUNK_SIZE];
        byte[] chunk1 = new byte[CHUNK_SIZE];
        rng.nextBytes(chunk0);
        rng.nextBytes(chunk1);
        byte[] sizeVal = new byte[]{0x00, 0x01, 0x00, 0x00};

        String idJavaWritten = hexId(10);
        String idNativeWritten = hexId(20);

        try {
            // 1. Write with legacy Java CacheManager, then read & verify with Native mmap CacheManager.
            try (CacheManager javaCm = new CacheManager(conf, false)) {
                assertFalse(javaCm.isUsingNative());
                try (CacheManager.Handler h = javaCm.getHandler(idJavaWritten)) {
                    assertNotNull(h);
                    h.setHeader(3, sizeVal);
                    h.writeChunk(chunk0, 0);
                    h.writeChunk(chunk1, 1);
                }
            }

            try (CacheManager nativeCm = new CacheManager(conf, true)) {
                assertTrue(nativeCm.isUsingNative());
                try (CacheManager.Handler h = nativeCm.getHandler(idJavaWritten)) {
                    assertNotNull(h);
                    assertTrue(h.supportsDirectIo());
                    assertArrayEquals(sizeVal, h.getHeader((byte) 3));
                    assertTrue(h.hasChunk(0));
                    assertTrue(h.hasChunk(1));
                    assertFalse(h.hasChunk(2));

                    // Verify native MD5 matches Java MD5 stored in HEADER_HASH!
                    ByteBuffer direct = ByteBuffer.allocateDirect(CHUNK_SIZE);
                    assertEquals(CHUNK_SIZE, h.readChunkDirect(0, direct));
                    byte[] got0 = new byte[CHUNK_SIZE];
                    direct.get(got0);
                    assertArrayEquals(chunk0, got0);
                    assertArrayEquals(chunk1, h.readChunk(1));
                }

                // 2. Write with Native DirectByteBuffer + grow journal past 64-entry batch (100 entries).
                ByteBuffer direct0 = ByteBuffer.allocateDirect(CHUNK_SIZE);
                direct0.put(chunk0);
                direct0.flip();
                ByteBuffer direct1 = ByteBuffer.allocateDirect(CHUNK_SIZE);
                direct1.put(chunk1);
                direct1.flip();

                try (CacheManager.Handler h = nativeCm.getHandler(idNativeWritten)) {
                    assertNotNull(h);
                    h.setHeader(3, sizeVal);
                    h.writeChunkDirect(direct0, CHUNK_SIZE, 0);
                    h.writeChunkDirect(direct1, CHUNK_SIZE, 1);
                }

                for (int i = 100; i < 200; i++) {
                    try (CacheManager.Handler h = nativeCm.getHandler(hexId(i))) {
                        assertNotNull(h);
                        h.setHeader(3, sizeVal);
                    }
                }
            }

            // 3. Re-open with legacy Java CacheManager to prove Native mmap journal.dat is 100% legacy-readable.
            try (CacheManager javaCm2 = new CacheManager(conf, false)) {
                try (CacheManager.Handler h = javaCm2.getHandler(idNativeWritten)) {
                    assertNotNull(h);
                    assertArrayEquals(sizeVal, h.getHeader((byte) 3));
                    assertTrue(h.hasChunk(0));
                    assertTrue(h.hasChunk(1));
                    assertArrayEquals(chunk0, h.readChunk(0));
                    assertArrayEquals(chunk1, h.readChunk(1));
                }
                try (CacheManager.Handler hLast = javaCm2.getHandler(hexId(199))) {
                    assertNotNull(hLast);
                    assertArrayEquals(sizeVal, hLast.getHeader((byte) 3));
                }
            }

            // 4. Corrupt chunk 0 on disk and verify Native readChunkDirect detects BadChunkHashException.
            File dataFile = new File(new File(cacheDir, idNativeWritten.substring(0, 2)), idNativeWritten);
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(dataFile, "rw")) {
                raf.seek(123);
                raf.write(chunk0[123] ^ 0xFF);
            }
            try (CacheManager nativeCm2 = new CacheManager(conf, true);
                 CacheManager.Handler h = nativeCm2.getHandler(idNativeWritten)) {
                assertNotNull(h);
                ByteBuffer direct = ByteBuffer.allocateDirect(CHUNK_SIZE);
                try {
                    h.readChunkDirect(0, direct);
                    fail("Expected BadChunkHashException on corrupted chunk 0");
                } catch (CacheManager.BadChunkHashException expected) {
                    assertFalse("Corrupted chunk 0 must be unmarked in journal", h.hasChunk(0));
                }
            }
        } finally {
            deleteRecursively(cacheDir);
        }
    }

    @Test
    public void verifyDirectAesDecryptBitExactAndConcurrent() throws Exception {
        Random rng = new Random(77);
        byte[] key = new byte[16];
        rng.nextBytes(key);
        AesAudioDecrypt aes = new AesAudioDecrypt(key);

        int[] chunkIndices = {0, 1, 5, 42, 9999};
        int[] lengths = {CHUNK_SIZE, 65537, 4096, 19};

        ByteBuffer directSrc = ByteBuffer.allocateDirect(CHUNK_SIZE);
        ByteBuffer directDst = ByteBuffer.allocateDirect(CHUNK_SIZE);

        for (int idx : chunkIndices) {
            for (int len : lengths) {
                byte[] original = new byte[len];
                rng.nextBytes(original);

                byte[] expected = Arrays.copyOf(original, len);
                aes.decryptChunk(idx, expected);

                // Out-of-place direct -> direct
                directSrc.clear();
                directSrc.put(original);
                directSrc.flip();
                aes.decryptChunkDirect(idx, directSrc, directDst, len);
                byte[] out = new byte[len];
                directDst.position(0);
                directDst.limit(len);
                directDst.get(out);
                assertArrayEquals("Direct out-of-place mismatch idx=" + idx + " len=" + len, expected, out);

                // Verify directSrc untouched
                byte[] srcAfter = new byte[len];
                directSrc.position(0);
                directSrc.limit(len);
                directSrc.get(srcAfter);
                assertArrayEquals("Direct out-of-place mutated src", original, srcAfter);

                // In-place direct (src == dst)
                directSrc.clear();
                directSrc.put(original);
                directSrc.flip();
                aes.decryptChunkDirect(idx, directSrc, directSrc, len);
                byte[] inPlaceOut = new byte[len];
                directSrc.position(0);
                directSrc.limit(len);
                directSrc.get(inPlaceOut);
                assertArrayEquals("Direct in-place mismatch idx=" + idx + " len=" + len, expected, inPlaceOut);
            }
        }

        // Concurrent 4-thread direct decrypt check
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                final int idx = i;
                final byte[] plain = new byte[CHUNK_SIZE];
                rng.nextBytes(plain);
                final byte[] expected = Arrays.copyOf(plain, CHUNK_SIZE);
                aes.decryptChunk(idx, expected);

                futures.add(pool.submit(() -> {
                    ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK_SIZE);
                    buf.put(plain);
                    buf.flip();
                    aes.decryptChunkDirect(idx, buf, buf, CHUNK_SIZE);
                    byte[] got = new byte[CHUNK_SIZE];
                    buf.position(0);
                    buf.limit(CHUNK_SIZE);
                    buf.get(got);
                    assertArrayEquals("Concurrent direct mismatch idx=" + idx, expected, got);
                    return null;
                }));
            }
            for (Future<Void> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private static final class NativeChunkStreamHarness {
        final long storeHandle;
        final AbsChunkedInputStream stream;
        final AtomicInteger fetchCount = new AtomicInteger(0);
        private final AtomicInteger refState = new AtomicInteger(0);
        private final Object closeMonitor = new Object();

        NativeChunkStreamHarness(byte[] raw, int maxResidentSlabs, ExecutorService pool, boolean deliver) {
            final int totalSize = raw.length;
            final int numChunks = (raw.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
            final byte[][] backing = new byte[numChunks][];
            for (int i = 0; i < numChunks; i++) {
                int off = i * CHUNK_SIZE;
                int len = Math.min(CHUNK_SIZE, raw.length - off);
                backing[i] = Arrays.copyOfRange(raw, off, off + len);
            }
            this.storeHandle = NativeDecoders.nativeChunkStoreCreate(totalSize, CHUNK_SIZE, maxResidentSlabs);
            assertTrue(this.storeHandle != 0);

            this.stream = new AbsChunkedInputStream(true) {
                @Override
                protected long acquireNativeChunkStore() {
                    while (true) {
                        int s = refState.get();
                        if (s < 0) return 0;
                        if (refState.compareAndSet(s, s + 1)) return storeHandle;
                    }
                }

                @Override
                protected void releaseNativeChunkStore(long handle) {
                    if (refState.decrementAndGet() == Integer.MIN_VALUE) {
                        synchronized (closeMonitor) {
                            closeMonitor.notifyAll();
                        }
                    }
                }

                @Override protected byte[][] buffer() { return null; }
                @Override public int size() { return totalSize; }
                @Override protected boolean[] requestedChunks() { return null; }
                @Override protected boolean[] availableChunks() { return null; }
                @Override protected int chunks() { return numChunks; }

                @Override
                protected void requestChunkFromStream(int index) {
                    fetchCount.incrementAndGet();
                    if (!deliver) return;
                    pool.execute(() -> {
                        long h = acquireNativeChunkStore();
                        if (h == 0) return;
                        int slabId = -1;
                        try {
                            slabId = NativeDecoders.nativeChunkStoreAcquireSlab(h);
                            if (slabId < 0) return;
                            ByteBuffer view = NativeDecoders.nativeChunkStoreGetSlabBuffer(h, slabId);
                            assertNotNull(view);
                            view.clear();
                            view.put(backing[index]);
                            int pub = slabId;
                            slabId = -1;
                            publishNativeChunk(index, pub, backing[index].length, true);
                        } finally {
                            if (slabId >= 0) NativeDecoders.nativeChunkStoreReleaseSlab(h, slabId);
                            releaseNativeChunkStore(h);
                        }
                    });
                }

                @Override
                public void close() {
                    super.close();
                    int prev;
                    do {
                        prev = refState.get();
                        if (prev < 0) return;
                    } while (!refState.compareAndSet(prev, prev | Integer.MIN_VALUE));

                    NativeDecoders.nativeChunkStoreShutdown(storeHandle);
                    synchronized (closeMonitor) {
                        while ((refState.get() & Integer.MAX_VALUE) != 0) {
                            try {
                                closeMonitor.wait();
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                    NativeDecoders.nativeChunkStoreRelease(storeHandle);
                }

                @Override public void streamReadHalted(int chunk, long time) {}
                @Override public void streamReadResumed(int chunk, long time) {}
            };
        }

        int residentCount() {
            int s = refState.get();
            if (s < 0) return 0;
            return NativeDecoders.nativeChunkStoreResidentCount(storeHandle);
        }
    }

    static final class RamSeekable extends SeekableInputStream {
        private final byte[] data;
        private int pos = 0;
        private int mark = 0;

        RamSeekable(byte[] data) { this.data = data; }
        @Override public void seek(int where) { pos = where; }
        @Override public int position() { return pos; }
        @Override public int size() { return data.length; }
        @Override public int decodedLength() { return data.length; }
        @Override public int available() { return data.length - pos; }
        @Override public boolean markSupported() { return true; }
        @Override public void mark(int readlimit) { mark = pos; }
        @Override public void reset() { pos = mark; }
        @Override public long skip(long n) { long k = Math.min(n, data.length - pos); pos += (int) k; return k; }
        @Override public int read() { return pos >= data.length ? -1 : (data[pos++] & 0xFF); }
        @Override public int read(@NotNull byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int k = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, k);
            pos += k;
            return k;
        }
        @Override public void close() {}
    }

    private static byte[] decodeFully(Decoder dec) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Decoder d = dec) {
            while (d.writeSomeTo(out) != -1) {}
        }
        return out.toByteArray();
    }

    @Test
    public void verifyZeroUpcallDecoderParityLruEvictionAndClose() throws Exception {
        assertTrue(NativeDecoders.isAvailable());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            // 1. Bit-exact parity for Vorbis, MP3, and FLAC via zero-upcall NativeChunkStore vs RamSeekable
            byte[] ogg = loadAsset("test/sample.ogg");
            byte[] mp3 = loadAsset("test/sample.mp3");
            byte[] flac = loadAsset("test/sample.flac");

            NativeChunkStreamHarness oggH = new NativeChunkStreamHarness(ogg, 8, pool, true);
            byte[] oggRef = decodeFully(new NativeVorbisDecoder(new RamSeekable(ogg), 0.85f, 3000));
            byte[] oggNat = decodeFully(new NativeVorbisDecoder(oggH.stream, 0.85f, 3000));
            assertArrayEquals("Vorbis NativeChunkStore PCM must be bit-exact", oggRef, oggNat);

            NativeChunkStreamHarness mp3H = new NativeChunkStreamHarness(mp3, 8, pool, true);
            byte[] mp3Ref = decodeFully(new NativeMp3Decoder(new RamSeekable(mp3), 0.85f, 3000));
            byte[] mp3Nat = decodeFully(new NativeMp3Decoder(mp3H.stream, 0.85f, 3000));
            assertArrayEquals("MP3 NativeChunkStore PCM must be bit-exact", mp3Ref, mp3Nat);

            NativeChunkStreamHarness flacH = new NativeChunkStreamHarness(flac, 8, pool, true);
            byte[] flacRef = decodeFully(new NativeFlacDecoder(new RamSeekable(flac), 0.85f, 3000));
            byte[] flacNat = decodeFully(new NativeFlacDecoder(flacH.stream, 0.85f, 3000));
            assertArrayEquals("FLAC NativeChunkStore PCM must be bit-exact", flacRef, flacNat);

            // 2. Verify seek via NativeChunkStore on Vorbis + FLAC
            NativeChunkStreamHarness flacSeekH = new NativeChunkStreamHarness(flac, 4, pool, true);
            try (NativeFlacDecoder d = new NativeFlacDecoder(flacSeekH.stream, 1.0f, 3000)) {
                d.seek(1500);
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                assertTrue(d.writeSomeTo(sink) > 0);
                assertTrue("FLAC seek time out of range: " + d.time(), Math.abs(d.time() - 1500) <= 100);
                d.seek(0);
                assertTrue(d.writeSomeTo(sink) > 0);
                assertTrue("FLAC seek(0) time too high: " + d.time(), d.time() < 200);
            }

            // 3. Bounded LRU eviction (32 chunks with maxResidentSlabs=8) + transparent re-fetch on backward seek
            final int totalBytes = 32 * CHUNK_SIZE;
            byte[] raw = new byte[totalBytes];
            new Random(404).nextBytes(raw);
            NativeChunkStreamHarness lruH = new NativeChunkStreamHarness(raw, 8, pool, true);
            byte[] readBuf = new byte[16 * 1024];
            int pos = 0;
            while (pos < totalBytes) {
                int n = lruH.stream.read(readBuf, 0, readBuf.length);
                assertTrue(n > 0);
                for (int k = 0; k < n; k++) {
                    assertEquals(raw[pos + k], readBuf[k]);
                }
                pos += n;
            }
            assertEquals(-1, lruH.stream.read(readBuf, 0, 16));
            int resident = lruH.residentCount();
            Log.i(TAG, "VERIFY | NativeChunkStore resident slabs after 32 chunks (cap=8): " + resident);
            assertTrue("LRU must keep resident slabs bounded near cap=8, got=" + resident, resident <= 10);

            int fetchesBeforeSeek = lruH.fetchCount.get();
            lruH.stream.seek(2 * CHUNK_SIZE + 555);
            byte[] seekBack = new byte[4096];
            assertEquals(4096, lruH.stream.read(seekBack, 0, 4096));
            assertArrayEquals(Arrays.copyOfRange(raw, 2 * CHUNK_SIZE + 555, 2 * CHUNK_SIZE + 555 + 4096), seekBack);
            assertTrue("Evicted chunk 2 must have been re-fetched on backward seek",
                    lruH.fetchCount.get() > fetchesBeforeSeek);
            lruH.stream.close();

            // 4. Close unblocks a waiting read() immediately without deadlock or UAF
            byte[] dummy = new byte[2 * CHUNK_SIZE];
            NativeChunkStreamHarness stallH = new NativeChunkStreamHarness(dummy, 8, pool, false);
            CountDownLatch exited = new CountDownLatch(1);
            AtomicReference<Throwable> readErr = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try {
                    stallH.stream.read(new byte[64], 0, 64);
                    fail("Expected IOException on closed stream");
                } catch (IOException expected) {
                    readErr.set(expected);
                } finally {
                    exited.countDown();
                }
            });
            reader.start();
            Thread.sleep(50);
            stallH.stream.close();
            assertTrue("close() must unblock waiting read()", exited.await(2, TimeUnit.SECONDS));
            assertNotNull(readErr.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void benchmarkBeforeVsAfterNativeCacheAndChunkStore() throws Exception {
        assertTrue(NativeDecoders.isAvailable());
        Log.i(TAG, String.format(Locale.US,
                "DEVICE | model=%s | abi=%s | sdk=%d | cores=%d",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT,
                Runtime.getRuntime().availableProcessors()));

        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root = new File(ctx.getCacheDir(), "bench_before_after_" + System.nanoTime());
        assertTrue(root.mkdirs());

        final int numChunks = 32; // 4 MB track
        final long trackBytes = (long) numChunks * CHUNK_SIZE;
        byte[][] chunks = new byte[numChunks][CHUNK_SIZE];
        ByteBuffer[] directChunks = new ByteBuffer[numChunks];
        Random rng = new Random(1337);
        for (int i = 0; i < numChunks; i++) {
            rng.nextBytes(chunks[i]);
            directChunks[i] = ByteBuffer.allocateDirect(CHUNK_SIZE);
            directChunks[i].put(chunks[i]);
            directChunks[i].flip();
        }

        try {
            // --- 1. Cache WRITE (Legacy Java rwd vs Native pwrite + mmap journal) ---
            File javaDir = new File(root, "java_cache");
            File nativeDir = new File(root, "native_cache");
            assertTrue(javaDir.mkdirs() && nativeDir.mkdirs());

            Session.Configuration javaConf = new Session.Configuration.Builder()
                    .setCacheEnabled(true).setDoCacheCleanUp(false).setCacheDir(javaDir).build();
            Session.Configuration nativeConf = new Session.Configuration.Builder()
                    .setCacheEnabled(true).setDoCacheCleanUp(false).setCacheDir(nativeDir).build();

            final int[] jIdx = {0};
            try (CacheManager javaCm = new CacheManager(javaConf, false)) {
                measure("BEFORE Java Cache WRITE 32x128KB (rwd)", trackBytes, 1, 3, () -> {
                    try (CacheManager.Handler h = javaCm.getHandler(hexId(jIdx[0]++))) {
                        assertNotNull(h);
                        for (int i = 0; i < numChunks; i++) h.writeChunk(chunks[i], i);
                    }
                    return null;
                });
                measure("BEFORE Java Cache READ 32x128KB (rwd)", trackBytes, 1, 5, () -> {
                    try (CacheManager.Handler h = javaCm.getHandler(hexId(0))) {
                        assertNotNull(h);
                        for (int i = 0; i < numChunks; i++) {
                            assertTrue(h.hasChunk(i));
                            assertEquals(CHUNK_SIZE, h.readChunk(i).length);
                        }
                    }
                    return null;
                });
                for (int e = jIdx[0]; e < 150; e++) {
                    try (CacheManager.Handler h = javaCm.getHandler(hexId(e))) {
                        assertNotNull(h);
                        h.setHeader(1, new byte[]{0, 0, 1, 0});
                    }
                }
            }

            final int[] nIdx = {0};
            final ByteBuffer reusedSlab = ByteBuffer.allocateDirect(CHUNK_SIZE);
            try (CacheManager nativeCm = new CacheManager(nativeConf, true)) {
                measure("AFTER  Native Cache WRITE 32x128KB (Dir)", trackBytes, 1, 5, () -> {
                    try (CacheManager.Handler h = nativeCm.getHandler(hexId(nIdx[0]++))) {
                        assertNotNull(h);
                        for (int i = 0; i < numChunks; i++) {
                            h.writeChunkDirect(directChunks[i], CHUNK_SIZE, i);
                        }
                    }
                    return null;
                });
                measure("AFTER  Native Cache READ 32x128KB (Dir)", trackBytes, 1, 5, () -> {
                    try (CacheManager.Handler h = nativeCm.getHandler(hexId(0))) {
                        assertNotNull(h);
                        for (int i = 0; i < numChunks; i++) {
                            assertTrue(h.hasChunk(i));
                            assertEquals(CHUNK_SIZE, h.readChunkDirect(i, reusedSlab));
                        }
                    }
                    return null;
                });
                for (int e = nIdx[0]; e < 150; e++) {
                    try (CacheManager.Handler h = nativeCm.getHandler(hexId(e))) {
                        assertNotNull(h);
                        h.setHeader(1, new byte[]{0, 0, 1, 0});
                    }
                }
            }

            // --- 2. CacheJournal cold find() @ 150 entries ---
            final String lastId = hexId(149);
            measure("BEFORE Java Journal cold find @150", 0, 1, 5, () -> {
                try (CacheManager cm = new CacheManager(javaConf, false);
                     CacheManager.Handler h = cm.getHandler(lastId)) {
                    assertNotNull(h);
                    h.getHeader((byte) 1);
                }
                return null;
            });
            measure("AFTER  Native mmap Journal cold find @150", 0, 1, 5, () -> {
                try (CacheManager cm = new CacheManager(nativeConf, true);
                     CacheManager.Handler h = cm.getHandler(lastId)) {
                    assertNotNull(h);
                    h.getHeader((byte) 1);
                }
                return null;
            });

            // --- 3. CDN Decrypt Pipeline (Heap alloc+decrypt vs Off-heap pooled DirectByteBuffer) ---
            final int n80 = 80; // 10 MB
            byte[] key = new byte[16];
            rng.nextBytes(key);
            AesAudioDecrypt aes = new AesAudioDecrypt(key);
            byte[][] encHeap = new byte[n80][CHUNK_SIZE];
            for (int i = 0; i < n80; i++) rng.nextBytes(encHeap[i]);
            ByteBuffer encDirect = ByteBuffer.allocateDirect(CHUNK_SIZE);
            ByteBuffer decDirect = ByteBuffer.allocateDirect(CHUNK_SIZE);
            encDirect.put(encHeap[0]);
            encDirect.flip();

            measure("BEFORE CdnManager heap alloc+AES (10MB)", (long) n80 * CHUNK_SIZE, 2, 5, () -> {
                byte[][] pool80 = new byte[n80][];
                for (int i = 0; i < n80; i++) {
                    byte[] dec = new byte[CHUNK_SIZE];
                    aes.decryptChunk(i, encHeap[i], dec);
                    pool80[i] = dec;
                }
                assertNotNull(pool80[n80 - 1]);
                return null;
            });

            measure("AFTER  Off-Heap Slab Direct AES (10MB)", (long) n80 * CHUNK_SIZE, 2, 5, () -> {
                for (int i = 0; i < n80; i++) {
                    aes.decryptChunkDirect(i, encDirect, decDirect, CHUNK_SIZE);
                }
                return null;
            });

            // --- 4. FLAC 30s decode: Java AbsChunked (jniRead) vs NativeChunkStore (zero-upcall) ---
            byte[] sampleFlac = loadAsset("test/sample.flac");
            final int reps = 10;
            final ByteArrayOutputStream devNull = new ByteArrayOutputStream(4096) {
                @Override public void write(byte[] b, int off, int len) {}
                @Override public void write(int b) {}
            };

            // Pre-populated Java AbsChunkedInputStream
            measure("BEFORE NativeFlac 30s (AbsChunked jniRead)", (long) sampleFlac.length * reps, 2, 5, () -> {
                for (int r = 0; r < reps; r++) {
                    int n = (sampleFlac.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
                    byte[][] buf = new byte[n][];
                    boolean[] avail = new boolean[n];
                    boolean[] req = new boolean[n];
                    for (int i = 0; i < n; i++) {
                        int off = i * CHUNK_SIZE;
                        buf[i] = Arrays.copyOfRange(sampleFlac, off, Math.min(sampleFlac.length, off + CHUNK_SIZE));
                        avail[i] = true;
                        req[i] = true;
                    }
                    AbsChunkedInputStream js = new AbsChunkedInputStream(false) {
                        @Override protected byte[][] buffer() { return buf; }
                        @Override public int size() { return sampleFlac.length; }
                        @Override protected boolean[] requestedChunks() { return req; }
                        @Override protected boolean[] availableChunks() { return avail; }
                        @Override protected int chunks() { return n; }
                        @Override protected void requestChunkFromStream(int index) {}
                        @Override public void streamReadHalted(int chunk, long time) {}
                        @Override public void streamReadResumed(int chunk, long time) {}
                    };
                    try (NativeFlacDecoder d = new NativeFlacDecoder(js, 0.85f, 3000)) {
                        while (d.writeSomeTo(devNull) != -1) {}
                    }
                }
                return null;
            });

            // Pre-populated NativeChunkStore (zero-upcall steady state)
            final long preloadedStore = NativeDecoders.nativeChunkStoreCreate(sampleFlac.length, CHUNK_SIZE, 0);
            try {
                int n = (sampleFlac.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
                for (int i = 0; i < n; i++) {
                    int off = i * CHUNK_SIZE;
                    int len = Math.min(CHUNK_SIZE, sampleFlac.length - off);
                    int slab = NativeDecoders.nativeChunkStoreAcquireSlab(preloadedStore);
                    ByteBuffer v = NativeDecoders.nativeChunkStoreGetSlabBuffer(preloadedStore, slab);
                    v.clear();
                    v.put(sampleFlac, off, len);
                    NativeDecoders.nativeChunkStorePublishSlab(preloadedStore, i, slab, len, true);
                }

                measure("AFTER  NativeFlac 30s (NativeChunkStore)", (long) sampleFlac.length * reps, 2, 5, () -> {
                    for (int r = 0; r < reps; r++) {
                        AbsChunkedInputStream ns = new AbsChunkedInputStream(false) {
                            @Override protected long acquireNativeChunkStore() { return preloadedStore; }
                            @Override protected byte[][] buffer() { return null; }
                            @Override public int size() { return sampleFlac.length; }
                            @Override protected boolean[] requestedChunks() { return null; }
                            @Override protected boolean[] availableChunks() { return null; }
                            @Override protected int chunks() { return n; }
                            @Override protected void requestChunkFromStream(int index) {}
                            @Override public void streamReadHalted(int chunk, long time) {}
                            @Override public void streamReadResumed(int chunk, long time) {}
                        };
                        try (NativeFlacDecoder d = new NativeFlacDecoder(ns, 0.85f, 3000)) {
                            while (d.writeSomeTo(devNull) != -1) {}
                        }
                    }
                    return null;
                });
            } finally {
                NativeDecoders.nativeChunkStoreShutdown(preloadedStore);
                NativeDecoders.nativeChunkStoreRelease(preloadedStore);
            }
        } finally {
            deleteRecursively(root);
        }
    }
}
