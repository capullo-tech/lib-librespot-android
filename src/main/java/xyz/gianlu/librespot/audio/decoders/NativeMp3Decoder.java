package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;

/**
 * Native MP3 decoder backed by dr_mp3 (minimp3 core with NEON/SSE2 SIMD).
 */
public final class NativeMp3Decoder extends NativeDecoderBase {
    public NativeMp3Decoder(@NotNull SeekableInputStream audioIn, float normalizationFactor, int duration)
            throws IOException, DecoderException {
        super(NativeDecoders.CODEC_MP3, audioIn, normalizationFactor, duration);
    }
}
