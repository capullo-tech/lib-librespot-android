#include "native_chunk_store.h"

#include <algorithm>
#include <cstring>
#include <new>

namespace librespot {

NativeChunkStore* NativeChunkStore::create(int32_t totalSize, int32_t chunkSize, int32_t maxResidentSlabs) {
    if (totalSize < 0 || chunkSize <= 0) return nullptr;
    return new (std::nothrow) NativeChunkStore(totalSize, chunkSize, maxResidentSlabs);
}

NativeChunkStore::NativeChunkStore(int32_t totalSize, int32_t chunkSize, int32_t maxResidentSlabs)
        : totalSize_(totalSize),
          chunkSize_(chunkSize),
          numChunks_(totalSize == 0 ? 0 : static_cast<int32_t>((static_cast<int64_t>(totalSize) + chunkSize - 1) / chunkSize)),
          maxResidentSlabs_(maxResidentSlabs),
          chunkSlab_(static_cast<size_t>(numChunks_), -1),
          chunkLen_(static_cast<size_t>(numChunks_), 0),
          available_(static_cast<size_t>(numChunks_), 0),
          requested_(static_cast<size_t>(numChunks_), 0),
          everPublished_(static_cast<size_t>(numChunks_), 0),
          cachedOnDisk_(static_cast<size_t>(numChunks_), 0),
          lruPrev_(static_cast<size_t>(numChunks_), -1),
          lruNext_(static_cast<size_t>(numChunks_), -1),
          inLru_(static_cast<size_t>(numChunks_), 0) {}

NativeChunkStore::~NativeChunkStore() {
    for (auto& slab : slabs_) {
        delete[] slab.data;
        slab.data = nullptr;
    }
    slabs_.clear();
}

void NativeChunkStore::release() {
    if (refCount_.fetch_sub(1, std::memory_order_acq_rel) == 1) {
        delete this;
    }
}

void NativeChunkStore::shutdown() {
    closed_.store(true, std::memory_order_release);
    std::lock_guard<std::mutex> lk(mu_);
    // Slabs currently published in chunkSlab_ are owned solely by the store (not by any
    // in-flight writer), so mark them not-in-use to free their memory immediately below.
    for (int32_t slabId : chunkSlab_) {
        if (slabId >= 0 && static_cast<size_t>(slabId) < slabs_.size()) {
            slabs_[slabId].inUse = false;
        }
    }
    std::fill(chunkSlab_.begin(), chunkSlab_.end(), -1);
    std::fill(available_.begin(), available_.end(), 0);
    std::fill(inLru_.begin(), inLru_.end(), 0);
    lruHead_ = -1;
    lruTail_ = -1;
    residentCount_ = 0;
    freeSlabs_.clear();
    // Free slabs not currently checked out to an in-flight writer; in-flight writers will
    // free their slab when releaseSlab/publishSlab sees closed_.
    for (auto& slab : slabs_) {
        if (!slab.inUse && slab.data != nullptr) {
            delete[] slab.data;
            slab.data = nullptr;
            slab.capacity = 0;
        }
    }
}

int32_t NativeChunkStore::acquireSlab() {
    if (closed_.load(std::memory_order_acquire)) return -1;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return -1;

    while (!freeSlabs_.empty()) {
        int32_t id = freeSlabs_.back();
        freeSlabs_.pop_back();
        if (id >= 0 && static_cast<size_t>(id) < slabs_.size() && slabs_[id].data != nullptr) {
            slabs_[id].inUse = true;
            return id;
        }
    }

    auto* mem = new (std::nothrow) uint8_t[static_cast<size_t>(chunkSize_)];
    if (mem == nullptr) return -1;

    // Reuse an empty slot if one was previously freed.
    for (size_t i = 0; i < slabs_.size(); ++i) {
        if (!slabs_[i].inUse && slabs_[i].data == nullptr) {
            slabs_[i].data = mem;
            slabs_[i].capacity = chunkSize_;
            slabs_[i].inUse = true;
            return static_cast<int32_t>(i);
        }
    }

    int32_t id = static_cast<int32_t>(slabs_.size());
    slabs_.push_back(Slab{mem, chunkSize_, true});
    return id;
}

void NativeChunkStore::recycleSlabLocked(int32_t slabId) {
    if (slabId < 0 || static_cast<size_t>(slabId) >= slabs_.size()) return;
    Slab& slab = slabs_[slabId];
    slab.inUse = false;
    if (closed_.load(std::memory_order_acquire)) {
        delete[] slab.data;
        slab.data = nullptr;
        slab.capacity = 0;
        return;
    }
    // Keep backing memory pooled until shutdown() so cached Java DirectByteBuffer views
    // indexed by slabId remain valid without use-after-free risk.
    freeSlabs_.push_back(slabId);
}

void NativeChunkStore::releaseSlab(int32_t slabId) {
    std::lock_guard<std::mutex> lk(mu_);
    recycleSlabLocked(slabId);
}

uint8_t* NativeChunkStore::slabData(int32_t slabId, int32_t* outCapacity) {
    std::lock_guard<std::mutex> lk(mu_);
    if (slabId < 0 || static_cast<size_t>(slabId) >= slabs_.size()) return nullptr;
    const Slab& slab = slabs_[slabId];
    if (slab.data == nullptr) return nullptr;
    if (outCapacity != nullptr) *outCapacity = slab.capacity;
    return slab.data;
}

void NativeChunkStore::lruRemoveLocked(int32_t chunkIndex) {
    if (!inLru_[chunkIndex]) return;
    int32_t prev = lruPrev_[chunkIndex];
    int32_t next = lruNext_[chunkIndex];
    if (prev >= 0) {
        lruNext_[prev] = next;
    } else {
        lruHead_ = next;
    }
    if (next >= 0) {
        lruPrev_[next] = prev;
    } else {
        lruTail_ = prev;
    }
    lruPrev_[chunkIndex] = -1;
    lruNext_[chunkIndex] = -1;
    inLru_[chunkIndex] = 0;
}

void NativeChunkStore::lruTouchLocked(int32_t chunkIndex) {
    if (inLru_[chunkIndex]) {
        if (lruTail_ == chunkIndex) return;  // Already MRU
        lruRemoveLocked(chunkIndex);
    }
    lruPrev_[chunkIndex] = lruTail_;
    lruNext_[chunkIndex] = -1;
    if (lruTail_ >= 0) {
        lruNext_[lruTail_] = chunkIndex;
    } else {
        lruHead_ = chunkIndex;
    }
    lruTail_ = chunkIndex;
    inLru_[chunkIndex] = 1;
}

void NativeChunkStore::evictIfNeededLocked() {
    if (maxResidentSlabs_ <= 0 || residentCount_ <= maxResidentSlabs_) return;

    int32_t activeChunk = lastAccessedChunk_;
    int32_t cur = lruHead_;
    while (residentCount_ > maxResidentSlabs_ && cur >= 0) {
        int32_t next = lruNext_[cur];
        // Preserve chunk 0 (headers), chunks not yet persisted to disk, active wait target,
        // and the active playback + preload window [activeChunk - 1, activeChunk + 4].
        if (cur != 0 &&
            cachedOnDisk_[cur] != 0 &&
            cur != waitForChunk_ &&
            (cur < activeChunk - 1 || cur > activeChunk + 4)) {
            int32_t oldSlab = chunkSlab_[cur];
            if (oldSlab >= 0) {
                chunkSlab_[cur] = -1;
                chunkLen_[cur] = 0;
                available_[cur] = 0;
                requested_[cur] = 0;
                lruRemoveLocked(cur);
                residentCount_--;
                recycleSlabLocked(oldSlab);
            }
        }
        cur = next;
    }
}

int32_t NativeChunkStore::publishSlab(int32_t chunkIndex, int32_t slabId, int32_t dataLen, bool cachedOnDisk) {
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire) ||
        chunkIndex < 0 || chunkIndex >= numChunks_ ||
        slabId < 0 || static_cast<size_t>(slabId) >= slabs_.size() ||
        slabs_[slabId].data == nullptr ||
        dataLen < 0 || dataLen > slabs_[slabId].capacity) {
        recycleSlabLocked(slabId);
        return -1;
    }

    int32_t oldSlab = chunkSlab_[chunkIndex];
    if (oldSlab >= 0) {
        if (oldSlab != slabId) {
            recycleSlabLocked(oldSlab);
        }
    } else {
        residentCount_++;
    }

    chunkSlab_[chunkIndex] = slabId;
    chunkLen_[chunkIndex] = dataLen;
    available_[chunkIndex] = 1;
    requested_[chunkIndex] = 1;
    if (cachedOnDisk) {
        cachedOnDisk_[chunkIndex] = 1;
    }

    int32_t addedBytes = 0;
    if (everPublished_[chunkIndex] == 0) {
        everPublished_[chunkIndex] = 1;
        addedBytes = dataLen;
    }

    lruTouchLocked(chunkIndex);
    evictIfNeededLocked();
    return addedBytes;
}

