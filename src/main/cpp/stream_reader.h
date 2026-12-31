#ifndef LIBRESPOT_STREAM_READER_H
#define LIBRESPOT_STREAM_READER_H

#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#include "native_chunk_store.h"

namespace librespot {

// Buffered, lazy-seeking adapter over Java NativeDecoderBase.jniRead / jniSeek,
// with a direct zero-upcall fast path when backed by a NativeChunkStore.
// Maps logical stream range [0, logicalSize_) onto underlying SeekableInputStream
// range [baseOffset_, baseOffset_ + logicalSize_).
class StreamReader {
public:
    static constexpr size_t kBufferSize = 16 * 1024;

    static bool cacheMethodIds(JNIEnv* env);

    StreamReader(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize);
    ~StreamReader();

    StreamReader(const StreamReader&) = delete;
    StreamReader& operator=(const StreamReader&) = delete;

    // Attach a ref-counted NativeChunkStore for direct zero-upcall reads.
    void attachChunkStore(NativeChunkStore* store);

    bool isValid() const { return true; }

    // Bind the active JNIEnv + Java NativeDecoderBase instance for the duration of a JNI call.
    void bind(JNIEnv* env, jobject javaDecoder) {
        env_ = env;
        javaDecoder_ = javaDecoder;
    }

    void unbind() {
        env_ = nullptr;
        javaDecoder_ = nullptr;
    }

    void releaseJavaRefs(JNIEnv* env);

    // Adjust base offset (e.g. for O(1) MP3 re-sync seek) without reallocating buffers.
    void resetOrigin(int32_t newBaseOffset);

    size_t read(void* dst, size_t bytesToRead);
    bool seekAbsolute(int64_t logicalOffset);
    bool seekRelative(int64_t delta);
    bool seekFromEnd(int64_t offsetFromEnd);

    int64_t tell() const { return logicalPos_; }
    int64_t size() const { return logicalSize_; }
    int32_t baseOffset() const { return baseOffset_; }
    bool hasIoError() const { return ioError_; }

private:
    bool flushLazySeek();
    size_t refillBuffer();
    size_t readFromChunkStore(void* dst, size_t bytesToRead);

    JNIEnv* env_ = nullptr;
    jobject javaDecoder_ = nullptr;
    jbyteArray javaReadBuf_ = nullptr;
    NativeChunkStore* chunkStore_ = nullptr;
    int32_t lastPrefetchChunk_ = -1;

    int32_t initialBaseOffset_ = 0;
    int32_t totalStreamSize_ = 0;
    int32_t baseOffset_ = 0;
    int64_t logicalSize_ = 0;
    int64_t logicalPos_ = 0;
    int64_t actualJavaPos_ = 0;  // relative to baseOffset_
    bool needsJavaSeek_ = false;
    bool ioError_ = false;

    uint8_t buf_[kBufferSize];
    size_t bufPos_ = 0;
    size_t bufLen_ = 0;
};

}  // namespace librespot

#endif  // LIBRESPOT_STREAM_READER_H
