#ifndef LIBRESPOT_PCM_CONVERT_H
#define LIBRESPOT_PCM_CONVERT_H

#include <stdint.h>
#include <stddef.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define LIBRESPOT_USE_NEON 1
#elif defined(__SSE2__)
#include <emmintrin.h>
#define LIBRESPOT_USE_SSE2 1
#endif

namespace librespot {

static inline int16_t float_to_s16_scalar(float v) {
    if (v >= 32767.0f) return 32767;
    if (v <= -32768.0f) return -32768;
    return static_cast<int16_t>(v);
}

// Convert planar float PCM (channels x frames, [-1.0, 1.0]) into interleaved S16LE
// applying scale = 32767.0f * normalizationFactor with branchless saturation.
static inline void float_planar_to_s16_interleaved(
        float** pcm, int channels, int frames, float scale, int16_t* dst) {
    if (frames <= 0 || channels <= 0) return;

    if (channels == 2) {
        const float* left = pcm[0];
        const float* right = pcm[1];
        int j = 0;

#if defined(LIBRESPOT_USE_NEON)
        const float32x4_t vscale = vdupq_n_f32(scale);
        const float32x4_t vmax = vdupq_n_f32(32767.0f);
        const float32x4_t vmin = vdupq_n_f32(-32768.0f);

        for (; j + 4 <= frames; j += 4) {
            float32x4_t fl = vmulq_f32(vld1q_f32(left + j), vscale);
            float32x4_t fr = vmulq_f32(vld1q_f32(right + j), vscale);
            fl = vmaxq_f32(vminq_f32(fl, vmax), vmin);
            fr = vmaxq_f32(vminq_f32(fr, vmax), vmin);

            int16x4x2_t interleaved;
            interleaved.val[0] = vqmovn_s32(vcvtq_s32_f32(fl));
            interleaved.val[1] = vqmovn_s32(vcvtq_s32_f32(fr));
            vst2_s16(dst + j * 2, interleaved);
        }
#elif defined(LIBRESPOT_USE_SSE2)
        const __m128 vscale = _mm_set1_ps(scale);
        const __m128 vmax = _mm_set1_ps(32767.0f);
        const __m128 vmin = _mm_set1_ps(-32768.0f);

        for (; j + 4 <= frames; j += 4) {
            __m128 fl = _mm_mul_ps(_mm_loadu_ps(left + j), vscale);
            __m128 fr = _mm_mul_ps(_mm_loadu_ps(right + j), vscale);
            fl = _mm_max_ps(_mm_min_ps(fl, vmax), vmin);
            fr = _mm_max_ps(_mm_min_ps(fr, vmax), vmin);

            __m128i il = _mm_cvttps_epi32(fl);
            __m128i ir = _mm_cvttps_epi32(fr);
            // Pack L0..L3, R0..R3 into 8 int16 lanes then interleave L0,R0,L1,R1,L2,R2,L3,R3
            __m128i packed = _mm_packs_epi32(il, ir);
            __m128i lo = packed;
            __m128i hi = _mm_srli_si128(packed, 8);
            __m128i interleaved = _mm_unpacklo_epi16(lo, hi);
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + j * 2), interleaved);
        }
#endif
        for (; j < frames; ++j) {
            dst[j * 2] = float_to_s16_scalar(left[j] * scale);
            dst[j * 2 + 1] = float_to_s16_scalar(right[j] * scale);
        }
        return;
    }

    if (channels == 1) {
        const float* mono = pcm[0];
        int j = 0;

#if defined(LIBRESPOT_USE_NEON)
        const float32x4_t vscale = vdupq_n_f32(scale);
        const float32x4_t vmax = vdupq_n_f32(32767.0f);
        const float32x4_t vmin = vdupq_n_f32(-32768.0f);
        for (; j + 4 <= frames; j += 4) {
            float32x4_t f = vmulq_f32(vld1q_f32(mono + j), vscale);
            f = vmaxq_f32(vminq_f32(f, vmax), vmin);
            vst1_s16(dst + j, vqmovn_s32(vcvtq_s32_f32(f)));
        }
#elif defined(LIBRESPOT_USE_SSE2)
        const __m128 vscale = _mm_set1_ps(scale);
        const __m128 vmax = _mm_set1_ps(32767.0f);
        const __m128 vmin = _mm_set1_ps(-32768.0f);
        for (; j + 8 <= frames; j += 8) {
            __m128 f0 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_loadu_ps(mono + j), vscale), vmax), vmin);
            __m128 f1 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_loadu_ps(mono + j + 4), vscale), vmax), vmin);
            __m128i packed = _mm_packs_epi32(_mm_cvttps_epi32(f0), _mm_cvttps_epi32(f1));
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + j), packed);
        }
