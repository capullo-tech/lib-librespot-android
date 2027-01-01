#include "native_cache.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cstring>

namespace librespot {

namespace {

constexpr size_t kGrowBatchEntries = 64;  // ~657 KB per growth step

// --- Self-contained RFC 1321 MD5 (100% portable across all ABIs) ---
struct Md5Ctx {
    uint32_t state[4];
    uint64_t bitCount;
    uint8_t buffer[64];
};

static inline uint32_t rotl32(uint32_t x, uint32_t n) {
    return (x << n) | (x >> (32u - n));
}

static inline uint32_t loadLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

static inline void storeLe32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFFu);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFFu);
}

static void md5Transform(uint32_t state[4], const uint8_t block[64]) {
    static constexpr uint32_t kS[64] = {
        7, 12, 17, 22,  7, 12, 17, 22,  7, 12, 17, 22,  7, 12, 17, 22,
        5,  9, 14, 20,  5,  9, 14, 20,  5,  9, 14, 20,  5,  9, 14, 20,
        4, 11, 16, 23,  4, 11, 16, 23,  4, 11, 16, 23,  4, 11, 16, 23,
        6, 10, 15, 21,  6, 10, 15, 21,  6, 10, 15, 21,  6, 10, 15, 21
    };
    static constexpr uint32_t kK[64] = {
        0xd76aa478u, 0xe8c7b756u, 0x242070dbu, 0xc1bdceeeu,
        0xf57c0fafu, 0x4787c62au, 0xa8304613u, 0xfd469501u,
        0x698098d8u, 0x8b44f7afu, 0xffff5bb1u, 0x895cd7beu,
        0x6b901122u, 0xfd987193u, 0xa679438eu, 0x49b40821u,
        0xf61e2562u, 0xc040b340u, 0x265e5a51u, 0xe9b6c7aau,
        0xd62f105du, 0x02441453u, 0xd8a1e681u, 0xe7d3fbc8u,
        0x21e1cde6u, 0xc33707d6u, 0xf4d50d87u, 0x455a14edu,
        0xa9e3e905u, 0xfcefa3f8u, 0x676f02d9u, 0x8d2a4c8au,
        0xfffa3942u, 0x8771f681u, 0x6d9d6122u, 0xfde5380cu,
        0xa4beea44u, 0x4bdecfa9u, 0xf6bb4b60u, 0xbebfbc70u,
        0x289b7ec6u, 0xeaa127fau, 0xd4ef3085u, 0x04881d05u,
        0xd9d4d039u, 0xe6db99e5u, 0x1fa27cf8u, 0xc4ac5665u,
        0xf4292244u, 0x432aff97u, 0xab9423a7u, 0xfc93a039u,
        0x655b59c3u, 0x8f0ccc92u, 0xffeff47du, 0x85845dd1u,
        0x6fa87e4fu, 0xfe2ce6e0u, 0xa3014314u, 0x4e0811a1u,
        0xf7537e82u, 0xbd3af235u, 0x2ad7d2bbu, 0xeb86d391u
    };

    uint32_t m[16];
    for (int i = 0; i < 16; ++i) {
        m[i] = loadLe32(block + i * 4);
    }

    uint32_t a = state[0];
    uint32_t b = state[1];
    uint32_t c = state[2];
    uint32_t d = state[3];

    for (uint32_t i = 0; i < 64; ++i) {
        uint32_t f, g;
        if (i < 16) {
            f = (b & c) | ((~b) & d);
            g = i;
        } else if (i < 32) {
            f = (d & b) | ((~d) & c);
            g = (5 * i + 1) & 15u;
        } else if (i < 48) {
            f = b ^ c ^ d;
            g = (3 * i + 5) & 15u;
        } else {
            f = c ^ (b | (~d));
            g = (7 * i) & 15u;
        }
        uint32_t tmp = d;
        d = c;
        c = b;
        b = b + rotl32(a + f + kK[i] + m[g], kS[i]);
        a = tmp;
    }

    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
}

std::string readNullTerminated(const uint8_t* ptr, size_t maxLen) {
    const void* nul = memchr(ptr, 0, maxLen);
    size_t len = nul ? static_cast<size_t>(static_cast<const uint8_t*>(nul) - ptr) : maxLen;
    return std::string(reinterpret_cast<const char*>(ptr), len);
}

}  // namespace

