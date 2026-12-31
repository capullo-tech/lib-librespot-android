package xyz.gianlu.librespot.player.mixing;

import android.os.Build;
import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Correctness, audio-quality (SNR, anti-aliasing, zipper-free ramping, soft-knee limiting,
 * mixed-rate crossfade), and throughput benchmarks for NativeResampler & smooth DSP in MixingLine.
 */
@RunWith(AndroidJUnit4.class)
public class NativeResamplerAndDspTest {
    private static final String TAG = "ResamplerBench";
    private static final int OUT_RATE = 44100;
    private static final int BLOCK_BYTES = 4096;

    private static byte[] generateSinePcm(int sampleRate, int channels, int frames, double freqHz, double amp) {
        byte[] pcm = new byte[frames * channels * 2];
        for (int f = 0; f < frames; f++) {
            double s = Math.sin(2.0 * Math.PI * freqHz * f / sampleRate) * amp;
            short v = (short) Math.max(-32768, Math.min(32767, Math.round(s)));
            int base = f * channels * 2;
            for (int c = 0; c < channels; c++) {
                pcm[base + c * 2] = (byte) v;
                pcm[base + c * 2 + 1] = (byte) (v >>> 8);
            }
        }
        return pcm;
    }

    /**
     * Measures SNR of a resampled 1 kHz stereo sine wave against an ideal reference sine at outRate,
     * allowing for the constant linear-phase group delay of the 16-tap FIR filter.
     */
    private static double measureResampledSineSnrDb(byte[] outStereo, int outRate, double freqHz, double amp) {
        int totalFrames = outStereo.length / 4;
        // Skip initial/final 64 frames for filter warmup/edge
        int start = 64;
        int end = totalFrames - 64;
        assertTrue("Too few output frames: " + totalFrames, end > start + 256);

        // Fit optimal phase offset (group delay) via quadrature correlation: A*cos(wt) + B*sin(wt)
        double sumCos = 0, sumSin = 0;
        double n = end - start;
        for (int f = start; f < end; f++) {
            short l = (short) ((outStereo[f * 4] & 0xFF) | ((outStereo[f * 4 + 1] & 0xFF) << 8));
            double angle = 2.0 * Math.PI * freqHz * f / outRate;
            sumCos += l * Math.cos(angle);
            sumSin += l * Math.sin(angle);
        }
        double a = (2.0 / n) * sumCos;
        double b = (2.0 / n) * sumSin;
        double measuredAmp = Math.hypot(a, b);
        assertTrue("Amplitude attenuation too high: " + measuredAmp + " vs " + amp,
                Math.abs(measuredAmp - amp) / amp < 0.03);

        double sigPow = 0, noisePow = 0;
        for (int f = start; f < end; f++) {
            short l = (short) ((outStereo[f * 4] & 0xFF) | ((outStereo[f * 4 + 1] & 0xFF) << 8));
            double angle = 2.0 * Math.PI * freqHz * f / outRate;
            double ref = a * Math.cos(angle) + b * Math.sin(angle);
            double diff = l - ref;
            sigPow += ref * ref;
            noisePow += diff * diff;
        }
        if (noisePow == 0.0) return 120.0;
        return 10.0 * Math.log10(sigPow / noisePow);
    }

    private static byte[] runResampleCapture(int inRate, int inChannels, byte[] inputPcm) throws Exception {
        int inFrames = inputPcm.length / (inChannels * 2);
        int expectedOutFrames = (int) Math.floor((long) inFrames * (double) OUT_RATE / inRate);
        // Align expected read to multiple of 4096 bytes minus safety margin for FIR latency
        int targetOutBytes = ((expectedOutFrames - 32) * 4 / BLOCK_BYTES) * BLOCK_BYTES;

        try (MixingLine line = new MixingLine(true)) {
            OutputAudioFormat inFmt = new OutputAudioFormat(inRate, 16, inChannels, true, false);
            MixingLine.MixingOutput out = line.firstOut();
            out.toggle(true, inFmt);
            assertFalse("Native resampler must NOT trigger switchFormat", line.switchFormat);

            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread producer = new Thread(() -> {
                try {
                    for (int off = 0; off < inputPcm.length; off += BLOCK_BYTES) {
                        out.write(inputPcm, off, Math.min(BLOCK_BYTES, inputPcm.length - off));
                    }
                } catch (Throwable t) {
                    err.set(t);
                } finally {
                    out.clear();
                }
            });
            producer.start();

            ByteArrayOutputStream captured = new ByteArrayOutputStream(targetOutBytes);
            ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
            byte[] tmp = new byte[BLOCK_BYTES];
            while (captured.size() < targetOutBytes) {
                int n = line.readDirect(direct, Math.min(BLOCK_BYTES, targetOutBytes - captured.size()));
                if (n <= 0) {
                    if (!producer.isAlive()) break;
                    Thread.yield();
                    continue;
                }
                direct.position(0);
                direct.get(tmp, 0, n);
                captured.write(tmp, 0, n);
            }
            producer.join(5000);
            assertNull(err.get());
            return captured.toByteArray();
        }
    }