#endif
        for (; j < frames; ++j) {
            dst[j] = float_to_s16_scalar(mono[j] * scale);
        }
        return;
    }

    // Generic N-channel fallback
    for (int j = 0; j < frames; ++j) {
        int base = j * channels;
        for (int c = 0; c < channels; ++c) {
            dst[base + c] = float_to_s16_scalar(pcm[c][j] * scale);
        }
    }
}

// Convert interleaved float PCM ([-1.0, 1.0]) into interleaved S16LE with scale.
static inline void float_interleaved_to_s16(
        const float* src, int sampleCount, float scale, int16_t* dst) {
    int i = 0;
#if defined(LIBRESPOT_USE_NEON)
    const float32x4_t vscale = vdupq_n_f32(scale);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        float32x4_t f0 = vmaxq_f32(vminq_f32(vmulq_f32(vld1q_f32(src + i), vscale), vmax), vmin);
        float32x4_t f1 = vmaxq_f32(vminq_f32(vmulq_f32(vld1q_f32(src + i + 4), vscale), vmax), vmin);
        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(f0)), vqmovn_s32(vcvtq_s32_f32(f1)));
        vst1q_s16(dst + i, out);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    const __m128 vscale = _mm_set1_ps(scale);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        __m128 f0 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_loadu_ps(src + i), vscale), vmax), vmin);
        __m128 f1 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_loadu_ps(src + i + 4), vscale), vmax), vmin);
        __m128i out = _mm_packs_epi32(_mm_cvttps_epi32(f0), _mm_cvttps_epi32(f1));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i), out);
    }
#endif
    for (; i < sampleCount; ++i) {
        dst[i] = float_to_s16_scalar(src[i] * scale);
    }
}

// Convert left-justified 32-bit signed PCM (from dr_flac) into S16LE with normalization.
static inline void s32_to_s16_normalized(
        const int32_t* src, int sampleCount, float normalizationFactor, int16_t* dst) {
    int i = 0;
    if (normalizationFactor == 1.0f) {
#if defined(LIBRESPOT_USE_NEON)
        for (; i + 8 <= sampleCount; i += 8) {
            int16x4_t lo = vshrn_n_s32(vld1q_s32(src + i), 16);
            int16x4_t hi = vshrn_n_s32(vld1q_s32(src + i + 4), 16);
            vst1q_s16(dst + i, vcombine_s16(lo, hi));
        }
#elif defined(LIBRESPOT_USE_SSE2)
        for (; i + 8 <= sampleCount; i += 8) {
            __m128i s0 = _mm_srai_epi32(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i)), 16);
            __m128i s1 = _mm_srai_epi32(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 4)), 16);
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i), _mm_packs_epi32(s0, s1));
        }
#endif
        for (; i < sampleCount; ++i) {
            dst[i] = static_cast<int16_t>(src[i] >> 16);
        }
        return;
    }

    const float scale = normalizationFactor * (1.0f / 65536.0f);
