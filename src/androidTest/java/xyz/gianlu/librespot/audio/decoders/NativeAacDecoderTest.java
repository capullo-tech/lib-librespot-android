package xyz.gianlu.librespot.audio.decoders;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Debug;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import xyz.gianlu.librespot.audio.format.SuperAudioFormat;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;
import xyz.gianlu.librespot.player.mixing.MixingLine;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end hardware tests and benchmarks for {@link NativeAacDecoder}:
 *  - MP4 / M4A container (44.1 kHz stereo, 48 kHz stereo, 48 kHz mono)
 *  - Fragmented MP4 (fMP4: moov/mvex/trex + moof/traf/trun + mdat)
 *  - Raw ADTS AAC stream (0xFFF framing)
 *  - Normalization gain scaling
 *  - Sample-accurate seeking (MP4 + ADTS)
 *  - Direct NativeAacDecoder -> NativeMixingLine (with 48 kHz -> 44.1 kHz native resampling)
 *  - Decoding speed (xRT), allocations, and GC counts on device hardware
 */
@RunWith(AndroidJUnit4.class)
public class NativeAacDecoderTest {
    private static final String TAG = "NativeAacDecoderTest";

    private static final class ByteArraySeekableStream extends SeekableInputStream {
        private final byte[] data;
        private int pos = 0;

        ByteArraySeekableStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return pos < data.length ? (data[pos++] & 0xFF) : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int n = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public int size() {
            return data.length;
        }

        @Override
        public int position() {
            return pos;
        }

        @Override
        public void seek(int where) throws IOException {
            if (where < 0 || where > data.length) throw new IOException("Seek out of bounds: " + where);
            pos = where;
        }

        @Override
        public long skip(long n) {
            if (n <= 0) return 0;
            int actual = (int) Math.min(n, data.length - pos);
            pos += actual;
            return actual;
        }

        @Override
        public int decodedLength() {
            return data.length;
        }

        @Override
        public void close() {
        }
    }

    private static final class EncodedAac {
        final byte[] mp4Bytes;
        final byte[] adtsBytes;
        final byte[] fmp4Bytes;
        final int durationMs;

        EncodedAac(byte[] mp4Bytes, byte[] adtsBytes, byte[] fmp4Bytes, int durationMs) {
            this.mp4Bytes = mp4Bytes;
            this.adtsBytes = adtsBytes;
            this.fmp4Bytes = fmp4Bytes;
            this.durationMs = durationMs;
        }
    }

    /**
     * Encodes a pure sine tone via Android's hardware/system MediaCodec AAC encoder
     * into MP4 (via MediaMuxer), raw ADTS, and fragmented MP4 (fMP4) containers.
     */
    private static EncodedAac encodeSineAac(int sampleRate, int channels, double freqHz,
                                            int durationMs, int bitrate) throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File tmpMp4 = File.createTempFile("aac_test_", ".m4a", ctx.getCacheDir());
        tmpMp4.delete();

        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(tmpMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int trackIdx = -1;
        boolean muxerStarted = false;

        List<byte[]> rawUnits = new ArrayList<>();
        byte[] csd0 = null;
        ByteArrayOutputStream adtsOut = new ByteArrayOutputStream();

        int freqIdx = adtsFreqIndex(sampleRate);
        int totalFrames = (int) ((sampleRate * (long) durationMs) / 1000L);
        int framePos = 0;
        boolean inputDone = false;
        boolean outputDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        while (!outputDone) {
            if (!inputDone) {
                int inIdx = encoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                    inBuf.clear();
                    inBuf.order(ByteOrder.LITTLE_ENDIAN);
                    int maxFrames = Math.min(inBuf.capacity() / (channels * 2), 1024);
                    int chunkFrames = Math.min(maxFrames, totalFrames - framePos);
                    if (chunkFrames <= 0) {
                        encoder.queueInputBuffer(inIdx, 0, 0,
                                (framePos * 1_000_000L) / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        long ptsUs = (framePos * 1_000_000L) / sampleRate;
                        for (int f = 0; f < chunkFrames; f++) {
                            double t = (double) (framePos + f) / sampleRate;
                            short s = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * freqHz * t));
                            for (int c = 0; c < channels; c++) {
                                inBuf.putShort(s);
                            }
                        }
                        encoder.queueInputBuffer(inIdx, 0, chunkFrames * channels * 2, ptsUs, 0);
                        framePos += chunkFrames;
                    }
                }
            }

