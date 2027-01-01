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

package xyz.gianlu.librespot.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * @author Gianlu
 */
public final class ApResolver {
    private static final String BASE_URL = "https://apresolve.spotify.com/";
    private static final Logger LOGGER = LoggerFactory.getLogger(ApResolver.class);

    private final OkHttpClient client;
    private volatile Map<String, List<String>> pool = Collections.emptyMap();

    public ApResolver(OkHttpClient client) throws IOException {
        this.client = client;
        fillPool();
    }

    private void fillPool() throws IOException {
        request("accesspoint", "dealer");
    }

    public void refreshPool() throws IOException {
        fillPool();
    }

    @NotNull
    private static List<String> getUrls(@NotNull JsonObject body, @NotNull String type) {
        JsonArray aps = body.getAsJsonArray(type);
        if (aps == null) return Collections.emptyList();
        List<String> list = new ArrayList<>(aps.size());
        for (JsonElement ap : aps) list.add(ap.getAsString());
        return Collections.unmodifiableList(list);
    }

    private void request(@NotNull String... types) throws IOException {
        if (types.length == 0) throw new IllegalArgumentException();

        StringBuilder url = new StringBuilder(BASE_URL.length() + 32);
        url.append(BASE_URL).append('?');
        for (int i = 0; i < types.length; i++) {
            if (i != 0) url.append('&');
            url.append("type=").append(types[i]);
        }

        Request request = new Request.Builder()
                .url(url.toString())
                .build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (body == null) throw new IOException("No body");
            JsonObject obj = JsonParser.parseReader(body.charStream()).getAsJsonObject();
            Map<String, List<String>> nextPool = new HashMap<>(types.length * 2);
            for (String type : types)
                nextPool.put(type, getUrls(obj, type));

            this.pool = Collections.unmodifiableMap(nextPool);
            LOGGER.info("Loaded aps into pool: {}", nextPool);
        }
    }

    @NotNull
    private String getRandomOf(@NotNull String type) {
        List<String> urls = pool.get(type);
        if (urls == null || urls.isEmpty()) throw new IllegalStateException();
        return urls.get(ThreadLocalRandom.current().nextInt(urls.size()));
    }

    @NotNull
    public String getRandomDealer() {
        return getRandomOf("dealer");
    }

    @NotNull
    public String getRandomSpclient() {
        return "spclient.wg.spotify.com:443";
        //return getRandomOf("spclient");
    }

    @NotNull
    public String getRandomAccesspoint() {
        return getRandomOf("accesspoint");
    }

    /**
     * @return Every access point in the pool, in random order, so callers can fall back to the next one when a
     * connection is refused (Spotify's APs reset a fraction of incoming connections).
     */
    @NotNull
    public List<String> getAccesspoints() {
        List<String> aps = pool.get("accesspoint");
        if (aps == null || aps.isEmpty()) throw new IllegalStateException();
        List<String> urls = new ArrayList<>(aps);
        Collections.shuffle(urls, ThreadLocalRandom.current());
        return urls;
    }
}
