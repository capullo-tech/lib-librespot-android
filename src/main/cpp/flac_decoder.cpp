#include "native_decoder.h"
#include "pcm_convert.h"

#define DR_FLAC_NO_STDIO
#include "dr_flac.h"

#include <algorithm>

namespace librespot {

namespace {

constexpr int32_t kScratchFrames = 2048;
constexpr int32_t kMaxChannels = 8;

class NativeFlacDecoderImpl final : public NativeDecoder {
public:
    NativeFlacDecoderImpl(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                          float normalizationFactor, int32_t durationMs)
            : NativeDecoder(env, baseOffset, totalStreamSize, normalizationFactor, durationMs) {}

    ~NativeFlacDecoderImpl() override {
        destroyFlac();
    }

    bool open(JNIEnv* env, jobject javaDecoder) override {
        if (!reader_.isValid()) return false;
        reader_.bind(env, javaDecoder);

        flac_ = drflac_open(onRead, onSeek, onTell, &reader_, nullptr);
        if (flac_ == nullptr) {
            reader_.unbind();
            return false;
        }

        if (flac_->sampleRate == 0 || flac_->channels == 0 || flac_->channels > kMaxChannels) {
            destroyFlac();
            reader_.unbind();
            return false;
        }

        sampleRate_ = static_cast<int32_t>(flac_->sampleRate);
        channels_ = static_cast<int32_t>(flac_->channels);
        currentPcmFrame_ = 0;

        reader_.unbind();
        return true;
    }

    int32_t decode(JNIEnv* env, jobject javaDecoder, int16_t* outPcm, int32_t maxFrames) override {
        if (flac_ == nullptr || maxFrames <= 0) return 0;

        reader_.bind(env, javaDecoder);

        int32_t want = std::min(maxFrames, kScratchFrames);
        int32_t decoded = static_cast<int32_t>(
                drflac_read_pcm_frames_s32(flac_, static_cast<drflac_uint64>(want), s32Scratch_));
        if (decoded > 0) {
            s32_to_s16_normalized(s32Scratch_, decoded * channels_, normalizationFactor_, outPcm);
            currentPcmFrame_ += decoded;
        }

        reader_.unbind();
        if (reader_.hasIoError() && decoded == 0) {
            return -1;
        }
        return decoded;
    }

    bool seekMs(JNIEnv* env, jobject javaDecoder, int32_t positionMs) override {
        if (flac_ == nullptr) return false;
        if (positionMs < 0) positionMs = 0;

        reader_.bind(env, javaDecoder);
        int64_t targetFrame = (static_cast<int64_t>(positionMs) * sampleRate_) / 1000LL;
        if (flac_->totalPCMFrameCount > 0 &&
            static_cast<drflac_uint64>(targetFrame) >= flac_->totalPCMFrameCount) {
            targetFrame = static_cast<int64_t>(flac_->totalPCMFrameCount - 1);
        }

        bool ok = drflac_seek_to_pcm_frame(flac_, static_cast<drflac_uint64>(targetFrame)) != DRFLAC_FALSE;
        if (ok) {
            currentPcmFrame_ = targetFrame;
        }
        reader_.unbind();
        return ok;
    }

    void close(JNIEnv* env) override {
        destroyFlac();
        NativeDecoder::close(env);
    }

private:
    static size_t onRead(void* pUserData, void* pBufferOut, size_t bytesToRead) {
        return static_cast<StreamReader*>(pUserData)->read(pBufferOut, bytesToRead);
    }

    static drflac_bool32 onSeek(void* pUserData, int offset, drflac_seek_origin origin) {
        auto* reader = static_cast<StreamReader*>(pUserData);
        if (origin == DRFLAC_SEEK_SET) {
            return reader->seekAbsolute(offset) ? DRFLAC_TRUE : DRFLAC_FALSE;
        }
        if (origin == DRFLAC_SEEK_CUR) {
            return reader->seekRelative(offset) ? DRFLAC_TRUE : DRFLAC_FALSE;
        }
        if (origin == DRFLAC_SEEK_END) {
            // StreamReader uses lazy seek: DRFLAC_SEEK_END(0) + onTell() returns
            // exact logicalSize without forcing an EOF CDN chunk fetch.
            return reader->seekFromEnd(offset) ? DRFLAC_TRUE : DRFLAC_FALSE;
        }
        return DRFLAC_FALSE;
    }

    static drflac_bool32 onTell(void* pUserData, drflac_int64* pCursor) {
        *pCursor = static_cast<StreamReader*>(pUserData)->tell();
        return DRFLAC_TRUE;
    }

    void destroyFlac() {
        if (flac_ != nullptr) {
            drflac_close(flac_);
            flac_ = nullptr;
        }
    }

    drflac* flac_ = nullptr;
    int32_t s32Scratch_[kScratchFrames * kMaxChannels];
};

}  // namespace

NativeDecoder* createFlacDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                 float normalizationFactor, int32_t durationMs) {
    return new NativeFlacDecoderImpl(env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
}

}  // namespace librespot