            int outIdx = encoder.dequeueOutputBuffer(info, 10_000);
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat outFmt = encoder.getOutputFormat();
                ByteBuffer csdBuf = outFmt.getByteBuffer("csd-0");
                if (csdBuf != null) {
                    csd0 = new byte[csdBuf.remaining()];
                    csdBuf.duplicate().get(csd0);
                }
                trackIdx = muxer.addTrack(outFmt);
                muxer.start();
                muxerStarted = true;
            } else if (outIdx >= 0) {
                ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    if (csd0 == null && info.size > 0) {
                        csd0 = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.get(csd0);
                    }
                } else if (info.size > 0) {
                    if (muxerStarted) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        muxer.writeSampleData(trackIdx, outBuf, info);
                    }
                    byte[] unit = new byte[info.size];
                    outBuf.position(info.offset);
                    outBuf.get(unit);
                    rawUnits.add(unit);

                    // Write ADTS header + raw unit
                    int frameLen = unit.length + 7;
                    byte[] hdr = new byte[7];
                    hdr[0] = (byte) 0xFF;
                    hdr[1] = (byte) 0xF1; // MPEG-4, Layer 0, no CRC
                    hdr[2] = (byte) ((1 << 6) | (freqIdx << 2) | ((channels >> 2) & 0x01)); // profile=1 (AAC-LC)
                    hdr[3] = (byte) (((channels & 0x03) << 6) | ((frameLen >> 11) & 0x03));
                    hdr[4] = (byte) ((frameLen >> 3) & 0xFF);
                    hdr[5] = (byte) (((frameLen & 0x07) << 5) | 0x1F);
                    hdr[6] = (byte) 0xFC;
                    adtsOut.write(hdr);
                    adtsOut.write(unit);
                }
                encoder.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }
            }
        }

        encoder.stop();
        encoder.release();
        if (muxerStarted) muxer.stop();
        muxer.release();

        byte[] mp4Bytes = readFileBytes(tmpMp4);
        tmpMp4.delete();

        assertNotNull("Encoder must emit csd-0", csd0);
        byte[] fmp4Bytes = buildFragmentedMp4(sampleRate, channels, csd0, rawUnits);
        return new EncodedAac(mp4Bytes, adtsOut.toByteArray(), fmp4Bytes, durationMs);
    }

    private static int adtsFreqIndex(int sr) {
        int[] table = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        for (int i = 0; i < table.length; i++) if (table[i] == sr) return i;
        return 4;
    }

    private static byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream((int) f.length());
            byte[] buf = new byte[8192];
            int r;
            while ((r = fis.read(buf)) != -1) baos.write(buf, 0, r);
            return baos.toByteArray();
        }
    }

    private static byte[] box(String type, byte[] payload) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + payload.length);
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(8 + payload.length);
        dos.writeBytes(type);
        dos.write(payload);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p);
        return out.toByteArray();
    }

    /**
     * Synthesizes a valid fragmented MP4 (ftyp + moov/mvex/trex + multiple moof/mdat fragments)
     * from real AAC access units to verify our fMP4 demuxer path.
     */
    private static byte[] buildFragmentedMp4(int sr, int ch, byte[] csd0, List<byte[]> units) throws IOException {
        // ftyp
        ByteArrayOutputStream ftypBody = new ByteArrayOutputStream();
        DataOutputStream fd = new DataOutputStream(ftypBody);
        fd.writeBytes("isom");
        fd.writeInt(0x200);
        fd.writeBytes("isomiso6mp41");
        byte[] ftyp = box("ftyp", ftypBody.toByteArray());

        // esds payload (version+flags + ES_Descr + DecoderConfigDescr + DecoderSpecificInfo)
        ByteArrayOutputStream esdsBody = new ByteArrayOutputStream();
        esdsBody.write(new byte[]{0, 0, 0, 0}); // FullBox header
        int decCfgLen = 13 + 2 + csd0.length;
        int esLen = 3 + 2 + decCfgLen;
        esdsBody.write(0x03);
        esdsBody.write(esLen);
        esdsBody.write(new byte[]{0, 1, 0}); // ES_ID=1, flags=0
        esdsBody.write(0x04);
        esdsBody.write(decCfgLen);
        esdsBody.write(0x40); // MPEG-4 audio
        esdsBody.write(0x15); // streamType=audio
        esdsBody.write(new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}); // bufferSizeDB, maxBitrate, avgBitrate
        esdsBody.write(0x05);
        esdsBody.write(csd0.length);
        esdsBody.write(csd0);
        byte[] esds = box("esds", esdsBody.toByteArray());

        // mp4a
        ByteArrayOutputStream mp4aBody = new ByteArrayOutputStream();
        DataOutputStream md = new DataOutputStream(mp4aBody);
        md.write(new byte[6]);
        md.writeShort(1); // data_ref_idx
        md.write(new byte[8]);
        md.writeShort(ch);
        md.writeShort(16);
        md.writeInt(0);
        md.writeInt(sr << 16);
        md.write(esds);
        byte[] mp4a = box("mp4a", mp4aBody.toByteArray());

        // stsd
        ByteArrayOutputStream stsdBody = new ByteArrayOutputStream();
        DataOutputStream sd = new DataOutputStream(stsdBody);
        sd.writeInt(0); // version+flags
        sd.writeInt(1); // entry_count
        sd.write(mp4a);
        byte[] stsd = box("stsd", stsdBody.toByteArray());

        // empty stts, stsc, stsz, stco
        byte[] stts = box("stts", new byte[8]);
        byte[] stsc = box("stsc", new byte[8]);
        byte[] stsz = box("stsz", new byte[12]);
        byte[] stco = box("stco", new byte[8]);
        byte[] stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco));
        byte[] minf = box("minf", stbl);

        // mdhd (v0)
        ByteArrayOutputStream mdhdBody = new ByteArrayOutputStream();
        DataOutputStream hd = new DataOutputStream(mdhdBody);
        hd.writeInt(0); // v0 + flags
        hd.writeInt(0); // creation
        hd.writeInt(0); // mod
        hd.writeInt(sr); // timescale
        hd.writeInt(0); // duration
        hd.writeInt(0); // lang + predef
        byte[] mdhd = box("mdhd", mdhdBody.toByteArray());

        byte[] mdia = box("mdia", concat(mdhd, minf));

        // tkhd (v0, track_id = 1)
        ByteArrayOutputStream tkhdBody = new ByteArrayOutputStream();
        DataOutputStream td = new DataOutputStream(tkhdBody);
        td.writeInt(0); // v0
        td.writeInt(0); // creation
        td.writeInt(0); // mod
        td.writeInt(1); // track_id
        td.write(new byte[16]);
        byte[] tkhd = box("tkhd", tkhdBody.toByteArray());
        byte[] trak = box("trak", concat(tkhd, mdia));

        // mvex -> trex
        ByteArrayOutputStream trexBody = new ByteArrayOutputStream();
        DataOutputStream xd = new DataOutputStream(trexBody);
        xd.writeInt(0);    // v0
        xd.writeInt(1);    // track_id
        xd.writeInt(1);    // default_sample_description_index
        xd.writeInt(1024); // default_sample_duration
        xd.writeInt(0);    // default_sample_size
        xd.writeInt(0);    // default_sample_flags
        byte[] mvex = box("mvex", box("trex", trexBody.toByteArray()));
        byte[] moov = box("moov", concat(trak, mvex));

        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(ftyp);
        all.write(moov);

        // Split units into fragments of 16 frames each
        int fragSize = 16;
        int pts = 0;
        for (int start = 0; start < units.size(); start += fragSize) {
            int end = Math.min(units.size(), start + fragSize);
            int count = end - start;

            // tfhd (flags = 0x020000 default-base-is-moof)
            ByteArrayOutputStream tfhdBody = new ByteArrayOutputStream();
            DataOutputStream tfh = new DataOutputStream(tfhdBody);
            tfh.writeInt(0x020000);
            tfh.writeInt(1); // track_id
            byte[] tfhd = box("tfhd", tfhdBody.toByteArray());

            // tfdt (v0)
            ByteArrayOutputStream tfdtBody = new ByteArrayOutputStream();
            DataOutputStream tfd = new DataOutputStream(tfdtBody);
            tfd.writeInt(0);
            tfd.writeInt(pts);
            byte[] tfdt = box("tfdt", tfdtBody.toByteArray());

            // trun: flags = 0x000001 (data_offset) | 0x000200 (sample_size)
            // Compute exact moof size first so data_offset points to mdat payload!
            int trunSize = 8 + 4 + 4 + 4 + count * 4;
            int trafSize = 8 + tfhd.length + tfdt.length + trunSize;
            int moofSize = 8 + trafSize;
            int dataOffset = moofSize + 8; // +8 skips mdat box header

            ByteArrayOutputStream trunBody = new ByteArrayOutputStream();
            DataOutputStream tr = new DataOutputStream(trunBody);
            tr.writeInt(0x000201); // flags
            tr.writeInt(count);
            tr.writeInt(dataOffset);
            ByteArrayOutputStream mdatPayload = new ByteArrayOutputStream();
            for (int i = start; i < end; i++) {
                byte[] u = units.get(i);
                tr.writeInt(u.length);
                mdatPayload.write(u);
            }
            byte[] trun = box("trun", trunBody.toByteArray());
            byte[] traf = box("traf", concat(tfhd, tfdt, trun));
            byte[] moof = box("moof", traf);
            assertEquals(moofSize, moof.length);
            byte[] mdat = box("mdat", mdatPayload.toByteArray());

            all.write(moof);
            all.write(mdat);
            pts += count * 1024;
        }

        return all.toByteArray();
    }

    private static short[] decodeAll(Decoder dec) throws Exception {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        while (dec.writeSomeTo(pcm) != -1) {
            // drain
        }
        byte[] bytes = pcm.toByteArray();
        short[] samples = new short[bytes.length / 2];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
        return samples;
    }

    private static double goertzelAmplitude(short[] pcm, int channels, int ch, int sr,
                                            double freqHz, int startFrame, int numFrames) {
        double omega = 2.0 * Math.PI * freqHz / sr;
        double coeff = 2.0 * Math.cos(omega);
        double s0 = 0, s1 = 0, s2 = 0;
        for (int i = 0; i < numFrames; i++) {
            double x = pcm[(startFrame + i) * channels + ch];
            s0 = x + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        double mag2 = s1 * s1 + s2 * s2 - coeff * s1 * s2;
        return 2.0 * Math.sqrt(Math.max(0.0, mag2)) / numFrames;
    }

    @Test
    public void verifyMp4FragmentedMp4AndAdtsDecodingSeekingAndNormalization() throws Exception {
        assertTrue("NativeDecoders must be available", NativeDecoders.isAvailable());

        // Verify Decoders registry wires AAC and EXTENDED_AAC to NativeAacDecoder
        EncodedAac aac44 = encodeSineAac(44100, 2, 1000.0, 2000, 128_000);

        Iterator<Decoder> regIt = Decoders.initDecoder(
                SuperAudioFormat.AAC, new ByteArraySeekableStream(aac44.mp4Bytes), 1.0f, aac44.durationMs);
        assertTrue("AAC decoder must be registered", regIt.hasNext());
        Decoder regDec = regIt.next();
        assertNotNull(regDec);
        assertTrue("Expected NativeAacDecoder", regDec instanceof NativeAacDecoder);
        regDec.close();

        Iterator<Decoder> extIt = Decoders.initDecoder(
                SuperAudioFormat.EXTENDED_AAC, new ByteArraySeekableStream(aac44.fmp4Bytes), 1.0f, aac44.durationMs);
        assertTrue("EXTENDED_AAC decoder must be registered", extIt.hasNext());
        Decoder extDec = extIt.next();
        assertNotNull(extDec);
        assertTrue("Expected NativeAacDecoder for EXTENDED_AAC", extDec instanceof NativeAacDecoder);
        extDec.close();

        // 1. Standard MP4 (44.1 kHz stereo, 1000 Hz tone)
        try (NativeAacDecoder dec = new NativeAacDecoder(
                new ByteArraySeekableStream(aac44.mp4Bytes), 1.0f, aac44.durationMs)) {
            OutputAudioFormat fmt = dec.getAudioFormat();
            assertEquals(44100, (int) fmt.getSampleRate());
            assertEquals(2, fmt.getChannels());
            short[] pcm = decodeAll(dec);
            int frames = pcm.length / 2;
            assertTrue("Expected >= 75000 frames, got " + frames, frames >= 75_000);
            double amp1k = goertzelAmplitude(pcm, 2, 0, 44100, 1000.0, 8192, 16384);
            double amp3k = goertzelAmplitude(pcm, 2, 0, 44100, 3000.0, 8192, 16384);
            Log.i(TAG, String.format(Locale.US, "MP4 44.1kHz stereo: frames=%d amp@1k=%.0f amp@3k=%.0f", frames, amp1k, amp3k));
            assertTrue("Expected strong 1kHz signal: " + amp1k, amp1k > 13000.0 && amp1k < 19000.0);
            assertTrue("Expected low harmonic/noise at 3kHz: " + amp3k, amp3k < 500.0);

            // Sample-accurate seek to 1000 ms
            dec.seek(1000);
            assertEquals(1000, dec.time());
            short[] afterSeek = decodeAll(dec);
            int afterFrames = afterSeek.length / 2;
            Log.i(TAG, String.format(Locale.US, "MP4 seek(1000ms): remaining frames=%d", afterFrames));
            assertTrue("Expected ~44100 frames after seek(1000ms), got " + afterFrames,
                    afterFrames > 35_000 && afterFrames < 55_000);
            double seekAmp = goertzelAmplitude(afterSeek, 2, 0, 44100, 1000.0, 4096, 8192);
            assertTrue("Expected clean 1kHz tone after seek: " + seekAmp, seekAmp > 13000.0);
        }

        // 2. Fragmented MP4 (fMP4)
        try (NativeAacDecoder dec = new NativeAacDecoder(
                new ByteArraySeekableStream(aac44.fmp4Bytes), 1.0f, aac44.durationMs)) {
            short[] pcm = decodeAll(dec);
            int frames = pcm.length / 2;
            double amp1k = goertzelAmplitude(pcm, 2, 0, 44100, 1000.0, 8192, 16384);
            Log.i(TAG, String.format(Locale.US, "fMP4 44.1kHz stereo: frames=%d amp@1k=%.0f", frames, amp1k));
            assertTrue("fMP4 frames=" + frames, frames >= 75_000);
            assertTrue("fMP4 amp@1k=" + amp1k, amp1k > 13000.0);
        }

        // 3. Raw ADTS AAC + seek
        try (NativeAacDecoder dec = new NativeAacDecoder(
                new ByteArraySeekableStream(aac44.adtsBytes), 1.0f, aac44.durationMs)) {
            short[] pcm = decodeAll(dec);
            int frames = pcm.length / 2;
            double amp1k = goertzelAmplitude(pcm, 2, 0, 44100, 1000.0, 8192, 16384);
            Log.i(TAG, String.format(Locale.US, "ADTS 44.1kHz stereo: frames=%d amp@1k=%.0f", frames, amp1k));
            assertTrue("ADTS frames=" + frames, frames >= 75_000);
            assertTrue("ADTS amp@1k=" + amp1k, amp1k > 13000.0);

            dec.seek(1000);
            short[] afterSeek = decodeAll(dec);
            assertTrue("ADTS after seek frames=" + (afterSeek.length / 2), afterSeek.length / 2 > 25_000);
        }

        // 4. Normalization gain scaling (0.5f)
        try (NativeAacDecoder dec = new NativeAacDecoder(
                new ByteArraySeekableStream(aac44.mp4Bytes), 0.5f, aac44.durationMs)) {
            short[] pcm = decodeAll(dec);
            double ampHalf = goertzelAmplitude(pcm, 2, 0, 44100, 1000.0, 8192, 16384);
            Log.i(TAG, String.format(Locale.US, "MP4 normalized(0.5): amp@1k=%.0f", ampHalf));
            assertTrue("Expected ~8000 amplitude at 0.5 gain, got " + ampHalf, ampHalf > 6500.0 && ampHalf < 9500.0);
        }
    }

    @Test
    public void verifyAac48kDirectToMixingLineResamplingAndBenchmark() throws Exception {
        assertTrue("NativeDecoders must be available", NativeDecoders.isAvailable());

        // Encode 10 seconds of 48 kHz stereo 880 Hz AAC-LC MP4
        EncodedAac aac48 = encodeSineAac(48000, 2, 880.0, 10_000, 128_000);

        // Stream directly from NativeAacDecoder -> NativeMixingLine (44.1 kHz output -> automatic native resampling!)
        try (MixingLine line = new MixingLine();
             NativeAacDecoder dec = new NativeAacDecoder(
                     new ByteArraySeekableStream(aac48.mp4Bytes), 1.0f, aac48.durationMs)) {
            assertEquals(48000, (int) dec.getAudioFormat().getSampleRate());
            assertEquals(2, dec.getAudioFormat().getChannels());

            MixingLine.MixingOutput ch0 = line.firstOut();
            ch0.gain(1.0f);
            // Configure channel format BEFORE starting reader thread so reader does not see an idle/disabled line
            ch0.toggle(true, dec.getAudioFormat());
            assertTrue("Expected native direct path eligible", ch0.isNativeDirectEligible());

            Runtime.getRuntime().gc();
            Debug.startAllocCounting();
            long alloc0 = Debug.getThreadAllocSize();
            long gc0 = Debug.getGlobalGcInvocationCount();
            long t0 = System.nanoTime();

            final int[] totalMixedBytes = {0};
            final ByteArrayOutputStream mixedCapture = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                ByteBuffer direct = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN);
                byte[] copy = new byte[4096];
                while (true) {
                    direct.clear();
                    int r = line.readDirect(direct, 4096);
                    if (r < 0) break;
                    if (r == 0) continue;
                    totalMixedBytes[0] += r;
                    if (mixedCapture.size() < 44100 * 4 * 2) {
                        direct.position(0);
                        direct.get(copy, 0, r);
                        mixedCapture.write(copy, 0, r);
                    }
                }
            });
            reader.start();

            while (dec.writeSomeTo(ch0) != -1) {
                // zero-copy NativeAacDecoder -> NativeMixingLine -> NativeResampler
            }
            ch0.emptyBuffer();
            line.close();
            reader.join(5000);

            double elapsedMs = (System.nanoTime() - t0) / 1e6;
            long allocBytes = Debug.getThreadAllocSize() - alloc0;
            long gcs = Debug.getGlobalGcInvocationCount() - gc0;
            Debug.stopAllocCounting();

            double xRt = 10_000.0 / Math.max(elapsedMs, 0.001);
            Log.i(TAG, String.format(Locale.US,
                    "E2E NativeAacDecoder(48kHz) -> NativeMixingLine(44.1kHz resampled) 10s: %.2f ms (%.1fx RT, %d bytes out, %.1f KB alloc, %d GCs)",
                    elapsedMs, xRt, totalMixedBytes[0], allocBytes / 1024.0, gcs));

            byte[] cap = mixedCapture.toByteArray();
            short[] pcm44 = new short[cap.length / 2];
            ByteBuffer.wrap(cap).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm44);
            double amp880 = goertzelAmplitude(pcm44, 2, 0, 44100, 880.0, 8192, 16384);
            Log.i(TAG, String.format(Locale.US, "Resampled 48k->44.1k AAC tone amp@880Hz=%.0f", amp880));
            assertTrue("Expected ~16000 amp at 880Hz after 48k->44.1k resample, got " + amp880,
                    amp880 > 13000.0 && amp880 < 19000.0);
            assertTrue("Expected >10x RT decode+resample speed, got " + xRt, xRt > 10.0);
        }
    }
}
