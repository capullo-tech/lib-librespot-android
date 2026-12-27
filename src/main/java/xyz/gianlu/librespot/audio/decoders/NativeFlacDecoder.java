package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;

/**
 * Native FLAC / Ogg-FLAC decoder backed by dr_flac (supports 8/16/24-bit streams).
 */
public final class NativeFlacDecoder extends NativeDecoderBase {
    public NativeFlacDecoder(@NotNull SeekableInputStream audioIn, float normalizationFactor, int duration)
            throws IOException, DecoderException {
        super(NativeDecoders.CODEC_FLAC, audioIn, normalizationFactor, duration);
    }
}
