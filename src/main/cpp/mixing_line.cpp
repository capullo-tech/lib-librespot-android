#include "mixing_line.h"
#include "pcm_convert.h"

#include <algorithm>
#include <cstring>

namespace librespot {

// --- NativeRingBuffer ---

void NativeRingBuffer::open() {
    std::lock_guard<std::mutex> lk(mu_);
    head_ = 0;
    tail_ = 0;
    closed_ = false;
    cvSpace_.notify_all();
    cvData_.notify_all();
}

bool NativeRingBuffer::write(const uint8_t* src, size_t len) {
    if (src == nullptr || len == 0) return true;

    size_t offset = 0;
    while (offset < len) {
        // Chunk writes larger than kCapacity into <= kCapacity pieces so awaitSpace never deadlocks.
        size_t chunk = std::min(len - offset, kCapacity);

        std::unique_lock<std::mutex> lk(mu_);
        if (!closed_ && (kCapacity - static_cast<size_t>(tail_ - head_)) < chunk) {
            waitingSpace_++;
            cvSpace_.wait(lk, [this, chunk]() {
                return closed_ || (kCapacity - static_cast<size_t>(tail_ - head_)) >= chunk;
            });
            waitingSpace_--;
        }
        if (closed_) return false;

        size_t writeIdx = static_cast<size_t>(tail_ & kMask);
        size_t first = std::min(chunk, kCapacity - writeIdx);
        memcpy(data_ + writeIdx, src + offset, first);
        if (chunk > first) {
            memcpy(data_, src + offset + first, chunk - first);
        }
        tail_ += chunk;
        offset += chunk;
        bool wakeReader = waitingData_ > 0;
        lk.unlock();
        if (wakeReader) cvData_.notify_one();
    }
    return true;
}

size_t NativeRingBuffer::readGainRamp(
        int16_t* dst, size_t bytes, float startGain, float endGain,
        int32_t frameSize, const std::atomic<bool>& enabledFlag) {
    if (dst == nullptr || bytes == 0) return 0;

    std::unique_lock<std::mutex> lk(mu_);
    if (!closed_ && enabledFlag.load(std::memory_order_acquire) &&
        static_cast<size_t>(tail_ - head_) < bytes) {
        waitingData_++;
        cvData_.wait(lk, [this, bytes, &enabledFlag]() {
            return closed_ || !enabledFlag.load(std::memory_order_acquire) ||
                   static_cast<size_t>(tail_ - head_) >= bytes;
        });
        waitingData_--;
    }
    if (closed_ || !enabledFlag.load(std::memory_order_acquire)) return 0;

    size_t readIdx = static_cast<size_t>(head_ & kMask);
    size_t first = std::min(bytes, kCapacity - readIdx);

    if (startGain == endGain) {
        if (startGain == 1.0f) {
            auto* outBytes = reinterpret_cast<uint8_t*>(dst);
            memcpy(outBytes, data_ + readIdx, first);
            if (bytes > first) {
                memcpy(outBytes + first, data_, bytes - first);
            }
        } else if ((readIdx & 1) == 0 && (first & 1) == 0) {
            // Aligned 16-bit segments: run SIMD gain directly from ring memory into dst (zero scratch copy).
            size_t firstSamples = first / 2;
            s16_apply_gain(reinterpret_cast<const int16_t*>(data_ + readIdx),
                           static_cast<int>(firstSamples), startGain, dst);
            if (bytes > first) {
                size_t secondSamples = (bytes - first) / 2;
                s16_apply_gain(reinterpret_cast<const int16_t*>(data_),
                               static_cast<int>(secondSamples), startGain, dst + firstSamples);
            }
        } else {
            auto* outBytes = reinterpret_cast<uint8_t*>(dst);
            memcpy(outBytes, data_ + readIdx, first);
            if (bytes > first) {
                memcpy(outBytes + first, data_, bytes - first);
            }
            s16_apply_gain(dst, static_cast<int>(bytes / 2), startGain, dst);
        }
    } else if (frameSize == 4 && (readIdx & 3) == 0 && (first & 3) == 0 && (bytes & 3) == 0) {
        // Stereo S16LE smooth per-frame ramp directly from ring memory (zero scratch copy).
        size_t totalFrames = bytes / 4;
        size_t firstFrames = first / 4;
        float midGain = startGain + (endGain - startGain) *
                (static_cast<float>(firstFrames) / static_cast<float>(totalFrames));
        s16_stereo_apply_gain_ramp(
                reinterpret_cast<const int16_t*>(data_ + readIdx),
                static_cast<int>(firstFrames), startGain, midGain, dst);
        if (bytes > first) {
            size_t secondFrames = (bytes - first) / 4;
            s16_stereo_apply_gain_ramp(
                    reinterpret_cast<const int16_t*>(data_),
                    static_cast<int>(secondFrames), midGain, endGain, dst + firstFrames * 2);
        }
    } else {
        auto* outBytes = reinterpret_cast<uint8_t*>(dst);
        memcpy(outBytes, data_ + readIdx, first);
        if (bytes > first) {
            memcpy(outBytes + first, data_, bytes - first);
        }
        if (frameSize == 4 && (bytes & 3) == 0) {
            s16_stereo_apply_gain_ramp(dst, static_cast<int>(bytes / 4), startGain, endGain, dst);
        } else {
            s16_apply_gain(dst, static_cast<int>(bytes / 2), endGain, dst);
        }
    }

    head_ += bytes;
    bool wakeWriter = waitingSpace_ > 0;
    lk.unlock();
    if (wakeWriter) cvSpace_.notify_one();
    return bytes;
}

size_t NativeRingBuffer::waitAvailable(size_t minBytes, const std::atomic<bool>& enabledFlag) {
    std::unique_lock<std::mutex> lk(mu_);
    if (!closed_ && enabledFlag.load(std::memory_order_acquire) &&
        static_cast<size_t>(tail_ - head_) < minBytes) {
        waitingData_++;
        cvData_.wait(lk, [this, minBytes, &enabledFlag]() {
            return closed_ || !enabledFlag.load(std::memory_order_acquire) ||
                   static_cast<size_t>(tail_ - head_) >= minBytes;
        });
        waitingData_--;
    }
    if (closed_ || !enabledFlag.load(std::memory_order_acquire)) return 0;
    return static_cast<size_t>(tail_ - head_);
}

size_t NativeRingBuffer::available() const {
    std::lock_guard<std::mutex> lk(mu_);
    if (closed_) return 0;
    return static_cast<size_t>(tail_ - head_);
}

size_t NativeRingBuffer::popRaw(uint8_t* dst, size_t bytes) {
    if (dst == nullptr || bytes == 0) return 0;

    std::unique_lock<std::mutex> lk(mu_);
    if (closed_) return 0;
    size_t avail = static_cast<size_t>(tail_ - head_);
    size_t toRead = std::min(bytes, avail);
    if (toRead == 0) return 0;

    size_t readIdx = static_cast<size_t>(head_ & kMask);
    size_t first = std::min(toRead, kCapacity - readIdx);
    memcpy(dst, data_ + readIdx, first);
    if (toRead > first) {
        memcpy(dst + first, data_, toRead - first);
    }
    head_ += toRead;
    bool wakeWriter = waitingSpace_ > 0;
    lk.unlock();
    if (wakeWriter) cvSpace_.notify_one();
    return toRead;
}

void NativeRingBuffer::notifyAll() {
    std::lock_guard<std::mutex> lk(mu_);
    cvSpace_.notify_all();
    cvData_.notify_all();
}

void NativeRingBuffer::empty() {
    std::lock_guard<std::mutex> lk(mu_);
    head_ = 0;
    tail_ = 0;
    cvSpace_.notify_all();
    cvData_.notify_all();
}

void NativeRingBuffer::close() {
    std::lock_guard<std::mutex> lk(mu_);
    closed_ = true;
    cvSpace_.notify_all();
    cvData_.notify_all();
}

// --- NativeMixingLine ---

void NativeMixingLine::openChannel(int ch) {
    if (!isValidChannel(ch)) return;
    enabled_[ch].store(false, std::memory_order_release);
    conversion_[ch].store(static_cast<int32_t>(ChannelConversion::NONE), std::memory_order_release);
    channelGain_[ch].store(1.0f, std::memory_order_release);
    channelGainReset_[ch].store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        resamplers_[ch].configure(0, 0);
    }
    channels_[ch].open();
}