void NativeChunkStore::markCachedOnDisk(int32_t chunkIndex) {
    if (chunkIndex < 0 || chunkIndex >= numChunks_) return;
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return;
    cachedOnDisk_[chunkIndex] = 1;
    evictIfNeededLocked();
}

bool NativeChunkStore::isAvailable(int32_t chunkIndex) {
    if (chunkIndex < 0 || chunkIndex >= numChunks_) return false;
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return false;
    return available_[chunkIndex] != 0 && chunkSlab_[chunkIndex] >= 0;
}

bool NativeChunkStore::tryMarkRequested(int32_t chunkIndex) {
    if (chunkIndex < 0 || chunkIndex >= numChunks_) return false;
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return false;
    if (requested_[chunkIndex] != 0 || (available_[chunkIndex] != 0 && chunkSlab_[chunkIndex] >= 0)) {
        return false;
    }
    requested_[chunkIndex] = 1;
    return true;
}

uint32_t NativeChunkStore::tryMarkPrefetch(int32_t startChunk, int32_t maxAhead, uint32_t eligibleMask) {
    if (startChunk < 0 || startChunk >= numChunks_ || maxAhead < 0) return 0;
    int32_t cappedAhead = std::min<int32_t>(maxAhead, 30);
    int32_t lastChunk = std::min<int32_t>(numChunks_ - 1, startChunk + cappedAhead);
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return 0;

    uint32_t markedMask = 0;
    for (int32_t idx = startChunk; idx <= lastChunk; ++idx) {
        uint32_t bit = 1u << static_cast<uint32_t>(idx - startChunk);
        if ((eligibleMask & bit) == 0) continue;
        if (requested_[idx] == 0 && !(available_[idx] != 0 && chunkSlab_[idx] >= 0)) {
            requested_[idx] = 1;
            markedMask |= bit;
        }
    }
    return markedMask;
}

