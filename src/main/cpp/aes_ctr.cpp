#include "aes_ctr.h"
#include "cpu_features.h"

#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__)
#include <emmintrin.h>
#include <wmmintrin.h>
#endif

namespace librespot {

namespace {

constexpr uint64_t kSpotifyIvHi = 0x72e067fbddcbcf77ULL;
constexpr uint64_t kSpotifyIvLo = 0xebe8bc643f630d93ULL;
constexpr uint64_t kBlocksPerChunk = (128u * 1024u) / 16u;  // 8192

constexpr uint8_t kSbox[256] = {
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
};

constexpr uint8_t kRcon[10] = {
    0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36
};

inline uint8_t xtime(uint8_t x) {
    return static_cast<uint8_t>((x << 1) ^ ((x & 0x80u) ? 0x1bu : 0x00u));
}

// Portable FIPS-197 single-block AES-128 encryption (fallback when HW AES is absent).
void aes128EncryptBlockScalar(const NativeAes128Key& key, const uint8_t in[16], uint8_t out[16]) {
    uint8_t s[16];
    for (int i = 0; i < 16; ++i) {
        s[i] = in[i] ^ key.roundKeys[0][i];
    }

    for (int r = 1; r <= 9; ++r) {
        uint8_t t[16];
        // SubBytes + ShiftRows
        t[0]  = kSbox[s[0]];  t[1]  = kSbox[s[5]];  t[2]  = kSbox[s[10]]; t[3]  = kSbox[s[15]];
        t[4]  = kSbox[s[4]];  t[5]  = kSbox[s[9]];  t[6]  = kSbox[s[14]]; t[7]  = kSbox[s[3]];
        t[8]  = kSbox[s[8]];  t[9]  = kSbox[s[13]]; t[10] = kSbox[s[2]];  t[11] = kSbox[s[7]];
        t[12] = kSbox[s[12]]; t[13] = kSbox[s[1]];  t[14] = kSbox[s[6]];  t[15] = kSbox[s[11]];

        // MixColumns + AddRoundKey
        const uint8_t* rk = key.roundKeys[r];
        for (int c = 0; c < 16; c += 4) {
            uint8_t a0 = t[c], a1 = t[c + 1], a2 = t[c + 2], a3 = t[c + 3];
            uint8_t xr = a0 ^ a1 ^ a2 ^ a3;
            s[c]     = static_cast<uint8_t>(a0 ^ xr ^ xtime(a0 ^ a1)) ^ rk[c];
            s[c + 1] = static_cast<uint8_t>(a1 ^ xr ^ xtime(a1 ^ a2)) ^ rk[c + 1];
            s[c + 2] = static_cast<uint8_t>(a2 ^ xr ^ xtime(a2 ^ a3)) ^ rk[c + 2];
            s[c + 3] = static_cast<uint8_t>(a3 ^ xr ^ xtime(a3 ^ a0)) ^ rk[c + 3];
        }
    }

    // Final round (SubBytes + ShiftRows + AddRoundKey, no MixColumns)
    const uint8_t* rk10 = key.roundKeys[10];
    out[0]  = kSbox[s[0]]  ^ rk10[0];  out[1]  = kSbox[s[5]]  ^ rk10[1];
    out[2]  = kSbox[s[10]] ^ rk10[2];  out[3]  = kSbox[s[15]] ^ rk10[3];
    out[4]  = kSbox[s[4]]  ^ rk10[4];  out[5]  = kSbox[s[9]]  ^ rk10[5];
    out[6]  = kSbox[s[14]] ^ rk10[6];  out[7]  = kSbox[s[3]]  ^ rk10[7];
    out[8]  = kSbox[s[8]]  ^ rk10[8];  out[9]  = kSbox[s[13]] ^ rk10[9];
    out[10] = kSbox[s[2]]  ^ rk10[10]; out[11] = kSbox[s[7]]  ^ rk10[11];
    out[12] = kSbox[s[12]] ^ rk10[12]; out[13] = kSbox[s[1]]  ^ rk10[13];
    out[14] = kSbox[s[6]]  ^ rk10[14]; out[15] = kSbox[s[11]] ^ rk10[15];
}

inline void storeBe128(uint8_t out[16], uint64_t hi, uint64_t lo) {
    uint64_t hiBe = __builtin_bswap64(hi);
    uint64_t loBe = __builtin_bswap64(lo);
    memcpy(out, &hiBe, 8);
    memcpy(out + 8, &loBe, 8);
}

void aes128CtrScalar(const NativeAes128Key& key, uint64_t hi, uint64_t lo,
                     const uint8_t* src, uint8_t* dst, size_t len) {
    uint8_t ctr[16];
    uint8_t ks[16];
    size_t i = 0;
    while (i < len) {
        storeBe128(ctr, hi, lo);
        if (++lo == 0) ++hi;
        aes128EncryptBlockScalar(key, ctr, ks);
        size_t take = (len - i) < 16u ? (len - i) : 16u;
        for (size_t k = 0; k < take; ++k) {
            dst[i + k] = src[i + k] ^ ks[k];
        }
        i += take;
    }
}

#if defined(__aarch64__)
__attribute__((target("crypto")))
void aes128CtrArmv8Ce(const NativeAes128Key& key, uint64_t hi, uint64_t lo,
                      const uint8_t* src, uint8_t* dst, size_t len) {
    const uint8x16_t rk0  = vld1q_u8(key.roundKeys[0]);
    const uint8x16_t rk1  = vld1q_u8(key.roundKeys[1]);
    const uint8x16_t rk2  = vld1q_u8(key.roundKeys[2]);
    const uint8x16_t rk3  = vld1q_u8(key.roundKeys[3]);
    const uint8x16_t rk4  = vld1q_u8(key.roundKeys[4]);
    const uint8x16_t rk5  = vld1q_u8(key.roundKeys[5]);
    const uint8x16_t rk6  = vld1q_u8(key.roundKeys[6]);
    const uint8x16_t rk7  = vld1q_u8(key.roundKeys[7]);
    const uint8x16_t rk8  = vld1q_u8(key.roundKeys[8]);
    const uint8x16_t rk9  = vld1q_u8(key.roundKeys[9]);
    const uint8x16_t rk10 = vld1q_u8(key.roundKeys[10]);

    auto makeBlock = [](uint64_t h, uint64_t l) -> uint8x16_t {
        uint64x2_t v = vsetq_lane_u64(__builtin_bswap64(l),
                                      vdupq_n_u64(__builtin_bswap64(h)), 1);
        return vreinterpretq_u8_u64(v);
    };

    size_t i = 0;

    // 4x-interleaved AES-128-CTR saturates Cortex-A73/A53 crypto execution pipelines.
    while (i + 64u <= len) {
        uint64_t hi0 = hi, lo0 = lo;
        uint64_t lo1 = lo0 + 1u; uint64_t hi1 = hi0 + (lo1 < lo0 ? 1u : 0u);
        uint64_t lo2 = lo1 + 1u; uint64_t hi2 = hi1 + (lo2 < lo1 ? 1u : 0u);
        uint64_t lo3 = lo2 + 1u; uint64_t hi3 = hi2 + (lo3 < lo2 ? 1u : 0u);
        lo = lo3 + 1u;
        hi = hi3 + (lo < lo3 ? 1u : 0u);

        uint8x16_t b0 = makeBlock(hi0, lo0);
        uint8x16_t b1 = makeBlock(hi1, lo1);
        uint8x16_t b2 = makeBlock(hi2, lo2);
        uint8x16_t b3 = makeBlock(hi3, lo3);

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk0)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk0));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk0)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk0));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk1)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk1));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk1)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk1));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk2)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk2));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk2)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk2));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk3)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk3));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk3)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk3));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk4)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk4));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk4)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk4));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk5)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk5));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk5)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk5));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk6)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk6));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk6)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk6));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk7)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk7));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk7)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk7));

        b0 = vaesmcq_u8(vaeseq_u8(b0, rk8)); b1 = vaesmcq_u8(vaeseq_u8(b1, rk8));
        b2 = vaesmcq_u8(vaeseq_u8(b2, rk8)); b3 = vaesmcq_u8(vaeseq_u8(b3, rk8));

        b0 = veorq_u8(vaeseq_u8(b0, rk9), rk10);
        b1 = veorq_u8(vaeseq_u8(b1, rk9), rk10);
        b2 = veorq_u8(vaeseq_u8(b2, rk9), rk10);
        b3 = veorq_u8(vaeseq_u8(b3, rk9), rk10);

        vst1q_u8(dst + i + 0,  veorq_u8(vld1q_u8(src + i + 0),  b0));
        vst1q_u8(dst + i + 16, veorq_u8(vld1q_u8(src + i + 16), b1));
        vst1q_u8(dst + i + 32, veorq_u8(vld1q_u8(src + i + 32), b2));
        vst1q_u8(dst + i + 48, veorq_u8(vld1q_u8(src + i + 48), b3));
        i += 64u;
    }

    while (i < len) {
        uint8x16_t b = makeBlock(hi, lo);
        if (++lo == 0) ++hi;
        b = vaesmcq_u8(vaeseq_u8(b, rk0));
        b = vaesmcq_u8(vaeseq_u8(b, rk1));
        b = vaesmcq_u8(vaeseq_u8(b, rk2));
        b = vaesmcq_u8(vaeseq_u8(b, rk3));
        b = vaesmcq_u8(vaeseq_u8(b, rk4));
        b = vaesmcq_u8(vaeseq_u8(b, rk5));
        b = vaesmcq_u8(vaeseq_u8(b, rk6));
        b = vaesmcq_u8(vaeseq_u8(b, rk7));
        b = vaesmcq_u8(vaeseq_u8(b, rk8));
        b = veorq_u8(vaeseq_u8(b, rk9), rk10);

        if (i + 16u <= len) {
            vst1q_u8(dst + i, veorq_u8(vld1q_u8(src + i), b));
            i += 16u;
        } else {
            uint8_t ks[16];
            vst1q_u8(ks, b);
            size_t rem = len - i;
            for (size_t k = 0; k < rem; ++k) {
                dst[i + k] = src[i + k] ^ ks[k];
            }
            break;
        }
    }
}
#elif defined(__x86_64__)
__attribute__((target("aes,sse2")))
void aes128CtrX86AesNi(const NativeAes128Key& key, uint64_t hi, uint64_t lo,
                       const uint8_t* src, uint8_t* dst, size_t len) {
    const __m128i rk0  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[0]));
    const __m128i rk1  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[1]));
    const __m128i rk2  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[2]));
    const __m128i rk3  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[3]));
    const __m128i rk4  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[4]));
    const __m128i rk5  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[5]));
    const __m128i rk6  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[6]));
    const __m128i rk7  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[7]));
    const __m128i rk8  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[8]));
    const __m128i rk9  = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[9]));
    const __m128i rk10 = _mm_loadu_si128(reinterpret_cast<const __m128i*>(key.roundKeys[10]));