#if defined(LIBRESPOT_USE_NEON)
    const float32x4_t vscale = vdupq_n_f32(scale);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        float32x4_t f0 = vmaxq_f32(vminq_f32(vmulq_f32(vcvtq_f32_s32(vld1q_s32(src + i)), vscale), vmax), vmin);
        float32x4_t f1 = vmaxq_f32(vminq_f32(vmulq_f32(vcvtq_f32_s32(vld1q_s32(src + i + 4)), vscale), vmax), vmin);
        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(f0)), vqmovn_s32(vcvtq_s32_f32(f1)));
        vst1q_s16(dst + i, out);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    const __m128 vscale = _mm_set1_ps(scale);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        __m128 f0 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i))), vscale), vmax), vmin);
        __m128 f1 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 4))), vscale), vmax), vmin);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i), _mm_packs_epi32(_mm_cvttps_epi32(f0), _mm_cvttps_epi32(f1)));
    }
#endif
    for (; i < sampleCount; ++i) {
        dst[i] = float_to_s16_scalar(static_cast<float>(src[i]) * scale);
    }
}

// Apply float gain to S16LE samples with branchless saturation to [-32768, 32767].
static inline void s16_apply_gain(
        const int16_t* src, int sampleCount, float gain, int16_t* dst) {
    if (sampleCount <= 0) return;
    if (gain == 1.0f) {
        if (dst != src) {
            __builtin_memcpy(dst, src, static_cast<size_t>(sampleCount) * sizeof(int16_t));
        }
        return;
    }
    if (gain == 0.0f) {
        __builtin_memset(dst, 0, static_cast<size_t>(sampleCount) * sizeof(int16_t));
        return;
    }

    int i = 0;
#if defined(LIBRESPOT_USE_NEON)
    const float32x4_t vgain = vdupq_n_f32(gain);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        int16x8_t s = vld1q_s16(src + i);
        float32x4_t f0 = vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(s))), vgain);
        float32x4_t f1 = vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(s))), vgain);
        f0 = vmaxq_f32(vminq_f32(f0, vmax), vmin);
        f1 = vmaxq_f32(vminq_f32(f1, vmax), vmin);
        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(f0)), vqmovn_s32(vcvtq_s32_f32(f1)));
        vst1q_s16(dst + i, out);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    const __m128 vgain = _mm_set1_ps(gain);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    const __m128i zero = _mm_setzero_si128();
    for (; i + 8 <= sampleCount; i += 8) {
        __m128i s = _mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i));
        __m128i sign = _mm_cmpgt_epi16(zero, s);
        __m128i lo32 = _mm_unpacklo_epi16(s, sign);
        __m128i hi32 = _mm_unpackhi_epi16(s, sign);
        __m128 f0 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(lo32), vgain), vmax), vmin);
        __m128 f1 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(hi32), vgain), vmax), vmin);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i),
                _mm_packs_epi32(_mm_cvttps_epi32(f0), _mm_cvttps_epi32(f1)));
    }
#endif
    for (; i < sampleCount; ++i) {
        dst[i] = float_to_s16_scalar(static_cast<float>(src[i]) * gain);
    }
}

