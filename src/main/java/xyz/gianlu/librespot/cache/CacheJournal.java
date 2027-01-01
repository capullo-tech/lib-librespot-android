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
import xyz.gianlu.librespot.audio.decoders.NativeDecoders;
import xyz.gianlu.librespot.common.Utils;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Journal storing chunk bitmaps and headers for cached audio streams ("journal.dat").
 * <p>
 * When the native library is available, backs directly onto a POSIX {@code mmap}'d
 * {@code NativeCacheJournal} with an O(1) in-memory index and zero per-lookup syscalls,
 * preserving bit-exact compatibility with the legacy {@code journal.dat} binary layout.
 * Falls back transparently to pure-Java {@link RandomAccessFile} when native libraries are absent.
 *
 * @author Gianlu
 */
class CacheJournal implements Closeable {
    static final int MAX_CHUNKS_SIZE = 2048;
    static final int MAX_CHUNKS = MAX_CHUNKS_SIZE * 8;
    static final int MAX_HEADER_LENGTH = 1023;
    static final int MAX_ID_LENGTH = 40;
    private static final int MAX_HEADERS = 8;
    static final int JOURNAL_ENTRY_SIZE = MAX_ID_LENGTH + MAX_CHUNKS_SIZE + (1 + MAX_HEADER_LENGTH) * MAX_HEADERS;
    private static volatile byte[] zeroArray;

    private static byte[] getZeroArray() {
        byte[] arr = zeroArray;
        if (arr == null) {
            arr = new byte[JOURNAL_ENTRY_SIZE];
            zeroArray = arr;
        }
        return arr;
    }

    // Native mmap backend state (lock-free active-call refcount for safe concurrent close)
    private static final int CLOSED_BIT = Integer.MIN_VALUE;
    private static final int COUNT_MASK = Integer.MAX_VALUE;
    private final boolean useNative;
    private final AtomicInteger nativeState = new AtomicInteger(0);
    private final Object nativeCloseMonitor = new Object();
    private volatile long nativeHandle = 0;

    // Pure-Java fallback state
    private final RandomAccessFile io;
    private final Map<String, Entry> entries;

    CacheJournal(@NotNull File parent) throws IOException {
        this(parent, NativeDecoders.isAvailable());
    }

    CacheJournal(@NotNull File parent, boolean tryNative) throws IOException {
        File file = new File(parent, "journal.dat");
        if (!file.exists() && !file.createNewFile())
            throw new IOException("Failed creating empty cache journal.");

        if (tryNative && NativeDecoders.isAvailable()) {
            long handle = NativeDecoders.nativeJournalOpen(file.getAbsolutePath());
            if (handle != 0) {
                this.useNative = true;
                this.nativeHandle = handle;
                this.io = null;
                this.entries = null;
                return;
            }
        }

        this.useNative = false;
        this.io = new RandomAccessFile(file, "rw");
        this.entries = Collections.synchronizedMap(new HashMap<>(1024));
    }

    boolean isUsingNative() {
        return useNative && nativeState.get() >= 0 && nativeHandle != 0;
    }

    private long acquireNativeHandle() throws IOException {
        while (true) {
            int state = nativeState.get();
            if (state < 0) throw new IOException("Cache journal is closed.");
            if (nativeState.compareAndSet(state, state + 1)) {
                long h = nativeHandle;
                if (h == 0) {
                    releaseNativeHandle();
                    throw new IOException("Cache journal is closed.");
                }
                return h;
            }
        }
    }

    private void releaseNativeHandle() {
        if (nativeState.decrementAndGet() == CLOSED_BIT) {
            synchronized (nativeCloseMonitor) {
                nativeCloseMonitor.notifyAll();
            }
        }
    }

    private static boolean checkId(@NotNull RandomAccessFile io, int first, @NotNull byte[] id) throws IOException {
        for (int i = 0; i < id.length; i++) {
            int read = i == 0 ? first : io.read();
            if (read == 0)
                return i != 0;

            if (read != id[i])
                return false;
        }

        return true;
    }

