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

package xyz.gianlu.librespot.player.mixing;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.mixing.output.OutputAudioFormat;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dual-channel audio mixing line with native C++ SIMD ring-buffer backend (falling back
 * transparently to pure-Java {@link GainAwareCircularBuffer} when native libraries are absent).
 *
 * @author Gianlu
 */
public final class MixingLine extends InputStream {
    private static final Logger LOGGER = LoggerFactory.getLogger(MixingLine.class);

    volatile boolean switchFormat = false;

    // Native backend state (used when useNative == true)
    // Lock-free active-call refcount: sign bit = closed, low 31 bits = active native calls.
    private static final int CLOSED_BIT = Integer.MIN_VALUE;
    private static final int COUNT_MASK = Integer.MAX_VALUE;
    private final boolean useNative;
    private final AtomicInteger nativeState = new AtomicInteger(0);
    private final Object nativeCloseMonitor = new Object();
    private volatile long nativeHandle = 0;

    // Activity monitor so AudioSink can block cleanly when both channels are disabled
    private final Object activityLock = new Object();
    private volatile boolean closed = false;
    private boolean wakeRequested = false;

    // Java fallback state (used when useNative == false)
    private GainAwareCircularBuffer fcb;
    private GainAwareCircularBuffer scb;
    private byte[] fallbackDirectBuf;

    private FirstOutputStream fout;
    private SecondOutputStream sout;
    private volatile boolean fe = false;
    private volatile boolean se = false;
    private volatile float fg = 1;
    private volatile float sg = 1;
    private volatile float gg = 1;
    private volatile OutputAudioFormat format = OutputAudioFormat.DEFAULT_FORMAT;

    public MixingLine() {
        this(NativeDecoders.isAvailable());
    }

    MixingLine(boolean useNative) {
        if (useNative && NativeDecoders.isAvailable()) {
            long handle = NativeDecoders.nativeMixerCreate();
            if (handle != 0) {
                this.useNative = true;
                this.nativeHandle = handle;
                return;
            }
        }
        this.useNative = false;
    }

    boolean isUsingNative() {
        return useNative && nativeState.get() >= 0 && nativeHandle != 0;
    }

    private long acquireNativeHandle() {
        while (true) {
            int state = nativeState.get();
            if (state < 0) return 0;
            if (nativeState.compareAndSet(state, state + 1)) {
                return nativeHandle;
            }
        }
    }

    private void releaseNativeHandle() {
        if (nativeState.decrementAndGet() == CLOSED_BIT) {
            synchronized (nativeCloseMonitor) {
                nativeCloseMonitor.notifyAll();
            }
        }
    }

    /**
     * Blocks while both channels are inactive until a channel activates, {@link #wakeReaders()}
     * is called (e.g. on pause), or {@link #close()} is called.
     *
     * @return {@code false} if closed or interrupted, {@code true} otherwise.
     */
    boolean awaitActiveOrWake() {
        synchronized (activityLock) {
            while (!fe && !se && !closed && !wakeRequested) {
                try {
                    activityLock.wait();
                } catch (InterruptedException ex) {
                    return false;
                }
            }
            wakeRequested = false;
            return !closed;
        }
    }

    void wakeReaders() {
        synchronized (activityLock) {
            wakeRequested = true;
            activityLock.notifyAll();
        }
    }

    @Override
    public int read() {
        throw new UnsupportedOperationException();
    }

    /**
     * Reads mixed S16LE PCM directly into an off-heap {@link ByteBuffer} without copying
     * through a Java {@code byte[]} when the native backend is active.
     *
     * @return number of bytes written into {@code directDst}, {@code 0} if idle, or {@code -1} if closed.
     */
    public int readDirect(@NotNull ByteBuffer directDst, int maxBytes) {
        if (!directDst.isDirect()) {
            throw new IllegalArgumentException("Expected a direct ByteBuffer");
        }
        int cap = Math.min(maxBytes, directDst.capacity());
        if (cap <= 0) return 0;

        if (useNative) {
            long handle = acquireNativeHandle();
            if (handle == 0) return -1;
            try {
                int frameSize = format != null ? format.getFrameSize() : 4;
                return NativeDecoders.nativeMixerReadDirect(handle, directDst, cap, frameSize);
            } finally {
                releaseNativeHandle();
            }
        }

        if (!fe && !se) return 0;
        byte[] tmp = fallbackDirectBuf;
        if (tmp == null || tmp.length < cap) {
            tmp = new byte[cap];
            fallbackDirectBuf = tmp;
        }
        int count = read(tmp, 0, cap);
        if (count > 0) {
            directDst.clear();
            directDst.put(tmp, 0, count);
            directDst.flip();
        }
        return count;
    }