void nativeComputeMd5(const uint8_t* data, size_t len, uint8_t outDigest[16]) {
    Md5Ctx ctx{};
    ctx.state[0] = 0x67452301u;
    ctx.state[1] = 0xefcdab89u;
    ctx.state[2] = 0x98badcfeu;
    ctx.state[3] = 0x10325476u;
    ctx.bitCount = static_cast<uint64_t>(len) * 8ULL;

    size_t offset = 0;
    while (offset + 64 <= len) {
        md5Transform(ctx.state, data + offset);
        offset += 64;
    }

    size_t rem = len - offset;
    if (rem > 0) {
        memcpy(ctx.buffer, data + offset, rem);
    }
    ctx.buffer[rem++] = 0x80u;
    if (rem > 56) {
        memset(ctx.buffer + rem, 0, 64 - rem);
        md5Transform(ctx.state, ctx.buffer);
        rem = 0;
    }
    memset(ctx.buffer + rem, 0, 56 - rem);
    storeLe32(ctx.buffer + 56, static_cast<uint32_t>(ctx.bitCount & 0xFFFFFFFFULL));
    storeLe32(ctx.buffer + 60, static_cast<uint32_t>(ctx.bitCount >> 32));
    md5Transform(ctx.state, ctx.buffer);

    for (int i = 0; i < 4; ++i) {
        storeLe32(outDigest + i * 4, ctx.state[i]);
    }
}

// --- NativeCacheJournal ---

NativeCacheJournal* NativeCacheJournal::open(const std::string& journalPath) {
    auto* j = new NativeCacheJournal();
    if (!j->init(journalPath)) {
        delete j;
        return nullptr;
    }
    return j;
}

NativeCacheJournal::~NativeCacheJournal() {
    close();
}

bool NativeCacheJournal::init(const std::string& journalPath) {
    fd_ = ::open(journalPath.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0644);
    if (fd_ < 0) return false;

    struct stat st{};
    if (::fstat(fd_, &st) != 0) {
        ::close(fd_);
        fd_ = -1;
        return false;
    }

    size_t fileSize = st.st_size > 0 ? static_cast<size_t>(st.st_size) : 0;
    if (fileSize == 0) {
        // Pre-allocate initial batch so journal is immediately mmap-able.
        size_t initialBytes = kGrowBatchEntries * kEntrySize;
        if (::ftruncate(fd_, static_cast<off_t>(initialBytes)) != 0) {
            ::close(fd_);
            fd_ = -1;
            return false;
        }
        fileSize = initialBytes;
    } else if (fileSize % kEntrySize != 0) {
        // Round up partial trailing record cleanly to whole entry boundary.
        size_t rounded = ((fileSize + kEntrySize - 1) / kEntrySize) * kEntrySize;
        if (::ftruncate(fd_, static_cast<off_t>(rounded)) != 0) {
            ::close(fd_);
            fd_ = -1;
            return false;
        }
        fileSize = rounded;
    }

    if (!remapLocked(fileSize)) {
        ::close(fd_);
        fd_ = -1;
        return false;
    }

    // Build in-memory O(1) index and free-slot stack in a single linear pass over mmap.
    index_.reserve(slotCapacity_);
    for (size_t slot = 0; slot < slotCapacity_; ++slot) {
        const uint8_t* entry = entryPtrLocked(static_cast<int32_t>(slot));
        if (entry[0] == 0) {
            freeSlots_.push_back(static_cast<int32_t>(slot));
        } else {
            std::string id = readNullTerminated(entry, kMaxIdLength);
            if (!id.empty()) {
                index_.emplace(std::move(id), static_cast<int32_t>(slot));
            } else {
                freeSlots_.push_back(static_cast<int32_t>(slot));
            }
        }
    }
    // Reverse freeSlots_ so pop_back() reuses lowest slot indices first (keeps file compact).
    std::reverse(freeSlots_.begin(), freeSlots_.end());
    return true;
}

bool NativeCacheJournal::remapLocked(size_t newFileSize) {
    if (mapBase_ != nullptr && mapSize_ > 0) {
        ::munmap(mapBase_, mapSize_);
        mapBase_ = nullptr;
        mapSize_ = 0;
        slotCapacity_ = 0;
    }
    if (newFileSize == 0) return true;

    void* ptr = ::mmap(nullptr, newFileSize, PROT_READ | PROT_WRITE, MAP_SHARED, fd_, 0);
    if (ptr == MAP_FAILED) {
        return false;
    }
    mapBase_ = static_cast<uint8_t*>(ptr);
    mapSize_ = newFileSize;
    slotCapacity_ = newFileSize / kEntrySize;
    return true;
}

bool NativeCacheJournal::ensureFreeSlotLocked() {
    if (!freeSlots_.empty()) return true;

    size_t oldSlots = slotCapacity_;
    size_t newSlots = oldSlots + kGrowBatchEntries;
    size_t newFileSize = newSlots * kEntrySize;

    if (::ftruncate(fd_, static_cast<off_t>(newFileSize)) != 0) {
        return false;
    }
    if (!remapLocked(newFileSize)) {
        return false;
    }

    // Push newly allocated slots in reverse order so lowest slot is popped first.
    freeSlots_.reserve(freeSlots_.size() + kGrowBatchEntries);
    for (size_t s = newSlots; s > oldSlots; --s) {
        freeSlots_.push_back(static_cast<int32_t>(s - 1));
    }
    return true;
}