#define MAKE_CTR_BLOCK_X86(h, l) \
    _mm_set_epi64x(static_cast<long long>(__builtin_bswap64(l)), \
                   static_cast<long long>(__builtin_bswap64(h)))

    size_t i = 0;
    while (i + 64u <= len) {
        uint64_t hi0 = hi, lo0 = lo;
        uint64_t lo1 = lo0 + 1u; uint64_t hi1 = hi0 + (lo1 < lo0 ? 1u : 0u);
        uint64_t lo2 = lo1 + 1u; uint64_t hi2 = hi1 + (lo2 < lo1 ? 1u : 0u);
        uint64_t lo3 = lo2 + 1u; uint64_t hi3 = hi2 + (lo3 < lo2 ? 1u : 0u);
        lo = lo3 + 1u;
        hi = hi3 + (lo < lo3 ? 1u : 0u);

        __m128i b0 = _mm_xor_si128(MAKE_CTR_BLOCK_X86(hi0, lo0), rk0);
        __m128i b1 = _mm_xor_si128(MAKE_CTR_BLOCK_X86(hi1, lo1), rk0);
        __m128i b2 = _mm_xor_si128(MAKE_CTR_BLOCK_X86(hi2, lo2), rk0);
        __m128i b3 = _mm_xor_si128(MAKE_CTR_BLOCK_X86(hi3, lo3), rk0);

        b0 = _mm_aesenc_si128(b0, rk1); b1 = _mm_aesenc_si128(b1, rk1);
        b2 = _mm_aesenc_si128(b2, rk1); b3 = _mm_aesenc_si128(b3, rk1);
        b0 = _mm_aesenc_si128(b0, rk2); b1 = _mm_aesenc_si128(b1, rk2);
        b2 = _mm_aesenc_si128(b2, rk2); b3 = _mm_aesenc_si128(b3, rk2);
        b0 = _mm_aesenc_si128(b0, rk3); b1 = _mm_aesenc_si128(b1, rk3);
        b2 = _mm_aesenc_si128(b2, rk3); b3 = _mm_aesenc_si128(b3, rk3);
        b0 = _mm_aesenc_si128(b0, rk4); b1 = _mm_aesenc_si128(b1, rk4);
        b2 = _mm_aesenc_si128(b2, rk4); b3 = _mm_aesenc_si128(b3, rk4);
        b0 = _mm_aesenc_si128(b0, rk5); b1 = _mm_aesenc_si128(b1, rk5);
        b2 = _mm_aesenc_si128(b2, rk5); b3 = _mm_aesenc_si128(b3, rk5);
        b0 = _mm_aesenc_si128(b0, rk6); b1 = _mm_aesenc_si128(b1, rk6);
        b2 = _mm_aesenc_si128(b2, rk6); b3 = _mm_aesenc_si128(b3, rk6);
        b0 = _mm_aesenc_si128(b0, rk7); b1 = _mm_aesenc_si128(b1, rk7);
        b2 = _mm_aesenc_si128(b2, rk7); b3 = _mm_aesenc_si128(b3, rk7);
        b0 = _mm_aesenc_si128(b0, rk8); b1 = _mm_aesenc_si128(b1, rk8);
        b2 = _mm_aesenc_si128(b2, rk8); b3 = _mm_aesenc_si128(b3, rk8);
        b0 = _mm_aesenc_si128(b0, rk9); b1 = _mm_aesenc_si128(b1, rk9);
        b2 = _mm_aesenc_si128(b2, rk9); b3 = _mm_aesenc_si128(b3, rk9);
        b0 = _mm_aesenclast_si128(b0, rk10); b1 = _mm_aesenclast_si128(b1, rk10);
        b2 = _mm_aesenclast_si128(b2, rk10); b3 = _mm_aesenclast_si128(b3, rk10);

        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i + 0),
                         _mm_xor_si128(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 0)), b0));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i + 16),
                         _mm_xor_si128(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 16)), b1));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i + 32),
                         _mm_xor_si128(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 32)), b2));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i + 48),
                         _mm_xor_si128(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i + 48)), b3));
        i += 64u;
    }

    while (i < len) {
        __m128i b = _mm_xor_si128(MAKE_CTR_BLOCK_X86(hi, lo), rk0);
        if (++lo == 0) ++hi;
        b = _mm_aesenc_si128(b, rk1);
        b = _mm_aesenc_si128(b, rk2);
        b = _mm_aesenc_si128(b, rk3);
        b = _mm_aesenc_si128(b, rk4);
        b = _mm_aesenc_si128(b, rk5);
        b = _mm_aesenc_si128(b, rk6);
        b = _mm_aesenc_si128(b, rk7);
        b = _mm_aesenc_si128(b, rk8);
        b = _mm_aesenc_si128(b, rk9);
        b = _mm_aesenclast_si128(b, rk10);

        if (i + 16u <= len) {
            _mm_storeu_si128(reinterpret_cast<__m128i*>(dst + i),
                             _mm_xor_si128(_mm_loadu_si128(reinterpret_cast<const __m128i*>(src + i)), b));
            i += 16u;
        } else {
            uint8_t ks[16];
            _mm_storeu_si128(reinterpret_cast<__m128i*>(ks), b);
            size_t rem = len - i;
            for (size_t k = 0; k < rem; ++k) {
                dst[i + k] = src[i + k] ^ ks[k];
            }
            break;
        }
    }
}
#endif

}  // namespace

