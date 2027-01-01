/*
 * Copyright 2022 devgianlu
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
 * @author devgianlu
 */
public final class PlaylistId implements SpotifyId {
    private static final String URI_PREFIX = "spotify:playlist:";
    public final String id;

    private PlaylistId(@NotNull String id) {
        this.id = id;
    }

    @NotNull
    public static PlaylistId fromUri(@NotNull String uri) {
        int idx = uri.indexOf(URI_PREFIX);
        if (idx >= 0 && uri.length() >= idx + URI_PREFIX.length() + 22) {
            int start = idx + URI_PREFIX.length();
            return new PlaylistId(uri.substring(start, start + 22));
        }
        throw new IllegalArgumentException("Not a Spotify playlist ID: " + uri);
    }

    @NotNull
    public String id() {
        return id;
    }

    @Override
    public @NotNull String toSpotifyUri() {
        return URI_PREFIX + id;
    }

    @Override
    public int hashCode() {
        return id.hashCode();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return id.equals(((PlaylistId) o).id);
    }
}
