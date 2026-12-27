package xyz.gianlu.librespot.audio.decoders;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JNI bridge for native C/C++ audio decoders (Vorbis, MP3, FLAC).
 */
public final class NativeDecoders {
    static final int CODEC_VORBIS = 0;
    static final int CODEC_MP3 = 1;
    static final int CODEC_FLAC = 2;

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

    static native boolean nativeSeek(
            long handle,
            NativeDecoderBase decoder,
            int positionMs
    );

    static native int nativeGetTimeMs(long handle);

    static native void nativeClose(long handle);
}