    @NotNull
    private static String trimArrayToNullTerminator(byte[] bytes) {
        for (int i = 0; i < bytes.length; i++)
            if (bytes[i] == 0)
                return new String(bytes, 0, i, StandardCharsets.US_ASCII);

        return new String(bytes, StandardCharsets.US_ASCII);
    }

    boolean hasChunk(@NotNull String streamId, int index) throws IOException {
        if (index < 0 || index >= MAX_CHUNKS) throw new IllegalArgumentException();

        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                int res = NativeDecoders.nativeJournalHasChunk(handle, streamId, index);
                if (res < 0) throw new JournalException("Couldn't find entry on journal: " + streamId);
                return res == 1;
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) throw new JournalException("Couldn't find entry on journal: " + streamId);

        synchronized (io) {
            return entry.hasChunk(index);
        }
    }

    boolean hasChunkAtSlot(int slot, @NotNull String streamId, int index) throws IOException {
        if (index < 0 || index >= MAX_CHUNKS) throw new IllegalArgumentException();

        if (useNative && slot >= 0) {
            long handle = acquireNativeHandle();
            try {
                int res = NativeDecoders.nativeJournalHasChunkAtSlot(handle, slot, index);
                if (res >= 0) return res == 1;
            } finally {
                releaseNativeHandle();
            }
        }
        return hasChunk(streamId, index);
    }

    void setChunk(@NotNull String streamId, int index, boolean val) throws IOException {
        if (index < 0 || index >= MAX_CHUNKS) throw new IllegalArgumentException();

        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                if (!NativeDecoders.nativeJournalSetChunk(handle, streamId, index, val)) {
                    throw new JournalException("Couldn't find entry on journal: " + streamId);
                }
                return;
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) throw new JournalException("Couldn't find entry on journal: " + streamId);

        synchronized (io) {
            entry.setChunk(index, val);
        }
    }

    void setChunkAtSlot(int slot, @NotNull String streamId, int index, boolean val) throws IOException {
        if (index < 0 || index >= MAX_CHUNKS) throw new IllegalArgumentException();

        if (useNative && slot >= 0) {
            long handle = acquireNativeHandle();
            try {
                if (NativeDecoders.nativeJournalSetChunkAtSlot(handle, slot, index, val)) {
                    return;
                }
            } finally {
                releaseNativeHandle();
            }
        }
        setChunk(streamId, index, val);
    }

    @NotNull
    List<JournalHeader> getHeaders(@NotNull String streamId) throws IOException {
        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                String[] raw = NativeDecoders.nativeJournalGetAllHeadersHex(handle, streamId);
                if (raw == null) throw new JournalException("Couldn't find entry on journal: " + streamId);
                List<JournalHeader> list = new ArrayList<>(raw.length / 2);
                for (int i = 0; i + 1 < raw.length; i += 2) {
                    int id = Integer.parseInt(raw[i]);
                    list.add(new JournalHeader(id, raw[i + 1]));
                }
                return list;
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) throw new JournalException("Couldn't find entry on journal: " + streamId);

        synchronized (io) {
            return entry.getHeaders();
        }
    }

    @Nullable
    JournalHeader getHeader(@NotNull String streamId, int id) throws IOException {
        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                String hex = NativeDecoders.nativeJournalGetHeaderHex(handle, streamId, id & 0xFF);
                return hex == null ? null : new JournalHeader(id & 0xFF, hex);
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) throw new JournalException("Couldn't find entry on journal: " + streamId);

        synchronized (io) {
            return entry.getHeader(id);
        }
    }

    void setHeader(@NotNull String streamId, int headerId, byte[] value) throws IOException {
        String strValue = Utils.bytesToHex(value);

        if (strValue.length() > MAX_HEADER_LENGTH) throw new IllegalArgumentException();
        else if (headerId == 0) throw new IllegalArgumentException();

        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                if (!NativeDecoders.nativeJournalSetHeaderHex(handle, streamId, headerId & 0xFF, strValue)) {
                    throw new JournalException("Couldn't set header on journal: " + streamId);
                }
                return;
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) throw new JournalException("Couldn't find entry on journal: " + streamId);

        synchronized (io) {
            entry.setHeader(headerId, strValue);
        }
    }

    void remove(@NotNull String streamId) throws IOException {
        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                NativeDecoders.nativeJournalRemove(handle, streamId);
                return;
            } finally {
                releaseNativeHandle();
            }
        }

        Entry entry = find(streamId);
        if (entry == null) return;

        synchronized (io) {
            entry.remove();
        }

        entries.remove(streamId);
    }

    @NotNull
    List<String> getEntries() throws IOException {
        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                String[] raw = NativeDecoders.nativeJournalGetEntries(handle);
                if (raw == null) return new ArrayList<>();
                return new ArrayList<>(Arrays.asList(raw));
            } finally {
                releaseNativeHandle();
            }
        }

        List<String> list = new ArrayList<>(1024);

        synchronized (io) {
            io.seek(0);

            int i = 0;
            while (true) {
                io.seek((long) i * JOURNAL_ENTRY_SIZE);

                int first = io.read();
                if (first == -1) // EOF
                    break;

                if (first == 0) { // Empty spot
                    i++;
                    continue;
                }

                byte[] id = new byte[MAX_ID_LENGTH];
                id[0] = (byte) first;
                io.read(id, 1, MAX_ID_LENGTH - 1);

                String idStr = trimArrayToNullTerminator(id);
                Entry entry = new Entry(idStr, i * JOURNAL_ENTRY_SIZE);
                entries.put(idStr, entry);
                list.add(idStr);

                i++;
            }
        }

        return list;
    }

    @Nullable
    private Entry find(@NotNull String id) throws IOException {
        if (id.length() > MAX_ID_LENGTH) throw new IllegalArgumentException();

        Entry entry = entries.get(id);
        if (entry != null) return entry;

        byte[] idBytes = id.getBytes(StandardCharsets.US_ASCII);
        synchronized (io) {
            io.seek(0);

            int i = 0;
            while (true) {
                io.seek((long) i * JOURNAL_ENTRY_SIZE);

                int first = io.read();
                if (first == -1) // EOF
                    return null;

                if (first == 0) { // Empty spot
                    i++;
                    continue;
                }

                if (checkId(io, first, idBytes)) {
                    entry = new Entry(id, i * JOURNAL_ENTRY_SIZE);
                    entries.put(id, entry);
                    return entry;
                }

                i++;
            }
        }
    }

    int createOrGetSlot(@NotNull String id) throws IOException {
        if (id.length() > MAX_ID_LENGTH) throw new IllegalArgumentException();

        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                int slot = NativeDecoders.nativeJournalCreateOrGetSlot(handle, id);
                if (slot < 0) {
                    throw new IOException("Failed creating journal entry for " + id);
                }
                return slot;
            } finally {
                releaseNativeHandle();
            }
        }

        createIfNeeded(id);
        return -1;
    }

    void createIfNeeded(@NotNull String id) throws IOException {
        if (id.length() > MAX_ID_LENGTH) throw new IllegalArgumentException();

        if (useNative) {
            long handle = acquireNativeHandle();
            try {
                if (!NativeDecoders.nativeJournalCreateIfNeeded(handle, id)) {
                    throw new IOException("Failed creating journal entry for " + id);
                }
                return;
            } finally {
                releaseNativeHandle();
            }
        }

        if (find(id) != null) return;

        synchronized (io) {
            io.seek(0);

            int i = 0;
            while (true) {
                io.seek((long) i * JOURNAL_ENTRY_SIZE);

                int first = io.read();
                if (first == 0 || first == -1) { // First empty spot or EOF
                    Entry entry = new Entry(id, i * JOURNAL_ENTRY_SIZE);
                    entry.writeId();
                    entries.put(id, entry);
                    return;
                }

                i++;
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (useNative) {
            int prev;
            do {
                prev = nativeState.get();
                if (prev < 0) return;
            } while (!nativeState.compareAndSet(prev, prev | CLOSED_BIT));

            synchronized (nativeCloseMonitor) {
                while ((nativeState.get() & COUNT_MASK) != 0) {
                    try {
                        nativeCloseMonitor.wait();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if ((nativeState.get() & COUNT_MASK) == 0 && nativeHandle != 0) {
                    long h = nativeHandle;
                    nativeHandle = 0;
                    NativeDecoders.nativeJournalClose(h);
                }
            }
            return;
        }

        synchronized (io) {
            io.close();
        }
    }

    private static class JournalException extends IOException {
        JournalException(String message) {
            super(message);
        }
    }

    private class Entry {
        private final String id;
        private final int offset;

        private Entry(@NotNull String id, int offset) {
            this.id = id;
            this.offset = offset;
        }

        void writeId() throws IOException {
            io.seek(offset);
            io.write(id.getBytes(StandardCharsets.US_ASCII));
            io.write(getZeroArray(), 0, JOURNAL_ENTRY_SIZE - id.length());
        }

        void remove() throws IOException {
            io.seek(offset);
            io.write(0);
        }

        private int findHeader(int headerId) throws IOException {
            for (int i = 0; i < MAX_HEADERS; i++) {
                io.seek(offset + MAX_ID_LENGTH + MAX_CHUNKS_SIZE + i * (MAX_HEADER_LENGTH + 1));
                if ((io.read() & 0xFF) == headerId)
                    return i;
            }

            return -1;
        }

        void setHeader(int id, @NotNull String value) throws IOException {
            int index = findHeader(id);
            if (index == -1) {
                for (int i = 0; i < MAX_HEADERS; i++) {
                    io.seek(offset + MAX_ID_LENGTH + MAX_CHUNKS_SIZE + i * (MAX_HEADER_LENGTH + 1));
                    if (io.read() == 0) {
                        index = i;
                        break;
                    }
                }

                if (index == -1) throw new IllegalStateException();
            }

            io.seek(offset + MAX_ID_LENGTH + MAX_CHUNKS_SIZE + (long) index * (MAX_HEADER_LENGTH + 1));
            io.write(id);
            byte[] valBytes = value.getBytes(StandardCharsets.US_ASCII);
            io.write(valBytes);
            if (valBytes.length < MAX_HEADER_LENGTH) {
                io.write(0);
            }
        }

        @NotNull
        List<JournalHeader> getHeaders() throws IOException {
            List<JournalHeader> list = new ArrayList<>(MAX_HEADERS);
            for (int i = 0; i < MAX_HEADERS; i++) {
                io.seek(offset + MAX_ID_LENGTH + MAX_CHUNKS_SIZE + i * (MAX_HEADER_LENGTH + 1));
                int headerId;
                if ((headerId = io.read()) == 0)
                    continue;

                byte[] read = new byte[MAX_HEADER_LENGTH];
                io.read(read);

                list.add(new JournalHeader((byte) headerId, trimArrayToNullTerminator(read)));
            }

            return list;
        }

        @Nullable
        JournalHeader getHeader(int id) throws IOException {
            int index = findHeader(id);
            if (index == -1) return null;

            io.seek(offset + MAX_ID_LENGTH + MAX_CHUNKS_SIZE + (long) index * (MAX_HEADER_LENGTH + 1) + 1);
            byte[] read = new byte[MAX_HEADER_LENGTH];
            io.read(read);

            return new JournalHeader(id, trimArrayToNullTerminator(read));
        }

        void setChunk(int index, boolean val) throws IOException {
            int pos = offset + MAX_ID_LENGTH + (index / 8);
            io.seek(pos);
            int read = io.read();
            if (val) read |= (1 << (index % 8));
            else read &= ~(1 << (index % 8));
            io.seek(pos);
            io.write(read);
        }

        boolean hasChunk(int index) throws IOException {
            io.seek(offset + MAX_ID_LENGTH + (index / 8));
            return ((io.read() >>> (index % 8)) & 0b00000001) == 1;
        }
    }
}
