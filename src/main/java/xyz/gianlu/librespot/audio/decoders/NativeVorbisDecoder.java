package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;

/**
 * Native Ogg Vorbis decoder backed by Xiph libogg + libvorbis with SIMD PCM conversion.
 */
public final class NativeVorbisDecoder extends NativeDecoderBase {
    public NativeVorbisDecoder(@NotNull SeekableInputStream audioIn, float normalizationFactor, int duration)
            throws IOException, DecoderException {
        super(NativeDecoders.CODEC_VORBIS, audioIn, normalizationFactor, duration);
    }
}
