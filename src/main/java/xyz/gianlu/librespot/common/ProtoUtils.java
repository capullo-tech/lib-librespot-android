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

package xyz.gianlu.librespot.common;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.spotify.connectstate.Player;
import com.spotify.connectstate.Player.ContextPlayerOptions;
import com.spotify.context.ContextOuterClass.Context;
import com.spotify.context.ContextPageOuterClass.ContextPage;
import com.spotify.context.ContextPlayerOptionsOuterClass;
import com.spotify.metadata.Metadata;
import com.spotify.playlist4.Playlist4ApiProto;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.metadata.PlayableId;

import java.util.*;

import static com.spotify.context.ContextTrackOuterClass.ContextTrack;
import static com.spotify.context.PlayOriginOuterClass.PlayOrigin;


/**
 * @author Gianlu
 */
public final class ProtoUtils {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProtoUtils.class);

    private ProtoUtils() {
    }

    @NotNull
    public static List<Playlist4ApiProto.Op.Kind> opsKindList(@NotNull List<Playlist4ApiProto.Op> ops) {
        List<Playlist4ApiProto.Op.Kind> kinds = new ArrayList<>(ops.size());
        for (Playlist4ApiProto.Op op : ops) kinds.add(op.getKind());
        return kinds;
    }

    @NotNull
    private static JsonObject mapToJson(@NotNull Map<String, String> map) {
        JsonObject obj = new JsonObject();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            obj.addProperty(entry.getKey(), entry.getValue());
        }
        return obj;
    }

    @NotNull
    private static JsonObject trackToJson(@NotNull Player.ProvidedTrack track) {
        JsonObject obj = new JsonObject();
        obj.addProperty("uri", track.getUri());
        obj.addProperty("uid", track.getUid());
        obj.add("metadata", mapToJson(track.getMetadataMap()));
        return obj;
    }

    @NotNull
    private static JsonObject trackToJson(@NotNull ContextTrack track, String uriPrefix) {
        JsonObject obj = new JsonObject();
        if (track.hasUid()) obj.addProperty("uid", track.getUid());
        obj.add("metadata", mapToJson(track.getMetadataMap()));
        if (track.hasUri() && !track.getUri().isEmpty())
            obj.addProperty("uri", track.getUri());
        else if (track.hasGid() && uriPrefix != null)
            obj.addProperty("uri", uriPrefix + new String(PlayableId.BASE62.encode(track.getGid().toByteArray(), 22)));

        return obj;
    }

    @NotNull
    public static JsonObject craftContextStateCombo(@NotNull Player.PlayerStateOrBuilder ps, @NotNull List<ContextTrack> tracks) {
        JsonObject context = new JsonObject();
        context.addProperty("uri", ps.getContextUri());
        context.addProperty("url", ps.getContextUrl());
        context.add("metadata", mapToJson(ps.getContextMetadataMap()));

        JsonArray pages = new JsonArray(1);
        context.add("pages", pages);

        JsonObject page = new JsonObject();
        page.addProperty("page_url", "");
        page.addProperty("next_page_url", "");
        JsonArray tracksJson = new JsonArray(tracks.size());
        String uriPrefix = PlayableId.inferUriPrefix(ps.getContextUri());
        for (ContextTrack t : tracks) tracksJson.add(trackToJson(t, uriPrefix));
        page.add("tracks", tracksJson);
        page.add("metadata", mapToJson(ps.getPageMetadataMap()));
        pages.add(page);


        JsonObject state = new JsonObject();

        JsonObject options = new JsonObject();
        options.addProperty("shuffling_context", ps.getOptions().getShufflingContext());
        options.addProperty("repeating_context", ps.getOptions().getRepeatingContext());
        options.addProperty("repeating_track", ps.getOptions().getRepeatingTrack());
        state.add("options", options);
        state.add("skip_to", new JsonObject());
        state.add("track", trackToJson(ps.getTrack()));

        JsonObject result = new JsonObject();
        result.add("context", context);
        result.add("state", state);
        return result;
    }

    @NotNull
    public static ContextTrack jsonToContextTrack(@NotNull JsonObject obj) {
        ContextTrack.Builder builder = ContextTrack.newBuilder();

        String uri = Utils.optString(obj, "uri", null);
        if (uri != null) {
            builder.setUri(uri);

            int len = uri.length();
            if (len == 36 && uri.startsWith("spotify:track:")) {
                builder.setGid(UnsafeByteOperations.unsafeWrap(PlayableId.BASE62.decode(uri, 14, 22, 16)));
            } else if (len == 38 && uri.startsWith("spotify:episode:")) {
                builder.setGid(UnsafeByteOperations.unsafeWrap(PlayableId.BASE62.decode(uri, 16, 22, 16)));
            } else if (!PlayableId.isDelimiter(uri) && !PlayableId.isLocal(uri)) {
                PlayableId playable = PlayableId.fromUri(uri);
                if (playable.hasGid()) builder.setGid(UnsafeByteOperations.unsafeWrap(playable.getGid()));
            }
        }

        String uid = Utils.optString(obj, "uid", null);
        if (uid != null) builder.setUid(uid);

        JsonObject metadata = obj.getAsJsonObject("metadata");
        if (metadata != null) {
            for (Map.Entry<String, JsonElement> entry : metadata.entrySet())
                builder.putMetadata(entry.getKey(), entry.getValue().getAsString());
        }

        return builder.build();
    }

    @NotNull
    public static List<ContextTrack> jsonToContextTracks(@NotNull JsonArray array) {
        int n = array.size();
        List<ContextTrack> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) list.add(jsonToContextTrack(array.get(i).getAsJsonObject()));
        return list;
    }

    @NotNull
    public static ContextPage jsonToContextPage(@NotNull JsonObject obj) {
        ContextPage.Builder builder = ContextPage.newBuilder();
        String nextPageUrl = Utils.optString(obj, "next_page_url", null);
        if (nextPageUrl != null) builder.setNextPageUrl(nextPageUrl);
        String pageUrl = Utils.optString(obj, "page_url", null);
        if (pageUrl != null) builder.setPageUrl(pageUrl);

        JsonArray tracks = obj.getAsJsonArray("tracks");
        if (tracks != null) builder.addAllTracks(jsonToContextTracks(tracks));

        return builder.build();
    }

    @NotNull
    public static List<ContextPage> jsonToContextPages(@NotNull JsonArray array) {
        int n = array.size();
        List<ContextPage> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) list.add(jsonToContextPage(array.get(i).getAsJsonObject()));
        return list;
    }

    @NotNull
    public static Player.PlayOrigin jsonToPlayOrigin(@NotNull JsonObject obj) {
        Player.PlayOrigin.Builder builder = Player.PlayOrigin.newBuilder();

        JsonElement elm;
        if ((elm = obj.get("feature_identifier")) != null) builder.setFeatureIdentifier(elm.getAsString());
        if ((elm = obj.get("feature_version")) != null) builder.setFeatureVersion(elm.getAsString());
        if ((elm = obj.get("view_uri")) != null) builder.setViewUri(elm.getAsString());
        if ((elm = obj.get("external_referrer")) != null) builder.setExternalReferrer(elm.getAsString());
        if ((elm = obj.get("referrer_identifier")) != null) builder.setReferrerIdentifier(elm.getAsString());
        if ((elm = obj.get("device_identifier")) != null) builder.setDeviceIdentifier(elm.getAsString());

        return builder.build();
    }

    @Nullable
    @Contract("null -> null")
    public static Player.PlayOrigin convertPlayOrigin(@Nullable PlayOrigin po) {
        if (po == null) return null;

        Player.PlayOrigin.Builder builder = Player.PlayOrigin.newBuilder();

        if (po.hasFeatureIdentifier()) builder.setFeatureIdentifier(po.getFeatureIdentifier());
        if (po.hasFeatureVersion()) builder.setFeatureVersion(po.getFeatureVersion());
        if (po.hasViewUri()) builder.setViewUri(po.getViewUri());
        if (po.hasExternalReferrer()) builder.setExternalReferrer(po.getExternalReferrer());
        if (po.hasReferrerIdentifier()) builder.setReferrerIdentifier(po.getReferrerIdentifier());
        if (po.hasDeviceIdentifier()) builder.setDeviceIdentifier(po.getDeviceIdentifier());

        if (po.getFeatureClassesCount() > 0)
            for (String feature : po.getFeatureClassesList())
                builder.addFeatureClasses(feature);

        return builder.build();
    }


    @NotNull
    public static ContextPlayerOptions jsonToPlayerOptions(@Nullable JsonObject obj, @Nullable ContextPlayerOptions old) {
        ContextPlayerOptions.Builder builder = old == null ? ContextPlayerOptions.newBuilder() : old.toBuilder();

        if (obj != null) {
            JsonElement elm;
            if ((elm = obj.get("repeating_context")) != null) builder.setRepeatingContext(elm.getAsBoolean());
            if ((elm = obj.get("repeating_track")) != null) builder.setRepeatingTrack(elm.getAsBoolean());
            if ((elm = obj.get("shuffling_context")) != null) builder.setShufflingContext(elm.getAsBoolean());
        }

        return builder.build();
    }

    @NotNull
    public static Context jsonToContext(@NotNull JsonObject obj) {
        Context.Builder builder = Context.newBuilder();

        JsonElement elm;
        if ((elm = obj.get("uri")) != null) builder.setUri(elm.getAsString());
        if ((elm = obj.get("url")) != null) builder.setUrl(elm.getAsString());

        JsonObject metadata = obj.getAsJsonObject("metadata");
        if (metadata != null) {
            for (Map.Entry<String, JsonElement> entry : metadata.entrySet())
                builder.putMetadata(entry.getKey(), entry.getValue().getAsString());
        }

        JsonArray pages = obj.getAsJsonArray("pages");
        if (pages != null) {
            for (int i = 0, n = pages.size(); i < n; i++)
                builder.addPages(jsonToContextPage(pages.get(i).getAsJsonObject()));
        }

        return builder.build();
    }

    @Contract("null -> null")
    @Nullable
    public static ContextPlayerOptions convertPlayerOptions(@Nullable ContextPlayerOptionsOuterClass.ContextPlayerOptions options) {
        if (options == null) return null;

        ContextPlayerOptions.Builder builder = ContextPlayerOptions.newBuilder();
        if (options.hasRepeatingContext()) builder.setRepeatingContext(options.getRepeatingContext());
        if (options.hasRepeatingTrack()) builder.setRepeatingTrack(options.getRepeatingTrack());
        if (options.hasShufflingContext()) builder.setShufflingContext(options.getShufflingContext());

        return builder.build();
    }

    public static void copyOverMetadata(@NotNull Context from, @NotNull Player.PlayerState.Builder to) {
        to.putAllContextMetadata(from.getMetadataMap());
    }

    public static void copyOverMetadata(@NotNull JsonObject obj, @NotNull Player.PlayerState.Builder to) {
        for (Map.Entry<String, JsonElement> entry : obj.entrySet())
            to.putContextMetadata(entry.getKey(), entry.getValue().getAsString());
    }

    public static int indexOfTrackByUid(@NotNull List<ContextTrack> tracks, @NotNull String uid) {
        for (int i = 0; i < tracks.size(); i++) {
            if (Objects.equals(tracks.get(i).getUid(), uid))
                return i;
        }

        return -1;
    }

    public static int indexOfTrackByUri(@NotNull List<ContextTrack> tracks, @NotNull String uri) {
        for (int i = 0; i < tracks.size(); i++) {
            if (Objects.equals(tracks.get(i).getUri(), uri))
                return i;
        }

        return -1;
    }

    public static boolean isQueued(@NotNull ContextTrack track) {
        String val = track.getMetadataOrDefault("is_queued", null);
        return val != null && Boolean.parseBoolean(val);
    }

    public static void enrichTrack(@NotNull ContextTrack.Builder subject, @NotNull ContextTrack track) {
        if (subject.hasUri() && track.hasUri() && !subject.getUri().isEmpty() && !track.getUri().isEmpty() && !Objects.equals(subject.getUri(), track.getUri()))
            throw new IllegalArgumentException(subject.getUri() + " is not " + track.getUri());

        if (subject.hasGid() && track.hasGid() && !Objects.equals(subject.getGid(), track.getGid()))
            throw new IllegalArgumentException(Utils.bytesToHex(subject.getGid()) + " is not " + Utils.bytesToHex(track.getGid()));

        subject.putAllMetadata(track.getMetadataMap());
    }

    public static void enrichTrack(@NotNull Player.ProvidedTrack.Builder subject, @NotNull ContextTrack track) {
        if (track.hasUri() && !track.getUri().isEmpty() && !Objects.equals(subject.getUri(), track.getUri()))
            throw new IllegalArgumentException(subject.getUri() + " is not " + track.getUri());

        subject.putAllMetadata(track.getMetadataMap());
    }

    @Nullable
    @Contract("null, _ -> null")
    public static Player.ProvidedTrack toProvidedTrack(@Nullable ContextTrack track, String contextUri) {
        if (track == null) return null;

        Player.ProvidedTrack.Builder builder = Player.ProvidedTrack.newBuilder();
        builder.setProvider("context");
        if (track.hasUid()) builder.setUid(track.getUid());
        if (track.hasUri() && !track.getUri().isEmpty()) {
            builder.setUri(track.getUri());
        } else if (track.hasGid()) {
            String uriPrefix = PlayableId.inferUriPrefix(contextUri);
            builder.setUri(uriPrefix + new String(PlayableId.BASE62.encode(track.getGid().toByteArray(), 22)));
        }

        String albumUri = track.getMetadataOrDefault("album_uri", null);
        if (albumUri != null) builder.setAlbumUri(albumUri);

        String artistUri = track.getMetadataOrDefault("artist_uri", null);
        if (artistUri != null) builder.setArtistUri(artistUri);

        builder.putAllMetadata(track.getMetadataMap());

        return builder.build();
    }

    public static void putFilesAsMetadata(@NotNull Player.ProvidedTrack.Builder builder, @NotNull List<Metadata.AudioFile> files) {
        if (files.isEmpty()) return;

        StringBuilder sb = new StringBuilder(files.size() * 16 + 2);
        sb.append('[');
        int count = 0;
        for (int i = 0, n = files.size(); i < n; i++) {
            Metadata.AudioFile file = files.get(i);
            if (file.hasFormat()) {
                if (count++ > 0) sb.append(',');
                sb.append('"').append(file.getFormat().name()).append('"');
            }
        }
        sb.append(']');

        if (count > 0) builder.putMetadata("available_file_formats", sb.toString());
    }

    public static int getTrackCount(@NotNull Metadata.Album album) {
        int total = 0;
        for (Metadata.Disc disc : album.getDiscList()) total += disc.getTrackCount();
        return total;
    }

    @NotNull
    public static List<ContextTrack> join(@NotNull List<ContextPage> pages) {
        if (pages.isEmpty()) return Collections.emptyList();

        int total = 0;
        for (int i = 0, n = pages.size(); i < n; i++) total += pages.get(i).getTracksCount();
        List<ContextTrack> tracks = new ArrayList<>(total);
        for (int i = 0, n = pages.size(); i < n; i++)
            tracks.addAll(pages.get(i).getTracksList());

        return tracks;
    }

    public static void copyOverMetadata(@NotNull ContextTrack from, @NotNull ContextTrack.Builder to) {
        to.putAllMetadata(from.getMetadataMap());
    }

    public static void copyOverMetadata(@NotNull ContextTrack from, @NotNull Player.ProvidedTrack.Builder to) {
        to.putAllMetadata(from.getMetadataMap());
    }

    public static boolean trackEquals(ContextTrack first, ContextTrack second) {
        if (first == null || second == null) return false;
        if (first == second) return true;

        if (first.hasUri() && !first.getUri().isEmpty() && second.hasUri() && !second.getUri().isEmpty())
            return first.getUri().equals(second.getUri());

        if (first.hasGid() && second.hasGid())
            return first.getGid().equals(second.getGid());

        if (first.hasUid() && !first.getUid().isEmpty() && second.hasUid() && !second.getUid().isEmpty())
            return first.getUid().equals(second.getUid());

        return false;
    }

    public static int indexOfTrack(List<ContextTrack> list, ContextTrack track) {
        for (int i = 0; i < list.size(); i++)
            if (trackEquals(list.get(i), track))
                return i;

        return -1;
    }

    public static boolean isTrack(Player.ProvidedTrack track, Metadata.Track metadata) {
        return track.getUri().equals(PlayableId.from(metadata).toSpotifyUri());
    }

    public static boolean isEpisode(Player.ProvidedTrack track, Metadata.Episode metadata) {
        return track.getUri().equals(PlayableId.from(metadata).toSpotifyUri());
    }

    @NotNull
    public static String toString(ContextTrack track) {
        return String.format("ContextTrack{uri: %s, uid: %s, gid: %s}", track.getUri(), track.getUid(), Utils.bytesToHex(track.getGid()));
    }

    @NotNull
    public static String toString(Player.ProvidedTrack track) {
        return String.format("ProvidedTrack{uri: %s, uid: %s}", track.getUri(), track.getUid());
    }

    @NotNull
    public static String toString(Metadata.Track metadata) {
        return String.format("Metadata.Track{%s,%s}", Utils.bytesToHex(metadata.getGid()), PlayableId.from(metadata).toSpotifyUri());
    }

    @NotNull
    public static String toString(Metadata.Episode metadata) {
        return String.format("Metadata.Episode{%s,%s}", Utils.bytesToHex(metadata.getGid()), PlayableId.from(metadata).toSpotifyUri());
    }
}