    @Test
    public void verifyResamplerAccuracyAcrossSampleRates() throws Exception {
        assertTrue("Native library must be loaded", NativeDecoders.isAvailable());

        int[][] cases = {
                {48000, 2},  // Standard video/podcast/AAC/FLAC -> 44.1kHz
                {96000, 2},  // Hi-Res FLAC downsampling -> 44.1kHz
                {24000, 2},  // Low-rate podcast upsampling -> 44.1kHz
                {48000, 1},  // Combined Mono->Stereo + 48k->44.1k resampling
        };

        for (int[] c : cases) {
            int inRate = c[0];
            int ch = c[1];
            byte[] inPcm = generateSinePcm(inRate, ch, inRate, 1000.0, 20000.0); // 1 second
            byte[] outPcm = runResampleCapture(inRate, ch, inPcm);
            assertTrue("Output too short for " + inRate + "Hz/" + ch + "ch", outPcm.length > 120_000);

            double snr = measureResampledSineSnrDb(outPcm, OUT_RATE, 1000.0, 20000.0);
            Log.i(TAG, String.format(Locale.US,
                    "VERIFY | Resample %dHz %dch -> 44100Hz 2ch | SNR=%.2f dB | out=%dB",
                    inRate, ch, snr, outPcm.length));
            assertTrue("Resampler SNR too low for " + inRate + "Hz: " + snr, snr > 60.0);
        }
    }

    @Test
    public void verifyMixedRateDualChannelCrossfadeWithoutSinkTeardown() throws Exception {
        assertTrue(NativeDecoders.isAvailable());

        // Channel 0: 44100 Hz (440 Hz sine) + Channel 1: 48000 Hz (1000 Hz sine) simultaneously!
        byte[] pcm44 = generateSinePcm(44100, 2, 44100, 440.0, 16000.0);
        byte[] pcm48 = generateSinePcm(48000, 2, 48000, 1000.0, 16000.0);
        int targetBytes = 32 * BLOCK_BYTES; // ~0.74s of mixed output

        try (MixingLine line = new MixingLine(true)) {
            MixingLine.MixingOutput ch0 = line.firstOut();
            MixingLine.MixingOutput ch1 = line.secondOut();
            ch0.gain(0.5f);
            ch1.gain(0.5f);
            ch0.toggle(true, new OutputAudioFormat(44100f, 16, 2, true, false));
            ch1.toggle(true, new OutputAudioFormat(48000f, 16, 2, true, false));

            assertFalse("Cross-rate dual channel MUST NOT trigger sink format switch", line.switchFormat);

            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread p0 = new Thread(() -> {
                try {
                    for (int off = 0; off < pcm44.length; off += BLOCK_BYTES) {
                        ch0.write(pcm44, off, Math.min(BLOCK_BYTES, pcm44.length - off));
                    }
                } catch (Throwable t) { err.compareAndSet(null, t); }
            });
            Thread p1 = new Thread(() -> {
                try {
                    for (int off = 0; off < pcm48.length; off += BLOCK_BYTES) {
                        ch1.write(pcm48, off, Math.min(BLOCK_BYTES, pcm48.length - off));
                    }
                } catch (Throwable t) { err.compareAndSet(null, t); }
            });
            p0.start();
            p1.start();

            ByteArrayOutputStream mixed = new ByteArrayOutputStream(targetBytes);
            ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
            byte[] tmp = new byte[BLOCK_BYTES];
            while (mixed.size() < targetBytes) {
                int n = line.readDirect(direct, Math.min(BLOCK_BYTES, targetBytes - mixed.size()));
                if (n <= 0) {
                    Thread.yield();
                    continue;
                }
                direct.position(0);
                direct.get(tmp, 0, n);
                mixed.write(tmp, 0, n);
            }
            ch0.clear();
            ch1.clear();
            p0.join(5000);
            p1.join(5000);
            assertNull(err.get());

            // Verify BOTH 440 Hz and 1000 Hz tones are strongly present in the mixed 44.1 kHz output!
            byte[] out = mixed.toByteArray();
            int frames = out.length / 4;
            double mag440 = dftMagnitudeAt(out, frames, OUT_RATE, 440.0);
            double mag1000 = dftMagnitudeAt(out, frames, OUT_RATE, 1000.0);
            Log.i(TAG, String.format(Locale.US,
                    "VERIFY | Mixed-rate Crossfade (44.1k + 48k) | amp@440Hz=%.0f | amp@1000Hz=%.0f",
                    mag440, mag1000));
            assertTrue("Expected ~8000 amp at 440 Hz, got " + mag440, mag440 > 7000 && mag440 < 9000);
            assertTrue("Expected ~8000 amp at 1000 Hz, got " + mag1000, mag1000 > 7000 && mag1000 < 9000);
        }
    }

