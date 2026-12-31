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

package xyz.gianlu.librespot.cache;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.gianlu.librespot.audio.GeneralWritableStream;
import xyz.gianlu.librespot.audio.StreamId;
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.common.Utils;
import xyz.gianlu.librespot.core.Session;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static xyz.gianlu.librespot.audio.storage.ChannelManager.CHUNK_SIZE;


/**
 * @author Gianlu
 */
public class CacheManager implements Closeable {
    private static final long CLEAN_UP_THRESHOLD = TimeUnit.DAYS.toMillis(7);
    private static final Logger LOGGER = LoggerFactory.getLogger(CacheManager.class);
    /**
     * The header indicating when the file was last read or written to.
     */
    private static final int HEADER_TIMESTAMP = 254;
    /**
     * The header indicating the hash of the first chunk of the file.
     */
    private static final int HEADER_HASH = 253;
    private final File parent;
    private final CacheJournal journal;
    private final boolean useNative;
    private final Map<String, SharedFile> openFiles = new HashMap<>();

    public CacheManager(@NotNull Session.Configuration conf) throws IOException {
        this(conf, NativeDecoders.isAvailable());
    }

    CacheManager(@NotNull Session.Configuration conf, boolean tryNative) throws IOException {
        if (!conf.cacheEnabled) {
            parent = null;
            journal = null;
            useNative = false;
            return;
        }

        this.parent = conf.cacheDir;
        if (!parent.exists() && !parent.mkdir())
            throw new IOException("Couldn't create cache directory!");

        this.journal = new CacheJournal(parent, tryNative);
        this.useNative = this.journal.isUsingNative();

        new Thread(() -> {
            try {
                List<String> entries = journal.getEntries();
                Iterator<String> iter = entries.iterator();
                while (iter.hasNext()) {
                    String id = iter.next();
                    if (!exists(parent, id)) {
                        iter.remove();
                        journal.remove(id);
                    }
                }

                if (conf.doCacheCleanUp) {
                    for (String id : entries) {
                        JournalHeader header = journal.getHeader(id, HEADER_TIMESTAMP);
                        if (header == null) continue;

                        long timestamp = new BigInteger(header.value).longValue() * 1000;
                        if (System.currentTimeMillis() - timestamp > CLEAN_UP_THRESHOLD)
                            remove(id);
                    }
                }

                LOGGER.info("There are {} cached entries.", entries.size());
            } catch (IOException ex) {
                LOGGER.warn("Failed performing maintenance operations.", ex);
            }
        }, "cache-maintenance").start();
    }

    boolean isUsingNative() {
        return useNative;
    }

    @NotNull
    private static File getCacheFile(@NotNull File parent, @NotNull String hex) throws IOException {
        String dir = hex.substring(0, 2);
        parent = new File(parent, "/" + dir + "/");
        if (!parent.exists() && !parent.mkdirs()) throw new IOException("Couldn't create cache directories!");
        return new File(parent, hex);
    }

    private static boolean exists(@NotNull File parent, @NotNull String hex) {
        String dir = hex.substring(0, 2);
        parent = new File(parent, "/" + dir + "/");
        return new File(parent, hex).exists();
    }

    private void remove(@NotNull String streamId) throws IOException {
        journal.remove(streamId);

        File file = getCacheFile(parent, streamId);
        if (file.exists() && !file.delete())
            LOGGER.warn("Couldn't delete cache file: " + file.getAbsolutePath());

        LOGGER.trace("Removed {} from cache.", streamId);
    }

    @Override
    public void close() throws IOException {
        List<SharedFile> toClose;
        synchronized (openFiles) {
            toClose = new ArrayList<>(openFiles.values());
            openFiles.clear();
        }

        for (SharedFile shared : toClose)
            shared.forceClose();

        if (journal != null) journal.close();
    }

    // Performs exists(..) cleanup process + removes ALL journal entries
    public void clearEverything() throws IOException {
        List<String> entries = journal.getEntries();

        Iterator<String> iter = entries.iterator();
        while (iter.hasNext()) {
            String id = iter.next();
            if (!exists(parent, id)) {
                iter.remove();
                journal.remove(id);
            }
        }

        for (String id : entries) {
            JournalHeader header = journal.getHeader(id, HEADER_TIMESTAMP);
            if (header == null) continue;
            remove(id);
        }
    }

