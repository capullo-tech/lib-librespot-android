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

package xyz.gianlu.librespot.player;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.spotify.context.ContextOuterClass.Context;
import com.spotify.context.ContextTrackOuterClass.ContextTrack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.gianlu.librespot.common.ProtoUtils;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.json.ResolvedContextWrapper;
import xyz.gianlu.librespot.mercury.MercuryClient;
import xyz.gianlu.librespot.mercury.MercuryRequests;
import xyz.gianlu.librespot.mercury.RawMercuryRequest;
import xyz.gianlu.librespot.metadata.PlayableId;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static com.spotify.context.ContextPageOuterClass.ContextPage;

/**
 * @author Gianlu
 */
public final class PagesLoader {
    private final List<ContextPage> pages;
    private final Session session;
    private String resolveUrl = null;
    private int currentPage = -1;
    private String zeroPageContextDescription = null;

    private PagesLoader(@NotNull Session session) {
        this.session = session;
        this.pages = new ArrayList<>();
    }

    @NotNull
    public static PagesLoader from(@NotNull Session session, @NotNull String context) {
        PagesLoader loader = new PagesLoader(session);
        loader.resolveUrl = context;
        return loader;
    }

    @NotNull
    public static PagesLoader from(@NotNull Session session, @NotNull Context context) {
        List<ContextPage> pages = context.getPagesList();
        if (pages.isEmpty()) return from(session, context.getUri());

        PagesLoader loader = new PagesLoader(session);
        loader.putFirstPages(pages, PlayableId.inferUriPrefix(context.getUri()));
        return loader;
    }

    private static boolean sanitizeTracks(List<ContextTrack> tracks, String uriPrefix) {
        boolean modified = false;
        for (int i = 0; i < tracks.size(); i++) {
            ContextTrack track = tracks.get(i);
            if ((track.hasUri() && !track.getUri().isEmpty()) || !track.hasGid()) continue;

            ContextTrack.Builder builder = track.toBuilder();
            builder.setUri(uriPrefix + new String(PlayableId.BASE62.encode(track.getGid().toByteArray(), 22), StandardCharsets.US_ASCII));
            tracks.set(i, builder.build());
            modified = true;
        }
        return modified;
    }

    private static boolean needsSanitization(List<ContextTrack> tracks) {
        for (int i = 0; i < tracks.size(); i++) {
            ContextTrack track = tracks.get(i);
            if ((!track.hasUri() || track.getUri().isEmpty()) && track.hasGid()) return true;
        }
        return false;
    }

    @NotNull
    private List<ContextTrack> fetchTracks(@NotNull String url) throws IOException {
        MercuryClient.Response resp = session.mercury().sendSync(RawMercuryRequest.get(url));

        try (Reader reader = new InputStreamReader(resp.payload.stream(), StandardCharsets.UTF_8)) {
            JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
            return ProtoUtils.jsonToContextTracks(obj.getAsJsonArray("tracks"));
        }
    }

    @Nullable
    private List<ContextTrack> loadPage(int index) throws IOException, MercuryClient.MercuryException {
        if (index == -1) throw new IllegalStateException("You must call nextPage() first!");

        if (index == 0 && pages.isEmpty() && resolveUrl != null) {
            ResolvedContextWrapper rcw = session.mercury().sendSync(MercuryRequests.resolveContext(resolveUrl));
            JsonObject meta = rcw.metadata();
            zeroPageContextDescription = (meta != null && meta.has("context_description")) ? meta.get("context_description").getAsString() : null;
            pages.addAll(rcw.pages());
        }

        resolveUrl = null;

        if (index < pages.size()) {
            ContextPage page = pages.get(index);
            if (page.getTracksCount() > 0) {
                return page.getTracksList();
            }
            if (page.hasPageUrl()) {
                List<ContextTrack> tracks = fetchTracks(page.getPageUrl());
                pages.set(index, page.toBuilder().clearPageUrl().clearTracks().addAllTracks(tracks).build());
                return tracks;
            } else if (page.hasLoading() && page.getLoading()) {
                throw new UnsupportedOperationException("What does loading even mean?");
            } else {
                return null;
            }
        } else {
            if (index > pages.size()) throw new IndexOutOfBoundsException();
            if (index == 0) return null;

            ContextPage prev = pages.get(index - 1);
            if (!prev.hasNextPageUrl()) return null;

            String nextPageUrl = prev.getNextPageUrl();
            pages.set(index - 1, prev.toBuilder().clearNextPageUrl().build());

            List<ContextTrack> tracks = fetchTracks(nextPageUrl);
            pages.add(ContextPage.newBuilder()
                    .addAllTracks(tracks)
                    .build());

            return tracks;
        }
    }

    @NotNull
    private List<ContextTrack> getPage(int index) throws IOException, IllegalStateException, MercuryClient.MercuryException {
        List<ContextTrack> tracks = loadPage(index);
        if (tracks == null) throw new IllegalStateException("Cannot load page, not enough information!");
        return tracks;
    }

    @NotNull
    public List<ContextTrack> currentPage() throws IOException, MercuryClient.MercuryException {
        return getPage(currentPage);
    }

    @Nullable
    String currentPageDescription() {
        return zeroPageContextDescription;
    }

    public boolean nextPage() throws IOException, MercuryClient.MercuryException {
        if (loadPage(currentPage + 1) != null) {
            currentPage++;
            return true;
        }
        return false;
    }

    void putFirstPages(@NotNull List<ContextPage> pages, String contextUri) {
        if (currentPage != -1 || !this.pages.isEmpty()) throw new IllegalStateException();
        String uriPrefix = contextUri == null ? null : PlayableId.inferUriPrefix(contextUri);
        for (ContextPage page : pages) {
            List<ContextTrack> pageTracks = page.getTracksList();
            if (needsSanitization(pageTracks)) {
                List<ContextTrack> tracks = new ArrayList<>(pageTracks);
                sanitizeTracks(tracks, uriPrefix);
                this.pages.add(page.toBuilder().clearTracks().addAllTracks(tracks).build());
            } else {
                this.pages.add(page);
            }
        }
    }

    void putFirstPage(@NotNull List<ContextTrack> tracks, String contextUri) {
        if (currentPage != -1 || !pages.isEmpty()) throw new IllegalStateException();
        String uriPrefix = contextUri == null ? null : PlayableId.inferUriPrefix(contextUri);
        if (needsSanitization(tracks)) {
            List<ContextTrack> copy = new ArrayList<>(tracks);
            sanitizeTracks(copy, uriPrefix);
            pages.add(ContextPage.newBuilder().addAllTracks(copy).build());
        } else {
            pages.add(ContextPage.newBuilder().addAllTracks(tracks).build());
        }
    }
}
