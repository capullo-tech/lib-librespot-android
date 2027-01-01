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
import okio.BufferedSource;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.*;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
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
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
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
     * Maximum number of decrypted 128 KB chunks kept in memory per track when disk caching is
     * enabled (32 chunks = 4 MB cap, preventing unbounded RAM growth on podcasts and FLAC tracks).
     */
    private static final int MAX_IN_MEMORY_CHUNKS = 32;
    /**
     * Maximum number of reusable 128 KB off-heap staging buffers pooled across CDN HTTP fetches
     * and asynchronous cache writes (8 x 128 KB = 1 MB max).
     */
    private static final int MAX_POOLED_STAGE_BUFFERS = 8;

    private final Session session;
    private final ThreadPoolExecutor fetchExecutor;
    private final ThreadPoolExecutor cacheWriteExecutor;
    private final ConcurrentLinkedQueue<ByteBuffer> directStagePool = new ConcurrentLinkedQueue<>();
    private final AtomicInteger directStagePoolCount = new AtomicInteger(0);

    public CdnManager(@NotNull Session session) {
        this.session = session;
        this.fetchExecutor = new ThreadPoolExecutor(
                6, 6, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                new NameThreadFactory(r -> "cdn-fetch-" + r.hashCode())
        );
        this.fetchExecutor.allowCoreThreadTimeOut(true);

        // Bounded queue caps pending 128 KB off-heap DirectByteBuffers when flash I/O lags network.
        // Excess cache writes reject cleanly and release their stage buffer in scheduleAsyncDirectCacheWrite.
        this.cacheWriteExecutor = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(8),
                new NameThreadFactory(r -> "cdn-cache-write-" + r.hashCode())
        );
        this.cacheWriteExecutor.allowCoreThreadTimeOut(true);
    }

    @NotNull
    private ByteBuffer acquireStageBuffer() {
        ByteBuffer buf = directStagePool.poll();
        if (buf != null) {
            directStagePoolCount.decrementAndGet();
            buf.clear();
            return buf;
        }
        return ByteBuffer.allocateDirect(CHUNK_SIZE);
    }

    private void releaseStageBuffer(@Nullable ByteBuffer buf) {
        if (buf == null || !buf.isDirect() || buf.capacity() < CHUNK_SIZE) return;
        if (directStagePoolCount.incrementAndGet() <= MAX_POOLED_STAGE_BUFFERS) {
            buf.clear();
            directStagePool.offer(buf);
        } else {
            directStagePoolCount.decrementAndGet();
        }
    }

    @NotNull
    ExecutorService fetchExecutor() {
        return fetchExecutor;
    }

    @Override
    public void close() {
        fetchExecutor.shutdown();
        cacheWriteExecutor.shutdown();
        directStagePool.clear();
        directStagePoolCount.set(0);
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
        try (Response resp = session.api().send("GET", "/storage-resolve/files/audio/interactive/" + Utils.bytesToHex(fileId), null, null)) {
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

    private static class DirectInternalResponse {
        private final int length;
        private final Headers headers;

        DirectInternalResponse(int length, Headers headers) {
            this.length = length;
            this.headers = headers;
        }
    }

    private static final class UrlState {
        final HttpUrl url;
        final long expiration;

        UrlState(@NotNull HttpUrl url, long expiration) {
            this.url = url;
            this.expiration = expiration;
        }
    }

    private class CdnUrl {
        private static final long RENEW_MARGIN_MS = TimeUnit.MINUTES.toMillis(5);
        private final ByteString fileId;
        private volatile UrlState state;

        CdnUrl(@Nullable ByteString fileId, @NotNull HttpUrl url) {
            this.fileId = fileId;
            this.setUrl(url);
        }

        @NotNull
        HttpUrl url() throws CdnException {
            UrlState s = state;
            if (s.expiration == -1 || s.expiration > System.currentTimeMillis() + RENEW_MARGIN_MS) {
                return s.url;
            }

            synchronized (this) {
                s = state;
                if (s.expiration != -1 && s.expiration <= System.currentTimeMillis() + RENEW_MARGIN_MS) {
                    try {
                        setUrl(getAudioUrl(fileId));
                    } catch (IOException | TokenProvider.TokenException ex) {
                        throw new CdnException(ex);
                    }
                    s = state;
                }
                return s.url;
            }
        }

        void setUrl(@NotNull HttpUrl url) {
            long exp = -1;
            if (fileId != null) {
                String tokenStr = url.queryParameter("__token__");
                if (tokenStr != null && !tokenStr.isEmpty()) {
                    long expireAt = -1;
                    int pos = 0;
                    int len = tokenStr.length();
                    while (pos < len) {
                        int tilde = tokenStr.indexOf('~', pos);
                        int end = tilde == -1 ? len : tilde;
                        int eq = tokenStr.indexOf('=', pos);
                        if (eq > pos && eq < end && (eq - pos) == 3 && tokenStr.regionMatches(pos, "exp", 0, 3)) {
                            expireAt = Long.parseLong(tokenStr.substring(eq + 1, end));
                            break;
                        }
                        pos = end + 1;
                    }

                    if (expireAt == -1) {
                        LOGGER.warn("Invalid __token__ in CDN url: {}", url);
                    } else {
                        exp = expireAt * 1000L;
                    }
                } else if (url.querySize() > 0) {
                    String param = url.queryParameterName(0);
                    int i = param.indexOf('_');
                    if (i == -1) {
                        LOGGER.warn("Couldn't extract expiration, invalid parameter in CDN url: {}", url);
                    } else {
                        exp = Long.parseLong(param.substring(0, i)) * 1000L;
                    }
                }
            }
            this.state = new UrlState(url, exp);
        }
    }

    public class Streamer implements DecodedAudioStream, GeneralWritableStream {
        private static final int STORE_CLOSED_BIT = Integer.MIN_VALUE;
        private static final int STORE_COUNT_MASK = Integer.MAX_VALUE;

        private final StreamId streamId;
        private final SuperAudioFormat format;
        private final AudioDecrypt audioDecrypt;
        private final CdnUrl cdnUrl;
        private final int size;
        private final int chunks;
        private final InternalStream internalStream;
        private final CacheManager.Handler cacheHandler;
        private final HaltListener haltListener;

        // Native off-heap ChunkStore state (active whenever NativeDecoders.isAvailable())
        private final boolean useNativeStore;
        private final AtomicInteger nativeStoreState = new AtomicInteger(0);
        private final Object nativeStoreCloseMonitor = new Object();
        private volatile long nativeStoreHandle = 0;
        private final Object slabViewsLock = new Object();
        private volatile ByteBuffer[] slabViews = new ByteBuffer[48];

        // Pure-Java fallback chunk state (null when useNativeStore == true)
        private final byte[][] buffer;
        private final boolean[] available;
        private final boolean[] requested;
        private final boolean[] cachedOnDisk;
        private final Object lruLock = new Object();
        private final LinkedHashMap<Integer, Boolean> lruChunks;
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

            final boolean nativeAvailable = NativeDecoders.isAvailable();
            boolean fromCache;
            byte[] firstChunkHeap = null;
            ByteBuffer firstChunkDirect = null;
            int firstChunkLen = 0;

            try {
                byte[] sizeHeader;
                if (cacheHandler != null && (sizeHeader = cacheHandler.getHeader(AudioFileFetch.HEADER_SIZE)) != null) {
                    size = ByteBuffer.wrap(sizeHeader).getInt() * 4;
                    chunks = (size + CHUNK_SIZE - 1) / CHUNK_SIZE;

                    if (nativeAvailable) {
                        firstChunkDirect = acquireStageBuffer();
                        try {
                            firstChunkLen = cacheHandler.readChunkDirect(0, firstChunkDirect);
                            fromCache = true;
                        } catch (IOException | CacheManager.BadChunkHashException ex) {
                            LOGGER.error("Failed getting first chunk from cache.", ex);
                            DirectInternalResponse resp = requestDirect(0, CHUNK_SIZE - 1, firstChunkDirect);
                            firstChunkLen = resp.length;
                            fromCache = false;
                        }
                    } else {
                        try {
                            firstChunkHeap = cacheHandler.readChunk(0);
                            fromCache = true;
                        } catch (IOException | CacheManager.BadChunkHashException ex) {
                            LOGGER.error("Failed getting first chunk from cache.", ex);
                            InternalResponse resp = request(0, CHUNK_SIZE - 1);
                            firstChunkHeap = resp.buffer;
                            fromCache = false;
                        }
                    }
                } else {
                    if (nativeAvailable) {
                        firstChunkDirect = acquireStageBuffer();
                        DirectInternalResponse resp = requestDirect(0, CHUNK_SIZE - 1, firstChunkDirect);
                        String contentRange = resp.headers.get("Content-Range");
                        if (contentRange == null)
                            throw new IOException("Missing Content-Range header!");

                        String[] split = Utils.split(contentRange, '/');
                        size = Integer.parseInt(split[1]);
                        chunks = (size + CHUNK_SIZE - 1) / CHUNK_SIZE;

                        if (cacheHandler != null)
                            cacheHandler.setHeader(AudioFileFetch.HEADER_SIZE, ByteBuffer.allocate(4).putInt(size / 4).array());

                        firstChunkLen = resp.length;
                        fromCache = false;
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

                        firstChunkHeap = resp.buffer;
                        fromCache = false;
                    }
                }

                if (audioDecrypt != null) {
                    this.audioDecrypt = audioDecrypt;
                } else if (keyFuture != null) {
                    this.audioDecrypt = new AesAudioDecrypt(awaitAudioKey(keyFuture));
                } else {
                    this.audioDecrypt = new NoopAudioDecrypt();
                }
            } catch (IOException | CdnException | RuntimeException ex) {
                releaseStageBuffer(firstChunkDirect);
                if (keyFuture != null) keyFuture.cancel(true);
                closeCacheHandlerOnce();
                throw ex;
            }

            long createdStore = nativeAvailable
                    ? NativeDecoders.nativeChunkStoreCreate(size, CHUNK_SIZE, cacheHandler != null ? MAX_IN_MEMORY_CHUNKS : 0)
                    : 0;

            if (createdStore != 0) {
                this.useNativeStore = true;
                this.nativeStoreHandle = createdStore;
                this.available = null;
                this.requested = null;
                this.cachedOnDisk = null;
                this.buffer = null;
                this.lruChunks = null;
            } else {
                this.useNativeStore = false;
                this.available = new boolean[chunks];
                this.requested = new boolean[chunks];
                this.cachedOnDisk = new boolean[chunks];
                this.buffer = new byte[chunks][];
                this.lruChunks = new LinkedHashMap<>(48, 0.75f, true);
            }

            this.internalStream = new InternalStream(session.configuration().retryOnChunkError);

            if (useNativeStore) {
                // writeDirectChunk takes ownership of firstChunkDirect (either releasing it immediately or after async cache write).
                writeDirectChunk(firstChunkDirect, firstChunkLen, 0, fromCache);
            } else {
                requested[0] = true;
                if (firstChunkHeap != null) {
                    writeChunk(firstChunkHeap, 0, fromCache);
                } else if (firstChunkDirect != null) {
                    byte[] copy = new byte[firstChunkLen];
                    firstChunkDirect.position(0);
                    firstChunkDirect.limit(firstChunkLen);
                    firstChunkDirect.get(copy);
                    releaseStageBuffer(firstChunkDirect);
                    writeChunk(copy, 0, fromCache);
                }
            }
        }

        private long acquireStoreHandle() {
            if (!useNativeStore) return 0;
            while (true) {
                int state = nativeStoreState.get();
                if (state < 0) return 0;
                if (nativeStoreState.compareAndSet(state, state + 1)) {
                    return nativeStoreHandle;
                }
            }
        }

        private void releaseStoreHandle() {
            if (nativeStoreState.decrementAndGet() == STORE_CLOSED_BIT) {
                synchronized (nativeStoreCloseMonitor) {
                    nativeStoreCloseMonitor.notifyAll();
                }
            }
        }

        private void closeNativeStore() {
            if (!useNativeStore) return;
            int prev;
            do {
                prev = nativeStoreState.get();
                if (prev < 0) return;
            } while (!nativeStoreState.compareAndSet(prev, prev | STORE_CLOSED_BIT));

            long handleToShutdown = nativeStoreHandle;
            if (handleToShutdown != 0) {
                NativeDecoders.nativeChunkStoreShutdown(handleToShutdown);
                synchronized (nativeStoreCloseMonitor) {
                    while ((nativeStoreState.get() & STORE_COUNT_MASK) != 0) {
                        try {
                            nativeStoreCloseMonitor.wait();
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if ((nativeStoreState.get() & STORE_COUNT_MASK) == 0 && nativeStoreHandle != 0) {
                        long h = nativeStoreHandle;
                        nativeStoreHandle = 0;
                        NativeDecoders.nativeChunkStoreRelease(h);
                    }
                }
            }
            synchronized (slabViewsLock) {
                Arrays.fill(slabViews, null);
            }
        }

        @Nullable
        private ByteBuffer getSlabBuffer(long handle, int slabId) {
            if (slabId < 0) return null;
            ByteBuffer[] arr = slabViews;
            if (slabId < arr.length) {
                ByteBuffer view = arr[slabId];
                if (view != null) return view;
            }
            synchronized (slabViewsLock) {
                arr = slabViews;
                if (slabId >= arr.length) {
                    arr = Arrays.copyOf(arr, Math.max(slabId + 1, arr.length * 2));
                    slabViews = arr;
                }
                ByteBuffer view = arr[slabId];
                if (view == null) {
                    view = NativeDecoders.nativeChunkStoreGetSlabBuffer(handle, slabId);
                    arr[slabId] = view;
                }
                return view;
            }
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
                            if (cachedOnDisk != null) {
                                cachedOnDisk[chunkIndex] = true;
                            }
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

        /**
         * Takes ownership of {@code encryptedStageBuf} and always returns it to {@code directStagePool}.
         */
        private void scheduleAsyncDirectCacheWrite(@NotNull ByteBuffer encryptedStageBuf, int len, int chunkIndex) {
            if (!tryAcquireCacheOp()) {
                releaseStageBuffer(encryptedStageBuf);
                return;
            }
            try {
                cacheWriteExecutor.execute(() -> {
                    try {
                        if (!streamClosed.get()) {
                            cacheHandler.writeChunkDirect(encryptedStageBuf, len, chunkIndex);
                            long handle = acquireStoreHandle();
                            if (handle != 0) {
                                try {
                                    NativeDecoders.nativeChunkStoreMarkCachedOnDisk(handle, chunkIndex);
                                } finally {
                                    releaseStoreHandle();
                                }
                            }
                        }
                    } catch (IOException ex) {
                        if (!streamClosed.get()) {
                            LOGGER.warn("Failed writing direct chunk to cache! {index: {}}", chunkIndex, ex);
                        }
                    } finally {
                        releaseStageBuffer(encryptedStageBuf);
                        releaseCacheOp();
                    }
                });
            } catch (RejectedExecutionException ex) {
                releaseStageBuffer(encryptedStageBuf);
                releaseCacheOp();
            }
        }

        private void touchAndMaybeEvict(int chunkIndex) {
            if (useNativeStore || cacheHandler == null) return;
            int activeChunk = lastAccessedChunk;
            synchronized (lruLock) {
                lruChunks.put(chunkIndex, Boolean.TRUE);
                if (lruChunks.size() <= MAX_IN_MEMORY_CHUNKS) return;

                Iterator<Map.Entry<Integer, Boolean>> it = lruChunks.entrySet().iterator();
                while (lruChunks.size() > MAX_IN_MEMORY_CHUNKS && it.hasNext()) {
                    int candidate = it.next().getKey();
                    if (candidate == 0) continue;
                    if (!cachedOnDisk[candidate]) continue;
                    if (candidate >= activeChunk - 1 && candidate <= activeChunk + 4) continue;
                    if (internalStream.evictChunk(candidate)) {
                        it.remove();
                    }
                }
            }
        }

        /**
         * Decrypts an off-heap staging buffer into a recycled native chunk slab and publishes it.
         * Always consumes ownership of {@code stageBuf}.
         */
        private void writeDirectChunk(@NotNull ByteBuffer stageBuf, int len, int chunkIndex, boolean cached) throws IOException {
            if (internalStream.isClosed()) {
                releaseStageBuffer(stageBuf);
                return;
            }

            long handle = acquireStoreHandle();
            if (handle == 0) {
                releaseStageBuffer(stageBuf);
                return;
            }

            int slabId = -1;
            boolean transferredStageToCache = false;
            try {
                slabId = NativeDecoders.nativeChunkStoreAcquireSlab(handle);
                if (slabId < 0) {
                    throw new IOException("Failed acquiring native chunk slab for chunk " + chunkIndex);
                }
                ByteBuffer slabBuf = getSlabBuffer(handle, slabId);
                if (slabBuf == null) {
                    throw new IOException("Failed mapping native chunk slab " + slabId);
                }

                // Decrypt directly from off-heap stageBuf -> off-heap slabBuf (zero heap allocations).
                audioDecrypt.decryptChunkDirect(chunkIndex, stageBuf, slabBuf, len);

                int publishedSlabId = slabId;
                slabId = -1; // Ownership transfers to publishNativeChunk
                internalStream.publishNativeChunk(chunkIndex, publishedSlabId, len, cached);

                if (!cached && cacheHandler != null) {
                    transferredStageToCache = true;
                    scheduleAsyncDirectCacheWrite(stageBuf, len, chunkIndex);
                }
            } finally {
                if (slabId >= 0) {
                    NativeDecoders.nativeChunkStoreReleaseSlab(handle, slabId);
                }
                releaseStoreHandle();
                if (!transferredStageToCache) {
                    releaseStageBuffer(stageBuf);
                }
            }
        }

        @Override
        public void writeChunk(@NotNull byte[] chunk, int chunkIndex, boolean cached) throws IOException {
            if (internalStream.isClosed()) return;

            if (LOGGER.isTraceEnabled()) {
                LOGGER.trace("Chunk {}/{} completed, cached: {}, stream: {}", chunkIndex, chunks, cached, describe());
            }

            if (useNativeStore) {
                ByteBuffer stageBuf = acquireStageBuffer();
                stageBuf.position(0);
                stageBuf.limit(chunk.length);
                stageBuf.put(chunk);
                stageBuf.flip();
                writeDirectChunk(stageBuf, chunk.length, chunkIndex, cached);
                return;
            }

            byte[] decrypted;
            if (!cached && cacheHandler != null) {
                if (audioDecrypt instanceof NoopAudioDecrypt) {
                    decrypted = chunk;
                } else {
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

        private int expectedChunkLength(int index) {
            int rem = size - index * CHUNK_SIZE;
            return Math.min(CHUNK_SIZE, Math.max(rem, 0));
        }

        private void requestChunk(int index) {
            if (internalStream.isClosed()) return;

            int expectedLen = expectedChunkLength(index);
            if (tryAcquireCacheOp()) {
                try {
                    if (cacheHandler.hasChunk(index, expectedLen)) {
                        if (useNativeStore) {
                            if (readCachedChunkDirectlyIntoStore(index, expectedLen)) {
                                return;
                            }
                        } else {
                            cacheHandler.readChunk(index, this);
                            return;
                        }
                    }
                } catch (IOException | CacheManager.BadChunkHashException ex) {
                    if (internalStream.isClosed()) return;
                    LOGGER.error("Failed requesting chunk from cache, index: {}", index, ex);
                } finally {
                    releaseCacheOp();
                }
            }

            if (internalStream.isClosed()) return;

            if (useNativeStore) {
                if (cacheHandler == null) {
                    // Uncached fast path: download straight into native slab and decrypt in-place (zero staging copy).
                    requestNetworkChunkDirectlyIntoStore(index);
                    return;
                }
                ByteBuffer stageBuf = acquireStageBuffer();
                boolean handedOff = false;
                try {
                    int len = requestDirectLength(index, stageBuf);
                    handedOff = true;
                    writeDirectChunk(stageBuf, len, index, false);
                } catch (IOException | CdnException ex) {
                    if (!handedOff) releaseStageBuffer(stageBuf);
                    if (internalStream.isClosed()) return;
                    LOGGER.error("Failed requesting chunk from network, index: {}", index, ex);
                    internalStream.notifyChunkError(index, new AbsChunkedInputStream.ChunkException(ex));
                }
                return;
            }

            try {
                InternalResponse resp = request(index);
                writeChunk(resp.buffer, index, false);
            } catch (IOException | CdnException ex) {
                if (internalStream.isClosed()) return;
                LOGGER.error("Failed requesting chunk from network, index: {}", index, ex);
                internalStream.notifyChunkError(index, new AbsChunkedInputStream.ChunkException(ex));
            }
        }

        private void requestNetworkChunkDirectlyIntoStore(int index) {
            long handle = acquireStoreHandle();
            if (handle == 0) return;
            int slabId = -1;
            try {
                slabId = NativeDecoders.nativeChunkStoreAcquireSlab(handle);
                if (slabId < 0) {
                    throw new IOException("Failed acquiring native chunk slab for chunk " + index);
                }
                ByteBuffer slabBuf = getSlabBuffer(handle, slabId);
                if (slabBuf == null) {
                    throw new IOException("Failed mapping native chunk slab " + slabId);
                }
                int len = requestDirectLength(index, slabBuf);
                audioDecrypt.decryptChunkDirect(index, slabBuf, slabBuf, len);
                int publishedSlabId = slabId;
                slabId = -1;
                internalStream.publishNativeChunk(index, publishedSlabId, len, false);
            } catch (IOException | CdnException ex) {
                if (internalStream.isClosed()) return;
                LOGGER.error("Failed requesting chunk from network, index: {}", index, ex);
                internalStream.notifyChunkError(index, new AbsChunkedInputStream.ChunkException(ex));
            } finally {
                if (slabId >= 0) {
                    NativeDecoders.nativeChunkStoreReleaseSlab(handle, slabId);
                }
                releaseStoreHandle();
            }
        }

        /**
         * Zero-copy cache hit fast path: POSIX pread -> native slab -> in-place AES-CTR -> publish.
         */
        private boolean readCachedChunkDirectlyIntoStore(int index, int expectedLen) throws IOException, CacheManager.BadChunkHashException {
            long handle = acquireStoreHandle();
            if (handle == 0) return false;
            int slabId = -1;
            try {
                slabId = NativeDecoders.nativeChunkStoreAcquireSlab(handle);
                if (slabId < 0) return false;
                ByteBuffer slabBuf = getSlabBuffer(handle, slabId);
                if (slabBuf == null) return false;

                int readLen = cacheHandler.readChunkDirect(index, slabBuf, expectedLen);
                audioDecrypt.decryptChunkDirect(index, slabBuf, slabBuf, readLen);

                int publishedSlabId = slabId;
                slabId = -1;
                internalStream.publishNativeChunk(index, publishedSlabId, readLen, true);
                return true;
            } finally {
                if (slabId >= 0) {
                    NativeDecoders.nativeChunkStoreReleaseSlab(handle, slabId);
                }
                releaseStoreHandle();
            }
        }

        private int requestDirectLength(int chunk, @NotNull ByteBuffer dst) throws IOException, CdnException {
            int rangeStart = CHUNK_SIZE * chunk;
            int rangeEnd = (chunk + 1) * CHUNK_SIZE - 1;
            try (Response resp = session.client().newCall(new Request.Builder().get().url(cdnUrl.url())
                    .header("Range", "bytes=" + rangeStart + "-" + rangeEnd)
                    .build()).execute()) {

                if (resp.code() != 206)
                    throw new IOException(resp.code() + ": " + resp.message());

                ResponseBody body = resp.body();
                if (body == null)
                    throw new IOException("Response body is empty!");

                BufferedSource source = body.source();
                dst.clear();
                int total = 0;
                while (dst.hasRemaining()) {
                    int n = source.read(dst);
                    if (n == -1) break;
                    total += n;
                }
                dst.flip();
                return total;
            }
        }

        @NotNull
        private DirectInternalResponse requestDirect(int chunk, @NotNull ByteBuffer dst) throws IOException, CdnException {
            return requestDirect(CHUNK_SIZE * chunk, (chunk + 1) * CHUNK_SIZE - 1, dst);
        }

        @NotNull
        private DirectInternalResponse requestDirect(int rangeStart, int rangeEnd, @NotNull ByteBuffer dst) throws IOException, CdnException {
            try (Response resp = session.client().newCall(new Request.Builder().get().url(cdnUrl.url())
                    .header("Range", "bytes=" + rangeStart + "-" + rangeEnd)
                    .build()).execute()) {

                if (resp.code() != 206)
                    throw new IOException(resp.code() + ": " + resp.message());

                ResponseBody body = resp.body();
                if (body == null)
                    throw new IOException("Response body is empty!");

                BufferedSource source = body.source();
                dst.clear();
                int total = 0;
                while (dst.hasRemaining()) {
                    int n = source.read(dst);
                    if (n == -1) break;
                    total += n;
                }
                dst.flip();
                return new DirectInternalResponse(total, resp.headers());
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
            protected long acquireNativeChunkStore() {
                return acquireStoreHandle();
            }

            @Override
            protected void releaseNativeChunkStore(long handle) {
                releaseStoreHandle();
            }

            @Override
            public void close() {
                streamClosed.set(true);
                super.close();
                if (useNativeStore) {
                    closeNativeStore();
                } else {
                    clearBuffers();
                    synchronized (lruLock) {
                        lruChunks.clear();
                    }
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