// Single-pass dual-channel crossfade mix: dst[i] = clamp((a[i] * fg + b[i] * sg) * gg).
static inline void s16_merge_gain(
        const int16_t* a, const int16_t* b, int sampleCount,
        float gg, float fg, float sg, int16_t* dst) {
    if (sampleCount <= 0) return;

    const float ga = fg * gg;
    const float gb = sg * gg;
    int i = 0;

#if defined(LIBRESPOT_USE_NEON)
    const float32x4_t vga = vdupq_n_f32(ga);
    const float32x4_t vgb = vdupq_n_f32(gb);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);
    for (; i + 8 <= sampleCount; i += 8) {
        int16x8_t sa = vld1q_s16(a + i);
        int16x8_t sb = vld1q_s16(b + i);
        float32x4_t fa0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(sa)));
        float32x4_t fa1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(sa)));
        float32x4_t fb0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(sb)));
        float32x4_t fb1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(sb)));

        float32x4_t m0 = vmlaq_f32(vmulq_f32(fa0, vga), fb0, vgb);
        float32x4_t m1 = vmlaq_f32(vmulq_f32(fa1, vga), fb1, vgb);
        m0 = vmaxq_f32(vminq_f32(m0, vmax), vmin);
        m1 = vmaxq_f32(vminq_f32(m1, vmax), vmin);

        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(m0)), vqmovn_s32(vcvtq_s32_f32(m1)));
        vst1q_s16(dst + i, out);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    const __m128 vga = _mm_set1_ps(ga);
    const __m128 vgb = _mm_set1_ps(gb);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    const __m128i zero = _mm_setzero_si128();
    for (; i + 8 <= sampleCount; i += 8) {
        __m128i sa = _mm_loadu_si128(reinterpret_cast<const __m128i*>(a + i));
        __m128i sb = _mm_loadu_si128(reinterpret_cast<const __m128i*>(b + i));
        __m128i sgnA = _mm_cmpgt_epi16(zero, sa);
        __m128i sgnB = _mm_cmpgt_epi16(zero, sb);
        __m128 m0 = _mm_add_ps(
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(sa, sgnA)), vga),
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(sb, sgnB)), vgb));
        __m128 m1 = _mm_add_ps(
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(sa, sgnA)), vga),
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(sb, sgnB)), vgb));
        m0 = _mm_max_ps(_mm_min_ps(m0, vmax), vmin);
        m1 = _mm_max_ps(_mm_min_ps(m1, vmax), vmin);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i),
                _mm_packs_epi32(_mm_cvttps_epi32(m0), _mm_cvttps_epi32(m1)));
    }
#endif
    for (; i < sampleCount; ++i) {
        float val = static_cast<float>(a[i]) * ga + static_cast<float>(b[i]) * gb;
        dst[i] = float_to_s16_scalar(val);
    }
}

// Duplicate 16-bit mono samples into interleaved stereo (L=R=mono[i]).
static inline void s16_mono_to_stereo(const int16_t* src, int monoSamples, int16_t* dst) {
    int i = 0;
#if defined(LIBRESPOT_USE_NEON)
    for (; i + 8 <= monoSamples; i += 8) {
        int16x8_t s = vld1q_s16(src + i);
        int16x8x2_t dup = { { s, s } };
        vst2q_s16(dst + i * 2, dup);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    for (; i + 8 <= monoSamples; i += 8) {
        __m128i s = _mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i * 2), _mm_unpacklo_epi16(s, s));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i * 2 + 8), _mm_unpackhi_epi16(s, s));
    }
#endif
    for (; i < monoSamples; ++i) {
        int16_t v = src[i];
        dst[i * 2] = v;
        dst[i * 2 + 1] = v;
    }
}

// Smooth C1 soft-knee limiter above +/-31500 (~ -0.34 dBFS) for dual-channel crossfade headroom.
// Completely bit-transparent (linear identity) for |v| <= 31500.
static inline int16_t soft_limit_s16_scalar(float v) {
    constexpr float kKnee = 31500.0f;
    constexpr float kHeadroom = 1267.0f;  // 32767 - 31500
    if (v > kKnee) {
        float d = v - kKnee;
        v = kKnee + (kHeadroom * d) / (kHeadroom + d);
        return v >= 32767.0f ? 32767 : static_cast<int16_t>(v);
    }
    if (v < -kKnee) {
        float d = -v - kKnee;
        v = -(kKnee + (kHeadroom * d) / (kHeadroom + d));
        return v <= -32768.0f ? -32768 : static_cast<int16_t>(v);
    }
    return static_cast<int16_t>(v);
}