    private static double dftMagnitudeAt(byte[] stereo, int frames, int sr, double freqHz) {
        int start = 128;
        int end = frames - 128;
        double c = 0, s = 0;
        for (int f = start; f < end; f++) {
            short l = (short) ((stereo[f * 4] & 0xFF) | ((stereo[f * 4 + 1] & 0xFF) << 8));
            double ang = 2.0 * Math.PI * freqHz * f / sr;
            c += l * Math.cos(ang);
            s += l * Math.sin(ang);
        }
        return (2.0 / (end - start)) * Math.hypot(c, s);
    }

    @Test
    public void verifySmoothGainRampingAndSoftKneeLimiter() throws Exception {
        assertTrue(NativeDecoders.isAvailable());

        // 1. Constant DC signal (+24000) stepped from gain 1.0 -> 0.25 mid-stream:
        //    A hard step causes an 18,000-LSB single-sample jump (audible click/zipper).
        //    Per-frame ramping across 1024 frames caps max sample-to-sample delta to ~18 LSB!
        byte[] dcBlock = new byte[BLOCK_BYTES];
        for (int i = 0; i < BLOCK_BYTES; i += 2) {
            short v = 24000;
            dcBlock[i] = (byte) v;
            dcBlock[i + 1] = (byte) (v >>> 8);
        }

        try (MixingLine line = new MixingLine(true)) {
            MixingLine.MixingOutput ch0 = line.firstOut();
            ch0.toggle(true, OutputAudioFormat.DEFAULT_FORMAT);

            Thread p = new Thread(() -> {
                for (int i = 0; i < 4; i++) ch0.write(dcBlock, 0, BLOCK_BYTES);
            });
            p.start();

            ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            // Block 0 at gain = 1.0
            assertEquals(BLOCK_BYTES, line.readDirect(direct, BLOCK_BYTES));
            short prevEnd = direct.getShort(BLOCK_BYTES - 2);
            assertEquals(24000, prevEnd);

            // Step gain to 0.25 mid-stream and read Block 1
            ch0.gain(0.25f);
            assertEquals(BLOCK_BYTES, line.readDirect(direct, BLOCK_BYTES));

            int maxStep = 0;
            short prev = prevEnd;
            for (int f = 0; f < BLOCK_BYTES / 4; f++) {
                short cur = (short) ((direct.get(f * 4) & 0xFF) | ((direct.get(f * 4 + 1) & 0xFF) << 8));
                int delta = Math.abs(cur - prev);
                if (delta > maxStep) maxStep = delta;
                prev = cur;
            }
            short rampedEnd = prev;
            Log.i(TAG, String.format(Locale.US,
                    "VERIFY | Smooth Gain Ramp (1.0->0.25) | maxStepDelta=%d LSB | endVal=%d (target=6000)",
                    maxStep, rampedEnd));
            assertTrue("Gain ramp must eliminate step clicks (maxStepDelta=" + maxStep + ")", maxStep < 100);
            assertTrue("Ramped end value should reach ~6000, got " + rampedEnd, Math.abs(rampedEnd - 6000) < 50);

            ch0.clear();
            p.join(3000);
        }

        // 2. Soft-knee limiter on dual-channel overloaded crossfade (0.95 FS + 0.95 FS):
        //    Verify monotonic smooth limiting below 32767 (no flat-top 32767 hard clipping!).
        byte[] hotA = generateSinePcm(44100, 2, 1024, 200.0, 31000.0);
        byte[] hotB = generateSinePcm(44100, 2, 1024, 200.0, 31000.0);
        try (MixingLine line = new MixingLine(true)) {
            MixingLine.MixingOutput ch0 = line.firstOut();
            MixingLine.MixingOutput ch1 = line.secondOut();
            ch0.gain(1.0f);
            ch1.gain(1.0f);
            ch0.toggle(true, OutputAudioFormat.DEFAULT_FORMAT);
            ch1.toggle(true, OutputAudioFormat.DEFAULT_FORMAT);

            ch0.write(hotA, 0, hotA.length);
            ch1.write(hotB, 0, hotB.length);

            ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
            assertEquals(BLOCK_BYTES, line.readDirect(direct, BLOCK_BYTES));
            int peak = 0;
            int hardClippedCount = 0;
            for (int i = 0; i < BLOCK_BYTES; i += 2) {
                int s = Math.abs((short) ((direct.get(i) & 0xFF) | ((direct.get(i + 1) & 0xFF) << 8)));
                if (s > peak) peak = s;
                if (s == 32767) hardClippedCount++;
            }
            Log.i(TAG, String.format(Locale.US,
                    "VERIFY | Soft-knee Crossfade Limiter (1.9x peak) | peak=%d | hardClipped=%d",
                    peak, hardClippedCount));
            assertTrue("Peak must exceed knee 31500, got " + peak, peak > 32000 && peak < 32767);
            assertEquals("Soft-knee limiter must avoid hard flat-top clipping at 32767", 0, hardClippedCount);

            ch0.clear();
            ch1.clear();
        }
    }

