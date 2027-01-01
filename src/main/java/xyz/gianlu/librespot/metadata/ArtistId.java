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
import org.jetbrains.annotations.Nullable;
import xyz.gianlu.librespot.common.Base62;

import java.util.Locale;

/**
 * @author Gianlu
 */
public final class ArtistId implements SpotifyId {
    private static final String URI_PREFIX = "spotify:artist:";
    private static final Base62 BASE62 = Base62.createInstanceWithInvertedCharacterSet();
    private final long hi;
    private final long lo;
    @Nullable
    private String cachedHex;
    @Nullable
    private String cachedUri;

    private ArtistId(long hi, long lo, @Nullable String hex, @Nullable String uri) {
        this.hi = hi;
        this.lo = lo;
        this.cachedHex = hex;
        this.cachedUri = uri;
    }

    @NotNull
    public static ArtistId fromUri(@NotNull String uri) {
        int idx = uri.indexOf(URI_PREFIX);
        if (idx >= 0 && uri.length() >= idx + URI_PREFIX.length() + 22) {
            int start = idx + URI_PREFIX.length();
            long[] hiLo = new long[2];
            BASE62.decode128(uri, start, 22, hiLo);
            String exact = (idx == 0 && uri.length() == start + 22) ? uri : null;
            return new ArtistId(hiLo[0], hiLo[1], null, exact);
        }
        throw new IllegalArgumentException("Not a Spotify artist ID: " + uri);
    }

    @NotNull
    public static ArtistId fromBase62(@NotNull String base62) {
        long[] hiLo = new long[2];
        BASE62.decode128(base62, 0, base62.length(), hiLo);
        String uri = base62.length() == 22 ? (URI_PREFIX + base62) : null;
        return new ArtistId(hiLo[0], hiLo[1], null, uri);
    }

    @NotNull
    public static ArtistId fromHex(@NotNull String hex) {
        String lower = hex.toLowerCase(Locale.ROOT);
        if (lower.length() == 32) {
            return new ArtistId(GidUtils.parseHexLong(lower, 0), GidUtils.parseHexLong(lower, 16), lower, null);
        }
        return new ArtistId(0L, 0L, lower, null);
    }

    public @NotNull String toMercuryUri() {
        return "hm://metadata/4/artist/" + hexId();
    }

    @Override
    public @NotNull String toSpotifyUri() {
        String uri = cachedUri;
        if (uri == null) {
            uri = GidUtils.toSpotifyUri(URI_PREFIX, hi, lo, BASE62);
            cachedUri = uri;
        }
        return uri;
    }

    public @NotNull String hexId() {
        String hex = cachedHex;
        if (hex == null) {
            hex = GidUtils.toHexLower(hi, lo);
            cachedHex = hex;
        }
        return hex;
    }

    @Override
    public int hashCode() {
        return GidUtils.hash(hi, lo);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ArtistId other = (ArtistId) o;
        return hi == other.hi && lo == other.lo;
    }
}