    @Nullable
    public Handler getHandler(@NotNull String id) throws IOException {
        if (journal == null) return null;

        synchronized (openFiles) {
            SharedFile shared = openFiles.get(id);
            if (shared == null || shared.isClosed()) {
                shared = new SharedFile(id, getCacheFile(parent, id), useNative);
                openFiles.put(id, shared);
            }
            shared.retain();
            return new Handler(id, shared);
        }
    }

    private void releaseSharedFile(@NotNull String streamId, @NotNull SharedFile shared) throws IOException {
        boolean shouldClose;
        synchronized (openFiles) {
            shouldClose = shared.release();
            if (shouldClose && openFiles.get(streamId) == shared) {
                openFiles.remove(streamId);
            }
        }
        if (shouldClose) {
            shared.forceClose();
        }
    }

    @Nullable
    public Handler getHandler(@NotNull StreamId streamId) throws IOException {
        return getHandler(streamId.isEpisode() ? streamId.getEpisodeGid() : streamId.getFileId());
    }

    public static class BadChunkHashException extends Exception {
        BadChunkHashException(@NotNull String streamId, byte[] expected, byte[] actual) {
            super(String.format("Failed verifying chunk hash for %s, expected: %s, actual: %s",
                    streamId, Utils.bytesToHex(expected), Utils.bytesToHex(actual)));
        }
    }

    private final class SharedFile {
        private static final int FD_CLOSED_BIT = Integer.MIN_VALUE;
        private static final int FD_COUNT_MASK = Integer.MAX_VALUE;

        private final boolean nativeIo;
        private volatile int nativeFd;
        private final AtomicInteger fdState = new AtomicInteger(0);
        private final Object fdCloseMonitor = new Object();

        private final RandomAccessFile io;
        private int refCount = 0;
        private volatile boolean closed = false;

        private SharedFile(@NotNull String streamId, @NotNull File file, boolean useNativeIo) throws IOException {
            if (!file.exists() && !file.createNewFile())
                throw new IOException("Couldn't create cache file!");

            if (useNativeIo) {
                int fd = NativeDecoders.nativeCacheFileOpen(file.getAbsolutePath());
                if (fd >= 0) {
                    this.nativeIo = true;
                    this.nativeFd = fd;
                    this.io = null;
                    journal.createIfNeeded(streamId);
                    return;
                }
            }

            this.nativeIo = false;
            this.nativeFd = -1;
            this.io = new RandomAccessFile(file, "rwd");
            journal.createIfNeeded(streamId);
        }

        boolean isNativeIo() {
            return nativeIo;
        }

        int acquireFd() throws IOException {
            while (true) {
                int state = fdState.get();
                if (state < 0) throw new IOException("Cache file is closed!");
                if (fdState.compareAndSet(state, state + 1)) {
                    int fd = nativeFd;
                    if (fd < 0) {
                        releaseFd();
                        throw new IOException("Cache file is closed!");
                    }
                    return fd;
                }
            }
        }

        void releaseFd() {
            if (fdState.decrementAndGet() == FD_CLOSED_BIT) {
                synchronized (fdCloseMonitor) {
                    fdCloseMonitor.notifyAll();
                }
            }
        }

        void retain() {
            refCount++;
        }

        boolean release() {
            if (closed) return false;
            refCount--;
            if (refCount <= 0) {
                closed = true;
                return true;
            }
            return false;
        }

        boolean isClosed() {
            return closed;
        }

