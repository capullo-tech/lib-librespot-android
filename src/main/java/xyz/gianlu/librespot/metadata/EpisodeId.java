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

import com.google.protobuf.ByteString;
import com.spotify.context.ContextTrackOuterClass.ContextTrack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * @author Gianlu
 */
public final class EpisodeId implements SpotifyId, PlayableId {
    static final String URI_PREFIX = "spotify:episode:";
    private final long hi;
    private final long lo;
    @Nullable
    private String cachedHex;
    @Nullable
    private String cachedUri;

    private EpisodeId(long hi, long lo, @Nullable String hex, @Nullable String uri) {
        this.hi = hi;
        this.lo = lo;
        this.cachedHex = hex;
        this.cachedUri = uri;
    }

    @NotNull
    static EpisodeId fromExactUri(@NotNull String uri) {
        long[] hiLo = new long[2];
        BASE62.decode128(uri, URI_PREFIX.length(), 22, hiLo);
        return new EpisodeId(hiLo[0], hiLo[1], null, uri);
    }

    @NotNull
    static EpisodeId fromGid(@NotNull ByteString gid) {
        if (gid.size() == 16) {
            return new EpisodeId(GidUtils.readLongBe(gid, 0), GidUtils.readLongBe(gid, 8), null, null);
        }
        return fromHex(xyz.gianlu.librespot.common.Utils.bytesToHexLower(gid));
    }

    @NotNull
    public static EpisodeId fromUri(@NotNull String uri) {
        if (uri.length() == 38 && uri.startsWith(URI_PREFIX)) {
            return fromExactUri(uri);
        }
        int idx = uri.indexOf(URI_PREFIX);
        if (idx >= 0 && uri.length() >= idx + URI_PREFIX.length() + 22) {
            int start = idx + URI_PREFIX.length();
            long[] hiLo = new long[2];
            BASE62.decode128(uri, start, 22, hiLo);
            String exact = (idx == 0 && uri.length() == start + 22) ? uri : null;
            return new EpisodeId(hiLo[0], hiLo[1], null, exact);
        }
        throw new IllegalArgumentException("Not a Spotify episode ID: " + uri);
    }

    @NotNull
    public static EpisodeId fromBase62(@NotNull String base62) {
        if (base62.length() <= 26) {
            long[] hiLo = new long[2];
            BASE62.decode128(base62, 0, base62.length(), hiLo);
            String uri = base62.length() == 22 ? (URI_PREFIX + base62) : null;
            return new EpisodeId(hiLo[0], hiLo[1], null, uri);
        }
        byte[] decoded = BASE62.decode(base62, 0, base62.length(), 16);
        return fromHex(xyz.gianlu.librespot.common.Utils.bytesToHexLower(decoded));
    }

    @NotNull
    public static EpisodeId fromHex(@NotNull String hex) {
        String lower = hex.toLowerCase(Locale.ROOT);
        if (lower.length() == 32) {
            return new EpisodeId(GidUtils.parseHexLong(lower, 0), GidUtils.parseHexLong(lower, 16), lower, null);
        }
        byte[] bytes = xyz.gianlu.librespot.common.Utils.hexToBytes(lower);
        ByteString bs = ByteString.copyFrom(bytes);
        if (bs.size() == 16) {
            return new EpisodeId(GidUtils.readLongBe(bs, 0), GidUtils.readLongBe(bs, 8), lower, null);
        }
        return new EpisodeId(0L, 0L, lower, null);
    }

    public @NotNull String toMercuryUri() {
        return "hm://metadata/4/episode/" + hexId();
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

    @Override
    public @NotNull String hexId() {
        String hex = cachedHex;
        if (hex == null) {
            hex = GidUtils.toHexLower(hi, lo);
            cachedHex = hex;
        }
        return hex;
    }

    @Override
    public boolean hasGid() {
        return true;
    }

    @Override
    @NotNull
    public byte[] getGid() {
        return GidUtils.toBytes(hi, lo);
    }

    @Override
    public boolean matches(@NotNull ContextTrack current) {
        if (current.hasUri() && !current.getUri().isEmpty()) {
            return toSpotifyUri().equals(current.getUri());
        } else if (current.hasGid()) {
            return GidUtils.matchesByteString(hi, lo, current.getGid());
        }
        return false;
    }

    @NotNull
    @Override
    public String toString() {
        return "EpisodeId{" + toSpotifyUri() + '}';
    }

    @Override
    public int hashCode() {
        return GidUtils.hash(hi, lo);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        EpisodeId episodeId = (EpisodeId) o;
        return hi == episodeId.hi && lo == episodeId.lo;
    }
}
