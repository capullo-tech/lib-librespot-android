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

import com.spotify.connectstate.Player;
import com.spotify.metadata.Metadata;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.gianlu.librespot.common.Utils;

import java.util.Locale;

/**
 * @author Gianlu
 */
public final class ImageId implements SpotifyId {
    public static final String[] IMAGE_SIZES_URLS = new String[]{"image_xlarge_url", "image_large_url", "image_url", "image_small_url"};
    private static final String URI_PREFIX = "spotify:image:";
    private final String hexId;

    private ImageId(@NotNull String hex, boolean alreadyLower) {
        this.hexId = alreadyLower ? hex : hex.toLowerCase(Locale.ROOT);
    }

    @NotNull
    public static ImageId fromUri(@NotNull String uri) {
        int idx = uri.indexOf(URI_PREFIX);
        if (idx >= 0 && uri.length() >= idx + URI_PREFIX.length() + 40) {
            int start = idx + URI_PREFIX.length();
            return new ImageId(uri.substring(start, start + 40), false);
        }
        throw new IllegalArgumentException("Not a Spotify image ID: " + uri);
    }

    @NotNull
    public static ImageId fromHex(@NotNull String hex) {
        return new ImageId(hex, false);
    }

    @Nullable
    public static ImageId biggestImage(@NotNull Metadata.ImageGroup group) {
        Metadata.Image biggest = null;
        for (Metadata.Image image : group.getImageList()) {
            if (biggest == null || biggest.getSize().getNumber() < image.getSize().getNumber())
                biggest = image;
        }

        return biggest == null ? null : new ImageId(Utils.bytesToHexLower(biggest.getFileId()), true);
    }

    public static void putAsMetadata(@NotNull Player.ProvidedTrack.Builder builder, @NotNull Metadata.ImageGroup group) {
        for (Metadata.Image image : group.getImageList()) {
            String key;
            switch (image.getSize()) {
                case DEFAULT:
                    key = "image_url";
                    break;
                case SMALL:
                    key = "image_small_url";
                    break;
                case LARGE:
                    key = "image_large_url";
                    break;
                case XLARGE:
                    key = "image_xlarge_url";
                    break;
                default:
                    continue;
            }

            builder.putMetadata(key, URI_PREFIX + Utils.bytesToHexLower(image.getFileId()));
        }
    }

    @Override
    public @NotNull String toSpotifyUri() {
        return URI_PREFIX + hexId;
    }

    @NotNull
    public String hexId() {
        return hexId;
    }

    @Override
    public int hashCode() {
        return hexId.hashCode();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        return hexId.equals(((ImageId) o).hexId);
    }
}
