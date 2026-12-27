package xyz.gianlu.librespot.player.mixing;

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
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.audio.decoders.NativeVorbisDecoder;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class MixingLineBenchmarkTest {
    private static final String TAG = "MixingBench";
    private static final int WARMUP_RUNS = 2;
    private static final int MEASURED_RUNS = 5;
    private static final int AUDIO_DURATION_MS = 30_000;
    private static final int STEREO_30S_BYTES = 44100 * 30 * 4; // 5,292,000 bytes
    private static final int BLOCK_BYTES = Decoder.BUFFER_SIZE * 2; // 4096 bytes
    private static final OutputAudioFormat STEREO_FORMAT = OutputAudioFormat.DEFAULT_FORMAT;
    private static final OutputAudioFormat MONO_FORMAT = new OutputAudioFormat(44100f, 16, 1, true, false);

    private static byte[] makePcmBlock(int bytes, int seed, int maxAbs) {
        byte[] block = new byte[bytes];
        Random rng = new Random(seed);
        for (int i = 0; i < bytes; i += 2) {
            short sample = (short) (rng.nextInt(maxAbs * 2) - maxAbs);
            block[i] = (byte) sample;
            block[i + 1] = (byte) (sample >>> 8);
        }
        return block;
    }

    private static double computeSnrDb(byte[] ref, byte[] test) {
        int len = Math.min(ref.length, test.length) & ~1;
        double sig = 0.0;
        double noise = 0.0;
        for (int i = 0; i < len; i += 2) {
            short r = (short) ((ref[i] & 0xFF) | ((ref[i + 1] & 0xFF) << 8));
            short t = (short) ((test[i] & 0xFF) | ((test[i + 1] & 0xFF) << 8));
            double d = r - t;
            sig += (double) r * r;
            noise += d * d;
        }
        if (noise == 0.0) return 120.0;
        return 10.0 * Math.log10(sig / noise);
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

    private static byte[] loadAssetOrNull(String path) {
        AssetManager assets = InstrumentationRegistry.getInstrumentation().getContext().getAssets();
        try (InputStream in = assets.open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    static final class ArraySeekableStream extends SeekableInputStream {
        private final byte[] data;
        private int pos = 0;
        private int mark = 0;

        ArraySeekableStream(byte[] data) {
            this.data = data;
        }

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

    @FunctionalInterface
    interface BenchBody {
        long runOnce() throws Exception;
    }

    private static void measure(String label, int durationMs, BenchBody body) throws Exception {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            body.runOnce();
        }

        double[] wallMs = new double[MEASURED_RUNS];
        long[] allocBytes = new long[MEASURED_RUNS];
        long[] gcCounts = new long[MEASURED_RUNS];
        long lastBytes = 0;

        for (int i = 0; i < MEASURED_RUNS; i++) {
            System.gc();
            long gcBefore = parseLongStat("art.gc.gc-count");
            long allocBefore = parseLongStat("art.gc.bytes-allocated");
            long wallBefore = System.nanoTime();

            lastBytes = body.runOnce();

            long wallAfter = System.nanoTime();
            long allocAfter = parseLongStat("art.gc.bytes-allocated");
            long gcAfter = parseLongStat("art.gc.gc-count");

            wallMs[i] = (wallAfter - wallBefore) / 1_000_000.0;
            allocBytes[i] = (allocBefore >= 0 && allocAfter >= 0) ? (allocAfter - allocBefore) : -1;
            gcCounts[i] = (gcBefore >= 0 && gcAfter >= 0) ? (gcAfter - gcBefore) : -1;
        }

        Arrays.sort(wallMs);
        Arrays.sort(allocBytes);
        double medWall = wallMs[MEASURED_RUNS / 2];
        long medAlloc = allocBytes[MEASURED_RUNS / 2];
        long totalGcs = 0;
        for (long g : gcCounts) if (g > 0) totalGcs += g;

        double mbPerSec = (lastBytes / (1024.0 * 1024.0)) / (medWall / 1000.0);
        double realtimeX = durationMs / medWall;

        Log.i(TAG, String.format(Locale.US,
                "BENCH | %-34s | wall=%6.2fms | %7.1fx RT | %7.1f MB/s | alloc=%8.1fKB | gcs=%d | bytes=%d",
                label, medWall, realtimeX, mbPerSec, medAlloc / 1024.0, totalGcs, lastBytes));
    }

    private static byte[] runSingleChannelCapture(boolean useNative, byte[] src, float gain, boolean monoInput) throws Exception {
        int outLen = monoInput ? src.length * 2 : src.length;
        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(gain);
            MixingLine.MixingOutput out = line.firstOut();
            out.toggle(true, monoInput ? MONO_FORMAT : STEREO_FORMAT);

            Thread p = new Thread(() -> {
                int step = monoInput ? 2048 : 4096;
                for (int off = 0; off < src.length; off += step) {
                    out.write(src, off, Math.min(step, src.length - off));
                }
            });
            p.start();

            ByteArrayOutputStream captured = new ByteArrayOutputStream(outLen);
            if (useNative) {
                ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
                byte[] copy = new byte[BLOCK_BYTES];
                while (captured.size() < outLen) {
                    int want = Math.min(BLOCK_BYTES, outLen - captured.size());
                    int n = line.readDirect(direct, want);
                    assertTrue(n > 0);
                    direct.position(0);
                    direct.get(copy, 0, n);
                    captured.write(copy, 0, n);
                }
            } else {
                byte[] buf = new byte[BLOCK_BYTES];
                while (captured.size() < outLen) {
                    int want = Math.min(BLOCK_BYTES, outLen - captured.size());
                    int n = line.read(buf, 0, want);
                    assertTrue(n > 0);
                    captured.write(buf, 0, n);
                }
            }
            p.join();
            out.clear();
            return captured.toByteArray();
        }
    }

    private static byte[] runCrossfadeCapture(boolean useNative, byte[] src1, byte[] src2, float gg, float fg, float sg) throws Exception {
        int outLen = src1.length;
        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(gg);
            MixingLine.MixingOutput out1 = line.firstOut();
            MixingLine.MixingOutput out2 = line.secondOut();
            out1.gain(fg);
            out2.gain(sg);
            out1.toggle(true, STEREO_FORMAT);
            out2.toggle(true, STEREO_FORMAT);

            Thread p1 = new Thread(() -> {
                for (int off = 0; off < src1.length; off += BLOCK_BYTES) {
                    out1.write(src1, off, Math.min(BLOCK_BYTES, src1.length - off));
                }
            });
            Thread p2 = new Thread(() -> {
                for (int off = 0; off < src2.length; off += BLOCK_BYTES) {
                    out2.write(src2, off, Math.min(BLOCK_BYTES, src2.length - off));
                }
            });
            p1.start();
            p2.start();

            ByteArrayOutputStream captured = new ByteArrayOutputStream(outLen);
            ByteBuffer direct = useNative ? ByteBuffer.allocateDirect(BLOCK_BYTES) : null;
            byte[] buf = new byte[BLOCK_BYTES];
            while (captured.size() < outLen) {
                int want = Math.min(BLOCK_BYTES, outLen - captured.size());
                int n;
                if (useNative) {
                    n = line.readDirect(direct, want);
                    if (n > 0) {
                        direct.position(0);
                        direct.get(buf, 0, n);
                        captured.write(buf, 0, n);
                    }
                } else {
                    n = line.read(buf, 0, want);
                    if (n > 0) captured.write(buf, 0, n);
                }
                if (n == 0) Thread.yield();
            }
            p1.join();
            p2.join();
            out1.clear();
            out2.clear();
            return captured.toByteArray();
        }
    }

    @Test
    public void verifyNativeMixingLineCorrectness() throws Exception {
        assertTrue("Native library must be loaded", NativeDecoders.isAvailable());

        // 64 KB spans 4 full wrap-arounds of the 16 KB native ring buffer.
        byte[] pcmA = makePcmBlock(64 * 1024, 101, 24000);
        byte[] pcmB = makePcmBlock(64 * 1024, 202, 24000);

        // 1. Gain = 1.0 (bit-exact fast path)
        byte[] j1 = runSingleChannelCapture(false, pcmA, 1.0f, false);
        byte[] n1 = runSingleChannelCapture(true, pcmA, 1.0f, false);
        assertArrayEquals("gain=1.0 must be bit-exact", j1, n1);

        // 2. Gain = 0.75 (normal software volume)
        byte[] j075 = runSingleChannelCapture(false, pcmA, 0.75f, false);
        byte[] n075 = runSingleChannelCapture(true, pcmA, 0.75f, false);
        double snr075 = computeSnrDb(j075, n075);
        Log.i(TAG, String.format(Locale.US, "VERIFY | readGain(0.75) SNR=%.2f dB", snr075));
        assertTrue("readGain(0.75) SNR too low: " + snr075, snr075 > 75.0);

        // 3. Gain = 1.8 (saturation / clipping check)
        byte[] jClip = runSingleChannelCapture(false, pcmA, 1.8f, false);
        byte[] nClip = runSingleChannelCapture(true, pcmA, 1.8f, false);
        double snrClip = computeSnrDb(jClip, nClip);
        Log.i(TAG, String.format(Locale.US, "VERIFY | readGain(1.8 clip) SNR=%.2f dB", snrClip));
        assertTrue("readGain(1.8) SNR too low: " + snrClip, snrClip > 75.0);

        // 4. Dual-channel crossfade merge
        byte[] jXfade = runCrossfadeCapture(false, pcmA, pcmB, 0.85f, 0.6f, 0.4f);
        byte[] nXfade = runCrossfadeCapture(true, pcmA, pcmB, 0.85f, 0.6f, 0.4f);
        double snrXfade = computeSnrDb(jXfade, nXfade);
        Log.i(TAG, String.format(Locale.US, "VERIFY | readMergeGain SNR=%.2f dB", snrXfade));
        assertTrue("readMergeGain SNR too low: " + snrXfade, snrXfade > 70.0);

        // 5. Mono -> Stereo inline conversion (bit-exact at gain=1.0)
        byte[] mono = makePcmBlock(32 * 1024, 303, 20000);
        byte[] jMono = runSingleChannelCapture(false, mono, 1.0f, true);
        byte[] nMono = runSingleChannelCapture(true, mono, 1.0f, true);
        assertArrayEquals("Mono->Stereo gain=1.0 must be bit-exact", jMono, nMono);

        // 6. Concurrent close() unblocks waiting reader & writer without deadlock
        MixingLine blockingLine = new MixingLine(true);
        MixingLine.MixingOutput ch0 = blockingLine.firstOut();
        ch0.toggle(true, STEREO_FORMAT);
        CountDownLatch readerExited = new CountDownLatch(1);
        Thread blockedReader = new Thread(() -> {
            ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
            blockingLine.readDirect(direct, BLOCK_BYTES);
            readerExited.countDown();
        });
        blockedReader.start();
        Thread.sleep(50);
        blockingLine.close();
        assertTrue("MixingLine.close() must unblock waiting reader", readerExited.await(2, TimeUnit.SECONDS));

        // 7. End-to-end direct NativeVorbisDecoder -> Native MixingLine -> DirectByteBuffer
        byte[] sampleOgg = loadAssetOrNull("test/sample.ogg");
        if (sampleOgg != null) {
            byte[] jE2e = captureE2eVorbisMix(false, sampleOgg);
            byte[] nE2e = captureE2eVorbisMix(true, sampleOgg);
            double snrE2e = computeSnrDb(jE2e, nE2e);
            Log.i(TAG, String.format(Locale.US, "VERIFY | E2E Vorbis->Mix->Direct SNR=%.2f dB (java=%dB, native=%dB)",
                    snrE2e, jE2e.length, nE2e.length));
            assertTrue("E2E SNR too low: " + snrE2e, snrE2e > 75.0);
        }
    }

    private static byte[] captureE2eVorbisMix(boolean useNative, byte[] ogg) throws Exception {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(0.75f);
            MixingLine.MixingOutput out = line.firstOut();
            AtomicReference<Throwable> err = new AtomicReference<>();
            final long[] produced = new long[1];
            Thread producer = new Thread(() -> {
                try (NativeVorbisDecoder dec = new NativeVorbisDecoder(new ArraySeekableStream(ogg), 0.85f, 3000)) {
                    out.toggle(true, dec.getAudioFormat());
                    long total = 0;
                    int n;
                    while ((n = dec.writeSomeTo(out)) != -1) total += n;
                    produced[0] = total;
                } catch (Throwable t) {
                    err.set(t);
                } finally {
                    out.clear();
                }
            });
            producer.start();

            ByteBuffer direct = useNative ? ByteBuffer.allocateDirect(BLOCK_BYTES) : null;
            byte[] buf = new byte[BLOCK_BYTES];
            while (producer.isAlive() || produced[0] == 0) {
                int n = useNative ? line.readDirect(direct, BLOCK_BYTES) : line.read(buf, 0, BLOCK_BYTES);
                if (n <= 0) {
                    if (!producer.isAlive()) break;
                    Thread.yield();
                    continue;
                }
                if (useNative) {
                    direct.position(0);
                    direct.get(buf, 0, n);
                }
                outBytes.write(buf, 0, n);
            }
            producer.join();
            assertNull(err.get());
        }
        return outBytes.toByteArray();
    }

    private static long runSingleChannelBench(boolean useNative, float gain, boolean monoInput) throws Exception {
        final int totalOutBytes = (STEREO_30S_BYTES / BLOCK_BYTES) * BLOCK_BYTES;
        final int writeChunkBytes = monoInput ? (BLOCK_BYTES / 2) : BLOCK_BYTES;
        final int totalInBytes = monoInput ? (totalOutBytes / 2) : totalOutBytes;
        final byte[] srcBlock = makePcmBlock(BLOCK_BYTES, 1234, 20000);

        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(gain);
            MixingLine.MixingOutput out = line.firstOut();
            out.toggle(true, monoInput ? MONO_FORMAT : STEREO_FORMAT);

            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread producer = new Thread(() -> {
                try {
                    int written = 0;
                    while (written < totalInBytes) {
                        out.write(srcBlock, 0, writeChunkBytes);
                        written += writeChunkBytes;
                    }
                } catch (Throwable t) {
                    err.set(t);
                }
            }, "bench-prod");
            producer.start();

            ByteBuffer directBuf = ByteBuffer.allocateDirect(BLOCK_BYTES);
            byte[] readBuf = useNative ? null : new byte[BLOCK_BYTES];
            int readTotal = 0;
            while (readTotal < totalOutBytes) {
                int n;
                if (useNative) {
                    n = line.readDirect(directBuf, BLOCK_BYTES);
                } else {
                    n = line.read(readBuf, 0, BLOCK_BYTES);
                    if (n > 0) {
                        directBuf.clear();
                        directBuf.put(readBuf, 0, n);
                        directBuf.flip();
                    }
                }
                if (n <= 0) break;
                readTotal += n;
            }

            producer.join();
            out.clear();
            assertNull(err.get());
            assertEquals(totalOutBytes, readTotal);
            return readTotal;
        }
    }

    private static long runCrossfadeBench(boolean useNative) throws Exception {
        final int totalBytes = (STEREO_30S_BYTES / BLOCK_BYTES) * BLOCK_BYTES;
        final byte[] srcBlock1 = makePcmBlock(BLOCK_BYTES, 111, 20000);
        final byte[] srcBlock2 = makePcmBlock(BLOCK_BYTES, 222, 20000);

        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(0.85f);
            MixingLine.MixingOutput out1 = line.firstOut();
            MixingLine.MixingOutput out2 = line.secondOut();
            out1.gain(0.6f);
            out2.gain(0.4f);
            out1.toggle(true, STEREO_FORMAT);
            out2.toggle(true, STEREO_FORMAT);

            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread p1 = new Thread(() -> {
                try {
                    int w = 0;
                    while (w < totalBytes) {
                        out1.write(srcBlock1, 0, BLOCK_BYTES);
                        w += BLOCK_BYTES;
                    }
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }, "bench-xfade-1");
            Thread p2 = new Thread(() -> {
                try {
                    int w = 0;
                    while (w < totalBytes) {
                        out2.write(srcBlock2, 0, BLOCK_BYTES);
                        w += BLOCK_BYTES;
                    }
                } catch (Throwable t) {
                    err.compareAndSet(null, t);
                }
            }, "bench-xfade-2");
            p1.start();
            p2.start();

            ByteBuffer directBuf = ByteBuffer.allocateDirect(BLOCK_BYTES);
            byte[] readBuf = useNative ? null : new byte[BLOCK_BYTES];
            int readTotal = 0;
            while (readTotal < totalBytes) {
                int want = Math.min(BLOCK_BYTES, totalBytes - readTotal);
                int n;
                if (useNative) {
                    n = line.readDirect(directBuf, want);
                } else {
                    n = line.read(readBuf, 0, want);
                    if (n > 0) {
                        directBuf.clear();
                        directBuf.put(readBuf, 0, n);
                        directBuf.flip();
                    }
                }
                if (n == 0) {
                    Thread.yield();
                    continue;
                }
                if (n < 0) break;
                readTotal += n;
            }

            p1.join();
            p2.join();
            out1.clear();
            out2.clear();
            assertNull(err.get());
            assertEquals(totalBytes, readTotal);
            return readTotal;
        }
    }

    private static long runE2eVorbisMixBench(boolean useNative, byte[] ogg, long[] outCpuNanos) throws Exception {
        try (MixingLine line = new MixingLine(useNative)) {
            line.setGlobalGain(0.75f);
            MixingLine.MixingOutput out = line.firstOut();

            AtomicReference<Throwable> err = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            final long[] prodCpu = new long[1];
            Thread producer = new Thread(() -> {
                long t0 = Debug.threadCpuTimeNanos();
                try (NativeVorbisDecoder dec = new NativeVorbisDecoder(new ArraySeekableStream(ogg), 0.85f, AUDIO_DURATION_MS)) {
                    out.toggle(true, dec.getAudioFormat());
                    started.countDown();
                    while (dec.writeSomeTo(out) != -1) {
                        // streaming into mixer
                    }
                } catch (Throwable t) {
                    err.set(t);
                    started.countDown();
                } finally {
                    out.clear();
                    prodCpu[0] = Debug.threadCpuTimeNanos() - t0;
                }
            }, "bench-e2e-vorbis");
            producer.start();
            started.await();

            long c0 = Debug.threadCpuTimeNanos();
            ByteBuffer directBuf = ByteBuffer.allocateDirect(BLOCK_BYTES);
            byte[] readBuf = useNative ? null : new byte[BLOCK_BYTES];
            long readTotal = 0;
            while (true) {
                int n;
                if (useNative) {
                    n = line.readDirect(directBuf, BLOCK_BYTES);
                } else {
                    n = line.read(readBuf, 0, BLOCK_BYTES);
                    if (n > 0) {
                        directBuf.clear();
                        directBuf.put(readBuf, 0, n);
                        directBuf.flip();
                    }
                }
                if (n <= 0) {
                    if (!producer.isAlive()) break;
                    Thread.yield();
                    continue;
                }
                readTotal += n;
            }
            long consCpu = Debug.threadCpuTimeNanos() - c0;
            producer.join();
            assertNull(err.get());
            if (outCpuNanos != null) {
                outCpuNanos[0] = prodCpu[0];
                outCpuNanos[1] = consCpu;
            }
            return readTotal;
        }
    }

    @Test
    public void benchmarkJavaVsNativeMixing() throws Exception {
        Log.i(TAG, String.format(Locale.US,
                "DEVICE | model=%s | abi=%s | sdk=%d | native=%s",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT, NativeDecoders.isAvailable()));

        measure("Java Mix 1ch gain=1.0 + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(false, 1.0f, false));
        measure("Native Mix 1ch gain=1.0 + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(true, 1.0f, false));

        measure("Java Mix 1ch gain=0.75 + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(false, 0.75f, false));
        measure("Native Mix 1ch gain=0.75 + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(true, 0.75f, false));

        measure("Java Mix 2ch Crossfade + Direct", AUDIO_DURATION_MS,
                () -> runCrossfadeBench(false));
        measure("Native Mix 2ch Crossfade + Direct", AUDIO_DURATION_MS,
                () -> runCrossfadeBench(true));

        measure("Java Mix Mono->Stereo + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(false, 0.75f, true));
        measure("Native Mix Mono->Stereo + Direct", AUDIO_DURATION_MS,
                () -> runSingleChannelBench(true, 0.75f, true));

        byte[] ogg160 = loadAssetOrNull("bench/vorbis_160k.ogg");
        if (ogg160 != null) {
            // Interleaved E2E comparison to eliminate thermal / DVFS / big.LITTLE ordering bias
            for (int w = 0; w < 2; w++) {
                runE2eVorbisMixBench(true, ogg160, null);
                runE2eVorbisMixBench(false, ogg160, null);
            }
            double[] jWall = new double[MEASURED_RUNS];
            double[] nWall = new double[MEASURED_RUNS];
            double[] jProd = new double[MEASURED_RUNS];
            double[] jCons = new double[MEASURED_RUNS];
            double[] nProd = new double[MEASURED_RUNS];
            double[] nCons = new double[MEASURED_RUNS];
            long[] jAlloc = new long[MEASURED_RUNS];
            long[] nAlloc = new long[MEASURED_RUNS];
            long jBytes = 0, nBytes = 0;

            for (int i = 0; i < MEASURED_RUNS; i++) {
                long[] cpu = new long[2];
                // Alternate order each iteration
                boolean nativeFirst = (i % 2 == 0);
                for (int pass = 0; pass < 2; pass++) {
                    boolean runNative = (pass == 0) == nativeFirst;
                    System.gc();
                    long a0 = parseLongStat("art.gc.bytes-allocated");
                    long t0 = System.nanoTime();
                    long bytes = runE2eVorbisMixBench(runNative, ogg160, cpu);
                    long t1 = System.nanoTime();
                    long a1 = parseLongStat("art.gc.bytes-allocated");
                    double ms = (t1 - t0) / 1e6;
                    long alloc = (a0 >= 0 && a1 >= 0) ? (a1 - a0) : -1;
                    Log.i(TAG, String.format(Locale.US,
                            "E2E-ITER[%d] %-6s | wall=%6.2fms | prod=%6.2fms | cons=%6.2fms | total=%6.2fms | alloc=%6.1fKB",
                            i, runNative ? "Native" : "Java", ms, cpu[0] / 1e6, cpu[1] / 1e6,
                            (cpu[0] + cpu[1]) / 1e6, alloc / 1024.0));
                    if (runNative) {
                        nWall[i] = ms; nProd[i] = cpu[0] / 1e6; nCons[i] = cpu[1] / 1e6; nAlloc[i] = alloc; nBytes = bytes;
                    } else {
                        jWall[i] = ms; jProd[i] = cpu[0] / 1e6; jCons[i] = cpu[1] / 1e6; jAlloc[i] = alloc; jBytes = bytes;
                    }
                }
            }
            Arrays.sort(jWall); Arrays.sort(nWall);
            Arrays.sort(jProd); Arrays.sort(nProd);
            Arrays.sort(jCons); Arrays.sort(nCons);
            Arrays.sort(jAlloc); Arrays.sort(nAlloc);
            int m = MEASURED_RUNS / 2;
            Log.i(TAG, String.format(Locale.US,
                    "BENCH | %-34s | wall=%6.2fms | prod=%6.2fms | cons=%6.2fms | alloc=%8.1fKB | bytes=%d",
                    "Java E2E Vorbis160->Mix->Direct", jWall[m], jProd[m], jCons[m], jAlloc[m] / 1024.0, jBytes));
            Log.i(TAG, String.format(Locale.US,
                    "BENCH | %-34s | wall=%6.2fms | prod=%6.2fms | cons=%6.2fms | alloc=%8.1fKB | bytes=%d",
                    "Native E2E Vorbis160->Mix->Direct", nWall[m], nProd[m], nCons[m], nAlloc[m] / 1024.0, nBytes));
        }
    }
}