        void forceClose() throws IOException {
            closed = true;
            if (nativeIo) {
                int prev;
                do {
                    prev = fdState.get();
                    if (prev < 0) return;
                } while (!fdState.compareAndSet(prev, prev | FD_CLOSED_BIT));

                synchronized (fdCloseMonitor) {
                    while ((fdState.get() & FD_COUNT_MASK) != 0) {
                        try {
                            fdCloseMonitor.wait();
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if ((fdState.get() & FD_COUNT_MASK) == 0 && nativeFd >= 0) {
                        int fd = nativeFd;
                        nativeFd = -1;
                        NativeDecoders.nativeCacheFileClose(fd);
                    }
                }
            } else if (io != null) {
                synchronized (io) {
                    io.close();
                }
            }
        }
    }

    public class Handler implements Closeable {
        private final String streamId;
        private final SharedFile shared;
        private final RandomAccessFile io;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private boolean updatedTimestamp = false;

        private Handler(@NotNull String streamId, @NotNull SharedFile shared) {
            this.streamId = streamId;
            this.shared = shared;
            this.io = shared.io;
        }

        public boolean supportsDirectIo() {
            return shared.isNativeIo();
        }

        private void updateTimestamp() {
            if (updatedTimestamp) return;

            try {
                journal.setHeader(streamId, HEADER_TIMESTAMP, BigInteger.valueOf(System.currentTimeMillis() / 1000).toByteArray());
                updatedTimestamp = true;
            } catch (IOException ex) {
                LOGGER.warn("Failed updating timestamp for " + streamId, ex);
            }
        }

        public void setHeader(int id, byte[] value) throws IOException {
            try {
                journal.setHeader(streamId, id, value);
            } finally {
                updateTimestamp();
            }
        }

        @NotNull
        public List<JournalHeader> getAllHeaders() throws IOException {
            return journal.getHeaders(streamId);
        }

        @Nullable
        public byte[] getHeader(byte id) throws IOException {
            JournalHeader header = journal.getHeader(streamId, id);
            return header == null ? null : header.value;
        }

        /**
         * Checks if the chunk is present in the cache, WITHOUT checking the hash.
         *
         * @param index The index of the chunk
         * @return Whether the chunk is available
         */
        public boolean hasChunk(int index) throws IOException {
            updateTimestamp();

            if (shared.isNativeIo()) {
                int fd = shared.acquireFd();
                long len;
                try {
                    len = NativeDecoders.nativeCacheFileLength(fd);
                } finally {
                    shared.releaseFd();
                }
                if (len < (long) (index + 1) * CHUNK_SIZE) {
                    return false;
                }
                return journal.hasChunk(streamId, index);
            }

            synchronized (io) {
                if (io.length() < (long) (index + 1) * CHUNK_SIZE)
                    return false;
            }

            return journal.hasChunk(streamId, index);
        }

        public void readChunk(int index, @NotNull GeneralWritableStream stream) throws IOException, BadChunkHashException {
            stream.writeChunk(readChunk(index), index, true);
        }

        /**
         * Reads the given chunk directly into a 0-based off-heap {@link ByteBuffer} using POSIX
         * {@code pread} (zero Java heap chunk allocation). Verifies chunk 0 MD5 natively.
         *
         * @return Number of bytes read (always {@code CHUNK_SIZE} for full cached chunks).
         */
        public int readChunkDirect(int index, @NotNull ByteBuffer directDst) throws IOException, BadChunkHashException {
            if (!directDst.isDirect() || directDst.capacity() < CHUNK_SIZE) {
                throw new IllegalArgumentException("Expected direct ByteBuffer with capacity >= CHUNK_SIZE");
            }
            updateTimestamp();

            if (!shared.isNativeIo()) {
                byte[] heap = readChunk(index);
                directDst.clear();
                directDst.put(heap);
                directDst.flip();
                return heap.length;
            }

            byte[] md5 = (index == 0) ? new byte[16] : null;
            int fd = shared.acquireFd();
            int read;
            try {
                read = NativeDecoders.nativeCacheFileReadChunkDirect(
                        fd, index, CHUNK_SIZE, directDst, CHUNK_SIZE, md5);
            } finally {
                shared.releaseFd();
            }

            if (read != CHUNK_SIZE) {
                throw new IOException(String.format("Couldn't read full chunk, read: %d, needed: %d", read, CHUNK_SIZE));
            }

            if (index == 0) {
                verifyChunkZeroMd5(md5);
            }

            directDst.position(0);
            directDst.limit(read);
            return read;
        }

        /**
         * Writes a chunk directly from a 0-based off-heap {@link ByteBuffer} using POSIX
         * {@code pwrite} (zero Java heap chunk copy, no {@code O_DSYNC} stall).
         */
        public void writeChunkDirect(@NotNull ByteBuffer directSrc, int len, int index) throws IOException {
            if (!directSrc.isDirect() || len <= 0 || len > directSrc.capacity()) {
                throw new IllegalArgumentException("Invalid direct ByteBuffer or length: " + len);
            }

            if (!shared.isNativeIo()) {
                byte[] heap = new byte[len];
                ByteBuffer dup = directSrc.duplicate();
                dup.position(0);
                dup.limit(len);
                dup.get(heap);
                writeChunk(heap, index);
                return;
            }

            byte[] md5 = (index == 0) ? new byte[16] : null;
            int fd = shared.acquireFd();
            boolean ok;
            try {
                ok = NativeDecoders.nativeCacheFileWriteChunkDirect(
                        fd, index, CHUNK_SIZE, directSrc, len, md5);
            } finally {
                shared.releaseFd();
            }
            if (!ok) {
                throw new IOException("Failed writing cache chunk " + index);
            }

            try {
                journal.setChunk(streamId, index, true);
                if (index == 0 && md5 != null) {
                    journal.setHeader(streamId, HEADER_HASH, md5);
                }
            } finally {
                updateTimestamp();
            }
        }

        private void verifyChunkZeroMd5(@NotNull byte[] actualMd5) throws IOException, BadChunkHashException {
            JournalHeader header = journal.getHeader(streamId, HEADER_HASH);
            if (header != null && !Arrays.equals(header.value, actualMd5)) {
                journal.setChunk(streamId, 0, false);
                throw new BadChunkHashException(streamId, header.value, actualMd5);
            }
        }

        /**
         * Reads the given chunk.
         *
         * @param index The index of the chunk
         * @return The buffer containing the content of the chunk
         * @throws BadChunkHashException If {@code index == 0} and the hash doesn't match
         */
        public byte[] readChunk(int index) throws IOException, BadChunkHashException {
            updateTimestamp();

            if (shared.isNativeIo()) {
                byte[] buffer = new byte[CHUNK_SIZE];
                byte[] md5 = (index == 0) ? new byte[16] : null;
                int fd = shared.acquireFd();
                int read;
                try {
                    read = NativeDecoders.nativeCacheFileReadChunkBytes(
                            fd, index, CHUNK_SIZE, buffer, CHUNK_SIZE, md5);
                } finally {
                    shared.releaseFd();
                }
                if (read != buffer.length)
                    throw new IOException(String.format("Couldn't read full chunk, read: %d, needed: %d", read, buffer.length));

                if (index == 0) {
                    verifyChunkZeroMd5(md5);
                }
                return buffer;
            }

            synchronized (io) {
                io.seek((long) index * CHUNK_SIZE);

                byte[] buffer = new byte[CHUNK_SIZE];
                int read = io.read(buffer);
                if (read != buffer.length)
                    throw new IOException(String.format("Couldn't read full chunk, read: %d, needed: %d", read, buffer.length));

                if (index == 0) {
                    JournalHeader header = journal.getHeader(streamId, HEADER_HASH);
                    if (header != null) {
                        try {
                            MessageDigest digest = MessageDigest.getInstance("MD5");
                            byte[] hash = digest.digest(buffer);
                            if (!Arrays.equals(header.value, hash)) {
                                journal.setChunk(streamId, index, false);
                                throw new BadChunkHashException(streamId, header.value, hash);
                            }
                        } catch (NoSuchAlgorithmException ex) {
                            LOGGER.error("Failed initializing MD5 digest.", ex);
                        }
                    }
                }

                return buffer;
            }
        }

        public void writeChunk(byte[] buffer, int index) throws IOException {
            if (shared.isNativeIo()) {
                byte[] md5 = (index == 0) ? new byte[16] : null;
                int fd = shared.acquireFd();
                boolean ok;
                try {
                    ok = NativeDecoders.nativeCacheFileWriteChunkBytes(
                            fd, index, CHUNK_SIZE, buffer, buffer.length, md5);
                } finally {
                    shared.releaseFd();
                }
                if (!ok) {
                    throw new IOException("Failed writing cache chunk " + index);
                }
                try {
                    journal.setChunk(streamId, index, true);
                    if (index == 0 && md5 != null) {
                        journal.setHeader(streamId, HEADER_HASH, md5);
                    }
                } finally {
                    updateTimestamp();
                }
                return;
            }

            synchronized (io) {
                io.seek((long) index * CHUNK_SIZE);
                io.write(buffer);
            }

            try {
                journal.setChunk(streamId, index, true);

                if (index == 0) {
                    try {
                        MessageDigest digest = MessageDigest.getInstance("MD5");
                        byte[] hash = digest.digest(buffer);
                        journal.setHeader(streamId, HEADER_HASH, hash);
                    } catch (NoSuchAlgorithmException ex) {
                        LOGGER.error("Failed initializing MD5 digest.", ex);
                    }
                }
            } finally {
                updateTimestamp();
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed.compareAndSet(false, true)) return;
            releaseSharedFile(streamId, shared);
        }
    }
}