void NativeChunkStore::clearChunkOnError(int32_t chunkIndex) {
    if (chunkIndex < 0 || chunkIndex >= numChunks_) return;
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return;
    int32_t oldSlab = chunkSlab_[chunkIndex];
    if (oldSlab >= 0) {
        chunkSlab_[chunkIndex] = -1;
        chunkLen_[chunkIndex] = 0;
        lruRemoveLocked(chunkIndex);
        residentCount_--;
        recycleSlabLocked(oldSlab);
    }
    available_[chunkIndex] = 0;
    requested_[chunkIndex] = 0;
}

void NativeChunkStore::setWaitForChunk(int32_t chunkIndex) {
    std::lock_guard<std::mutex> lk(mu_);
    waitForChunk_ = chunkIndex;
}

int32_t NativeChunkStore::readResident(
        int32_t chunkIndex, int32_t chunkOffset, uint8_t* dst, int32_t maxLen,
        bool* outNeedsPrefetch) {
    if (outNeedsPrefetch != nullptr) *outNeedsPrefetch = false;
    if (dst == nullptr || maxLen <= 0) return 0;
    if (closed_.load(std::memory_order_acquire)) return -1;
    if (chunkIndex < 0 || chunkIndex >= numChunks_ || chunkOffset < 0) return -1;

    std::lock_guard<std::mutex> lk(mu_);
    if (closed_.load(std::memory_order_acquire)) return -1;

    int32_t slabId = chunkSlab_[chunkIndex];
    if (available_[chunkIndex] == 0 || slabId < 0) {
        return 0;  // Not resident -> caller must fetch/wait via Java
    }

    int32_t len = chunkLen_[chunkIndex];
    if (chunkOffset >= len) {
        return -1;
    }

    int32_t copy = std::min(len - chunkOffset, maxLen);
    memcpy(dst, slabs_[slabId].data + chunkOffset, static_cast<size_t>(copy));

    lastAccessedChunk_ = chunkIndex;
    lruTouchLocked(chunkIndex);
    evictIfNeededLocked();

    if (outNeedsPrefetch != nullptr) {
        int32_t end = std::min(numChunks_ - 1, chunkIndex + kPreloadAhead);
        for (int32_t i = chunkIndex + 1; i <= end; ++i) {
            if (requested_[i] == 0 && available_[i] == 0) {
                *outNeedsPrefetch = true;
                break;
            }
        }
    }

    return copy;
}

int32_t NativeChunkStore::residentCount() {
    std::lock_guard<std::mutex> lk(mu_);
    return residentCount_;
}

}  // namespace librespot
