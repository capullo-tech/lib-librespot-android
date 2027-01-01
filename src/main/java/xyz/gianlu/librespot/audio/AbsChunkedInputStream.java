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

package xyz.gianlu.librespot.audio;

import org.jetbrains.annotations.NotNull;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.player.decoders.SeekableInputStream;

import java.io.IOException;

import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;

/**
 * @author devgianlu
 */
public abstract class AbsChunkedInputStream extends SeekableInputStream implements HaltListener {
    private static final int PRELOAD_AHEAD = 3;
    private static final int PRELOAD_CHUNK_RETRIES = 2;
    private static final int MAX_CHUNK_TRIES = 128;
    private final Object waitLock = new Object();
    private final int[] retries;
    private final boolean retryOnChunkError;
    private volatile int waitForChunk = -1;
    private volatile ChunkException chunkException = null;
    private int pos = 0;
    private int mark = 0;
    private int lastPrefetchChunk = -1;
    private final byte[] oneByte = new byte[1];
    private volatile boolean closed = false;
    private int decodedLength = 0;

    protected AbsChunkedInputStream(boolean retryOnChunkError) {
        this.retries = new int[chunks()];
        this.retryOnChunkError = retryOnChunkError;
    }

    public final boolean isClosed() {
        return closed;
    }

    /**
     * Subclasses backed by a native off-heap {@code NativeChunkStore} override this to acquire a
     * live handle for the duration of a single operation, paired with {@link #releaseNativeChunkStore(long)}.
     * Return {@code 0} when using standard Java {@code byte[][]} chunk storage.
     */
    protected long acquireNativeChunkStore() {
        return 0;
    }

    protected void releaseNativeChunkStore(long handle) {
    }

    /**
     * Returns a non-zero native chunk store handle for direct attachment to a native decoder's
     * {@code StreamReader} (which retains its own C++ refcount). Must be paired with
     * {@link #releaseNativeChunkStoreForDecoder(long)} after {@code nativeOpen} completes.
     */
    public final long acquireNativeChunkStoreForDecoder() {
        return closed ? 0 : acquireNativeChunkStore();
    }

    public final void releaseNativeChunkStoreForDecoder(long handle) {
        if (handle != 0) {
            releaseNativeChunkStore(handle);
        }
    }

    protected abstract byte[][] buffer();

    public abstract int size();

    @Override
    public void close() {
        closed = true;

        synchronized (waitLock) {
            waitLock.notifyAll();
        }
    }

    @Override
    public final synchronized int available() {
        return size() - pos;
    }

    @Override
    public final boolean markSupported() {
        return true;
    }

    @Override
    public final synchronized void mark(int readAheadLimit) {
        mark = pos;
    }

    @Override
    public final synchronized void reset() {
        pos = mark;
    }

    @Override
    public final synchronized int position() {
        return pos;
    }

    @Override
    public final synchronized void seek(int where) throws IOException {
        if (where < 0) throw new IllegalArgumentException();
        if (closed) throw new IOException("Stream is closed!");
        pos = where;

        if (pos < size()) {
            checkAvailability(pos / CHUNK_SIZE, false, false);
        }
    }

    @Override
    public final synchronized long skip(long n) throws IOException {
        if (n < 0) throw new IllegalArgumentException();
        if (closed) throw new IOException("Stream is closed!");

        long k = size() - pos;
        if (n < k) k = n;
        pos += k;

        if (pos < size()) {
            int chunk = pos / CHUNK_SIZE;
            checkAvailability(chunk, false, false);
        }

        return k;
    }

    protected abstract boolean[] requestedChunks();

    protected abstract boolean[] availableChunks();

    protected abstract int chunks();

    /**
     * This mustn't take long!
     */
    protected abstract void requestChunkFromStream(int index);

    /**
     * Should we retry fetching this chunk? MUST be called only for chunks that are needed immediately ({@code wait = true})!
     *
     * @param chunk The chunk index
     * @return Whether we should retry.
     */
    private boolean shouldRetry(int chunk) {
        if (retries[chunk] < 1) return true;
        if (retries[chunk] > MAX_CHUNK_TRIES) return false;
        return !retryOnChunkError;
    }

    /**
     * Optional hook invoked when a chunk is read; subclasses with disk backing may use this
     * to maintain a bounded in-memory LRU window.
     */
    protected void onChunkAccessed(int chunk) {
    }