    private static long parseLongStat(String key) {
        String val = Debug.getRuntimeStat(key);
        if (val == null || val.isEmpty()) return -1L;
        try { return Long.parseLong(val); } catch (NumberFormatException e) { return -1L; }
    }

    private static void benchResample(String label, int inRate, int inChannels) throws Exception {
        final int durationSec = 30;
        final int inFrames = inRate * durationSec;
        final int blockInBytes = BLOCK_BYTES;
        final byte[] srcBlock = generateSinePcm(inRate, inChannels, blockInBytes / (inChannels * 2), 1000.0, 20000.0);
        final int totalInBytes = (inFrames * inChannels * 2 / blockInBytes) * blockInBytes;
        final int expectedOutBytes = ((int) ((long) (totalInBytes / (inChannels * 2)) * OUT_RATE / inRate) * 4 / BLOCK_BYTES - 2) * BLOCK_BYTES;

        Callable<Void> runOnce = () -> {
            try (MixingLine line = new MixingLine(true)) {
                MixingLine.MixingOutput out = line.firstOut();
                out.toggle(true, new OutputAudioFormat(inRate, 16, inChannels, true, false));
                AtomicReference<Throwable> err = new AtomicReference<>();
                Thread prod = new Thread(() -> {
                    try {
                        for (int w = 0; w < totalInBytes; w += blockInBytes) {
                            out.write(srcBlock, 0, blockInBytes);
                        }
                    } catch (Throwable t) { err.set(t); } finally { out.clear(); }
                });
                prod.start();

                ByteBuffer direct = ByteBuffer.allocateDirect(BLOCK_BYTES);
                int read = 0;
                while (read < expectedOutBytes) {
                    int n = line.readDirect(direct, Math.min(BLOCK_BYTES, expectedOutBytes - read));
                    if (n <= 0) break;
                    read += n;
                }
                out.clear();
                prod.join(5000);
                assertNull(err.get());
            }
            return null;
        };

        for (int w = 0; w < 2; w++) runOnce.call();

        final int runs = 5;
        double[] wallMs = new double[runs];
        long[] allocB = new long[runs];
        long[] gcs = new long[runs];
        for (int i = 0; i < runs; i++) {
            System.gc();
            long g0 = parseLongStat("art.gc.gc-count");
            long a0 = parseLongStat("art.gc.bytes-allocated");
            long t0 = System.nanoTime();
            runOnce.call();
            long t1 = System.nanoTime();
            long a1 = parseLongStat("art.gc.bytes-allocated");
            long g1 = parseLongStat("art.gc.gc-count");
            wallMs[i] = (t1 - t0) / 1e6;
            allocB[i] = (a0 >= 0 && a1 >= 0) ? (a1 - a0) : -1;
            gcs[i] = (g0 >= 0 && g1 >= 0) ? (g1 - g0) : -1;
        }
        Arrays.sort(wallMs);
        Arrays.sort(allocB);
        double medWall = wallMs[runs / 2];
        double rtX = (durationSec * 1000.0) / medWall;
        double mbps = (expectedOutBytes / (1024.0 * 1024.0)) / (medWall / 1000.0);
        long totalGcs = 0;
        for (long g : gcs) if (g > 0) totalGcs += g;

        Log.i(TAG, String.format(Locale.US,
                "BENCH | %-34s | wall=%6.2fms | %6.1fx RT | %6.1f MB/s | alloc=%6.1fKB | gcs=%d",
                label, medWall, rtX, mbps, allocB[runs / 2] / 1024.0, totalGcs));
    }

    @Test
    public void benchmarkNativeResamplerThroughput() throws Exception {
        assertTrue(NativeDecoders.isAvailable());
        Log.i(TAG, String.format(Locale.US,
                "DEVICE | model=%s | abi=%s | sdk=%d",
                Build.MODEL, Arrays.toString(Build.SUPPORTED_ABIS), Build.VERSION.SDK_INT));

        benchResample("Native Resample 48k->44.1k 2ch", 48000, 2);
        benchResample("Native Resample 96k->44.1k 2ch", 96000, 2);
        benchResample("Native Resample 24k->44.1k 2ch", 24000, 2);
        benchResample("Native Resample 48k 1ch->44.1k 2ch", 48000, 1);
    }
}