int32_t NativeCacheJournal::findSlotLocked(const std::string& streamId) const {
    auto it = index_.find(streamId);
    return it == index_.end() ? -1 : it->second;
}

bool NativeCacheJournal::createIfNeeded(const std::string& streamId) {
    return createOrGetSlot(streamId) >= 0;
}

int32_t NativeCacheJournal::createOrGetSlot(const std::string& streamId) {
    if (streamId.empty() || streamId.size() > kMaxIdLength) return -1;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return -1;
    auto it = index_.find(streamId);
    if (it != index_.end()) return it->second;

    if (!ensureFreeSlotLocked()) return -1;

    int32_t slot = freeSlots_.back();
    freeSlots_.pop_back();

    uint8_t* entry = entryPtrLocked(slot);
    memset(entry, 0, kEntrySize);
    memcpy(entry, streamId.data(), streamId.size());
    index_.emplace(streamId, slot);
    return slot;
}

int NativeCacheJournal::hasChunk(const std::string& streamId, int32_t chunkIndex) {
    if (chunkIndex < 0 || static_cast<size_t>(chunkIndex) >= kMaxChunks) return -1;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return -1;

    int32_t slot = findSlotLocked(streamId);
    if (slot < 0) return -1;

    const uint8_t* entry = entryPtrLocked(slot);
    uint8_t byteVal = entry[kMaxIdLength + static_cast<size_t>(chunkIndex / 8)];
    return ((byteVal >> (chunkIndex % 8)) & 1u) != 0 ? 1 : 0;
}

int NativeCacheJournal::hasChunkAtSlot(int32_t slot, int32_t chunkIndex) {
    if (slot < 0 || chunkIndex < 0 || static_cast<size_t>(chunkIndex) >= kMaxChunks) return -1;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr || static_cast<size_t>(slot) >= slotCapacity_) return -1;

    const uint8_t* entry = entryPtrLocked(slot);
    if (entry[0] == 0) return -1;
    uint8_t byteVal = entry[kMaxIdLength + static_cast<size_t>(chunkIndex / 8)];
    return ((byteVal >> (chunkIndex % 8)) & 1u) != 0 ? 1 : 0;
}

bool NativeCacheJournal::setChunk(const std::string& streamId, int32_t chunkIndex, bool value) {
    if (chunkIndex < 0 || static_cast<size_t>(chunkIndex) >= kMaxChunks) return false;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return false;

    int32_t slot = findSlotLocked(streamId);
    if (slot < 0) return false;

    uint8_t* entry = entryPtrLocked(slot);
    uint8_t& byteRef = entry[kMaxIdLength + static_cast<size_t>(chunkIndex / 8)];
    uint8_t mask = static_cast<uint8_t>(1u << (chunkIndex % 8));
    if (value) {
        byteRef |= mask;
    } else {
        byteRef &= static_cast<uint8_t>(~mask);
    }
    return true;
}

bool NativeCacheJournal::setChunkAtSlot(int32_t slot, int32_t chunkIndex, bool value) {
    if (slot < 0 || chunkIndex < 0 || static_cast<size_t>(chunkIndex) >= kMaxChunks) return false;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr || static_cast<size_t>(slot) >= slotCapacity_) return false;

    uint8_t* entry = entryPtrLocked(slot);
    if (entry[0] == 0) return false;
    uint8_t& byteRef = entry[kMaxIdLength + static_cast<size_t>(chunkIndex / 8)];
    uint8_t mask = static_cast<uint8_t>(1u << (chunkIndex % 8));
    if (value) {
        byteRef |= mask;
    } else {
        byteRef &= static_cast<uint8_t>(~mask);
    }
    return true;
}

bool NativeCacheJournal::getHeaderHex(const std::string& streamId, uint8_t headerId, std::string& outHex) {
    if (headerId == 0) return false;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return false;

    int32_t slot = findSlotLocked(streamId);
    if (slot < 0) return false;

    const uint8_t* headersBase = entryPtrLocked(slot) + kMaxIdLength + kMaxChunksBytes;
    for (size_t i = 0; i < kMaxHeaders; ++i) {
        const uint8_t* h = headersBase + i * kHeaderSlotSize;
        if (h[0] == headerId) {
            outHex = readNullTerminated(h + 1, kMaxHeaderLength);
            return true;
        }
    }
    return false;
}

