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
    private volatile boolean closed = false;
    private int decodedLength = 0;

    protected AbsChunkedInputStream(boolean retryOnChunkError) {
        this.retries = new int[chunks()];
        this.retryOnChunkError = retryOnChunkError;
    }

    public final boolean isClosed() {
        return closed;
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

        checkAvailability(pos / CHUNK_SIZE, false, false);
    }

    @Override
    public final synchronized long skip(long n) throws IOException {
        if (n < 0) throw new IllegalArgumentException();
        if (closed) throw new IOException("Stream is closed!");

        long k = size() - pos;
        if (n < k) k = n;
        pos += k;

        int chunk = pos / CHUNK_SIZE;
        checkAvailability(chunk, false, false);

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
            for (int i = 0; i < buf.length; i++) {
                buf[i] = null;
                avail[i] = false;
            }
        }
    }

    /**
     * Chunk if {@param chunk} is available or wait until it becomes, also handles the retry mechanism.
     *
     * @param chunk  The chunk index
     * @param wait   Whether we should wait for {@param chunk} to be available
     * @param halted Whether we have already notified that the retrieving of this chunk is halted
     * @throws IOException If we fail to retrieve this chunk and no more retries are available
     */
    private void checkAvailability(int chunk, boolean wait, boolean halted) throws IOException {
        if (halted && !wait) throw new IllegalArgumentException();

        int[] toRequest = new int[PRELOAD_AHEAD + 1];
        int toRequestCount = 0;
        synchronized (waitLock) {
            if (closed) throw new IOException("Stream is closed!");

            if (!requestedChunks()[chunk] && !availableChunks()[chunk]) {
                requestedChunks()[chunk] = true;
                toRequest[toRequestCount++] = chunk;
            }

            int preloadEnd = Math.min(chunks() - 1, chunk + PRELOAD_AHEAD);
            for (int i = chunk + 1; i <= preloadEnd; i++) {
                if (!requestedChunks()[i] && !availableChunks()[i] && retries[i] < PRELOAD_CHUNK_RETRIES) {
                    requestedChunks()[i] = true;
                    toRequest[toRequestCount++] = i;
                }
            }
        }

        for (int k = 0; k < toRequestCount; k++) {
            requestChunkFromStream(toRequest[k]);
        }

        if (wait) {
            boolean retry = false;
            synchronized (waitLock) {
                if (closed) throw new IOException("Stream is closed!");
                if (availableChunks()[chunk] && buffer()[chunk] != null) return;

                if (!halted) streamReadHalted(chunk, System.currentTimeMillis());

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
                if (!retry) streamReadResumed(chunk, System.currentTimeMillis());
            }

            if (retry) {
                try {
                    Thread.sleep((long) (Math.log10(retries[chunk]) * 1000));
                } catch (InterruptedException ignored) {
                }

                checkAvailability(chunk, true, true); // We must exit the synchronized block!
            }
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
            throw new IndexOutOfBoundsException(String.format("off: %d, len: %d, buffer: %d", off, len, buffer().length));
        } else if (len == 0) {
            return 0;
        }

        if (pos >= size())
            return -1;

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
        synchronized (waitLock) {
            availableChunks()[index] = false;
            requestedChunks()[index] = false;
            retries[index] += 1;

            if (index == waitForChunk && !closed) {
                chunkException = ex;
                waitForChunk = -1;
                waitLock.notifyAll();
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