// Per-frame smooth linear gain ramp on interleaved stereo S16LE (both L and R of frame f
// receive the exact same instantaneous gain to avoid stereo image shift / zipper noise).
static inline void s16_stereo_apply_gain_ramp(
        const int16_t* src, int stereoFrames, float startGain, float endGain, int16_t* dst) {
    if (stereoFrames <= 0) return;
    if (startGain == endGain) {
        s16_apply_gain(src, stereoFrames * 2, startGain, dst);
        return;
    }

    const float step = (endGain - startGain) / static_cast<float>(stereoFrames);
    int f = 0;

#if defined(LIBRESPOT_USE_NEON)
    // Process 4 stereo frames (8 samples) per iteration: [g0,g0, g1,g1] and [g2,g2, g3,g3]
    const float g0Init[4] = { startGain, startGain, startGain + step, startGain + step };
    const float g1Init[4] = { startGain + 2.0f * step, startGain + 2.0f * step,
                              startGain + 3.0f * step, startGain + 3.0f * step };
    float32x4_t vg0 = vld1q_f32(g0Init);
    float32x4_t vg1 = vld1q_f32(g1Init);
    const float32x4_t vstep4 = vdupq_n_f32(4.0f * step);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);

    for (; f + 4 <= stereoFrames; f += 4) {
        int16x8_t s = vld1q_s16(src + f * 2);
        float32x4_t f0 = vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(s))), vg0);
        float32x4_t f1 = vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(s))), vg1);
        f0 = vmaxq_f32(vminq_f32(f0, vmax), vmin);
        f1 = vmaxq_f32(vminq_f32(f1, vmax), vmin);
        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(f0)), vqmovn_s32(vcvtq_s32_f32(f1)));
        vst1q_s16(dst + f * 2, out);
        vg0 = vaddq_f32(vg0, vstep4);
        vg1 = vaddq_f32(vg1, vstep4);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    __m128 vg0 = _mm_set_ps(startGain + step, startGain + step, startGain, startGain);
    __m128 vg1 = _mm_set_ps(startGain + 3.0f * step, startGain + 3.0f * step,
                            startGain + 2.0f * step, startGain + 2.0f * step);
    const __m128 vstep4 = _mm_set1_ps(4.0f * step);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    const __m128i zero = _mm_setzero_si128();

    for (; f + 4 <= stereoFrames; f += 4) {
        __m128i s = _mm_loadu_si128(reinterpret_cast<const __m128i*>(src + f * 2));
        __m128i sign = _mm_cmpgt_epi16(zero, s);
        __m128 f0 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(s, sign)), vg0), vmax), vmin);
        __m128 f1 = _mm_max_ps(_mm_min_ps(_mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(s, sign)), vg1), vmax), vmin);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + f * 2),
                _mm_packs_epi32(_mm_cvttps_epi32(f0), _mm_cvttps_epi32(f1)));
        vg0 = _mm_add_ps(vg0, vstep4);
        vg1 = _mm_add_ps(vg1, vstep4);
    }
#endif
    for (; f < stereoFrames; ++f) {
        float g = startGain + step * static_cast<float>(f);
        dst[f * 2] = float_to_s16_scalar(static_cast<float>(src[f * 2]) * g);
        dst[f * 2 + 1] = float_to_s16_scalar(static_cast<float>(src[f * 2 + 1]) * g);
    }
}

