#include "stream_reader.h"

#include <algorithm>
#include <string.h>

namespace librespot {

namespace {
jmethodID gJniReadMethod = nullptr;
jmethodID gJniSeekMethod = nullptr;
jmethodID gJniEnsureChunkMethod = nullptr;
jmethodID gJniPrefetchMethod = nullptr;
}  // namespace

bool StreamReader::cacheMethodIds(JNIEnv* env) {
    jclass cls = env->FindClass("xyz/gianlu/librespot/audio/decoders/NativeDecoderBase");
    if (cls == nullptr) {
        return false;
    }
    gJniReadMethod = env->GetMethodID(cls, "jniRead", "([BI)I");
    gJniSeekMethod = env->GetMethodID(cls, "jniSeek", "(I)Z");
    gJniEnsureChunkMethod = env->GetMethodID(cls, "jniEnsureChunk", "(I)Z");
    gJniPrefetchMethod = env->GetMethodID(cls, "jniTriggerPrefetch", "(I)V");
    env->DeleteLocalRef(cls);
    return gJniReadMethod != nullptr &&
           gJniSeekMethod != nullptr &&
           gJniEnsureChunkMethod != nullptr &&
           gJniPrefetchMethod != nullptr;
}

StreamReader::StreamReader(JNIEnv*, int32_t baseOffset, int32_t totalStreamSize)
        : initialBaseOffset_(baseOffset),
          totalStreamSize_(totalStreamSize),
          baseOffset_(baseOffset),
          logicalSize_(totalStreamSize > baseOffset ? (totalStreamSize - baseOffset) : 0) {}

StreamReader::~StreamReader() {
    if (chunkStore_ != nullptr) {
        chunkStore_->release();
        chunkStore_ = nullptr;
    }
}

void StreamReader::attachChunkStore(NativeChunkStore* store) {
    if (chunkStore_ == store) return;
    if (chunkStore_ != nullptr) {
        chunkStore_->release();
        chunkStore_ = nullptr;
    }
    if (store != nullptr) {
        store->addRef();
        chunkStore_ = store;
        lastPrefetchChunk_ = -1;
    }
}

void StreamReader::releaseJavaRefs(JNIEnv* env) {
    if (javaReadBuf_ != nullptr && env != nullptr) {
        env->DeleteGlobalRef(javaReadBuf_);
        javaReadBuf_ = nullptr;
    }
    if (chunkStore_ != nullptr) {
        chunkStore_->release();
        chunkStore_ = nullptr;
    }
}

void StreamReader::resetOrigin(int32_t newBaseOffset) {
    if (newBaseOffset < initialBaseOffset_) newBaseOffset = initialBaseOffset_;
    if (newBaseOffset > totalStreamSize_) newBaseOffset = totalStreamSize_;
    baseOffset_ = newBaseOffset;
    logicalSize_ = totalStreamSize_ - baseOffset_;
    logicalPos_ = 0;
    actualJavaPos_ = -1;
    needsJavaSeek_ = true;
    bufPos_ = 0;
    bufLen_ = 0;
    ioError_ = false;
    lastPrefetchChunk_ = -1;
}

bool StreamReader::flushLazySeek() {
    if (!needsJavaSeek_) return true;
    if (env_ == nullptr || javaDecoder_ == nullptr) return false;

    int64_t targetAbs = static_cast<int64_t>(baseOffset_) + logicalPos_;
    // Guard against AbsChunkedInputStream.seek(size) out-of-bounds when size % CHUNK_SIZE == 0.
    if (targetAbs >= totalStreamSize_) {
        needsJavaSeek_ = false;
        actualJavaPos_ = logicalPos_;
        return true;
    }

    jboolean ok = env_->CallBooleanMethod(javaDecoder_, gJniSeekMethod, static_cast<jint>(targetAbs));
    if (env_->ExceptionCheck()) {
        env_->ExceptionClear();
        ioError_ = true;
        return false;
    }
    if (!ok) {
        ioError_ = true;
        return false;
    }

    needsJavaSeek_ = false;
    actualJavaPos_ = logicalPos_;
    return true;
}

size_t StreamReader::refillBuffer() {
    if (ioError_ || env_ == nullptr || javaDecoder_ == nullptr) {
        return 0;
    }
    if (javaReadBuf_ == nullptr) {
        jbyteArray local = env_->NewByteArray(static_cast<jsize>(kBufferSize));
        if (local == nullptr) {
            if (env_->ExceptionCheck()) env_->ExceptionClear();
            ioError_ = true;
            return 0;
        }
        javaReadBuf_ = static_cast<jbyteArray>(env_->NewGlobalRef(local));
        env_->DeleteLocalRef(local);
        if (javaReadBuf_ == nullptr) {
            ioError_ = true;
            return 0;
        }
    }
    if (logicalPos_ >= logicalSize_) {
        return 0;
    }
    if (!flushLazySeek()) {
        return 0;
    }

    int64_t remaining = logicalSize_ - logicalPos_;
    int32_t toRead = remaining < static_cast<int64_t>(kBufferSize)
            ? static_cast<int32_t>(remaining)
            : static_cast<int32_t>(kBufferSize);

    jint got = env_->CallIntMethod(javaDecoder_, gJniReadMethod, javaReadBuf_, static_cast<jint>(toRead));
    if (env_->ExceptionCheck()) {
        env_->ExceptionClear();
        ioError_ = true;
        return 0;
    }
    if (got < 0) {
        ioError_ = true;
        return 0;
    }
    if (got == 0) {
        return 0;
    }

    env_->GetByteArrayRegion(javaReadBuf_, 0, got, reinterpret_cast<jbyte*>(buf_));
    if (env_->ExceptionCheck()) {
        env_->ExceptionClear();
        ioError_ = true;
        return 0;
    }

    bufPos_ = 0;
    bufLen_ = static_cast<size_t>(got);
    actualJavaPos_ += got;
    return bufLen_;
}

size_t StreamReader::readFromChunkStore(void* dst, size_t bytesToRead) {
    uint8_t* out = static_cast<uint8_t*>(dst);
    size_t totalCopied = 0;
    const int32_t chunkSize = chunkStore_->chunkSize();

    while (totalCopied < bytesToRead && logicalPos_ < logicalSize_) {
        int64_t absPos = static_cast<int64_t>(baseOffset_) + logicalPos_;
        int32_t chunkIdx = static_cast<int32_t>(absPos / chunkSize);
        int32_t chunkOff = static_cast<int32_t>(absPos % chunkSize);
        int64_t remaining = logicalSize_ - logicalPos_;
        int32_t want = static_cast<int32_t>(
                std::min<int64_t>(static_cast<int64_t>(bytesToRead - totalCopied), remaining));

        bool needsPrefetch = false;
        int32_t copied = chunkStore_->readResident(
                chunkIdx, chunkOff, out + totalCopied, want, &needsPrefetch);
        if (copied > 0) {
            logicalPos_ += copied;
            totalCopied += static_cast<size_t>(copied);
            if (needsPrefetch && chunkIdx != lastPrefetchChunk_ &&
                env_ != nullptr && javaDecoder_ != nullptr) {
                lastPrefetchChunk_ = chunkIdx;
                env_->CallVoidMethod(javaDecoder_, gJniPrefetchMethod, static_cast<jint>(chunkIdx));
                if (env_->ExceptionCheck()) {
                    env_->ExceptionClear();
                }
            }
            continue;
        }

        if (copied == 0) {
            // Chunk not resident in RAM yet -> let Java fetch/wait with full retry & HaltListener semantics.
            if (env_ == nullptr || javaDecoder_ == nullptr) {
                ioError_ = true;
                break;
            }
            jboolean ok = env_->CallBooleanMethod(
                    javaDecoder_, gJniEnsureChunkMethod, static_cast<jint>(chunkIdx));
            if (env_->ExceptionCheck()) {
                env_->ExceptionClear();
                ioError_ = true;
                break;
            }
            if (!ok) {
                ioError_ = true;
                break;
            }
            // Retry readResident now that the chunk is published in NativeChunkStore.
            continue;
        }

        // copied < 0 -> store closed or invalid offset
        ioError_ = true;
        break;
    }

    return totalCopied;
}

size_t StreamReader::read(void* dst, size_t bytesToRead) {
    if (bytesToRead == 0 || dst == nullptr || ioError_) return 0;

    if (chunkStore_ != nullptr) {
        return readFromChunkStore(dst, bytesToRead);
    }

    uint8_t* out = static_cast<uint8_t*>(dst);
    size_t totalCopied = 0;

    while (totalCopied < bytesToRead) {
        size_t avail = bufLen_ - bufPos_;
        if (avail == 0) {
            avail = refillBuffer();
            if (avail == 0) break;
        }
        size_t want = bytesToRead - totalCopied;
        size_t copy = avail < want ? avail : want;
        memcpy(out + totalCopied, buf_ + bufPos_, copy);
        bufPos_ += copy;
        logicalPos_ += static_cast<int64_t>(copy);
        totalCopied += copy;
    }

    return totalCopied;
}

bool StreamReader::seekAbsolute(int64_t logicalOffset) {
    if (logicalOffset < 0 || logicalOffset > logicalSize_) {
        return false;
    }
    if (logicalOffset == logicalPos_) {
        return true;
    }

    if (chunkStore_ != nullptr) {
        logicalPos_ = logicalOffset;
        lastPrefetchChunk_ = -1;
        return true;
    }

    // Fast path: target lies inside our currently buffered window in native RAM.
    if (!needsJavaSeek_ && bufLen_ > 0) {
        int64_t bufStartLogical = actualJavaPos_ - static_cast<int64_t>(bufLen_);
        if (logicalOffset >= bufStartLogical && logicalOffset <= actualJavaPos_) {
            bufPos_ = static_cast<size_t>(logicalOffset - bufStartLogical);
            logicalPos_ = logicalOffset;
            return true;
        }
    }

    // Lazy seek: defer Java SeekableInputStream.seek() until next read().
    logicalPos_ = logicalOffset;
    bufPos_ = 0;
    bufLen_ = 0;
    needsJavaSeek_ = (logicalPos_ != actualJavaPos_);
    return true;
}

bool StreamReader::seekRelative(int64_t delta) {
    return seekAbsolute(logicalPos_ + delta);
}

bool StreamReader::seekFromEnd(int64_t offsetFromEnd) {
    return seekAbsolute(logicalSize_ + offsetFromEnd);
}

}  // namespace librespot