    @Override
    public int read(@NotNull byte[] b, int off, int len) {
        if (useNative) {
            long handle = acquireNativeHandle();
            if (handle == 0) return -1;
            try {
                int frameSize = format != null ? format.getFrameSize() : 4;
                return NativeDecoders.nativeMixerReadBytes(handle, b, off, len, frameSize);
            } finally {
                releaseNativeHandle();
            }
        }

        synchronized (this) {
            if (fe && fcb != null && se && scb != null) {
                int willRead = Math.min(fcb.available(), scb.available());
                willRead = Math.min(willRead, len);
                if (format != null) willRead -= willRead % format.getFrameSize();

                fcb.read(b, off, willRead);
                scb.readMergeGain(b, off, willRead, gg, fg, sg);
                return willRead;
            } else if (fe && fcb != null) {
                fcb.readGain(b, off, len, gg * fg);
                return len;
            } else if (se && scb != null) {
                scb.readGain(b, off, len, gg * sg);
                return len;
            } else {
                return 0;
            }
        }
    }

    @Nullable
    public MixingOutput someOut() {
        if (fout == null) return firstOut();
        else if (sout == null) return secondOut();
        else return null;
    }

    @NotNull
    public MixingOutput firstOut() {
        if (fout == null) {
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerOpenChannel(handle, 0);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            } else {
                fcb = new GainAwareCircularBuffer(Decoder.BUFFER_SIZE * 4);
            }
            fout = new FirstOutputStream();
        }