void NativeAes128Key::expand(const uint8_t key[16]) {
    memcpy(roundKeys[0], key, 16);
    for (int r = 1; r <= 10; ++r) {
        const uint8_t* prev = roundKeys[r - 1];
        uint8_t* cur = roundKeys[r];

        cur[0] = prev[0] ^ kSbox[prev[13]] ^ kRcon[r - 1];
        cur[1] = prev[1] ^ kSbox[prev[14]];
        cur[2] = prev[2] ^ kSbox[prev[15]];
        cur[3] = prev[3] ^ kSbox[prev[12]];

        for (int i = 4; i < 16; ++i) {
            cur[i] = prev[i] ^ cur[i - 4];
        }
    }
}

bool hasHardwareAes() {
    return getCpuFeatures().aes;
}

void aes128CtrSpotifyChunk(const NativeAes128Key& key, int32_t chunkIndex,
                           const uint8_t* src, uint8_t* dst, size_t len) {
    if (len == 0u || src == nullptr || dst == nullptr) return;

    uint64_t blockOffset = kBlocksPerChunk * static_cast<uint64_t>(static_cast<int64_t>(chunkIndex));
    uint64_t lo = kSpotifyIvLo + blockOffset;
    uint64_t hi = kSpotifyIvHi + (lo < kSpotifyIvLo ? 1ULL : 0ULL);

#if defined(__aarch64__)
    if (getCpuFeatures().aes) {
        aes128CtrArmv8Ce(key, hi, lo, src, dst, len);
        return;
    }
#elif defined(__x86_64__)
    if (getCpuFeatures().aes) {
        aes128CtrX86AesNi(key, hi, lo, src, dst, len);
        return;
    }
#endif
    aes128CtrScalar(key, hi, lo, src, dst, len);
}

}  // namespace librespot