    /**
     * Atomically stores decrypted chunk bytes, marks the chunk available, and wakes any waiter.
     */
    public final void publishChunk(int index, @NotNull byte[] data) {
        synchronized (waitLock) {
            if (closed) return;
            boolean wasAvailable = availableChunks()[index];
            buffer()[index] = data;
            availableChunks()[index] = true;
            if (!wasAvailable) {
                decodedLength = Math.min(size(), decodedLength + data.length);
            }
            if (index == waitForChunk) {
                waitForChunk = -1;
                waitLock.notifyAll();
            }
        }
    }

    /**
     * Atomically publishes an off-heap native slab into the subclass's {@code NativeChunkStore}
     * and wakes any waiting reader. Always consumes ownership of {@code slabId}.
     */
    public final void publishNativeChunk(int index, int slabId, int dataLen, boolean cachedOnDisk) {
        long handle = acquireNativeChunkStore();
        if (handle == 0) return;
        try {
            synchronized (waitLock) {
                if (closed) {
                    NativeDecoders.nativeChunkStoreReleaseSlab(handle, slabId);
                    return;
                }
                int added = NativeDecoders.nativeChunkStorePublishSlab(handle, index, slabId, dataLen, cachedOnDisk);
                if (added > 0) {
                    decodedLength = Math.min(size(), decodedLength + added);
                }
                if (index == waitForChunk) {
                    waitForChunk = -1;
                    NativeDecoders.nativeChunkStoreSetWaitForChunk(handle, -1);
                    waitLock.notifyAll();
                }
            }
        } finally {
            releaseNativeChunkStore(handle);
        }
    }

    /**
     * Evicts a chunk from RAM while holding {@code waitLock}. Returns true if evicted.
     */
    public final boolean evictChunk(int index) {
        synchronized (waitLock) {
            if (closed || index == waitForChunk) return false;
            if (!availableChunks()[index] || buffer()[index] == null) return false;
            buffer()[index] = null;
            availableChunks()[index] = false;
            requestedChunks()[index] = false;
            return true;
        }
    }

    /**
     * Releases all in-memory chunk byte arrays under {@code waitLock} on close.
     */
    protected final void clearBuffers() {
        synchronized (waitLock) {
            byte[][] buf = buffer();
            boolean[] avail = availableChunks();
            if (buf != null && avail != null) {
                for (int i = 0; i < buf.length; i++) {
                    buf[i] = null;
                    avail[i] = false;
                }
            }
        }
    }

    /**
     * Ensures {@code chunk} is resident in {@code NativeChunkStore} (fetching / waiting with full
     * retry and {@link HaltListener} support). Invoked from native {@code StreamReader} on chunk miss.
     */
    public final boolean ensureChunkAvailable(int chunk) throws IOException {
        if (chunk < 0 || chunk >= chunks()) return false;
        while (true) {
            checkAvailability(chunk, true, false);
            long handle = acquireNativeChunkStore();
            if (handle == 0) {
                if (closed) throw new IOException("Stream is closed!");
                return false;
            }
            try {
                if (NativeDecoders.nativeChunkStoreIsAvailable(handle, chunk)) {
                    return true;
                }
                if (closed) throw new IOException("Stream is closed!");
                // Evicted between checkAvailability and check; clear requested flag and re-request.
                NativeDecoders.nativeChunkStoreClearOnError(handle, chunk);
            } finally {
                releaseNativeChunkStore(handle);
            }
        }
    }

    /**
     * Non-blocking lookahead trigger invoked from native {@code StreamReader} at most once per chunk.
     */
    public final void prefetchFromChunk(int chunk) {
        if (closed || chunk < 0 || chunk >= chunks()) return;
        try {
            checkAvailability(chunk, false, false);
        } catch (IOException ignored) {
        }
    }

    /**
     * Check if {@param chunk} is available or wait until it becomes, also handles the retry mechanism.
     */
    private static long retryBackoffMs(int retryCount) {
        int exp = Math.min(Math.max(retryCount - 1, 0), 4);
        return 250L << exp; // 250ms, 500ms, 1s, 2s, 4s
    }

