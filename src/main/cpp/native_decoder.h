#ifndef LIBRESPOT_NATIVE_DECODER_H
#define LIBRESPOT_NATIVE_DECODER_H

#include <jni.h>
#include <stdint.h>

#include "stream_reader.h"

namespace librespot {

enum class CodecType : int32_t {
    VORBIS = 0,
    MP3 = 1,
    FLAC = 2,
    AAC = 3,
};

class NativeDecoder {
public:
    NativeDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                  float normalizationFactor, int32_t durationMs)
            : reader_(env, baseOffset, totalStreamSize),
              normalizationFactor_(normalizationFactor),
              durationMs_(durationMs) {}

    virtual ~NativeDecoder() = default;

    void attachChunkStore(NativeChunkStore* store) {
        reader_.attachChunkStore(store);
    }

    virtual bool open(JNIEnv* env, jobject javaDecoder) = 0;

    // Decode up to maxFrames stereo/mono S16LE frames into outPcm.
    // Returns >0 frames decoded, 0 on clean EOF, <0 on fatal decode error.
    virtual int32_t decode(JNIEnv* env, jobject javaDecoder, int16_t* outPcm, int32_t maxFrames) = 0;

    virtual bool seekMs(JNIEnv* env, jobject javaDecoder, int32_t positionMs) = 0;

    virtual void close(JNIEnv* env) {
        reader_.releaseJavaRefs(env);
    }

    int32_t sampleRate() const { return sampleRate_; }
    int32_t channels() const { return channels_; }
    int64_t currentPcmFrame() const { return currentPcmFrame_; }

    int32_t currentTimeMs() const {
        if (sampleRate_ <= 0 || currentPcmFrame_ <= 0) return 0;
        return static_cast<int32_t>((currentPcmFrame_ * 1000LL) / sampleRate_);
    }

protected:
    StreamReader reader_;
    float normalizationFactor_ = 1.0f;
    int32_t durationMs_ = 0;
    int32_t sampleRate_ = 0;
    int32_t channels_ = 0;
    int64_t currentPcmFrame_ = 0;
};

NativeDecoder* createVorbisDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                   float normalizationFactor, int32_t durationMs);
NativeDecoder* createMp3Decoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                float normalizationFactor, int32_t durationMs);
NativeDecoder* createFlacDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                 float normalizationFactor, int32_t durationMs);
NativeDecoder* createAacDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                float normalizationFactor, int32_t durationMs);

}  // namespace librespot

#endif  // LIBRESPOT_NATIVE_DECODER_H
