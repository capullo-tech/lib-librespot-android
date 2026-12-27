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

}  // namespace librespot

#endif  // LIBRESPOT_PCM_CONVERT_H