void NativeMixingLine::setChannelEnabled(
        int ch, bool enabled, ChannelConversion conversion,
        int32_t inSampleRate, int32_t outSampleRate) {
    if (!isValidChannel(ch)) return;
    conversion_[ch].store(static_cast<int32_t>(conversion), std::memory_order_release);
    if (enabled && inSampleRate > 0 && outSampleRate > 0) {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        resamplers_[ch].configure(inSampleRate, outSampleRate);
    } else if (!enabled) {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        resamplers_[ch].reset();
    }
    enabled_[ch].store(enabled, std::memory_order_release);
    if (!enabled) {
        // Wake any consumer waiting on this channel without discarding buffered audio.
        channels_[ch].notifyAll();
    }
}

void NativeMixingLine::setChannelGain(int ch, float gain) {
    if (!isValidChannel(ch)) return;
    channelGain_[ch].store(gain, std::memory_order_release);
}

void NativeMixingLine::setGlobalGain(float gain) {
    globalGain_.store(gain, std::memory_order_release);
}

void NativeMixingLine::emptyChannel(int ch) {
    if (!isValidChannel(ch)) return;
    {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        resamplers_[ch].reset();
    }
    channels_[ch].empty();
}

void NativeMixingLine::clearChannel(int ch) {
    if (!isValidChannel(ch)) return;
    channelGain_[ch].store(1.0f, std::memory_order_release);
    channelGainReset_[ch].store(true, std::memory_order_release);
    enabled_[ch].store(false, std::memory_order_release);
    conversion_[ch].store(static_cast<int32_t>(ChannelConversion::NONE), std::memory_order_release);
    {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        resamplers_[ch].configure(0, 0);
    }
    channels_[ch].close();
}

