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

package xyz.gianlu.librespot.metadata;

import org.jetbrains.annotations.NotNull;

/**
 * @author Gianlu
 */
public interface SpotifyId {
    String STATIC_FROM_URI = "fromUri";
    String STATIC_FROM_BASE62 = "fromBase62";
    String STATIC_FROM_HEX = "fromHex";

    @SuppressWarnings("unchecked")
    @NotNull
    static <I extends SpotifyId> I fromBase62(Class<I> clazz, String base62) throws SpotifyIdParsingException {
        try {
            if (clazz == TrackId.class) return (I) TrackId.fromBase62(base62);
            if (clazz == EpisodeId.class) return (I) EpisodeId.fromBase62(base62);
            if (clazz == AlbumId.class) return (I) AlbumId.fromBase62(base62);
            if (clazz == ArtistId.class) return (I) ArtistId.fromBase62(base62);
            if (clazz == ShowId.class) return (I) ShowId.fromBase62(base62);
            throw new SpotifyIdParsingException(new NoSuchMethodException(clazz.getName() + ".fromBase62"));
        } catch (RuntimeException ex) {
            throw new SpotifyIdParsingException(ex);
        }
    }

    @SuppressWarnings("unchecked")
    @NotNull
    static <I extends SpotifyId> I fromHex(Class<I> clazz, String hex) throws SpotifyIdParsingException {
        try {
            if (clazz == TrackId.class) return (I) TrackId.fromHex(hex);
            if (clazz == EpisodeId.class) return (I) EpisodeId.fromHex(hex);
            if (clazz == AlbumId.class) return (I) AlbumId.fromHex(hex);
            if (clazz == ArtistId.class) return (I) ArtistId.fromHex(hex);
            if (clazz == ShowId.class) return (I) ShowId.fromHex(hex);
            if (clazz == ImageId.class) return (I) ImageId.fromHex(hex);
            throw new SpotifyIdParsingException(new NoSuchMethodException(clazz.getName() + ".fromHex"));
        } catch (RuntimeException ex) {
            throw new SpotifyIdParsingException(ex);
        }
    }

    @SuppressWarnings("unchecked")
    @NotNull
    static <I extends SpotifyId> I fromUri(Class<I> clazz, String uri) throws SpotifyIdParsingException {
        try {
            if (clazz == TrackId.class) return (I) TrackId.fromUri(uri);
            if (clazz == EpisodeId.class) return (I) EpisodeId.fromUri(uri);
            if (clazz == AlbumId.class) return (I) AlbumId.fromUri(uri);
            if (clazz == ArtistId.class) return (I) ArtistId.fromUri(uri);
            if (clazz == ShowId.class) return (I) ShowId.fromUri(uri);
            if (clazz == PlaylistId.class) return (I) PlaylistId.fromUri(uri);
            if (clazz == ImageId.class) return (I) ImageId.fromUri(uri);
            throw new SpotifyIdParsingException(new NoSuchMethodException(clazz.getName() + ".fromUri"));
        } catch (RuntimeException ex) {
            throw new SpotifyIdParsingException(ex);
        }
    }

    @NotNull String toSpotifyUri();

    class SpotifyIdParsingException extends Exception {
        SpotifyIdParsingException(Throwable cause) {
            super(cause);
        }
    }
}
