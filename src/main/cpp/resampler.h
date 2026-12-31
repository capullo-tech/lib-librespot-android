#ifndef LIBRESPOT_RESAMPLER_H
#define LIBRESPOT_RESAMPLER_H

#include <cstddef>
#include <cstdint>

namespace librespot {

// High-quality, zero-steady-state-allocation windowed-sinc polyphase FIR resampler for
// interleaved S16LE stereo PCM. Supports arbitrary sample-rate ratios (e.g., 48000 -> 44100,
// 96000 -> 44100, 44100 -> 48000, 24000 -> 44100) with NEON / SSE2 SIMD acceleration and
// automatic anti-aliasing cutoff scaling when downsampling.
class NativeResampler {
public:
    static constexpr int32_t kTaps = 16;          // Exact multiple of 4 for NEON/SSE2 SIMD
    static constexpr int32_t kPhases = 256;       // Sub-sample phase resolution (+ linear interp)
    static constexpr int32_t kHalfTaps = kTaps / 2;

    NativeResampler();
    ~NativeResampler() = default;

    NativeResampler(const NativeResampler&) = delete;
    NativeResampler& operator=(const NativeResampler&) = delete;

    // Configure input and output sample rates (Hz). If inRate == outRate or invalid, deactivates.
    void configure(int32_t inRate, int32_t outRate);

    // Clear filter history and fractional phase (call on seek / channel reopen / clear).
    void reset();

    bool isActive() const { return active_; }
    int32_t inRate() const { return inRate_; }
    int32_t outRate() const { return outRate_; }

    // Resample interleaved stereo S16LE frames from `inStereo` (inFrames frames) into
    // `outStereo` (up to maxOutFrames frames).
    // Writes the number of input frames consumed into *outConsumedFrames and returns the
    // number of output stereo frames produced.
    // Call in a loop advancing input by *outConsumedFrames until all input is consumed.
    int32_t processStereo(
            const int16_t* inStereo, int32_t inFrames,
            int16_t* outStereo, int32_t maxOutFrames,
            int32_t* outConsumedFrames);

private:
    void buildFilterTable(double cutoffRatio);
    void convolveStereoFrame(const float* histL, const float* histR,
                             int32_t phaseIdx, float frac,
                             float* outL, float* outR) const;

    bool active_ = false;
    int32_t inRate_ = 0;
    int32_t outRate_ = 0;
    double builtCutoff_ = -1.0;

    // 32.32 fixed-point phase accumulator (integer part = input frame index relative to history).
    uint64_t phaseStep_ = 0;   // (inRate << 32) / outRate
    uint64_t phaseFrac_ = 0;   // fractional offset in [0, 1<<32)
    int32_t skipInputFrames_ = 0;

    // Planar float sliding history window (last kTaps input frames) for contiguous SIMD loads.
    alignas(16) float histL_[kTaps]{};
    alignas(16) float histR_[kTaps]{};

    // Polyphase filter bank: (kPhases + 1) x kTaps (extra phase = kPhases wraps cleanly for lerp).
    alignas(16) float table_[kPhases + 1][kTaps]{};
};

}  // namespace librespot

#endif  // LIBRESPOT_RESAMPLER_H