// Single-pass dual-channel smooth-ramped crossfade mix with soft-knee peak limiting above +/-31500.
static inline void s16_stereo_merge_gain_ramp(
        const int16_t* a, const int16_t* b, int stereoFrames,
        float startGa, float endGa, float startGb, float endGb, int16_t* dst) {
    if (stereoFrames <= 0) return;

    const float stepA = (endGa - startGa) / static_cast<float>(stereoFrames);
    const float stepB = (endGb - startGb) / static_cast<float>(stereoFrames);
    int f = 0;

#if defined(LIBRESPOT_USE_NEON)
    const float a0Init[4] = { startGa, startGa, startGa + stepA, startGa + stepA };
    const float a1Init[4] = { startGa + 2.0f * stepA, startGa + 2.0f * stepA,
                              startGa + 3.0f * stepA, startGa + 3.0f * stepA };
    const float b0Init[4] = { startGb, startGb, startGb + stepB, startGb + stepB };
    const float b1Init[4] = { startGb + 2.0f * stepB, startGb + 2.0f * stepB,
                              startGb + 3.0f * stepB, startGb + 3.0f * stepB };
    float32x4_t vga0 = vld1q_f32(a0Init);
    float32x4_t vga1 = vld1q_f32(a1Init);
    float32x4_t vgb0 = vld1q_f32(b0Init);
    float32x4_t vgb1 = vld1q_f32(b1Init);
    const float32x4_t vsa4 = vdupq_n_f32(4.0f * stepA);
    const float32x4_t vsb4 = vdupq_n_f32(4.0f * stepB);
    const float32x4_t vknee = vdupq_n_f32(31500.0f);
    const float32x4_t vhead = vdupq_n_f32(1267.0f);
    const float32x4_t vmax = vdupq_n_f32(32767.0f);
    const float32x4_t vmin = vdupq_n_f32(-32768.0f);

    auto softLimit4 = [&](float32x4_t v) -> float32x4_t {
        float32x4_t av = vabsq_f32(v);
        uint32x4_t over = vcgtq_f32(av, vknee);
        // Fast path: skip soft-knee math completely when all 4 lanes are within [-31500, 31500]
#if defined(__aarch64__)
        if (vmaxvq_u32(over) == 0) return v;
#else
        uint32x2_t o2 = vorr_u32(vget_low_u32(over), vget_high_u32(over));
        if ((vget_lane_u32(o2, 0) | vget_lane_u32(o2, 1)) == 0) return v;
#endif
        float32x4_t d = vsubq_f32(av, vknee);
        float32x4_t denom = vaddq_f32(vhead, d);
        // Reciprocal with 1 Newton-Raphson refinement step (accurate to ~23 bits)
        float32x4_t recip = vrecpeq_f32(denom);
        recip = vmulq_f32(vrecpsq_f32(denom, recip), recip);
        float32x4_t lim = vaddq_f32(vknee, vmulq_f32(vmulq_f32(vhead, d), recip));
        uint32x4_t isNeg = vcltq_f32(v, vdupq_n_f32(0.0f));
        float32x4_t signedLim = vbslq_f32(isNeg, vnegq_f32(lim), lim);
        float32x4_t res = vbslq_f32(over, signedLim, v);
        return vmaxq_f32(vminq_f32(res, vmax), vmin);
    };

    for (; f + 4 <= stereoFrames; f += 4) {
        int16x8_t sa = vld1q_s16(a + f * 2);
        int16x8_t sb = vld1q_s16(b + f * 2);
        float32x4_t m0 = vmlaq_f32(
                vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(sa))), vga0),
                vcvtq_f32_s32(vmovl_s16(vget_low_s16(sb))), vgb0);
        float32x4_t m1 = vmlaq_f32(
                vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(sa))), vga1),
                vcvtq_f32_s32(vmovl_s16(vget_high_s16(sb))), vgb1);
        m0 = softLimit4(m0);
        m1 = softLimit4(m1);
        int16x8_t out = vcombine_s16(vqmovn_s32(vcvtq_s32_f32(m0)), vqmovn_s32(vcvtq_s32_f32(m1)));
        vst1q_s16(dst + f * 2, out);
        vga0 = vaddq_f32(vga0, vsa4);
        vga1 = vaddq_f32(vga1, vsa4);
        vgb0 = vaddq_f32(vgb0, vsb4);
        vgb1 = vaddq_f32(vgb1, vsb4);
    }
