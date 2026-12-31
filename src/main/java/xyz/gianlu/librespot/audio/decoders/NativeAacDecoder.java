package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;

/**
 * Native AAC / HE-AAC / xHE-AAC decoder backed by a native MP4/fMP4/ADTS demuxer
 * and Android NDK {@code AMediaCodec} ({@code audio/mp4a-latm}, API 21+).
 */
public final class NativeAacDecoder extends NativeDecoderBase {
    public NativeAacDecoder(@NotNull SeekableInputStream audioIn, float normalizationFactor, int duration)
            throws IOException, DecoderException {
        super(NativeDecoders.CODEC_AAC, audioIn, normalizationFactor, duration);
    }
}
