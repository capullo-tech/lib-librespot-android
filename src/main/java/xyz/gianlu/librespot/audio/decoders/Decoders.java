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

package xyz.gianlu.librespot.audio.decoders;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.format.SuperAudioFormat;
import xyz.gianlu.librespot.player.decoders.Decoder;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;
import java.util.*;

/**
 * @author devgianlu
 */
public final class Decoders {
    @FunctionalInterface
    public interface DecoderFactory {
        @NotNull Decoder create(@NotNull SeekableInputStream audioIn, float normalizationFactor, int duration)
                throws IOException, Decoder.DecoderException;
    }

    private static final class Entry {
        final Class<? extends Decoder> clazz;
        final DecoderFactory factory;

        Entry(@NotNull Class<? extends Decoder> clazz, @NotNull DecoderFactory factory) {
            this.clazz = clazz;
            this.factory = factory;
        }
    }

    private static final Map<SuperAudioFormat, List<Entry>> decoders = new EnumMap<>(SuperAudioFormat.class);
    private static final Logger LOGGER = LoggerFactory.getLogger(Decoders.class);

    static {
        if (NativeDecoders.isAvailable()) {
            registerDecoder(SuperAudioFormat.VORBIS, NativeVorbisDecoder.class, NativeVorbisDecoder::new);
            registerDecoder(SuperAudioFormat.MP3, NativeMp3Decoder.class, NativeMp3Decoder::new);
            registerDecoder(SuperAudioFormat.FLAC, NativeFlacDecoder.class, NativeFlacDecoder::new);
            registerDecoder(SuperAudioFormat.AAC, NativeAacDecoder.class, NativeAacDecoder::new);
            registerDecoder(SuperAudioFormat.EXTENDED_AAC, NativeAacDecoder.class, NativeAacDecoder::new);
        }
    }

    private Decoders() {
    }

    private static DecoderFactory reflectiveFactory(@NotNull Class<? extends Decoder> clazz) {
        return (audioIn, normalizationFactor, duration) -> {
            try {
                return clazz.getConstructor(SeekableInputStream.class, float.class, int.class)
                        .newInstance(audioIn, normalizationFactor, duration);
            } catch (ReflectiveOperationException ex) {
                throw new Decoder.DecoderException("Failed initializing Codec instance", ex.getCause() != null ? ex.getCause() : ex);
            }
        };
    }

    @NotNull
    public static Iterator<Decoder> initDecoder(@NotNull SuperAudioFormat format, @NotNull SeekableInputStream audioIn, float normalizationFactor, int duration) {
        List<Entry> list = decoders.get(format);
        if (list == null) list = Collections.emptyList();

        int seekZero = audioIn.position();
        Iterator<Entry> iter = list.listIterator();
        return new Iterator<Decoder>() {
            @Override
            public boolean hasNext() {
                return iter.hasNext();
            }

            @Override
            public @Nullable Decoder next() {
                try {
                    audioIn.seek(seekZero);
                } catch (IOException ex) {
                    LOGGER.error("Failed rewinding SeekableInputStream!", ex);
                    return null;
                }

                try {
                    Entry entry = iter.next();
                    return entry.factory.create(audioIn, normalizationFactor, duration);
                } catch (IOException | Decoder.DecoderException ex) {
                    LOGGER.error("Failed initializing Codec instance for {}", format, ex);
                    return null;
                }
            }
        };
    }

    public static void registerDecoder(@NotNull SuperAudioFormat format, int index, @NotNull Class<? extends Decoder> clazz) {
        decoders.computeIfAbsent(format, (key) -> new ArrayList<>(5)).add(index, new Entry(clazz, reflectiveFactory(clazz)));
    }

    public static void registerDecoder(@NotNull SuperAudioFormat format, @NotNull Class<? extends Decoder> clazz) {
        decoders.computeIfAbsent(format, (key) -> new ArrayList<>(5)).add(new Entry(clazz, reflectiveFactory(clazz)));
    }

    public static void registerDecoder(@NotNull SuperAudioFormat format, @NotNull Class<? extends Decoder> clazz, @NotNull DecoderFactory factory) {
        decoders.computeIfAbsent(format, (key) -> new ArrayList<>(5)).add(new Entry(clazz, factory));
    }

    public static void unregisterDecoder(@NotNull Class<? extends Decoder> clazz) {
        for (List<Entry> list : decoders.values())
            list.removeIf(e -> e.clazz == clazz);
    }

    public static void removeDecoders(@NotNull SuperAudioFormat format) {
        List<Entry> list = decoders.get(format);
        if (list != null) list.clear();
    }
}
