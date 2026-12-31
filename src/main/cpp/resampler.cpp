#include "resampler.h"
#include "pcm_convert.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace librespot {

namespace {

constexpr double kPi = 3.14159265358979323846;

// Zeroth-order modified Bessel function of the first kind I0(x) for Kaiser window generation.
double besselI0(double x) {
    double sum = 1.0;
    double term = 1.0;
    double halfX = x * 0.5;
    for (int k = 1; k <= 25; ++k) {
        term *= (halfX / static_cast<double>(k));
        double sq = term * term;
        sum += sq;
        if (sq < 1e-15 * sum) break;
    }
    return sum;
}

}  // namespace

NativeResampler::NativeResampler() {
    reset();
}

void NativeResampler::configure(int32_t inRate, int32_t outRate) {
    if (inRate <= 0 || outRate <= 0 || inRate == outRate) {
        active_ = false;
        inRate_ = inRate;
        outRate_ = outRate;
        reset();
        return;
    }

    bool ratesChanged = (inRate_ != inRate) || (outRate_ != outRate) || !active_;
    inRate_ = inRate;
    outRate_ = outRate;
    active_ = true;

    // 32.32 fixed-point step: input frames advanced per 1 output frame.
    phaseStep_ = (static_cast<uint64_t>(inRate) << 32) / static_cast<uint64_t>(outRate);

    // Anti-aliasing cutoff: 0.94 * Nyquist of the lower rate (prevents aliasing on downsampling).
    double ratio = static_cast<double>(outRate) / static_cast<double>(inRate);
    double cutoff = ratio < 1.0 ? (0.94 * ratio) : 0.94;
    if (std::fabs(cutoff - builtCutoff_) > 1e-6) {
        buildFilterTable(cutoff);
        builtCutoff_ = cutoff;
    }

    if (ratesChanged) {
        reset();
    }
}

void NativeResampler::reset() {
    memset(histL_, 0, sizeof(histL_));
    memset(histR_, 0, sizeof(histR_));
    phaseFrac_ = 0;
    skipInputFrames_ = 0;
}

void NativeResampler::buildFilterTable(double cutoffRatio) {
    // Kaiser beta = 6.5 gives ~68-75 dB stopband attenuation with 16 taps and sharp transition.
    constexpr double kBeta = 6.5;
    const double invI0Beta = 1.0 / besselI0(kBeta);
    const double halfSpan = static_cast<double>(kHalfTaps);

    for (int32_t p = 0; p <= kPhases; ++p) {
        // Sub-sample offset f in [0, 1] between hist[kHalfTaps - 1] and hist[kHalfTaps].
        double f = static_cast<double>(p) / static_cast<double>(kPhases);
        double sum = 0.0;
        double coeffs[kTaps];

        for (int32_t t = 0; t < kTaps; ++t) {
            // Distance from sample t to fractional position (kHalfTaps - 1 + f)
            double x = static_cast<double>(t) - (static_cast<double>(kHalfTaps - 1) + f);
            double arg = x * cutoffRatio;
            double sinc;
            if (std::fabs(arg) < 1e-9) {
                sinc = 1.0;
            } else {
                sinc = std::sin(kPi * arg) / (kPi * arg);
            }

            // Kaiser window over [-halfSpan, +halfSpan]
            double norm = x / halfSpan;
            double w = 0.0;
            if (std::fabs(norm) < 1.0) {
                w = besselI0(kBeta * std::sqrt(1.0 - norm * norm)) * invI0Beta;
            }
            coeffs[t] = sinc * w;
            sum += coeffs[t];
        }

        // Normalize each phase bank to unity DC gain to eliminate passband ripple / DC drift.
        double invSum = (std::fabs(sum) > 1e-9) ? (1.0 / sum) : 1.0;
        for (int32_t t = 0; t < kTaps; ++t) {
            table_[p][t] = static_cast<float>(coeffs[t] * invSum);
        }
    }
}

