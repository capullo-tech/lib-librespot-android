#ifndef LIBRESPOT_MIXING_LINE_H
#define LIBRESPOT_MIXING_LINE_H

#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <mutex>

#include "resampler.h"

namespace librespot {

// Power-of-2 blocking ring buffer with two-segment memcpy and zero-copy SIMD reads.
class NativeRingBuffer {
public:
    // 16 KB per channel (power of 2, 2x Java CircularBuffer's 8 KB for smoother pacing).
    static constexpr size_t kCapacity = 16 * 1024;
    static constexpr size_t kMask = kCapacity - 1;

    NativeRingBuffer() = default;
    ~NativeRingBuffer() = default;

    NativeRingBuffer(const NativeRingBuffer&) = delete;
    NativeRingBuffer& operator=(const NativeRingBuffer&) = delete;

    // Reset and mark open for reuse when a channel is re-acquired.
    void open();

    // Block until space is available or closed; copies src into ring via 1-2 memcpy calls.
    // Returns false if closed before writing.
    bool write(const uint8_t* src, size_t len);

    // Block until `bytes` are available, disabled, or closed; reads & applies SIMD gain
    // (with optional per-frame linear ramp from startGain -> endGain) into dst.
    // Returns bytes read (0 if disabled/closed).
    size_t readGainRamp(int16_t* dst, size_t bytes, float startGain, float endGain,
                        int32_t frameSize, const std::atomic<bool>& enabledFlag);

    // Wait until at least `minBytes` are available, disabled, or closed.
    size_t waitAvailable(size_t minBytes, const std::atomic<bool>& enabledFlag);

    // Non-blocking peek of available bytes.
    size_t available() const;

    // Pop exactly `bytes` into dst (caller must ensure available() >= bytes).
    size_t popRaw(uint8_t* dst, size_t bytes);

    void notifyAll();
    void empty();
    void close();

private:
    mutable std::mutex mu_;
    std::condition_variable cvSpace_;
    std::condition_variable cvData_;

    uint8_t data_[kCapacity];
    uint64_t head_ = 0;
    uint64_t tail_ = 0;
    uint32_t waitingSpace_ = 0;
    uint32_t waitingData_ = 0;
    bool closed_ = true;
};

// Format conversion applied inline on write (eliminates StreamConverter allocations).
enum class ChannelConversion : int32_t {
    NONE = 0,
    MONO_TO_STEREO_16 = 1,
    S8_TO_S16 = 2,
    S8_MONO_TO_S16_STEREO = 3,
    S16_TO_S8 = 4,
};

// Dual-channel native mixing line backing MixingLine.java with per-channel SIMD
// polyphase sample-rate conversion, per-frame smooth gain ramping, and soft-knee
// crossfade peak limiting.
class NativeMixingLine {
public:
    NativeMixingLine() = default;
    ~NativeMixingLine() = default;

    NativeMixingLine(const NativeMixingLine&) = delete;
    NativeMixingLine& operator=(const NativeMixingLine&) = delete;

    void openChannel(int ch);
    void setChannelEnabled(int ch, bool enabled, ChannelConversion conversion,
                           int32_t inSampleRate = 0, int32_t outSampleRate = 0);
    void setChannelGain(int ch, float gain);
    void setGlobalGain(float gain);

    void emptyChannel(int ch);
    void clearChannel(int ch);

    // Write PCM bytes into channel (0 or 1), applying inline format & sample-rate conversion if configured.
    bool writeChannel(int ch, const uint8_t* src, size_t len);

    // Read up to `maxBytes` (aligned to `frameSize`) of mixed S16LE PCM into `dst`.
    // Returns bytes written, 0 if no channel enabled, or -1 if shutdown.
    int32_t readMixed(uint8_t* dst, size_t maxBytes, int32_t frameSize);

    // Wake all blocked readers/writers prior to destruction.
    void shutdown();

private:
    bool isValidChannel(int ch) const { return ch == 0 || ch == 1; }
    bool writeResampledStereo(int ch, const int16_t* stereoSrc, int32_t stereoFrames);

    NativeRingBuffer channels_[2];
    NativeResampler resamplers_[2];
    std::mutex resamplerMu_[2];

    std::atomic<bool> enabled_[2]{ {false}, {false} };
    std::atomic<int32_t> conversion_[2]{ {0}, {0} };
    std::atomic<float> channelGain_[2]{ {1.0f}, {1.0f} };
    std::atomic<bool> channelGainReset_[2]{ {true}, {true} };
    std::atomic<float> globalGain_{1.0f};
    std::atomic<bool> shutdown_{false};

    // Smoothed gain state (only touched under readMu_)
    std::mutex readMu_;
    float currentChannelGain_[2]{ 1.0f, 1.0f };
    float currentGlobalGain_ = 1.0f;
    bool globalGainInit_ = false;
};

}  // namespace librespot

#endif  // LIBRESPOT_MIXING_LINE_H
