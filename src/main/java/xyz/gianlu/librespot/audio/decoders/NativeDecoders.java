package xyz.gianlu.librespot.audio.decoders;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

/**
 * JNI bridge for native C/C++ audio decoders (Vorbis, MP3, FLAC) and native MixingLine.
 */
public final class NativeDecoders {
    static final int CODEC_VORBIS = 0;
    static final int CODEC_MP3 = 1;
    static final int CODEC_FLAC = 2;

    public static final int CONV_NONE = 0;
    public static final int CONV_MONO_TO_STEREO_16 = 1;
    public static final int CONV_S8_TO_S16 = 2;
    public static final int CONV_S8_MONO_TO_S16_STEREO = 3;
    public static final int CONV_S16_TO_S8 = 4;

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeDecoders.class);
    private static final boolean AVAILABLE;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("librespot_decoders");
            loaded = true;
        } catch (UnsatisfiedLinkError | SecurityException ex) {
            LOGGER.warn("Native audio decoders unavailable; falling back to Java decoders.", ex);
        }
        AVAILABLE = loaded;
    }

    private NativeDecoders() {
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // --- Decoder JNI ---

    static native long nativeOpen(
            int codecType,
            NativeDecoderBase decoder,
            int baseOffset,
            int totalStreamSize,
            float normalizationFactor,
            int durationMs,
            int[] outFormatInfo
    );

    static native int nativeDecode(
            long handle,
            NativeDecoderBase decoder,
            byte[] outPcmBytes,
            int maxBytes
    );

    public static native int nativeDecodeToMixer(
            long decoderHandle,
            Object javaDecoder,
            long mixerHandle,
            int channelIdx,
            int maxBytes
    );

    static native boolean nativeSeek(
            long handle,
            NativeDecoderBase decoder,
            int positionMs
    );

    static native int nativeGetTimeMs(long handle);

    static native void nativeClose(long handle);

    // --- MixingLine JNI ---

    public static native long nativeMixerCreate();

    public static native void nativeMixerOpenChannel(long mixerHandle, int ch);

    public static native void nativeMixerSetEnabled(long mixerHandle, int ch, boolean enabled, int conversionMode);

    public static native void nativeMixerSetChannelGain(long mixerHandle, int ch, float gain);

    public static native void nativeMixerSetGlobalGain(long mixerHandle, float gain);

    public static native void nativeMixerEmptyChannel(long mixerHandle, int ch);

    public static native void nativeMixerClearChannel(long mixerHandle, int ch);

    public static native void nativeMixerWriteBytes(long mixerHandle, int ch, byte[] src, int off, int len);

    public static native int nativeMixerReadDirect(long mixerHandle, ByteBuffer directBuffer, int maxBytes, int frameSize);

    public static native int nativeMixerReadBytes(long mixerHandle, byte[] dst, int off, int len, int frameSize);

    public static native void nativeMixerShutdown(long mixerHandle);

    public static native void nativeMixerDestroy(long mixerHandle);
}
