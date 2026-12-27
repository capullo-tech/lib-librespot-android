#include "native_decoder.h"
#include "pcm_convert.h"

#define DR_MP3_NO_STDIO
#include "dr_mp3.h"

#include <algorithm>
#include <cstring>

namespace librespot {

namespace {

constexpr int32_t kScratchFrames = 2048;
constexpr int32_t kMaxChannels = 2;

class NativeMp3DecoderImpl final : public NativeDecoder {
public:
    NativeMp3DecoderImpl(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                         float normalizationFactor, int32_t durationMs)
            : NativeDecoder(env, baseOffset, totalStreamSize, normalizationFactor, durationMs),
              initialBaseOffset_(baseOffset),
              totalStreamSize_(totalStreamSize) {}

    ~NativeMp3DecoderImpl() override {
        destroyMp3();
    }

    bool open(JNIEnv* env, jobject javaDecoder) override {
        if (!reader_.isValid()) return false;
        reader_.bind(env, javaDecoder);

        if (!drmp3_init(&mp3_, onRead, onSeek, onTell, nullptr, &reader_, nullptr)) {
            reader_.unbind();
            return false;
        }
        initialized_ = true;

        if (mp3_.sampleRate == 0 || mp3_.channels == 0 || mp3_.channels > kMaxChannels) {
            destroyMp3();
            reader_.unbind();
            return false;
        }

        sampleRate_ = static_cast<int32_t>(mp3_.sampleRate);
        channels_ = static_cast<int32_t>(mp3_.channels);
        scale_ = 32767.0f * normalizationFactor_;
        // dr_mp3 stores the offset of the first MP3 frame (past ID3v2) in streamStartOffset.
        dataStartAbs_ = initialBaseOffset_ + static_cast<int32_t>(mp3_.streamStartOffset);
        currentPcmFrame_ = 0;

        reader_.unbind();
        return true;
    }

    int32_t decode(JNIEnv* env, jobject javaDecoder, int16_t* outPcm, int32_t maxFrames) override {
        if (!initialized_ || maxFrames <= 0) return 0;

        reader_.bind(env, javaDecoder);

        int32_t decoded;
        if (normalizationFactor_ == 1.0f) {
            decoded = static_cast<int32_t>(
                    drmp3_read_pcm_frames_s16(&mp3_, static_cast<drmp3_uint64>(maxFrames), outPcm));
        } else {
            int32_t want = std::min(maxFrames, kScratchFrames);
            decoded = static_cast<int32_t>(
                    drmp3_read_pcm_frames_f32(&mp3_, static_cast<drmp3_uint64>(want), floatScratch_));
            if (decoded > 0) {
                float_interleaved_to_s16(floatScratch_, decoded * channels_, scale_, outPcm);
            }
        }

        if (decoded > 0) {
            currentPcmFrame_ += decoded;
        }

        reader_.unbind();
        if (reader_.hasIoError() && decoded == 0) {
            return -1;
        }
        return decoded;
    }

    bool seekMs(JNIEnv* env, jobject javaDecoder, int32_t positionMs) override {
        if (!initialized_) return false;
        if (positionMs < 0) positionMs = 0;

        reader_.bind(env, javaDecoder);
        const int64_t targetFrame = (static_cast<int64_t>(positionMs) * sampleRate_) / 1000LL;

        if (positionMs == 0) {
            if (reader_.baseOffset() != initialBaseOffset_) {
                destroyMp3();
                reader_.resetOrigin(initialBaseOffset_);
                initialized_ = drmp3_init(&mp3_, onRead, onSeek, onTell, nullptr, &reader_, nullptr) != DRMP3_FALSE;
            } else {
                drmp3_seek_to_pcm_frame(&mp3_, 0);
            }
            currentPcmFrame_ = 0;
            reader_.unbind();
            return initialized_;
        }

        // O(1) streaming-friendly seek: estimate byte offset from duration and re-sync dr_mp3
        // at the target frame boundary without scanning intermediate CDN chunks.
        int32_t audioBytes = totalStreamSize_ - dataStartAbs_;
        if (durationMs_ > 0 && audioBytes > 0) {
            double ratio = static_cast<double>(positionMs) / static_cast<double>(durationMs_);
            if (ratio < 0.0) ratio = 0.0;
            if (ratio > 0.995) ratio = 0.995;

            int32_t targetAbs = dataStartAbs_ + static_cast<int32_t>(ratio * static_cast<double>(audioBytes));
            destroyMp3();
            reader_.resetOrigin(targetAbs);
            initialized_ = drmp3_init(&mp3_, onRead, onSeek, onTell, nullptr, &reader_, nullptr) != DRMP3_FALSE;
            if (!initialized_) {
                // Fallback to stream start if target was too close to EOF.
                reader_.resetOrigin(initialBaseOffset_);
                initialized_ = drmp3_init(&mp3_, onRead, onSeek, onTell, nullptr, &reader_, nullptr) != DRMP3_FALSE;
                currentPcmFrame_ = 0;
                reader_.unbind();
                return false;
            }
            currentPcmFrame_ = targetFrame;
            reader_.unbind();
            return true;
        }

        // Unknown duration fallback: exact frame walk.
        bool ok = drmp3_seek_to_pcm_frame(&mp3_, static_cast<drmp3_uint64>(targetFrame)) != DRMP3_FALSE;
        if (ok) {
            currentPcmFrame_ = targetFrame;
        }
        reader_.unbind();
        return ok;
    }

    void close(JNIEnv* env) override {
        destroyMp3();
        NativeDecoder::close(env);
    }

private:
    static size_t onRead(void* pUserData, void* pBufferOut, size_t bytesToRead) {
        return static_cast<StreamReader*>(pUserData)->read(pBufferOut, bytesToRead);
    }

    static drmp3_bool32 onSeek(void* pUserData, int offset, drmp3_seek_origin origin) {
        auto* reader = static_cast<StreamReader*>(pUserData);
        if (origin == DRMP3_SEEK_SET) {
            return reader->seekAbsolute(offset) ? DRMP3_TRUE : DRMP3_FALSE;
        }
        if (origin == DRMP3_SEEK_CUR) {
            return reader->seekRelative(offset) ? DRMP3_TRUE : DRMP3_FALSE;
        }
        // Reject DRMP3_SEEK_END so drmp3_init skips trailing ID3v1/APE tag scans
        // that would otherwise force an EOF CDN chunk fetch on track open.
        return DRMP3_FALSE;
    }

    static drmp3_bool32 onTell(void* pUserData, drmp3_int64* pCursor) {
        *pCursor = static_cast<StreamReader*>(pUserData)->tell();
        return DRMP3_TRUE;
    }

    void destroyMp3() {
        if (initialized_) {
            drmp3_uninit(&mp3_);
            initialized_ = false;
        }
    }

    drmp3 mp3_{};
    bool initialized_ = false;
    int32_t initialBaseOffset_ = 0;
    int32_t totalStreamSize_ = 0;
    int32_t dataStartAbs_ = 0;
    float scale_ = 32767.0f;
    float floatScratch_[kScratchFrames * kMaxChannels];
};

}  // namespace

NativeDecoder* createMp3Decoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                float normalizationFactor, int32_t durationMs) {
    return new NativeMp3DecoderImpl(env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
}

}  // namespace librespot