        return fout;
    }

    @NotNull
    public MixingOutput secondOut() {
        if (sout == null) {
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerOpenChannel(handle, 1);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            } else {
                scb = new GainAwareCircularBuffer(Decoder.BUFFER_SIZE * 4);
            }
            sout = new SecondOutputStream();
        }

        return sout;
    }

    public void setGlobalGain(float gain) {
        if (gain == gg) return;
        gg = gain;
        if (useNative) {
            long handle = acquireNativeHandle();
            if (handle != 0) {
                try {
                    NativeDecoders.nativeMixerSetGlobalGain(handle, gain);
                } finally {
                    releaseNativeHandle();
                }
            }
        }
    }

    @Nullable
    public OutputAudioFormat getFormat() {
        return format;
    }

    @Override
    public void close() {
        closed = true;
        synchronized (activityLock) {
            activityLock.notifyAll();
        }
        if (!useNative) return;

        int prev;
        do {
            prev = nativeState.get();
            if (prev < 0) return;
        } while (!nativeState.compareAndSet(prev, prev | CLOSED_BIT));

        long handleToDestroy = nativeHandle;
        if (handleToDestroy != 0) {
            NativeDecoders.nativeMixerShutdown(handleToDestroy);
            synchronized (nativeCloseMonitor) {
                while ((nativeState.get() & COUNT_MASK) != 0) {
                    try {
                        nativeCloseMonitor.wait();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if ((nativeState.get() & COUNT_MASK) == 0 && nativeHandle != 0) {
                    NativeDecoders.nativeMixerDestroy(nativeHandle);
                    nativeHandle = 0;
                }
            }
        }
    }

    private static int resolveNativeConversion(@NotNull OutputAudioFormat from, @NotNull OutputAudioFormat to) {
        if (from.matches(to)) return NativeDecoders.CONV_NONE;
        boolean monoToStereo = from.getChannels() == 1 && to.getChannels() == 2;
        int bitsFrom = from.getSampleSizeInBits();
        int bitsTo = to.getSampleSizeInBits();
        if (bitsFrom == 16 && bitsTo == 16 && monoToStereo) {
            return NativeDecoders.CONV_MONO_TO_STEREO_16;
        }
        if (bitsFrom == 8 && bitsTo == 16) {
            return monoToStereo ? NativeDecoders.CONV_S8_MONO_TO_S16_STEREO : NativeDecoders.CONV_S8_TO_S16;
        }
        if (bitsFrom == 16 && bitsTo == 8 && !monoToStereo) {
            return NativeDecoders.CONV_S16_TO_S8;
        }
        return NativeDecoders.CONV_NONE;
    }

    private static boolean canNativeConvertOrResample(@NotNull OutputAudioFormat from, @NotNull OutputAudioFormat to) {
        if (from.isBigEndian() || to.isBigEndian()) return false;
        if (from.getEncoding() != to.getEncoding()) return false;
        if (to.getSampleSizeInBits() != 16 || to.getChannels() != 2) {
            return StreamConverter.canConvert(from, to);
        }
        int bitsFrom = from.getSampleSizeInBits();
        int chFrom = from.getChannels();
        return (bitsFrom == 16 || bitsFrom == 8) && (chFrom == 1 || chFrom == 2)
                && from.getSampleRate() > 0 && to.getSampleRate() > 0;
    }

    @Nullable
    private StreamConverter setFormat(@NotNull OutputAudioFormat format, @NotNull MixingOutput from) {
        if (this.format == null) {
            this.format = format;
            from.nativeConversion = NativeDecoders.CONV_NONE;
            from.nativeInSampleRate = Math.round(format.getSampleRate());
            from.nativeOutSampleRate = Math.round(format.getSampleRate());
            return null;
        } else if (!this.format.matches(format)) {
            if (useNative && canNativeConvertOrResample(format, this.format)) {
                LOGGER.info("Native converting/resampling, '{}' -> '{}'", format, this.format);
                from.nativeConversion = resolveNativeConversion(format, this.format);
                from.nativeInSampleRate = Math.round(format.getSampleRate());
                from.nativeOutSampleRate = Math.round(this.format.getSampleRate());
                return null;
            } else if (StreamConverter.canConvert(format, this.format)) {
                LOGGER.info("Converting, '{}' -> '{}'", format, this.format);
                if (useNative) {
                    from.nativeConversion = resolveNativeConversion(format, this.format);
                    from.nativeInSampleRate = Math.round(format.getSampleRate());
                    from.nativeOutSampleRate = Math.round(this.format.getSampleRate());
                    return null;
                }
                return StreamConverter.converter(format, this.format);
            } else {
                if (fout == from && sout != null) sout.clear();
                else if (sout == from && fout != null) fout.clear();

                LOGGER.info("Switching format, '{}' -> '{}'", this.format, format);
                this.format = format;
                from.nativeConversion = NativeDecoders.CONV_NONE;
                from.nativeInSampleRate = Math.round(format.getSampleRate());
                from.nativeOutSampleRate = Math.round(format.getSampleRate());
                switchFormat = true;
                return null;
            }
        } else {
            from.nativeConversion = NativeDecoders.CONV_NONE;
            from.nativeInSampleRate = Math.round(format.getSampleRate());
            from.nativeOutSampleRate = Math.round(this.format.getSampleRate());
            return null;
        }
    }

    public abstract static class MixingOutput extends OutputStream {
        StreamConverter converter = null;
        int nativeConversion = NativeDecoders.CONV_NONE;
        int nativeInSampleRate = 0;
        int nativeOutSampleRate = 0;

        @Override
        public final void write(int b) {
            throw new UnsupportedOperationException();
        }

        @Override
        public final void write(@NotNull byte[] b, int off, int len) {
            if (converter != null) {
                converter.write(b, off, len);
                writeBuffer(converter.convert());
            } else {
                writeBuffer(b, off, len);
            }
        }

        /**
         * Returns true when a native decoder can write decoded PCM directly into this channel's
         * native ring buffer without copying through a Java {@code byte[]}.
         */
        public boolean isNativeDirectEligible() {
            return false;
        }

        /**
         * Decodes directly from {@code decoderHandle} into this channel's native ring buffer.
         */
        public int decodeDirectlyFrom(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            return -1;
        }

        public long decodeDirectlyFromPacked(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            return -1L;
        }

        protected void writeBuffer(byte[] b) {
            writeBuffer(b, 0, b.length);
        }

        protected abstract void writeBuffer(@NotNull byte[] b, int off, int len);

        public abstract void toggle(boolean enabled, @Nullable OutputAudioFormat format);

        public abstract void gain(float gain);

        public abstract void clear();

        public abstract void emptyBuffer();
    }

    public class FirstOutputStream extends MixingOutput {

        @Override
        public boolean isNativeDirectEligible() {
            return useNative && fout == this && nativeState.get() >= 0 && nativeHandle != 0;
        }

        @Override
        public int decodeDirectlyFrom(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            if (fout != this) return 0;
            long handle = acquireNativeHandle();
            if (handle == 0) return 0;
            try {
                return NativeDecoders.nativeDecodeToMixer(decoderHandle, javaDecoder, handle, 0, maxBytes);
            } finally {
                releaseNativeHandle();
            }
        }

        @Override
        public long decodeDirectlyFromPacked(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            if (fout != this) return 0L;
            long handle = acquireNativeHandle();
            if (handle == 0) return 0L;
            try {
                return NativeDecoders.nativeDecodeToMixerPacked(decoderHandle, javaDecoder, handle, 0, maxBytes);
            } finally {
                releaseNativeHandle();
            }
        }

        @Override
        public void writeBuffer(@NotNull byte[] b, int off, int len) {
            if (fout == null || fout != this) return;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle == 0) return;
                try {
                    NativeDecoders.nativeMixerWriteBytes(handle, 0, b, off, len);
                } finally {
                    releaseNativeHandle();
                }
            } else {
                fcb.write(b, off, len);
            }
        }

        @Override
        @SuppressWarnings("DuplicatedCode")
        public void toggle(boolean enabled, @Nullable OutputAudioFormat format) {
            if (enabled == fe) return;
            if (enabled && (fout == null || fout != this)) return;
            if (enabled && format == null) throw new IllegalArgumentException();

            if (format != null) converter = setFormat(format, this);
            fe = enabled;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerSetChannelFormat(
                                handle, 0, enabled, nativeConversion, nativeInSampleRate, nativeOutSampleRate);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            }
            if (enabled) {
                synchronized (activityLock) {
                    activityLock.notifyAll();
                }
            }
            LOGGER.trace("Toggle first channel: {}", enabled);
        }

        @Override
        public void gain(float gain) {
            if (fout == null || fout != this || gain == fg) return;
            fg = gain;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerSetChannelGain(handle, 0, gain);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            }
        }

        @Override
        public void clear() {
            if (fout == null || fout != this) return;

            fg = 1;
            fe = false;

            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerClearChannel(handle, 0);
                    } finally {
                        releaseNativeHandle();
                    }
                }
                synchronized (MixingLine.this) {
                    fout = null;
                }
            } else {
                fcb.close();
                synchronized (MixingLine.this) {
                    fout = null;
                    fcb = null;
                }
            }
        }

        @Override
        public void emptyBuffer() {
            if (fout == null || fout != this) return;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerEmptyChannel(handle, 0);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            } else {
                fcb.empty();
            }
        }
    }

    public class SecondOutputStream extends MixingOutput {

        @Override
        public boolean isNativeDirectEligible() {
            return useNative && sout == this && nativeState.get() >= 0 && nativeHandle != 0;
        }

        @Override
        public int decodeDirectlyFrom(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            if (sout != this) return 0;
            long handle = acquireNativeHandle();
            if (handle == 0) return 0;
            try {
                return NativeDecoders.nativeDecodeToMixer(decoderHandle, javaDecoder, handle, 1, maxBytes);
            } finally {
                releaseNativeHandle();
            }
        }

        @Override
        public long decodeDirectlyFromPacked(long decoderHandle, @NotNull Object javaDecoder, int maxBytes) {
            if (sout != this) return 0L;
            long handle = acquireNativeHandle();
            if (handle == 0) return 0L;
            try {
                return NativeDecoders.nativeDecodeToMixerPacked(decoderHandle, javaDecoder, handle, 1, maxBytes);
            } finally {
                releaseNativeHandle();
            }
        }

        @Override
        public void writeBuffer(@NotNull byte[] b, int off, int len) {
            if (sout == null || sout != this) return;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle == 0) return;
                try {
                    NativeDecoders.nativeMixerWriteBytes(handle, 1, b, off, len);
                } finally {
                    releaseNativeHandle();
                }
            } else {
                scb.write(b, off, len);
            }
        }

        @Override
        @SuppressWarnings("DuplicatedCode")
        public void toggle(boolean enabled, @Nullable OutputAudioFormat format) {
            if (enabled == se) return;
            if (enabled && (sout == null || sout != this)) return;
            if (enabled && format == null) throw new IllegalArgumentException();

            if (format != null) converter = setFormat(format, this);
            se = enabled;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerSetChannelFormat(
                                handle, 1, enabled, nativeConversion, nativeInSampleRate, nativeOutSampleRate);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            }
            if (enabled) {
                synchronized (activityLock) {
                    activityLock.notifyAll();
                }
            }
            LOGGER.trace("Toggle second channel: {}", enabled);
        }

        @Override
        public void gain(float gain) {
            if (sout == null || sout != this || gain == sg) return;
            sg = gain;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerSetChannelGain(handle, 1, gain);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            }
        }

        @Override
        public void clear() {
            if (sout == null || sout != this) return;

            sg = 1;
            se = false;

            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerClearChannel(handle, 1);
                    } finally {
                        releaseNativeHandle();
                    }
                }
                synchronized (MixingLine.this) {
                    sout = null;
                }
            } else {
                scb.close();
                synchronized (MixingLine.this) {
                    sout = null;
                    scb = null;
                }
            }
        }

        @Override
        public void emptyBuffer() {
            if (sout == null || sout != this) return;
            if (useNative) {
                long handle = acquireNativeHandle();
                if (handle != 0) {
                    try {
                        NativeDecoders.nativeMixerEmptyChannel(handle, 1);
                    } finally {
                        releaseNativeHandle();
                    }
                }
            } else {
                scb.empty();
            }
        }
    }
}
