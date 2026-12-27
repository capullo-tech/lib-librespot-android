package xyz.gianlu.librespot.audio.decoders;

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
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;

import xyz.gianlu.librespot.audio.format.SuperAudioFormat;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class DecoderBenchmarkTest {
    private static final String TAG = "DecoderBench";
    private static final int WARMUP_RUNS = 2;
    private static final int MEASURED_RUNS = 5;
    private static final int BENCH_DURATION_MS = 30_000;
    private static final float NORMALIZATION_FACTOR = 0.85f;

    @FunctionalInterface
    interface DecoderFactory {
        Decoder create(SeekableInputStream in, float normalizationFactor, int duration) throws Exception;
    }

    static final class ByteArraySeekableInputStream extends SeekableInputStream {
        private final byte[] data;
        private int pos = 0;
        private int mark = 0;

        ByteArraySeekableInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public void seek(int where) throws IOException {
            if (where < 0 || where > data.length) {
                throw new IOException("Seek out of bounds: " + where + " / " + data.length);
            }
            pos = where;
        }

        @Override
        public int position() {
            return pos;
        }

        @Override
        public int size() {
            return data.length;
        }

        @Override
        public int decodedLength() {
            return data.length;
        }

        @Override
        public int available() {
            return data.length - pos;
        }

        @Override
        public boolean markSupported() {
            return true;
        }

        @Override
        public void mark(int readlimit) {
            mark = pos;
        }

        @Override
        public void reset() {
            pos = mark;
        }

        @Override
        public long skip(long n) {
            if (n <= 0) return 0;
            long skipped = Math.min(n, data.length - pos);
            pos += (int) skipped;
            return skipped;
        }

        @Override
        public int read() {
            if (pos >= data.length) return -1;
            return data[pos++] & 0xFF;
        }

        @Override
        public int read(@NotNull byte[] b, int off, int len) {
            if (len == 0) return 0;
            if (pos >= data.length) return -1;
            int toCopy = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, toCopy);
            pos += toCopy;
            return toCopy;
        }

        @Override
        public void close() {
        }
    }

    static final class SinkCounter extends OutputStream {
        long totalBytes = 0;
        long checksum = 0;
        int writeCalls = 0;

        @Override
        public void write(int b) {
            totalBytes++;
            checksum += (b & 0xFF);
            writeCalls++;
        }

        @Override
        public void write(@NotNull byte[] b, int off, int len) {
            totalBytes += len;
            writeCalls++;
            if (len >= 4) {
                checksum += (b[off] & 0xFF) + (b[off + len - 1] & 0xFF);
            }
        }
    }

    private static byte[] loadAsset(String path) throws IOException {
        AssetManager assets = InstrumentationRegistry.getInstrumentation().getContext().getAssets();
        try (InputStream in = assets.open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static byte[] decodeAll(byte[] encoded, int prefixOffset, float norm, int durationMs, DecoderFactory factory) throws Exception {
        ByteArraySeekableInputStream stream = new ByteArraySeekableInputStream(encoded);
        if (prefixOffset > 0) {
            assertEquals(prefixOffset, stream.skip(prefixOffset));
        }
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try (Decoder dec = factory.create(stream, norm, durationMs)) {
            OutputAudioFormat fmt = dec.getAudioFormat();
            assertEquals(44100f, fmt.getSampleRate(), 0.1f);
            assertEquals(16, fmt.getSampleSizeInBits());
            assertEquals(2, fmt.getChannels());
            while (dec.writeSomeTo(pcm) != -1) {
                // drain
            }
        }
        return pcm.toByteArray();
    }

    private static double computeSnrDb(byte[] ref, byte[] test) {
        int len = Math.min(ref.length, test.length) & ~1;
        double signalPow = 0.0;
        double noisePow = 0.0;
        for (int i = 0; i < len; i += 2) {
            short r = (short) ((ref[i] & 0xFF) | ((ref[i + 1] & 0xFF) << 8));
            short t = (short) ((test[i] & 0xFF) | ((test[i + 1] & 0xFF) << 8));
            double diff = r - t;
            signalPow += (double) r * r;
            noisePow += diff * diff;
        }
        if (noisePow == 0.0) return 120.0;
        return 10.0 * Math.log10(signalPow / noisePow);
    }

    private static double computeRms(byte[] pcm) {
        int len = pcm.length & ~1;
        double sumSq = 0.0;
        int samples = len / 2;
        for (int i = 0; i < len; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
            sumSq += (double) s * s;
        }
        return Math.sqrt(sumSq / Math.max(1, samples));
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

    private static void runBenchmark(String label, String assetPath, DecoderFactory factory) throws Exception {
        byte[] encoded = loadAsset(assetPath);

        for (int i = 0; i < WARMUP_RUNS; i++) {
            SinkCounter sink = new SinkCounter();
            try (Decoder dec = factory.create(new ByteArraySeekableInputStream(encoded), NORMALIZATION_FACTOR, BENCH_DURATION_MS)) {
                while (dec.writeSomeTo(sink) != -1) {
                    // drain
                }
            }
        }

        double[] wallMs = new double[MEASURED_RUNS];
        double[] cpuMs = new double[MEASURED_RUNS];
        long[] allocBytes = new long[MEASURED_RUNS];
        long[] gcCounts = new long[MEASURED_RUNS];
        long pcmBytes = 0;
        long writeCalls = 0;

        for (int i = 0; i < MEASURED_RUNS; i++) {
            System.gc();
            long gcBefore = parseLongStat("art.gc.gc-count");
            long allocBefore = parseLongStat("art.gc.bytes-allocated");
            long cpuBefore = Debug.threadCpuTimeNanos();
            long wallBefore = System.nanoTime();

            SinkCounter sink = new SinkCounter();
            try (Decoder dec = factory.create(new ByteArraySeekableInputStream(encoded), NORMALIZATION_FACTOR, BENCH_DURATION_MS)) {
                while (dec.writeSomeTo(sink) != -1) {
                    // drain
                }
            }

            long wallAfter = System.nanoTime();
            long cpuAfter = Debug.threadCpuTimeNanos();
            long allocAfter = parseLongStat("art.gc.bytes-allocated");
            long gcAfter = parseLongStat("art.gc.gc-count");

            wallMs[i] = (wallAfter - wallBefore) / 1_000_000.0;
            cpuMs[i] = (cpuAfter - cpuBefore) / 1_000_000.0;
            allocBytes[i] = (allocBefore >= 0 && allocAfter >= 0) ? (allocAfter - allocBefore) : -1;
            gcCounts[i] = (gcBefore >= 0 && gcAfter >= 0) ? (gcAfter - gcBefore) : -1;
            pcmBytes = sink.totalBytes;
            writeCalls = sink.writeCalls;
            assertTrue(label + " produced too little PCM: " + pcmBytes, pcmBytes > 4_000_000L);
        }

        int[] seekTargetsMs = {25_000, 5_000, 18_000, 1_000, 29_000, 12_000, 22_000, 8_000, 15_000, 0};
        double seekTotalMs;
        try (Decoder dec = factory.create(new ByteArraySeekableInputStream(encoded), NORMALIZATION_FACTOR, BENCH_DURATION_MS)) {
            SinkCounter sink = new SinkCounter();
            long seekStart = System.nanoTime();
            for (int target : seekTargetsMs) {
                dec.seek(target);
                int r;
                do {
                    r = dec.writeSomeTo(sink);
                } while (r == 0);
            }
            seekTotalMs = (System.nanoTime() - seekStart) / 1_000_000.0;
        }
        double avgSeekMs = seekTotalMs / seekTargetsMs.length;

        Arrays.sort(wallMs);
        Arrays.sort(cpuMs);
        Arrays.sort(allocBytes);
        double medWall = wallMs[MEASURED_RUNS / 2];
        double medCpu = cpuMs[MEASURED_RUNS / 2];
        long medAlloc = allocBytes[MEASURED_RUNS / 2];
        long totalGcs = 0;
        for (long g : gcCounts) if (g > 0) totalGcs += g;

        double realtimeX = BENCH_DURATION_MS / medWall;
        double cpuPct1x = (medCpu / BENCH_DURATION_MS) * 100.0;

        String line = String.format(Locale.US,
                "BENCH | %-24s | wall=%.2fms | cpu=%.2fms | %.1fx RT | 1xCPU=%.2f%% | alloc=%.1fKB | gcs=%d | seek=%.2fms | pcm=%dB | writes=%d",
                label, medWall, medCpu, realtimeX, cpuPct1x, medAlloc / 1024.0, totalGcs, avgSeekMs, pcmBytes, writeCalls);
        Log.i(TAG, line);
    }

    @Test
    public void verifyNativeDecodersCorrectness() throws Exception {
        assertTrue("NativeDecoders library must load on Android", NativeDecoders.isAvailable());

        // 1. Verify Decoders registry selects native implementations first
        byte[] ogg = loadAsset("test/sample.ogg");
        byte[] mp3 = loadAsset("test/sample.mp3");
        byte[] flac = loadAsset("test/sample.flac");

        Iterator<Decoder> vorbisIter = Decoders.initDecoder(SuperAudioFormat.VORBIS, new ByteArraySeekableInputStream(ogg), 1.0f, 3000);
        try (Decoder d = vorbisIter.next()) {
            assertNotNull(d);
            assertEquals(NativeVorbisDecoder.class, d.getClass());
        }

        Iterator<Decoder> mp3Iter = Decoders.initDecoder(SuperAudioFormat.MP3, new ByteArraySeekableInputStream(mp3), 1.0f, 3000);
        try (Decoder d = mp3Iter.next()) {
            assertNotNull(d);
            assertEquals(NativeMp3Decoder.class, d.getClass());
        }

        Iterator<Decoder> flacIter = Decoders.initDecoder(SuperAudioFormat.FLAC, new ByteArraySeekableInputStream(flac), 1.0f, 3000);
        try (Decoder d = flacIter.next()) {
            assertNotNull(d);
            assertEquals(NativeFlacDecoder.class, d.getClass());
        }

        // 2. Verify Vorbis PCM matches Java JOrbis closely (high SNR)
        byte[] javaVorbisPcm = decodeAll(ogg, 0, NORMALIZATION_FACTOR, 3000, VorbisDecoder::new);
        byte[] nativeVorbisPcm = decodeAll(ogg, 0, NORMALIZATION_FACTOR, 3000, NativeVorbisDecoder::new);
        assertEquals("Vorbis decoded byte length mismatch", javaVorbisPcm.length, nativeVorbisPcm.length);
        double vorbisSnr = computeSnrDb(javaVorbisPcm, nativeVorbisPcm);
        Log.i(TAG, String.format(Locale.US, "VERIFY | Vorbis Java vs Native SNR=%.2f dB (bytes=%d)", vorbisSnr, nativeVorbisPcm.length));
        assertTrue("Vorbis SNR too low: " + vorbisSnr, vorbisSnr > 60.0);

        // 3. Verify Spotify 0xa7 header prefix handling on Vorbis + seeking
        byte[] spotifyPrefixedOgg = new byte[0xa7 + ogg.length];
        Arrays.fill(spotifyPrefixedOgg, 0, 0xa7, (byte) 0x5A);
        System.arraycopy(ogg, 0, spotifyPrefixedOgg, 0xa7, ogg.length);
        byte[] prefixedPcm = decodeAll(spotifyPrefixedOgg, 0xa7, NORMALIZATION_FACTOR, 3000, NativeVorbisDecoder::new);
        assertEquals("Prefixed Vorbis length mismatch", nativeVorbisPcm.length, prefixedPcm.length);
        assertTrue("Prefixed Vorbis bytes must match exactly", Arrays.equals(nativeVorbisPcm, prefixedPcm));

        // 4. Verify MP3 PCM energy & length + time() works (unlike Java Mp3Decoder)
        byte[] javaMp3Pcm = decodeAll(mp3, 0, NORMALIZATION_FACTOR, 3000, Mp3Decoder::new);
        byte[] nativeMp3Pcm = decodeAll(mp3, 0, NORMALIZATION_FACTOR, 3000, NativeMp3Decoder::new);
        double javaMp3Rms = computeRms(javaMp3Pcm);
        double nativeMp3Rms = computeRms(nativeMp3Pcm);
        Log.i(TAG, String.format(Locale.US, "VERIFY | MP3 Java bytes=%d rms=%.1f | Native bytes=%d rms=%.1f",
                javaMp3Pcm.length, javaMp3Rms, nativeMp3Pcm.length, nativeMp3Rms));
        assertTrue("Native MP3 RMS should match Java MP3 within 10%",
                Math.abs(javaMp3Rms - nativeMp3Rms) / javaMp3Rms < 0.10);

        // 5. Verify FLAC PCM length & energy & seek accuracy
        byte[] nativeFlacPcm = decodeAll(flac, 0, NORMALIZATION_FACTOR, 3000, NativeFlacDecoder::new);
        double flacRms = computeRms(nativeFlacPcm);
        Log.i(TAG, String.format(Locale.US, "VERIFY | FLAC bytes=%d rms=%.1f", nativeFlacPcm.length, flacRms));
        assertEquals("3s 44.1kHz stereo 16-bit FLAC should be 529200 bytes", 44100 * 3 * 4, nativeFlacPcm.length);
        assertTrue("FLAC RMS should match Vorbis RMS closely", Math.abs(flacRms - computeRms(nativeVorbisPcm)) / flacRms < 0.05);

        // 6. Verify seek + time() accuracy on all 3 native decoders
        verifySeekAndTime("NativeVorbis", ogg, NativeVorbisDecoder::new, 3000, 1500, 100);
        verifySeekAndTime("NativeMp3", mp3, NativeMp3Decoder::new, 3000, 1500, 100);
        verifySeekAndTime("NativeFlac", flac, NativeFlacDecoder::new, 3000, 1500, 100);
    }

    private static void verifySeekAndTime(
            String name, byte[] encoded, DecoderFactory factory, int durationMs, int targetMs, int toleranceMs) throws Exception {
        SinkCounter sink = new SinkCounter();
        try (Decoder dec = factory.create(new ByteArraySeekableInputStream(encoded), 1.0f, durationMs)) {
            dec.seek(targetMs);
            int n = dec.writeSomeTo(sink);
            assertTrue(name + " should output PCM after seek", n > 0);
            int t = dec.time();
            Log.i(TAG, String.format(Locale.US, "VERIFY | %s seek(%dms) -> time=%dms (tol=%dms)", name, targetMs, t, toleranceMs));
            assertTrue(name + " seek time out of tolerance: " + t, Math.abs(t - targetMs) <= toleranceMs);

            dec.seek(0);
            int n0 = dec.writeSomeTo(sink);
            assertTrue(name + " should output PCM after seek(0)", n0 > 0);
            int t0 = dec.time();
            assertTrue(name + " seek(0) time too high: " + t0, t0 < 200);
        }
    }

    private static boolean hasAsset(String path) {
        AssetManager assets = InstrumentationRegistry.getInstrumentation().getContext().getAssets();
        try (InputStream ignored = assets.open(path)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    public void benchmarkJavaVsNative() throws Exception {
        assumeTrue("30s benchmark fixtures not generated in build/bench-assets/bench/",
                hasAsset("bench/vorbis_96k.ogg"));
        Log.i(TAG, String.format(Locale.US,
                "DEVICE | model=%s | abi=%s | sdk=%d | cores=%d | native=%s",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT,
                Runtime.getRuntime().availableProcessors(), NativeDecoders.isAvailable()));

        // Vorbis 96k / 160k / 320k
        runBenchmark("Java Vorbis 96k", "bench/vorbis_96k.ogg", VorbisDecoder::new);
        runBenchmark("Native Vorbis 96k", "bench/vorbis_96k.ogg", NativeVorbisDecoder::new);

        runBenchmark("Java Vorbis 160k", "bench/vorbis_160k.ogg", VorbisDecoder::new);
        runBenchmark("Native Vorbis 160k", "bench/vorbis_160k.ogg", NativeVorbisDecoder::new);

        runBenchmark("Java Vorbis 320k", "bench/vorbis_320k.ogg", VorbisDecoder::new);
        runBenchmark("Native Vorbis 320k", "bench/vorbis_320k.ogg", NativeVorbisDecoder::new);

        // MP3 160k / 320k
        runBenchmark("Java MP3 160k", "bench/mp3_160k.mp3", Mp3Decoder::new);
        runBenchmark("Native MP3 160k", "bench/mp3_160k.mp3", NativeMp3Decoder::new);

        runBenchmark("Java MP3 320k", "bench/mp3_320k.mp3", Mp3Decoder::new);
        runBenchmark("Native MP3 320k", "bench/mp3_320k.mp3", NativeMp3Decoder::new);

        // FLAC 16-bit & 24-bit (new capability)
        runBenchmark("Native FLAC 16-bit", "bench/flac_16bit.flac", NativeFlacDecoder::new);
        runBenchmark("Native FLAC 24-bit", "bench/flac_24bit.flac", NativeFlacDecoder::new);
    }
}