bool NativeMixingLine::writeResampledStereo(int ch, const int16_t* stereoSrc, int32_t stereoFrames) {
    if (stereoFrames <= 0) return true;

    constexpr int32_t kOutChunkFrames = 1024;  // 4096 bytes stereo S16LE on stack
    alignas(16) int16_t outScratch[kOutChunkFrames * 2];

    int32_t inOffset = 0;
    while (inOffset < stereoFrames) {
        int32_t consumed = 0;
        int32_t produced = 0;
        {
            std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
            if (!resamplers_[ch].isActive()) {
                return channels_[ch].write(
                        reinterpret_cast<const uint8_t*>(stereoSrc + inOffset * 2),
                        static_cast<size_t>(stereoFrames - inOffset) * 4);
            }
            produced = resamplers_[ch].processStereo(
                    stereoSrc + inOffset * 2, stereoFrames - inOffset,
                    outScratch, kOutChunkFrames, &consumed);
        }
        inOffset += consumed;
        if (produced > 0) {
            if (!channels_[ch].write(reinterpret_cast<const uint8_t*>(outScratch),
                                     static_cast<size_t>(produced) * 4)) {
                return false;
            }
        }
        if (consumed == 0 && produced == 0) {
            break;
        }
    }
    return true;
}

bool NativeMixingLine::writeChannel(int ch, const uint8_t* src, size_t len) {
    if (!isValidChannel(ch) || src == nullptr || len == 0 || shutdown_.load(std::memory_order_acquire)) {
        return false;
    }

    auto conv = static_cast<ChannelConversion>(conversion_[ch].load(std::memory_order_acquire));
    bool needsResample = false;
    {
        std::lock_guard<std::mutex> rlk(resamplerMu_[ch]);
        needsResample = resamplers_[ch].isActive();
    }

    if (conv == ChannelConversion::NONE) {
        if (needsResample && (len & 3) == 0) {
            return writeResampledStereo(ch, reinterpret_cast<const int16_t*>(src),
                                        static_cast<int32_t>(len / 4));
        }
        return channels_[ch].write(src, len);
    }

    // Inline zero-allocation conversion into stack scratch blocks.
    constexpr size_t kScratchBytes = 4096;
    alignas(16) int16_t scratch[kScratchBytes / 2];

    if (conv == ChannelConversion::MONO_TO_STEREO_16) {
        const auto* in16 = reinterpret_cast<const int16_t*>(src);
        size_t totalMonoSamples = len / 2;
        size_t offset = 0;
        constexpr size_t kMaxMonoChunk = kScratchBytes / 4;  // produces kScratchBytes stereo
        while (offset < totalMonoSamples) {
            size_t n = std::min(totalMonoSamples - offset, kMaxMonoChunk);
            s16_mono_to_stereo(in16 + offset, static_cast<int>(n), scratch);
            bool ok = needsResample
                    ? writeResampledStereo(ch, scratch, static_cast<int32_t>(n))
                    : channels_[ch].write(reinterpret_cast<const uint8_t*>(scratch), n * 4);
            if (!ok) return false;
            offset += n;
        }
        return true;
    }

    if (conv == ChannelConversion::S8_TO_S16) {
        const auto* in8 = reinterpret_cast<const int8_t*>(src);
        size_t offset = 0;
        constexpr size_t kMaxChunk = kScratchBytes / 2;
        while (offset < len) {
            size_t n = std::min(len - offset, kMaxChunk);
            for (size_t i = 0; i < n; ++i) {
                scratch[i] = static_cast<int16_t>(static_cast<int32_t>(in8[offset + i]) << 8);
            }
            bool ok = (needsResample && (n & 1) == 0)
                    ? writeResampledStereo(ch, scratch, static_cast<int32_t>(n / 2))
                    : channels_[ch].write(reinterpret_cast<const uint8_t*>(scratch), n * 2);
            if (!ok) return false;
            offset += n;
        }
        return true;
    }

    if (conv == ChannelConversion::S8_MONO_TO_S16_STEREO) {
        const auto* in8 = reinterpret_cast<const int8_t*>(src);
        size_t offset = 0;
        constexpr size_t kMaxChunk = kScratchBytes / 4;
        while (offset < len) {
            size_t n = std::min(len - offset, kMaxChunk);
            for (size_t i = 0; i < n; ++i) {
                int16_t v = static_cast<int16_t>(static_cast<int32_t>(in8[offset + i]) << 8);
                scratch[i * 2] = v;
                scratch[i * 2 + 1] = v;
            }
            bool ok = needsResample
                    ? writeResampledStereo(ch, scratch, static_cast<int32_t>(n))
                    : channels_[ch].write(reinterpret_cast<const uint8_t*>(scratch), n * 4);
            if (!ok) return false;
            offset += n;
        }
        return true;
    }

    if (conv == ChannelConversion::S16_TO_S8) {
        const auto* in16 = reinterpret_cast<const int16_t*>(src);
        auto* out8 = reinterpret_cast<int8_t*>(scratch);
        size_t totalSamples = len / 2;
        size_t offset = 0;
        while (offset < totalSamples) {
            size_t n = std::min(totalSamples - offset, kScratchBytes);
            for (size_t i = 0; i < n; ++i) {
                out8[i] = static_cast<int8_t>(in16[offset + i] >> 8);
            }
            if (!channels_[ch].write(reinterpret_cast<const uint8_t*>(out8), n)) {
                return false;
            }
            offset += n;
        }
        return true;
    }

    return channels_[ch].write(src, len);
}

