#include "stream_reader.h"

#include <string.h>

namespace librespot {

namespace {
jmethodID gJniReadMethod = nullptr;
jmethodID gJniSeekMethod = nullptr;
}  // namespace

bool StreamReader::cacheMethodIds(JNIEnv* env) {
    jclass cls = env->FindClass("xyz/gianlu/librespot/audio/decoders/NativeDecoderBase");
    if (cls == nullptr) {
        return false;
    }
    gJniReadMethod = env->GetMethodID(cls, "jniRead", "([BI)I");
    gJniSeekMethod = env->GetMethodID(cls, "jniSeek", "(I)Z");
    env->DeleteLocalRef(cls);
    return gJniReadMethod != nullptr && gJniSeekMethod != nullptr;
}

StreamReader::StreamReader(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize)
        : initialBaseOffset_(baseOffset),
          totalStreamSize_(totalStreamSize),
          baseOffset_(baseOffset),
          logicalSize_(totalStreamSize > baseOffset ? (totalStreamSize - baseOffset) : 0) {
    jbyteArray local = env->NewByteArray(static_cast<jsize>(kBufferSize));
    if (local != nullptr) {
        javaReadBuf_ = static_cast<jbyteArray>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
    }
}

StreamReader::~StreamReader() = default;

void StreamReader::releaseJavaRefs(JNIEnv* env) {
    if (javaReadBuf_ != nullptr && env != nullptr) {
        env->DeleteGlobalRef(javaReadBuf_);
        javaReadBuf_ = nullptr;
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
    if (ioError_ || env_ == nullptr || javaDecoder_ == nullptr || javaReadBuf_ == nullptr) {
        return 0;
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

size_t StreamReader::read(void* dst, size_t bytesToRead) {
    if (bytesToRead == 0 || dst == nullptr || ioError_) return 0;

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