#elif defined(LIBRESPOT_USE_SSE2)
    __m128 vga0 = _mm_set_ps(startGa + stepA, startGa + stepA, startGa, startGa);
    __m128 vga1 = _mm_set_ps(startGa + 3.0f * stepA, startGa + 3.0f * stepA,
                             startGa + 2.0f * stepA, startGa + 2.0f * stepA);
    __m128 vgb0 = _mm_set_ps(startGb + stepB, startGb + stepB, startGb, startGb);
    __m128 vgb1 = _mm_set_ps(startGb + 3.0f * stepB, startGb + 3.0f * stepB,
                             startGb + 2.0f * stepB, startGb + 2.0f * stepB);
    const __m128 vsa4 = _mm_set1_ps(4.0f * stepA);
    const __m128 vsb4 = _mm_set1_ps(4.0f * stepB);
    const __m128 vknee = _mm_set1_ps(31500.0f);
    const __m128 vhead = _mm_set1_ps(1267.0f);
    const __m128 vmax = _mm_set1_ps(32767.0f);
    const __m128 vmin = _mm_set1_ps(-32768.0f);
    const __m128 signMask = _mm_set1_ps(-0.0f);
    const __m128i zero = _mm_setzero_si128();

    auto softLimit4 = [&](__m128 v) -> __m128 {
        __m128 av = _mm_andnot_ps(signMask, v);
        __m128 over = _mm_cmpgt_ps(av, vknee);
        if (_mm_movemask_ps(over) == 0) return v;
        __m128 d = _mm_sub_ps(av, vknee);
        __m128 lim = _mm_add_ps(vknee, _mm_div_ps(_mm_mul_ps(vhead, d), _mm_add_ps(vhead, d)));
        __m128 signedLim = _mm_or_ps(lim, _mm_and_ps(signMask, v));
        __m128 res = _mm_or_ps(_mm_and_ps(over, signedLim), _mm_andnot_ps(over, v));
        return _mm_max_ps(_mm_min_ps(res, vmax), vmin);
    };

    for (; f + 4 <= stereoFrames; f += 4) {
        __m128i sa = _mm_loadu_si128(reinterpret_cast<const __m128i*>(a + f * 2));
        __m128i sb = _mm_loadu_si128(reinterpret_cast<const __m128i*>(b + f * 2));
        __m128i sgnA = _mm_cmpgt_epi16(zero, sa);
        __m128i sgnB = _mm_cmpgt_epi16(zero, sb);
        __m128 m0 = _mm_add_ps(
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(sa, sgnA)), vga0),
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpacklo_epi16(sb, sgnB)), vgb0));
        __m128 m1 = _mm_add_ps(
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(sa, sgnA)), vga1),
                _mm_mul_ps(_mm_cvtepi32_ps(_mm_unpackhi_epi16(sb, sgnB)), vgb1));
        m0 = softLimit4(m0);
        m1 = softLimit4(m1);
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + f * 2),
                _mm_packs_epi32(_mm_cvttps_epi32(m0), _mm_cvttps_epi32(m1)));
        vga0 = _mm_add_ps(vga0, vsa4);
        vga1 = _mm_add_ps(vga1, vsa4);
        vgb0 = _mm_add_ps(vgb0, vsb4);
        vgb1 = _mm_add_ps(vgb1, vsb4);
    }
#endif
    for (; f < stereoFrames; ++f) {
        float ga = startGa + stepA * static_cast<float>(f);
        float gb = startGb + stepB * static_cast<float>(f);
        dst[f * 2] = soft_limit_s16_scalar(static_cast<float>(a[f * 2]) * ga + static_cast<float>(b[f * 2]) * gb);
        dst[f * 2 + 1] = soft_limit_s16_scalar(static_cast<float>(a[f * 2 + 1]) * ga + static_cast<float>(b[f * 2 + 1]) * gb);
    }
}

}  // namespace librespot

#endif  // LIBRESPOT_PCM_CONVERT_H