void NativeResampler::convolveStereoFrame(
        const float* histL, const float* histR,
        int32_t phaseIdx, float frac,
        float* outL, float* outR) const {
    const float* c0 = table_[phaseIdx];
    const float* c1 = table_[phaseIdx + 1];

#if defined(LIBRESPOT_USE_NEON)
    const float32x4_t vfrac = vdupq_n_f32(frac);
    float32x4_t accL = vdupq_n_f32(0.0f);
    float32x4_t accR = vdupq_n_f32(0.0f);
    for (int t = 0; t < kTaps; t += 4) {
        float32x4_t k0 = vld1q_f32(c0 + t);
        float32x4_t k1 = vld1q_f32(c1 + t);
        float32x4_t w = vmlaq_f32(k0, vsubq_f32(k1, k0), vfrac);
        accL = vmlaq_f32(accL, vld1q_f32(histL + t), w);
        accR = vmlaq_f32(accR, vld1q_f32(histR + t), w);
    }
#if defined(__aarch64__)
    *outL = vaddvq_f32(accL);
    *outR = vaddvq_f32(accR);
#else
    float32x2_t sumL = vadd_f32(vget_low_f32(accL), vget_high_f32(accL));
    float32x2_t sumR = vadd_f32(vget_low_f32(accR), vget_high_f32(accR));
    sumL = vpadd_f32(sumL, sumL);
    sumR = vpadd_f32(sumR, sumR);
    *outL = vget_lane_f32(sumL, 0);
    *outR = vget_lane_f32(sumR, 0);
#endif
#elif defined(LIBRESPOT_USE_SSE2)
    const __m128 vfrac = _mm_set1_ps(frac);
    __m128 accL = _mm_setzero_ps();
    __m128 accR = _mm_setzero_ps();
    for (int t = 0; t < kTaps; t += 4) {
        __m128 k0 = _mm_load_ps(c0 + t);
        __m128 k1 = _mm_load_ps(c1 + t);
        __m128 w = _mm_add_ps(k0, _mm_mul_ps(_mm_sub_ps(k1, k0), vfrac));
        accL = _mm_add_ps(accL, _mm_mul_ps(_mm_loadu_ps(histL + t), w));
        accR = _mm_add_ps(accR, _mm_mul_ps(_mm_loadu_ps(histR + t), w));
    }
    // Horizontal sum of 4 floats in SSE2
    __m128 shufL = _mm_shuffle_ps(accL, accL, _MM_SHUFFLE(2, 3, 0, 1));
    __m128 sumsL = _mm_add_ps(accL, shufL);
    shufL = _mm_movehl_ps(shufL, sumsL);
    sumsL = _mm_add_ss(sumsL, shufL);
    *outL = _mm_cvtss_f32(sumsL);

    __m128 shufR = _mm_shuffle_ps(accR, accR, _MM_SHUFFLE(2, 3, 0, 1));
    __m128 sumsR = _mm_add_ps(accR, shufR);
    shufR = _mm_movehl_ps(shufR, sumsR);
    sumsR = _mm_add_ss(sumsR, shufR);
    *outR = _mm_cvtss_f32(sumsR);
#else
    float sumL = 0.0f;
    float sumR = 0.0f;
    for (int t = 0; t < kTaps; ++t) {
        float w = c0[t] + (c1[t] - c0[t]) * frac;
        sumL += histL[t] * w;
        sumR += histR[t] * w;
    }
    *outL = sumL;
    *outR = sumR;
#endif
}

int32_t NativeResampler::processStereo(
        const int16_t* inStereo, int32_t inFrames,
        int16_t* outStereo, int32_t maxOutFrames,
        int32_t* outConsumedFrames) {
    if (!active_ || inStereo == nullptr || outStereo == nullptr ||
        inFrames <= 0 || maxOutFrames <= 0) {
        if (outConsumedFrames != nullptr) *outConsumedFrames = 0;
        return 0;
    }

    // Build a stack-resident planar block: [hist(kTaps) | input chunk(<= kBlockFrames)].
    constexpr int32_t kBlockFrames = 512;
    alignas(16) float bufL[kTaps + kBlockFrames];
    alignas(16) float bufR[kTaps + kBlockFrames];

    int32_t inPos = 0;
    int32_t outPos = 0;

    while (inPos < inFrames && outPos < maxOutFrames) {
        int32_t take = std::min(inFrames - inPos, kBlockFrames);

        // Prepend sliding history
        memcpy(bufL, histL_, sizeof(histL_));
        memcpy(bufR, histR_, sizeof(histR_));

        // Deinterleave S16LE stereo into planar float
        const int16_t* src = inStereo + inPos * 2;
        for (int32_t i = 0; i < take; ++i) {
            bufL[kTaps + i] = static_cast<float>(src[i * 2]);
            bufR[kTaps + i] = static_cast<float>(src[i * 2 + 1]);
        }

        // Produce output frames while our filter window [cur, cur + kTaps) fits in [0, kTaps + take).
        int32_t cur = skipInputFrames_;
        while (cur < take && outPos < maxOutFrames) {
            // Top 8 bits of 32-bit fractional phase select polyphase bank; next 24 bits interpolate.
            uint32_t frac32 = static_cast<uint32_t>(phaseFrac_ & 0xFFFFFFFFULL);
            int32_t phaseIdx = static_cast<int32_t>(frac32 >> 24);  // 0..255
            float subFrac = static_cast<float>(frac32 & 0x00FFFFFFu) * (1.0f / 16777216.0f);

            float outL = 0.0f;
            float outR = 0.0f;
            convolveStereoFrame(bufL + cur, bufR + cur, phaseIdx, subFrac, &outL, &outR);
            outStereo[outPos * 2] = float_to_s16_scalar(outL);
            outStereo[outPos * 2 + 1] = float_to_s16_scalar(outR);
            outPos++;

            uint64_t nextPhase = phaseFrac_ + phaseStep_;
            int32_t adv = static_cast<int32_t>(nextPhase >> 32);
            phaseFrac_ = nextPhase & 0xFFFFFFFFULL;
            cur += adv;
        }

        int32_t consumed;
        if (cur >= take) {
            // Consumed the entire chunk; carry any leftover integer skip into the next chunk.
            consumed = take;
            skipInputFrames_ = cur - take;
        } else {
            // Hit maxOutFrames before exhausting `take`; advance only up to `cur` so no frames drop!
            consumed = cur;
            skipInputFrames_ = 0;
        }

        // Update sliding history with the last kTaps frames up to `kTaps + consumed`.
        if (consumed > 0) {
            memcpy(histL_, bufL + consumed, sizeof(histL_));
            memcpy(histR_, bufR + consumed, sizeof(histR_));
            inPos += consumed;
        }
        if (outPos >= maxOutFrames) break;
    }

    if (outConsumedFrames != nullptr) {
        *outConsumedFrames = inPos;
    }
    return outPos;
}

}  // namespace librespot