    private void checkAvailability(int chunk, boolean wait, boolean halted) throws IOException {
        if (halted && !wait) throw new IllegalArgumentException();

        long nativeHandle = acquireNativeChunkStore();
        try {
            if (nativeHandle != 0) {
                checkAvailabilityNative(nativeHandle, chunk, wait, halted);
                return;
            }
        } finally {
            if (nativeHandle != 0) {
                releaseNativeChunkStore(nativeHandle);
            }
        }

        boolean isHalted = halted;
        while (true) {
            int requestMask = 0;
            int preloadEnd = Math.min(chunks() - 1, chunk + PRELOAD_AHEAD);
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");

                boolean[] req = requestedChunks();
                boolean[] avail = availableChunks();
                if (!req[chunk] && !avail[chunk]) {
                    req[chunk] = true;
                    requestMask |= 1;
                }

                for (int i = chunk + 1; i <= preloadEnd; i++) {
                    if (!req[i] && !avail[i] && retries[i] < PRELOAD_CHUNK_RETRIES) {
                        req[i] = true;
                        requestMask |= (1 << (i - chunk));
                    }
                }
            }

            if (requestMask != 0) {
                for (int k = 0; k <= PRELOAD_AHEAD; k++) {
                    if ((requestMask & (1 << k)) != 0) {
                        requestChunkFromStream(chunk + k);
                    }
                }
            }

            if (!wait) return;

            boolean retry = false;
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");
                if (availableChunks()[chunk] && buffer()[chunk] != null) return;

                if (!isHalted) streamReadHalted(chunk, System.currentTimeMillis());

                while (!closed && (!availableChunks()[chunk] || buffer()[chunk] == null)) {
                    try {
                        chunkException = null;
                        waitForChunk = chunk;
                        waitLock.wait();

                        if (closed) throw new IOException("Stream is closed!");

                        if (chunkException != null) {
                            if (shouldRetry(chunk)) {
                                retry = true;
                                break;
                            } else {
                                throw chunkException;
                            }
                        }
                    } catch (InterruptedException ex) {
                        throw new IOException(ex);
                    }
                }

                waitForChunk = -1;
                if (!retry) {
                    streamReadResumed(chunk, System.currentTimeMillis());
                    return;
                }
            }