bool NativeCacheJournal::setHeaderHex(const std::string& streamId, uint8_t headerId, const std::string& hexValue) {
    if (headerId == 0 || hexValue.size() > kMaxHeaderLength) return false;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return false;

    int32_t slot = findSlotLocked(streamId);
    if (slot < 0) return false;

    uint8_t* headersBase = entryPtrLocked(slot) + kMaxIdLength + kMaxChunksBytes;
    int targetIdx = -1;
    int firstEmpty = -1;
    for (size_t i = 0; i < kMaxHeaders; ++i) {
        uint8_t id = headersBase[i * kHeaderSlotSize];
        if (id == headerId) {
            targetIdx = static_cast<int>(i);
            break;
        }
        if (id == 0 && firstEmpty < 0) {
            firstEmpty = static_cast<int>(i);
        }
    }
    if (targetIdx < 0) {
        if (firstEmpty < 0) return false;
        targetIdx = firstEmpty;
    }

    uint8_t* h = headersBase + static_cast<size_t>(targetIdx) * kHeaderSlotSize;
    h[0] = headerId;
    memcpy(h + 1, hexValue.data(), hexValue.size());
    if (hexValue.size() < kMaxHeaderLength) {
        h[1 + hexValue.size()] = 0;  // Explicit null terminator so overwrites of longer values truncate cleanly.
    }
    return true;
}

bool NativeCacheJournal::getAllHeadersHex(
        const std::string& streamId,
        std::vector<std::pair<uint8_t, std::string>>& outHeaders) {
    outHeaders.clear();

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return false;

    int32_t slot = findSlotLocked(streamId);
    if (slot < 0) return false;

    const uint8_t* headersBase = entryPtrLocked(slot) + kMaxIdLength + kMaxChunksBytes;
    for (size_t i = 0; i < kMaxHeaders; ++i) {
        const uint8_t* h = headersBase + i * kHeaderSlotSize;
        if (h[0] != 0) {
            outHeaders.emplace_back(h[0], readNullTerminated(h + 1, kMaxHeaderLength));
        }
    }
    return true;
}

std::vector<std::string> NativeCacheJournal::getEntries() {
    std::lock_guard<std::mutex> lk(mu_);
    std::vector<std::string> result;
    result.reserve(index_.size());
    for (const auto& kv : index_) {
        result.push_back(kv.first);
    }
    return result;
}

bool NativeCacheJournal::remove(const std::string& streamId) {
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_ || mapBase_ == nullptr) return false;

    auto it = index_.find(streamId);
    if (it == index_.end()) return true;

    int32_t slot = it->second;
    entryPtrLocked(slot)[0] = 0;
    index_.erase(it);
    freeSlots_.push_back(slot);
    return true;
}

void NativeCacheJournal::close() {
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_) return;
    closed_ = true;

    if (mapBase_ != nullptr && mapSize_ > 0) {
        ::msync(mapBase_, mapSize_, MS_ASYNC);
        ::munmap(mapBase_, mapSize_);
        mapBase_ = nullptr;
        mapSize_ = 0;
        slotCapacity_ = 0;
    }
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
    index_.clear();
    freeSlots_.clear();
}

// --- POSIX pread/pwrite file operations ---

int nativeCacheFileOpen(const std::string& path) {
    return ::open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0644);
}

void nativeCacheFileClose(int fd) {
    if (fd >= 0) {
        ::close(fd);
    }
}

int64_t nativeCacheFileLength(int fd) {
    if (fd < 0) return -1;
    struct stat st{};
    if (::fstat(fd, &st) != 0) return -1;
    return static_cast<int64_t>(st.st_size);
}

int32_t nativeCacheFileReadChunk(int fd, int32_t chunkIndex, int32_t chunkSize,
                                 uint8_t* dst, int32_t len) {
    if (fd < 0 || chunkIndex < 0 || chunkSize <= 0 || dst == nullptr || len <= 0) return -1;

    off_t baseOffset = static_cast<off_t>(chunkIndex) * static_cast<off_t>(chunkSize);
    int32_t totalRead = 0;
    while (totalRead < len) {
        ssize_t n = ::pread(fd, dst + totalRead, static_cast<size_t>(len - totalRead),
                            baseOffset + static_cast<off_t>(totalRead));
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;  // EOF (valid for last partial chunk)
        totalRead += static_cast<int32_t>(n);
    }
    return totalRead;
}

bool nativeCacheFileWriteChunk(int fd, int32_t chunkIndex, int32_t chunkSize,
                               const uint8_t* src, int32_t len) {
    if (fd < 0 || chunkIndex < 0 || chunkSize <= 0 || src == nullptr || len <= 0) return false;

    off_t baseOffset = static_cast<off_t>(chunkIndex) * static_cast<off_t>(chunkSize);
    int32_t totalWritten = 0;
    while (totalWritten < len) {
        ssize_t n = ::pwrite(fd, src + totalWritten, static_cast<size_t>(len - totalWritten),
                             baseOffset + static_cast<off_t>(totalWritten));
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        totalWritten += static_cast<int32_t>(n);
    }
    return true;
}

}  // namespace librespot
