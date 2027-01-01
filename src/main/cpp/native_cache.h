#ifndef LIBRESPOT_NATIVE_CACHE_H
#define LIBRESPOT_NATIVE_CACHE_H

#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace librespot {

// Exact binary layout compatible with Java CacheJournal ("journal.dat"):
//   - 40 bytes: ASCII stream ID (null-padded; byte 0 == 0 means empty/free slot)
//   - 2048 bytes: chunk availability bitmap (16,384 chunks max)
//   - 8 headers * 1024 bytes: 1 byte headerId (0 = empty) + 1023 bytes null-terminated ASCII hex
class NativeCacheJournal {
public:
    static constexpr size_t kMaxIdLength = 40;
    static constexpr size_t kMaxChunksBytes = 2048;
    static constexpr size_t kMaxChunks = kMaxChunksBytes * 8;
    static constexpr size_t kMaxHeaderLength = 1023;
    static constexpr size_t kMaxHeaders = 8;
    static constexpr size_t kHeaderSlotSize = 1 + kMaxHeaderLength;
    static constexpr size_t kEntrySize = kMaxIdLength + kMaxChunksBytes + kMaxHeaders * kHeaderSlotSize;  // 10280

    static NativeCacheJournal* open(const std::string& journalPath);
    ~NativeCacheJournal();

    NativeCacheJournal(const NativeCacheJournal&) = delete;
    NativeCacheJournal& operator=(const NativeCacheJournal&) = delete;

    // Ensure an entry exists for streamId (O(1) lookup, O(1) free-slot reuse).
    bool createIfNeeded(const std::string& streamId);
    // Ensure an entry exists and return its slot index >= 0, or -1 on error.
    int32_t createOrGetSlot(const std::string& streamId);

    // Chunk bitmap accessors (zero syscalls; direct mmap page access).
    // Returns 1 = present, 0 = absent, -1 = entry not found / invalid index.
    int hasChunk(const std::string& streamId, int32_t chunkIndex);
    bool setChunk(const std::string& streamId, int32_t chunkIndex, bool value);

    // Slot-indexed fast paths (zero JNI string marshaling, zero hash map lookup).
    int hasChunkAtSlot(int32_t slot, int32_t chunkIndex);
    bool setChunkAtSlot(int32_t slot, int32_t chunkIndex, bool value);

    // Header accessors (header values are stored as ASCII hex strings, matching Java CacheJournal).
    bool getHeaderHex(const std::string& streamId, uint8_t headerId, std::string& outHex);
    bool setHeaderHex(const std::string& streamId, uint8_t headerId, const std::string& hexValue);
    bool getAllHeadersHex(const std::string& streamId,
                          std::vector<std::pair<uint8_t, std::string>>& outHeaders);

    // List all active stream IDs in the journal.
    std::vector<std::string> getEntries();

    // Mark entry slot as free.
    bool remove(const std::string& streamId);

    // Flush dirty pages asynchronously and release mmap + fd.
    void close();

private:
    NativeCacheJournal() = default;

    bool init(const std::string& journalPath);
    bool remapLocked(size_t newFileSize);
    bool ensureFreeSlotLocked();
    int32_t findSlotLocked(const std::string& streamId) const;
    uint8_t* entryPtrLocked(int32_t slot) const {
        return mapBase_ + static_cast<size_t>(slot) * kEntrySize;
    }

    std::mutex mu_;
    int fd_ = -1;
    uint8_t* mapBase_ = nullptr;
    size_t mapSize_ = 0;
    size_t slotCapacity_ = 0;
    std::unordered_map<std::string, int32_t> index_;
    std::vector<int32_t> freeSlots_;
    bool closed_ = false;
};

// Stateless POSIX pread/pwrite file operations (no O_DSYNC / "rwd" stalls, no shared cursor races).
int nativeCacheFileOpen(const std::string& path);
void nativeCacheFileClose(int fd);
int64_t nativeCacheFileLength(int fd);

// Read up to len bytes from offset = chunkIndex * chunkSize into dst.
// Returns bytes read (>= 0) or -1 on error.
int32_t nativeCacheFileReadChunk(int fd, int32_t chunkIndex, int32_t chunkSize,
                                 uint8_t* dst, int32_t len);

// Write len bytes to offset = chunkIndex * chunkSize from src.
// Returns true on full write, false on error.
bool nativeCacheFileWriteChunk(int fd, int32_t chunkIndex, int32_t chunkSize,
                               const uint8_t* src, int32_t len);

// Self-contained RFC 1321 MD5 (for chunk 0 hash verification without copying to Java heap).
void nativeComputeMd5(const uint8_t* data, size_t len, uint8_t outDigest[16]);

}  // namespace librespot

#endif  // LIBRESPOT_NATIVE_CACHE_H
