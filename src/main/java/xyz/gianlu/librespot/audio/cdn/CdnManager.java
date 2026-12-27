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

package xyz.gianlu.librespot.audio.cdn;

import com.google.protobuf.ByteString;
import com.spotify.metadata.Metadata;
import com.spotify.storage.StorageResolve.StorageResolveResponse;
import okhttp3.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.*;
import xyz.gianlu.librespot.audio.decrypt.AesAudioDecrypt;
import xyz.gianlu.librespot.audio.decrypt.AudioDecrypt;
import xyz.gianlu.librespot.audio.decrypt.NoopAudioDecrypt;
import xyz.gianlu.librespot.audio.format.SuperAudioFormat;
import xyz.gianlu.librespot.audio.storage.AudioFileFetch;
import xyz.gianlu.librespot.cache.CacheManager;
import xyz.gianlu.librespot.common.NameThreadFactory;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.Session;
import xyz.gianlu.librespot.core.TokenProvider;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

/**
 * @author Gianlu
 */
public class CdnManager implements Closeable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CdnManager.class);
    /**
     * Maximum number of decrypted 128 KB chunks kept in Java heap per track when disk caching is
     * enabled (32 chunks = 4 MB cap, preventing unbounded RAM growth on podcasts and FLAC tracks).
     */
    private static final int MAX_IN_MEMORY_CHUNKS = 32;

    private final Session session;
    private final ThreadPoolExecutor fetchExecutor;
    private final ThreadPoolExecutor cacheWriteExecutor;

    public CdnManager(@NotNull Session session) {
        this.session = session;
        this.fetchExecutor = new ThreadPoolExecutor(
                4, 8, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NameThreadFactory(r -> "cdn-fetch-" + r.hashCode())
        );
        this.fetchExecutor.allowCoreThreadTimeOut(true);

        this.cacheWriteExecutor = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NameThreadFactory(r -> "cdn-cache-write-" + r.hashCode())
        );
        this.cacheWriteExecutor.allowCoreThreadTimeOut(true);
    }

    @NotNull
    ExecutorService fetchExecutor() {
        return fetchExecutor;
    }

    @Override
    public void close() {
        fetchExecutor.shutdown();
        cacheWriteExecutor.shutdown();
    }

    @NotNull
    private InputStream getHead(@NotNull ByteString fileId) throws IOException {
        Response resp = session.client().newCall(new Request.Builder()
                .get().url(session.getUserAttribute("head-files-url", "https://heads-fa.spotify.com/head/{file_id}").replace("{file_id}", Utils.bytesToHex(fileId).toLowerCase()))
                .build()).execute();

        if (resp.code() != 200)
            throw new IOException(resp.code() + ": " + resp.message());

        ResponseBody body = resp.body();
        if (body == null)
            throw new IOException("Response body is empty!");

        return body.byteStream();
    }

    @NotNull
    public Streamer streamExternalEpisode(@NotNull Metadata.Episode episode, @NotNull HttpUrl externalUrl, @Nullable HaltListener haltListener) throws IOException, CdnException {
        return new Streamer(new StreamId(episode), SuperAudioFormat.MP3 /* Guaranteed */, new CdnUrl(null, externalUrl),
                session.cache(), new NoopAudioDecrypt(), null, haltListener);
    }

    @NotNull
    public Streamer streamFile(@NotNull Metadata.AudioFile file, @NotNull byte[] key, @NotNull HttpUrl url, @Nullable HaltListener haltListener) throws IOException, CdnException {
        return new Streamer(new StreamId(file), SuperAudioFormat.get(file.getFormat()), new CdnUrl(file.getFileId(), url),
                session.cache(), new AesAudioDecrypt(key), null, haltListener);
    }

    @NotNull
    Streamer streamFile(@NotNull Metadata.AudioFile file, @NotNull Future<byte[]> keyFuture, @NotNull HttpUrl url, @Nullable HaltListener haltListener) throws IOException, CdnException {
        return new Streamer(new StreamId(file), SuperAudioFormat.get(file.getFormat()), new CdnUrl(file.getFileId(), url),
                session.cache(), null, keyFuture, haltListener);
    }

    /**
     * This is used only to RENEW the url if needed.
     */
    @NotNull
    private HttpUrl getAudioUrl(@NotNull ByteString fileId) throws IOException, CdnException, TokenProvider.TokenException {
        try (Response resp = session.api().send("GET", String.format("/storage-resolve/files/audio/interactive/%s", Utils.bytesToHex(fileId)), null, null)) {
            if (resp.code() != 200)
                throw new IOException(resp.code() + ": " + resp.message());

            ResponseBody body = resp.body();
            if (body == null) throw new IOException("Response body is empty!");

            StorageResolveResponse proto = StorageResolveResponse.parseFrom(body.byteStream());
            if (proto.getResult() == StorageResolveResponse.Result.CDN) {
                String url = proto.getCdnurl(session.random().nextInt(proto.getCdnurlCount()));
                LOGGER.debug("Fetched CDN url for {}: {}", Utils.bytesToHex(fileId), url);
                return HttpUrl.get(url);
            } else {
                throw new CdnException(String.format("Could not retrieve CDN url! {result: %s}", proto.getResult()));
            }
        }
    }

    public static class CdnException extends Exception {

        CdnException(@NotNull String message) {
            super(message);
        }

        CdnException(@NotNull Throwable ex) {
            super(ex);
        }
    }

    private static class InternalResponse {
        private final byte[] buffer;
        private final Headers headers;

        InternalResponse(byte[] buffer, Headers headers) {
            this.buffer = buffer;
            this.headers = headers;
        }
    }

    private class CdnUrl {
        private final ByteString fileId;
        private long expiration;
        private HttpUrl url;

        CdnUrl(@Nullable ByteString fileId, @NotNull HttpUrl url) {
            this.fileId = fileId;
            this.setUrl(url);
        }

        @NotNull
        synchronized HttpUrl url() throws CdnException {
            if (expiration == -1) return url;

            if (expiration <= System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(5)) {
                try {
                    setUrl(getAudioUrl(fileId));
                } catch (IOException | TokenProvider.TokenException ex) {
                    throw new CdnException(ex);
                }
            }

            return url;
        }

        void setUrl(@NotNull HttpUrl url) {
            this.url = url;

            if (fileId != null) {
                String tokenStr = url.queryParameter("__token__");
                if (tokenStr != null && !tokenStr.isEmpty()) {
                    Long expireAt = null;
                    String[] split = tokenStr.split("~");
                    for (String str : split) {
                        int i = str.indexOf('=');
                        if (i == -1) continue;

                        if (str.substring(0, i).equals("exp")) {
                            expireAt = Long.parseLong(str.substring(i + 1));
                            break;
                        }
                    }

                    if (expireAt == null) {
                        expiration = -1;
                        LOGGER.warn("Invalid __token__ in CDN url: " + url);
                        return;
                    }

                    expiration = expireAt * 1000;
                } else {
                    String param = url.queryParameterName(0);
                    int i = param.indexOf('_');
                    if (i == -1) {
                        expiration = -1;
                        LOGGER.warn("Couldn't extract expiration, invalid parameter in CDN url: " + url);
                        return;
                    }

                    expiration = Long.parseLong(param.substring(0, i)) * 1000;
                }
            } else {
                expiration = -1;
            }
        }
    }

    public class Streamer implements DecodedAudioStream, GeneralWritableStream {
        private final StreamId streamId;
        private final SuperAudioFormat format;
        private final AudioDecrypt audioDecrypt;
        private final CdnUrl cdnUrl;
        private final int size;
        private final byte[][] buffer;
        private final boolean[] available;
        private final boolean[] requested;
        private final boolean[] cachedOnDisk;
        private final int chunks;
        private final InternalStream internalStream;
        private final CacheManager.Handler cacheHandler;
        private final HaltListener haltListener;

        private final Object lruLock = new Object();
        private final LinkedHashMap<Integer, Boolean> lruChunks = new LinkedHashMap<>(48, 0.75f, true);
        private volatile int lastAccessedChunk = 0;

        private final AtomicInteger activeCacheOps = new AtomicInteger(0);
        private final AtomicBoolean streamClosed = new AtomicBoolean(false);
        private final AtomicBoolean cacheClosed = new AtomicBoolean(false);

        private Streamer(@NotNull StreamId streamId, @NotNull SuperAudioFormat format, @NotNull CdnUrl cdnUrl, @Nullable CacheManager cache,
                         @Nullable AudioDecrypt audioDecrypt, @Nullable Future<byte[]> keyFuture, @Nullable HaltListener haltListener) throws IOException, CdnException {
            this.streamId = streamId;
            this.format = format;
            this.cdnUrl = cdnUrl;
            this.haltListener = haltListener;
            this.cacheHandler = cache != null ? cache.getHandler(streamId) : null;

            boolean fromCache;
            byte[] firstChunk;
            try {
                byte[] sizeHeader;
                if (cacheHandler != null && (sizeHeader = cacheHandler.getHeader(AudioFileFetch.HEADER_SIZE)) != null) {
                    size = ByteBuffer.wrap(sizeHeader).getInt() * 4;
                    chunks = (size + CHUNK_SIZE - 1) / CHUNK_SIZE;

                    try {
                        firstChunk = cacheHandler.readChunk(0);
                        fromCache = true;
                    } catch (IOException | CacheManager.BadChunkHashException ex) {
                        LOGGER.error("Failed getting first chunk from cache.", ex);

                        InternalResponse resp = request(0, CHUNK_SIZE - 1);
                        firstChunk = resp.buffer;
                        fromCache = false;
                    }
                } else {
                    InternalResponse resp = request(0, CHUNK_SIZE - 1);
                    String contentRange = resp.headers.get("Content-Range");
                    if (contentRange == null)
                        throw new IOException("Missing Content-Range header!");

                    String[] split = Utils.split(contentRange, '/');
                    size = Integer.parseInt(split[1]);
                    chunks = (size + CHUNK_SIZE - 1) / CHUNK_SIZE;

                    if (cacheHandler != null)
                        cacheHandler.setHeader(AudioFileFetch.HEADER_SIZE, ByteBuffer.allocate(4).putInt(size / 4).array());

                    firstChunk = resp.buffer;
                    fromCache = false;
                }

                if (audioDecrypt != null) {
                    this.audioDecrypt = audioDecrypt;
                } else if (keyFuture != null) {
                    this.audioDecrypt = new AesAudioDecrypt(awaitAudioKey(keyFuture));
                } else {
                    this.audioDecrypt = new NoopAudioDecrypt();
                }
            } catch (IOException | CdnException | RuntimeException ex) {
                if (keyFuture != null) keyFuture.cancel(true);
                closeCacheHandlerOnce();
                throw ex;
            }

            available = new boolean[chunks];
            requested = new boolean[chunks];
            cachedOnDisk = new boolean[chunks];
            buffer = new byte[chunks][];
            internalStream = new InternalStream(session.configuration().retryOnChunkError);

            requested[0] = true;
            writeChunk(firstChunk, 0, fromCache);
        }

        @NotNull
        private byte[] awaitAudioKey(@NotNull Future<byte[]> keyFuture) throws IOException {
            try {
                return keyFuture.get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for audio key", ex);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IOException) throw (IOException) cause;
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                throw new IOException("Failed fetching audio key", cause);
            }
        }

        private void closeCacheHandlerOnce() {
            if (cacheHandler != null && cacheClosed.compareAndSet(false, true)) {
                try {
                    cacheHandler.close();
                } catch (IOException ignored) {
                }
            }
        }

        private boolean tryAcquireCacheOp() {
            if (cacheHandler == null || streamClosed.get()) return false;
            activeCacheOps.incrementAndGet();
            if (streamClosed.get()) {
                releaseCacheOp();
                return false;
            }
            return true;
        }

        private void releaseCacheOp() {
            if (activeCacheOps.decrementAndGet() == 0 && streamClosed.get()) {
                closeCacheHandlerOnce();
            }
        }

        private void scheduleAsyncCacheWrite(@NotNull byte[] encryptedChunk, int chunkIndex) {
            if (!tryAcquireCacheOp()) return;
            try {
                cacheWriteExecutor.execute(() -> {
                    try {
                        if (!streamClosed.get()) {
                            cacheHandler.writeChunk(encryptedChunk, chunkIndex);
                            cachedOnDisk[chunkIndex] = true;
                        }
                    } catch (IOException ex) {
                        if (!streamClosed.get()) {
                            LOGGER.warn("Failed writing to cache! {index: {}}", chunkIndex, ex);
                        }
                    } finally {
                        releaseCacheOp();
                    }
                });
            } catch (RejectedExecutionException ex) {
                releaseCacheOp();
            }
        }

        private void touchAndMaybeEvict(int chunkIndex) {
            if (cacheHandler == null) return;
            int activeChunk = lastAccessedChunk;
            synchronized (lruLock) {
                lruChunks.put(chunkIndex, Boolean.TRUE);
                if (lruChunks.size() <= MAX_IN_MEMORY_CHUNKS) return;

                Iterator<Map.Entry<Integer, Boolean>> it = lruChunks.entrySet().iterator();
                while (lruChunks.size() > MAX_IN_MEMORY_CHUNKS && it.hasNext()) {
                    int candidate = it.next().getKey();
                    // Keep chunk 0 (headers), chunks not yet persisted to disk, and the active
                    // playback + preload window resident in RAM.
                    if (candidate == 0) continue;
                    if (!cachedOnDisk[candidate]) continue;
                    if (candidate >= activeChunk - 1 && candidate <= activeChunk + 4) continue;
                    if (internalStream.evictChunk(candidate)) {
                        it.remove();
                    }
                }
            }
        }

        @Override
        public void writeChunk(@NotNull byte[] chunk, int chunkIndex, boolean cached) throws IOException {
            if (internalStream.isClosed()) return;

            LOGGER.trace("Chunk {}/{} completed, cached: {}, stream: {}", chunkIndex, chunks, cached, describe());

            byte[] decrypted;
            if (!cached && cacheHandler != null) {
                if (audioDecrypt instanceof NoopAudioDecrypt) {
                    decrypted = chunk;
                } else {
                    // Decrypt out-of-place so the decoder wakes immediately while the untouched
                    // ciphertext is persisted to disk asynchronously.
                    decrypted = new byte[chunk.length];
                    audioDecrypt.decryptChunk(chunkIndex, chunk, decrypted);
                }
                internalStream.publishChunk(chunkIndex, decrypted);
                scheduleAsyncCacheWrite(chunk, chunkIndex);
            } else {
                if (cached) {
                    cachedOnDisk[chunkIndex] = true;
                }
                audioDecrypt.decryptChunk(chunkIndex, chunk);
                internalStream.publishChunk(chunkIndex, chunk);
            }

            touchAndMaybeEvict(chunkIndex);
        }

        @Override
        public @NotNull AbsChunkedInputStream stream() {
            return internalStream;
        }

        @Override
        public @NotNull SuperAudioFormat codec() {
            return format;
        }

        @Override
        public @NotNull String describe() {
            if (streamId.isEpisode()) return "{episodeGid: " + streamId.getEpisodeGid() + "}";
            else return "{fileId: " + streamId.getFileId() + "}";
        }

        @Override
        public int decryptTimeMs() {
            return audioDecrypt.decryptTimeMs();
        }

        private void requestChunk(int index) {
            if (internalStream.isClosed()) return;

            if (tryAcquireCacheOp()) {
                try {
                    if (cacheHandler.hasChunk(index)) {
                        cacheHandler.readChunk(index, this);
                        return;
                    }
                } catch (IOException | CacheManager.BadChunkHashException ex) {
                    if (internalStream.isClosed()) return;
                    LOGGER.error("Failed requesting chunk from cache, index: {}", index, ex);
                } finally {
                    releaseCacheOp();
                }
            }

            if (internalStream.isClosed()) return;

            try {
                InternalResponse resp = request(index);
                writeChunk(resp.buffer, index, false);
            } catch (IOException | CdnException ex) {
                if (internalStream.isClosed()) return;
                LOGGER.error("Failed requesting chunk from network, index: {}", index, ex);
                internalStream.notifyChunkError(index, new AbsChunkedInputStream.ChunkException(ex));
            }
        }

        @NotNull
        public InternalResponse request(int chunk) throws IOException, CdnException {
            return request(CHUNK_SIZE * chunk, (chunk + 1) * CHUNK_SIZE - 1);
        }

        @NotNull
        public InternalResponse request(int rangeStart, int rangeEnd) throws IOException, CdnException {
            try (Response resp = session.client().newCall(new Request.Builder().get().url(cdnUrl.url())
                    .header("Range", "bytes=" + rangeStart + "-" + rangeEnd)
                    .build()).execute()) {

                if (resp.code() != 206)
                    throw new IOException(resp.code() + ": " + resp.message());

                ResponseBody body = resp.body();
                if (body == null)
                    throw new IOException("Response body is empty!");

                return new InternalResponse(body.bytes(), resp.headers());
            }
        }

        public int size() {
            return size;
        }

        private class InternalStream extends AbsChunkedInputStream {

            private InternalStream(boolean retryOnChunkError) {
                super(retryOnChunkError);
            }

            @Override
            public void close() {
                streamClosed.set(true);
                super.close();
                clearBuffers();
                synchronized (lruLock) {
                    lruChunks.clear();
                }

                if (activeCacheOps.get() == 0) {
                    closeCacheHandlerOnce();
                }
            }

            @Override
            protected void onChunkAccessed(int chunk) {
                lastAccessedChunk = chunk;
                touchAndMaybeEvict(chunk);
            }

            @Override
            protected byte[][] buffer() {
                return buffer;
            }

            @Override
            public int size() {
                return size;
            }

            @Override
            protected boolean[] requestedChunks() {
                return requested;
            }

            @Override
            protected boolean[] availableChunks() {
                return available;
            }

            @Override
            protected int chunks() {
                return chunks;
            }

            @Override
            protected void requestChunkFromStream(int index) {
                if (isClosed()) return;
                try {
                    fetchExecutor.execute(() -> requestChunk(index));
                } catch (RejectedExecutionException ex) {
                    notifyChunkError(index, new ChunkException(ex));
                }
            }

            @Override
            public void streamReadHalted(int chunk, long time) {
                if (haltListener != null && !isClosed()) {
                    try {
                        fetchExecutor.execute(() -> haltListener.streamReadHalted(chunk, time));
                    } catch (RejectedExecutionException ignored) {
                    }
                }
            }

            @Override
            public void streamReadResumed(int chunk, long time) {
                if (haltListener != null && !isClosed()) {
                    try {
                        fetchExecutor.execute(() -> haltListener.streamReadResumed(chunk, time));
                    } catch (RejectedExecutionException ignored) {
                    }
                }
            }
        }
    }
}