            try {
                Thread.sleep(retryBackoffMs(retries[chunk]));
            } catch (InterruptedException ignored) {
            }
            isHalted = true;
        }
    }

    private void checkAvailabilityNative(long handle, int chunk, boolean wait, boolean halted) throws IOException {
        boolean isHalted = halted;
        while (true) {
            int preloadEnd = Math.min(chunks() - 1, chunk + PRELOAD_AHEAD);
            int eligibleMask = 1; // bit 0 = target chunk always eligible
            for (int i = chunk + 1; i <= preloadEnd; i++) {
                if (retries[i] < PRELOAD_CHUNK_RETRIES) {
                    eligibleMask |= (1 << (i - chunk));
                }
            }

            int requestMask;
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");
                requestMask = NativeDecoders.nativeChunkStoreTryMarkPrefetch(handle, chunk, PRELOAD_AHEAD, eligibleMask);
            }

            if (requestMask != 0) {
                for (int k = 0; k <= PRELOAD_AHEAD; k++) {
                    if ((requestMask & (1 << k)) != 0) {
                        requestChunkFromStream(chunk + k);
                    }
                }
            }

            if (!wait) return;

            boolean retry = false;
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");
                if (NativeDecoders.nativeChunkStoreIsAvailable(handle, chunk)) return;

                if (!isHalted) streamReadHalted(chunk, System.currentTimeMillis());

                while (!closed && !NativeDecoders.nativeChunkStoreIsAvailable(handle, chunk)) {
                    try {
                        chunkException = null;
                        waitForChunk = chunk;
                        NativeDecoders.nativeChunkStoreSetWaitForChunk(handle, chunk);
                        waitLock.wait();

                        if (closed) throw new IOException("Stream is closed!");

                        if (chunkException != null) {
                            if (shouldRetry(chunk)) {
                                retry = true;
                                break;
                            } else {
                                throw chunkException;
                            }
                        }
                    } catch (InterruptedException ex) {
                        throw new IOException(ex);
                    } finally {
                        NativeDecoders.nativeChunkStoreSetWaitForChunk(handle, -1);
                    }
                }

                waitForChunk = -1;
                if (!retry) {
                    streamReadResumed(chunk, System.currentTimeMillis());
                    return;
                }
            }

            try {
                Thread.sleep(retryBackoffMs(retries[chunk]));
            } catch (InterruptedException ignored) {
            }
            isHalted = true;
        }
    }

    @NotNull
    private byte[] acquireChunkData(int chunk) throws IOException {
        while (true) {
            checkAvailability(chunk, true, false);
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");
                byte[] chunkData = buffer()[chunk];
                if (availableChunks()[chunk] && chunkData != null) {
                    return chunkData;
                }
                // Chunk was evicted between availability check and lock acquisition; re-request.
                requestedChunks()[chunk] = false;
            }
        }
    }

    @Override
    public final synchronized int read(@NotNull byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("Stream is closed!");

        if (off < 0 || len < 0 || len > b.length - off) {
            throw new IndexOutOfBoundsException(String.format("off: %d, len: %d, buffer: %d", off, len, b.length));
        } else if (len == 0) {
            return 0;
        }

        if (pos >= size())
            return -1;

        long nativeHandle = acquireNativeChunkStore();
        if (nativeHandle != 0) {
            try {
                int i = 0;
                while (i < len && pos < size()) {
                    int chunk = pos / CHUNK_SIZE;
                    int chunkOff = pos % CHUNK_SIZE;
                    int remaining = Math.min(len - i, size() - pos);
                    int copied = NativeDecoders.nativeChunkStoreReadBytes(
                            nativeHandle, chunk, chunkOff, b, off + i, remaining);
                    if (copied > 0) {
                        i += copied;
                        pos += copied;
                        if (chunk != lastPrefetchChunk) {
                            lastPrefetchChunk = chunk;
                            prefetchFromChunk(chunk);
                        }
                    } else if (copied == 0) {
                        ensureChunkAvailable(chunk);
                    } else {
                        throw new IOException("Stream is closed!");
                    }
                }
                return i;
            } finally {
                releaseNativeChunkStore(nativeHandle);
            }
        }

        int i = 0;
        while (true) {
            int chunk = pos / CHUNK_SIZE;
            int chunkOff = pos % CHUNK_SIZE;

            byte[] chunkData = acquireChunkData(chunk);
            onChunkAccessed(chunk);

            int copy = Math.min(chunkData.length - chunkOff, len - i);
            System.arraycopy(chunkData, chunkOff, b, off + i, copy);
            i += copy;
            pos += copy;

            if (i == len || pos >= size())
                return i;
        }
    }

    @Override
    public final synchronized int read() throws IOException {
        if (closed) throw new IOException("Stream is closed!");

        if (pos >= size())
            return -1;

        long nativeHandle = acquireNativeChunkStore();
        if (nativeHandle != 0) {
            releaseNativeChunkStore(nativeHandle);
            int n = read(oneByte, 0, 1);
            return n <= 0 ? -1 : (oneByte[0] & 0xff);
        }

        int chunk = pos / CHUNK_SIZE;
        byte[] chunkData = acquireChunkData(chunk);
        onChunkAccessed(chunk);

        return chunkData[pos++ % CHUNK_SIZE] & 0xff;
    }

    public final void notifyChunkAvailable(int index) {
        synchronized (waitLock) {
            if (closed) return;
            boolean wasAvailable = availableChunks()[index];
            availableChunks()[index] = true;
            if (!wasAvailable && buffer()[index] != null) {
                decodedLength += buffer()[index].length;
            }

            if (index == waitForChunk) {
                waitForChunk = -1;
                waitLock.notifyAll();
            }
        }
    }

    public final void notifyChunkError(int index, @NotNull ChunkException ex) {
        long nativeHandle = acquireNativeChunkStore();
        try {
            synchronized (waitLock) {
                if (nativeHandle != 0) {
                    NativeDecoders.nativeChunkStoreClearOnError(nativeHandle, index);
                } else {
                    availableChunks()[index] = false;
                    requestedChunks()[index] = false;
                }
                retries[index] += 1;

                if (index == waitForChunk && !closed) {
                    chunkException = ex;
                    waitForChunk = -1;
                    if (nativeHandle != 0) {
                        NativeDecoders.nativeChunkStoreSetWaitForChunk(nativeHandle, -1);
                    }
                    waitLock.notifyAll();
                }
            }
        } finally {
            if (nativeHandle != 0) {
                releaseNativeChunkStore(nativeHandle);
            }
        }
    }

    @Override
    public int decodedLength() {
        return decodedLength;
    }

    public static class ChunkException extends IOException {
        public ChunkException(@NotNull Throwable cause) {
            super(cause);
        }

        protected ChunkException() {
        }

        private ChunkException(@NotNull String message) {
            super(message);
        }

        @NotNull
        public static ChunkException fromStreamError(short streamError) {
            return new ChunkException("Failed due to stream error, code: " + streamError);
        }
    }
}