int32_t NativeMixingLine::readMixed(uint8_t* dst, size_t maxBytes, int32_t frameSize) {
    if (dst == nullptr || maxBytes == 0 || shutdown_.load(std::memory_order_acquire)) {
        return -1;
    }
    if (frameSize <= 0) frameSize = 4;

    std::lock_guard<std::mutex> readLk(readMu_);

    bool fe = enabled_[0].load(std::memory_order_acquire);
    bool se = enabled_[1].load(std::memory_order_acquire);
    float targetGg = globalGain_.load(std::memory_order_acquire);
    if (!globalGainInit_) {
        currentGlobalGain_ = targetGg;
        globalGainInit_ = true;
    }

    if (fe && se) {
        // Ensure both active crossfade channels have at least one frame available without busy-spinning.
        size_t a0 = channels_[0].available();
        if (a0 < static_cast<size_t>(frameSize)) {
            a0 = channels_[0].waitAvailable(static_cast<size_t>(frameSize), enabled_[0]);
            if (shutdown_.load(std::memory_order_acquire)) return -1;
            fe = enabled_[0].load(std::memory_order_acquire);
        }
        size_t a1 = channels_[1].available();
        if (fe && a1 < static_cast<size_t>(frameSize)) {
            a1 = channels_[1].waitAvailable(static_cast<size_t>(frameSize), enabled_[1]);
            if (shutdown_.load(std::memory_order_acquire)) return -1;
            se = enabled_[1].load(std::memory_order_acquire);
        }

        if (fe && se && a0 >= static_cast<size_t>(frameSize) && a1 >= static_cast<size_t>(frameSize)) {
            size_t willRead = std::min({a0, a1, maxBytes});
            willRead -= willRead % static_cast<size_t>(frameSize);
            if (willRead == 0) return 0;

            constexpr size_t kMixChunk = 4096;
            alignas(16) int16_t tmp0[kMixChunk / 2];
            alignas(16) int16_t tmp1[kMixChunk / 2];

            float targetFg = channelGain_[0].load(std::memory_order_acquire);
            float targetSg = channelGain_[1].load(std::memory_order_acquire);
            if (channelGainReset_[0].exchange(false, std::memory_order_acq_rel)) {
                currentChannelGain_[0] = targetFg;
            }
            if (channelGainReset_[1].exchange(false, std::memory_order_acq_rel)) {
                currentChannelGain_[1] = targetSg;
            }

            float startGa = currentGlobalGain_ * currentChannelGain_[0];
            float endGa = targetGg * targetFg;
            float startGb = currentGlobalGain_ * currentChannelGain_[1];
            float endGb = targetGg * targetSg;

            size_t done = 0;
            while (done < willRead) {
                size_t chunk = std::min(willRead - done, kMixChunk);
                size_t r0 = channels_[0].popRaw(reinterpret_cast<uint8_t*>(tmp0), chunk);
                size_t r1 = channels_[1].popRaw(reinterpret_cast<uint8_t*>(tmp1), chunk);
                size_t got = std::min(r0, r1);
                if (got == 0) break;

                float t0 = static_cast<float>(done) / static_cast<float>(willRead);
                float t1 = static_cast<float>(done + got) / static_cast<float>(willRead);
                float cStartGa = startGa + (endGa - startGa) * t0;
                float cEndGa = startGa + (endGa - startGa) * t1;
                float cStartGb = startGb + (endGb - startGb) * t0;
                float cEndGb = startGb + (endGb - startGb) * t1;

                if (frameSize == 4 && (got & 3) == 0) {
                    s16_stereo_merge_gain_ramp(
                            tmp0, tmp1, static_cast<int>(got / 4),
                            cStartGa, cEndGa, cStartGb, cEndGb,
                            reinterpret_cast<int16_t*>(dst + done));
                } else {
                    s16_merge_gain(tmp0, tmp1, static_cast<int>(got / 2), targetGg, targetFg, targetSg,
                                   reinterpret_cast<int16_t*>(dst + done));
                }
                done += got;
            }

            currentGlobalGain_ = targetGg;
            currentChannelGain_[0] = targetFg;
            currentChannelGain_[1] = targetSg;
            return static_cast<int32_t>(done);
        }
        // If one channel was disabled/cleared while waiting, fall through to single-channel path.
    }

    if (fe) {
        size_t aligned = maxBytes - (maxBytes % static_cast<size_t>(frameSize));
        float targetFg = channelGain_[0].load(std::memory_order_acquire);
        if (channelGainReset_[0].exchange(false, std::memory_order_acq_rel)) {
            currentChannelGain_[0] = targetFg;
        }
        float startGain = currentGlobalGain_ * currentChannelGain_[0];
        float endGain = targetGg * targetFg;
        size_t got = channels_[0].readGainRamp(
                reinterpret_cast<int16_t*>(dst), aligned, startGain, endGain, frameSize, enabled_[0]);
        if (got > 0) {
            currentGlobalGain_ = targetGg;
            currentChannelGain_[0] = targetFg;
        }
        return static_cast<int32_t>(got);
    }

    if (se) {
        size_t aligned = maxBytes - (maxBytes % static_cast<size_t>(frameSize));
        float targetSg = channelGain_[1].load(std::memory_order_acquire);
        if (channelGainReset_[1].exchange(false, std::memory_order_acq_rel)) {
            currentChannelGain_[1] = targetSg;
        }
        float startGain = currentGlobalGain_ * currentChannelGain_[1];
        float endGain = targetGg * targetSg;
        size_t got = channels_[1].readGainRamp(
                reinterpret_cast<int16_t*>(dst), aligned, startGain, endGain, frameSize, enabled_[1]);
        if (got > 0) {
            currentGlobalGain_ = targetGg;
            currentChannelGain_[1] = targetSg;
        }
        return static_cast<int32_t>(got);
    }

    return 0;
}

void NativeMixingLine::shutdown() {
    shutdown_.store(true, std::memory_order_release);
    enabled_[0].store(false, std::memory_order_release);
    enabled_[1].store(false, std::memory_order_release);
    channels_[0].close();
    channels_[1].close();
}

}  // namespace librespot
