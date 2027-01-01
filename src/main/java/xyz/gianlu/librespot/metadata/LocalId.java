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

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;

/**
 * @author devgianlu
 */
public final class LocalId implements PlayableId {
    private final String uri;
    private final String[] data;
    private String artist;
    private String album;
    private String name;
    private int duration = -1;

    LocalId(@NotNull String uri) {
        this.uri = uri;
        this.data = xyz.gianlu.librespot.common.Utils.split(uri.substring("spotify:local:".length()), ':');
    }

    @Override
    public boolean hasGid() {
        return false;
    }

    @Override
    @NotNull
    public String toSpotifyUri() {
        return uri;
    }

    private static String decodeUtf8(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (UnsupportedEncodingException ex) {
            return s;
        }
    }

    @NotNull
    public String artist() {
        if (artist == null) artist = decodeUtf8(data[0]);
        return artist;
    }

    @NotNull
    public String album() {
        if (album == null) album = decodeUtf8(data[1]);
        return album;
    }

    @NotNull
    public String name() {
        if (name == null) name = decodeUtf8(data[2]);
        return name;
    }

    public int duration() {
        if (duration == -1) duration = Integer.parseInt(data[3]) * 1000;
        return duration;
    }

    @Override
    public int hashCode() {
        return uri.hashCode();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return uri.equals(((LocalId) o).uri);
    }

    @Override
    public String toString() {
        return "LocalId{" + toSpotifyUri() + "}";
    }
}
