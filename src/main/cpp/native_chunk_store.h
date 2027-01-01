#ifndef LIBRESPOT_NATIVE_CHUNK_STORE_H
#define LIBRESPOT_NATIVE_CHUNK_STORE_H

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

namespace librespot {

// Ref-counted off-heap 128 KB chunk slab store with O(1) LRU eviction and slab recycling.
// Owned jointly by Java AbsChunkedInputStream/CdnManager and any attached native StreamReader,
// enabling zero-upcall native-to-native reads and zero steady-state Java heap churn.
class NativeChunkStore {
public:
    static constexpr int32_t kPreloadAhead = 3;

    // maxResidentSlabs <= 0 means unbounded (used when disk cache is disabled).
    static NativeChunkStore* create(int32_t totalSize, int32_t chunkSize, int32_t maxResidentSlabs);

    NativeChunkStore(const NativeChunkStore&) = delete;
    NativeChunkStore& operator=(const NativeChunkStore&) = delete;

    // Intrusive atomic refcounting so StreamReader and Java can close in any order safely.
    void addRef() { refCount_.fetch_add(1, std::memory_order_relaxed); }
    void release();

    // Shutdown: marks closed and frees all off-heap slabs immediately.
    void shutdown();
    bool isClosed() const { return closed_.load(std::memory_order_acquire); }

    int32_t totalSize() const { return totalSize_; }
    int32_t chunkSize() const { return chunkSize_; }
    int32_t numChunks() const { return numChunks_; }

    // Slab pool management for zero-allocation DirectByteBuffer views.
    // Returns slabId >= 0, or -1 if closed/OOM.
    int32_t acquireSlab();
    void releaseSlab(int32_t slabId);
    uint8_t* slabData(int32_t slabId, int32_t* outCapacity);

    // Publish a populated slab for chunkIndex. Takes ownership of slabId.
    // Returns newly added decoded bytes (0 if chunk was already published previously, -1 if closed/invalid).
    int32_t publishSlab(int32_t chunkIndex, int32_t slabId, int32_t dataLen, bool cachedOnDisk);

    // Mark chunk as persisted to disk so LRU eviction may reclaim its RAM slab later.
    void markCachedOnDisk(int32_t chunkIndex);

    // Chunk request / availability state (mirrors AbsChunkedInputStream semantics).
    bool isAvailable(int32_t chunkIndex);
    // Atomically checks (!requested && !available) and marks requested=true if so.
    bool tryMarkRequested(int32_t chunkIndex);
    // Batched version for [startChunk .. startChunk + maxAhead] in a single mutex acquisition.
    // Bit k (0 <= k <= maxAhead) in eligibleMask controls whether chunk (startChunk + k) may be requested.
    // Returns a bitmask of chunks newly marked as requested.
    uint32_t tryMarkPrefetch(int32_t startChunk, int32_t maxAhead, uint32_t eligibleMask);
    void clearChunkOnError(int32_t chunkIndex);
    void setWaitForChunk(int32_t chunkIndex);

    // Direct zero-upcall read from a resident chunk into dst.
    // Returns:
    //   >0 : bytes copied directly from native slab
    //    0 : chunk is NOT resident in RAM (caller must fetch/wait via Java)
    //   -1 : store is closed or invalid range
    // Sets *outNeedsPrefetch = true if any lookahead chunk in [chunk+1..chunk+kPreloadAhead]
    // is neither available nor requested.
    int32_t readResident(int32_t chunkIndex, int32_t chunkOffset, uint8_t* dst, int32_t maxLen,
                         bool* outNeedsPrefetch);

    // Expose resident slab count for diagnostics/tests.
    int32_t residentCount();

private:
    NativeChunkStore(int32_t totalSize, int32_t chunkSize, int32_t maxResidentSlabs);
    ~NativeChunkStore();

    struct Slab {
        uint8_t* data = nullptr;
        int32_t capacity = 0;
        bool inUse = false;
    };

    void lruTouchLocked(int32_t chunkIndex);
    void lruRemoveLocked(int32_t chunkIndex);
    void evictIfNeededLocked();
    void recycleSlabLocked(int32_t slabId);

    std::atomic<int32_t> refCount_{1};
    std::atomic<bool> closed_{false};

    const int32_t totalSize_;
    const int32_t chunkSize_;
    const int32_t numChunks_;
    const int32_t maxResidentSlabs_;

    std::mutex mu_;

    // Per-chunk metadata (sized to numChunks_)
    std::vector<int32_t> chunkSlab_;      // -1 if not resident
    std::vector<int32_t> chunkLen_;       // valid bytes in slab
    std::vector<uint8_t> available_;
    std::vector<uint8_t> requested_;
    std::vector<uint8_t> everPublished_;
    std::vector<uint8_t> cachedOnDisk_;

    // Intrusive doubly-linked LRU over chunk indices (-1 = none)
    // Head = oldest (eviction candidate), Tail = most recently used.
    std::vector<int32_t> lruPrev_;
    std::vector<int32_t> lruNext_;
    std::vector<uint8_t> inLru_;
    int32_t lruHead_ = -1;
    int32_t lruTail_ = -1;
    int32_t residentCount_ = 0;
    int32_t lastAccessedChunk_ = 0;
    int32_t waitForChunk_ = -1;

    // Recycled off-heap 128 KB slab pool
    std::vector<Slab> slabs_;
    std::vector<int32_t> freeSlabs_;
};

}  // namespace librespot

#endif  // LIBRESPOT_NATIVE_CHUNK_STORE_H
