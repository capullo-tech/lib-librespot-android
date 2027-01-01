#include "sha_hash.h"
#include "cpu_features.h"

#include <algorithm>
#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace librespot {

namespace {

inline uint32_t rotl32(uint32_t x, unsigned int n) {
    return (x << n) | (x >> (32u - n));
}

inline uint32_t rotr32(uint32_t x, unsigned int n) {
    return (x >> n) | (x << (32u - n));
}

inline uint32_t loadBe32(const uint8_t* p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return __builtin_bswap32(v);
}

inline void storeBe32(uint8_t* p, uint32_t v) {
    uint32_t be = __builtin_bswap32(v);
    memcpy(p, &be, 4);
}

inline void storeBe64(uint8_t* p, uint64_t v) {
    uint64_t be = __builtin_bswap64(v);
    memcpy(p, &be, 8);
}

// --- SHA-1 ---

constexpr uint32_t kSha1Init[5] = {
    0x67452301u, 0xEFCDAB89u, 0x98BADCFEu, 0x10325476u, 0xC3D2E1F0u
};

void sha1CompressScalar(uint32_t state[5], const uint8_t block[64]) {
    uint32_t w[80];
    for (int i = 0; i < 16; ++i) {
        w[i] = loadBe32(block + i * 4);
    }
    for (int i = 16; i < 80; ++i) {
        w[i] = rotl32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3], e = state[4];
    for (int i = 0; i < 20; ++i) {
        uint32_t t = rotl32(a, 5) + ((b & c) | ((~b) & d)) + e + 0x5A827999u + w[i];
        e = d; d = c; c = rotl32(b, 30); b = a; a = t;
    }
    for (int i = 20; i < 40; ++i) {
        uint32_t t = rotl32(a, 5) + (b ^ c ^ d) + e + 0x6ED9EBA1u + w[i];
        e = d; d = c; c = rotl32(b, 30); b = a; a = t;
    }
    for (int i = 40; i < 60; ++i) {
        uint32_t t = rotl32(a, 5) + ((b & c) | (b & d) | (c & d)) + e + 0x8F1BBCDCu + w[i];
        e = d; d = c; c = rotl32(b, 30); b = a; a = t;
    }
    for (int i = 60; i < 80; ++i) {
        uint32_t t = rotl32(a, 5) + (b ^ c ^ d) + e + 0xCA62C1D6u + w[i];
        e = d; d = c; c = rotl32(b, 30); b = a; a = t;
    }

    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
}

#if defined(__aarch64__)
__attribute__((target("crypto")))
void sha1CompressArmv8(uint32_t state[5], const uint8_t block[64]) {
    const uint32x4_t k0 = vdupq_n_u32(0x5A827999u);
    const uint32x4_t k1 = vdupq_n_u32(0x6ED9EBA1u);
    const uint32x4_t k2 = vdupq_n_u32(0x8F1BBCDCu);
    const uint32x4_t k3 = vdupq_n_u32(0xCA62C1D6u);

    uint32x4_t abcd = vld1q_u32(state);
    uint32x4_t abcdSave = abcd;
    uint32_t e0 = state[4];
    uint32_t eSave = e0;
    uint32_t e1;

    uint32x4_t m0 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 0)));
    uint32x4_t m1 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 16)));
    uint32x4_t m2 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 32)));
    uint32x4_t m3 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 48)));

    uint32x4_t tmp;

    // Rounds 0..19
    tmp = vaddq_u32(m0, k0); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1cq_u32(abcd, e0, tmp); m0 = vsha1su1q_u32(vsha1su0q_u32(m0, m1, m2), m3);
    tmp = vaddq_u32(m1, k0); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1cq_u32(abcd, e1, tmp); m1 = vsha1su1q_u32(vsha1su0q_u32(m1, m2, m3), m0);
    tmp = vaddq_u32(m2, k0); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1cq_u32(abcd, e0, tmp); m2 = vsha1su1q_u32(vsha1su0q_u32(m2, m3, m0), m1);
    tmp = vaddq_u32(m3, k0); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1cq_u32(abcd, e1, tmp); m3 = vsha1su1q_u32(vsha1su0q_u32(m3, m0, m1), m2);
    tmp = vaddq_u32(m0, k0); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1cq_u32(abcd, e0, tmp); m0 = vsha1su1q_u32(vsha1su0q_u32(m0, m1, m2), m3);

    // Rounds 20..39
    tmp = vaddq_u32(m1, k1); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp); m1 = vsha1su1q_u32(vsha1su0q_u32(m1, m2, m3), m0);
    tmp = vaddq_u32(m2, k1); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e0, tmp); m2 = vsha1su1q_u32(vsha1su0q_u32(m2, m3, m0), m1);
    tmp = vaddq_u32(m3, k1); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp); m3 = vsha1su1q_u32(vsha1su0q_u32(m3, m0, m1), m2);
    tmp = vaddq_u32(m0, k1); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e0, tmp); m0 = vsha1su1q_u32(vsha1su0q_u32(m0, m1, m2), m3);
    tmp = vaddq_u32(m1, k1); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp); m1 = vsha1su1q_u32(vsha1su0q_u32(m1, m2, m3), m0);

    // Rounds 40..59
    tmp = vaddq_u32(m2, k2); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1mq_u32(abcd, e0, tmp); m2 = vsha1su1q_u32(vsha1su0q_u32(m2, m3, m0), m1);
    tmp = vaddq_u32(m3, k2); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1mq_u32(abcd, e1, tmp); m3 = vsha1su1q_u32(vsha1su0q_u32(m3, m0, m1), m2);
    tmp = vaddq_u32(m0, k2); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1mq_u32(abcd, e0, tmp); m0 = vsha1su1q_u32(vsha1su0q_u32(m0, m1, m2), m3);
    tmp = vaddq_u32(m1, k2); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1mq_u32(abcd, e1, tmp); m1 = vsha1su1q_u32(vsha1su0q_u32(m1, m2, m3), m0);
    tmp = vaddq_u32(m2, k2); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1mq_u32(abcd, e0, tmp); m2 = vsha1su1q_u32(vsha1su0q_u32(m2, m3, m0), m1);

    // Rounds 60..79
    tmp = vaddq_u32(m3, k3); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp); m3 = vsha1su1q_u32(vsha1su0q_u32(m3, m0, m1), m2);
    tmp = vaddq_u32(m0, k3); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e0, tmp);
    tmp = vaddq_u32(m1, k3); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp);
    tmp = vaddq_u32(m2, k3); e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e0, tmp);
    tmp = vaddq_u32(m3, k3); e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0)); abcd = vsha1pq_u32(abcd, e1, tmp);

    vst1q_u32(state, vaddq_u32(abcd, abcdSave));
    state[4] = e0 + eSave;
}
#endif

using Sha1CompressFn = void (*)(uint32_t state[5], const uint8_t block[64]);

inline Sha1CompressFn selectSha1Compress() {
#if defined(__aarch64__)
    if (getCpuFeatures().sha1) return sha1CompressArmv8;
#endif
    return sha1CompressScalar;
}

void sha1Hash(const uint8_t* data, size_t len, uint8_t out[20], Sha1CompressFn compress) {
    uint32_t st[5];
    memcpy(st, kSha1Init, sizeof(st));

    size_t i = 0;
    while (i + 64u <= len) {
        compress(st, data + i);
        i += 64u;
    }

    uint8_t tail[64];
    size_t rem = len - i;
    if (rem > 0u) memcpy(tail, data + i, rem);
    tail[rem++] = 0x80u;
    if (rem > 56u) {
        memset(tail + rem, 0, 64u - rem);
        compress(st, tail);
        rem = 0u;
    }
    memset(tail + rem, 0, 56u - rem);
    storeBe64(tail + 56, static_cast<uint64_t>(len) * 8ULL);
    compress(st, tail);

    for (int k = 0; k < 5; ++k) storeBe32(out + k * 4, st[k]);
}

// --- SHA-256 ---

constexpr uint32_t kSha256Init[8] = {
    0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
    0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
};

constexpr uint32_t kSha256K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
    0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
    0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
    0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
    0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

void sha256CompressScalar(uint32_t state[8], const uint8_t block[64]) {
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
        w[i] = loadBe32(block + i * 4);
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint32_t e = state[4], f = state[5], g = state[6], h = state[7];

    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + kSha256K[i] + w[i];
        uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;

        h = g; g = f; f = e; e = d + temp1;
        d = c; c = b; b = a; a = temp1 + temp2;
    }

    state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    state[4] += e; state[5] += f; state[6] += g; state[7] += h;
}

#if defined(__aarch64__)
__attribute__((target("crypto")))
void sha256CompressArmv8(uint32_t state[8], const uint8_t block[64]) {
    uint32x4_t s0 = vld1q_u32(state + 0);
    uint32x4_t s1 = vld1q_u32(state + 4);
    const uint32x4_t s0Save = s0;
    const uint32x4_t s1Save = s1;

    uint32x4_t m0 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 0)));
    uint32x4_t m1 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 16)));
    uint32x4_t m2 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 32)));
    uint32x4_t m3 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 48)));

#define SHA256_ROUND4(m, r)                                       \
    do {                                                          \
        uint32x4_t wk = vaddq_u32((m), vld1q_u32(kSha256K + (r))); \
        uint32x4_t t = s0;                                        \
        s0 = vsha256hq_u32(s0, s1, wk);                           \
        s1 = vsha256h2q_u32(s1, t, wk);                           \
    } while (0)

    SHA256_ROUND4(m0, 0);  m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
    SHA256_ROUND4(m1, 4);  m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
    SHA256_ROUND4(m2, 8);  m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
    SHA256_ROUND4(m3, 12); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

    SHA256_ROUND4(m0, 16); m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
    SHA256_ROUND4(m1, 20); m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
    SHA256_ROUND4(m2, 24); m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
    SHA256_ROUND4(m3, 28); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

    SHA256_ROUND4(m0, 32); m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
    SHA256_ROUND4(m1, 36); m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
    SHA256_ROUND4(m2, 40); m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
    SHA256_ROUND4(m3, 44); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

    SHA256_ROUND4(m0, 48);
    SHA256_ROUND4(m1, 52);
    SHA256_ROUND4(m2, 56);
    SHA256_ROUND4(m3, 60);

#undef SHA256_ROUND4

    vst1q_u32(state + 0, vaddq_u32(s0, s0Save));
    vst1q_u32(state + 4, vaddq_u32(s1, s1Save));
}
#endif

using Sha256CompressFn = void (*)(uint32_t state[8], const uint8_t block[64]);

inline Sha256CompressFn selectSha256Compress() {
#if defined(__aarch64__)
    if (getCpuFeatures().sha256) return sha256CompressArmv8;
#endif
    return sha256CompressScalar;
}

void sha256Hash(const uint8_t* data, size_t len, uint8_t out[32], Sha256CompressFn compress) {
    uint32_t st[8];
    memcpy(st, kSha256Init, sizeof(st));

    size_t i = 0;
    while (i + 64u <= len) {
        compress(st, data + i);
        i += 64u;
    }

    uint8_t tail[64];
    size_t rem = len - i;
    if (rem > 0u) memcpy(tail, data + i, rem);
    tail[rem++] = 0x80u;
    if (rem > 56u) {
        memset(tail + rem, 0, 64u - rem);
        compress(st, tail);
        rem = 0u;
    }
    memset(tail + rem, 0, 56u - rem);
    storeBe64(tail + 56, static_cast<uint64_t>(len) * 8ULL);
    compress(st, tail);

    for (int k = 0; k < 8; ++k) storeBe32(out + k * 4, st[k]);
}

inline bool hasTrailingZeroBitsSha1(const uint32_t st[5], int32_t bits) {
    if (bits <= 0) return true;
    if (bits <= 32) {
        uint32_t mask = (bits == 32) ? 0xFFFFFFFFu : ((1u << static_cast<unsigned>(bits)) - 1u);
        return (st[4] & mask) == 0u;
    }
    int32_t rem = bits;
    for (int idx = 4; idx >= 0 && rem > 0; --idx) {
        if (rem >= 32) {
            if (st[idx] != 0u) return false;
            rem -= 32;
        } else {
            uint32_t mask = (1u << static_cast<unsigned>(rem)) - 1u;
            return (st[idx] & mask) == 0u;
        }
    }
    return true;
}

}  // namespace

int32_t solveLogin5Hashcash(const uint8_t* prefix, size_t prefixLen, int32_t lengthBits,
                            const uint8_t seed8[8], uint8_t outSuffix16[16]) {
    if ((prefix == nullptr && prefixLen > 0u) || seed8 == nullptr || outSuffix16 == nullptr ||
        lengthBits < 0 || lengthBits > 160) {
        return -1;
    }

    const Sha1CompressFn compress = selectSha1Compress();

    // Precompute SHA-1 midstate for all full 64-byte blocks of prefix.
    uint32_t midState[5];
    memcpy(midState, kSha1Init, sizeof(midState));
    size_t fullBytes = prefixLen & ~static_cast<size_t>(63);
    for (size_t off = 0; off < fullBytes; off += 64u) {
        compress(midState, prefix + off);
    }

    const size_t prefixRem = prefixLen - fullBytes;
    const size_t totalLen = prefixLen + 16u;
    const uint64_t totalBits = static_cast<uint64_t>(totalLen) * 8ULL;

    // Prepare 1 or 2 tail blocks containing prefixRem + 16-byte suffix + SHA-1 padding.
    // Total tail payload = prefixRem + 16 <= 79 bytes -> fits in 1 block (<=55) or 2 blocks (56..119).
    const size_t tailPayload = prefixRem + 16u;
    const bool twoBlocks = (tailPayload > 55u);
    uint8_t blocks[128];
    memset(blocks, 0, sizeof(blocks));
    if (prefixRem > 0u) {
        memcpy(blocks, prefix + fullBytes, prefixRem);
    }
    blocks[tailPayload] = 0x80u;
    if (twoBlocks) {
        storeBe64(blocks + 120, totalBits);
    } else {
        storeBe64(blocks + 56, totalBits);
    }

    // Initialize 128-bit suffix: suffix[0..7] = seed8 (big-endian hi), suffix[8..15] = 0 (lo).
    uint64_t hiBe = 0;
    memcpy(&hiBe, seed8, 8);
    uint64_t hi = __builtin_bswap64(hiBe);
    uint64_t lo = 0;

    int32_t iters = 0;
    while (true) {
        storeBe64(blocks + prefixRem, hi);
        storeBe64(blocks + prefixRem + 8u, lo);

        uint32_t st[5] = {midState[0], midState[1], midState[2], midState[3], midState[4]};
        compress(st, blocks);
        if (twoBlocks) {
            compress(st, blocks + 64);
        }

        if (hasTrailingZeroBitsSha1(st, lengthBits)) {
            storeBe64(outSuffix16, hi);
            storeBe64(outSuffix16 + 8, lo);
            return iters;
        }

        // Exact match to Login5Api.java:
        // incrementCtr(suffix, 15);
        // incrementCtr(suffix, 7);
        if (++lo == 0ULL) ++hi;
        ++hi;
        ++iters;
    }
}

bool pbkdf2HmacSha1(const uint8_t* pass, size_t passLen,
                    const uint8_t* salt, size_t saltLen,
                    int32_t iterations, uint8_t* outDk, size_t dkLen) {
    if (iterations <= 0 || iterations > 0x100000 || dkLen == 0u || dkLen > 0x100000u ||
        outDk == nullptr) {
        return false;
    }

    const Sha1CompressFn compress = selectSha1Compress();

    // Prepare 64-byte key block for HMAC-SHA1.
    uint8_t kBlock[64];
    memset(kBlock, 0, sizeof(kBlock));
    if (passLen > 64u) {
        sha1Hash(pass, passLen, kBlock, compress);
    } else if (passLen > 0u && pass != nullptr) {
        memcpy(kBlock, pass, passLen);
    }

    // Precompute ipad and opad initial SHA-1 states ONCE.
    uint8_t pad[64];
    uint32_t ipadState[5];
    memcpy(ipadState, kSha1Init, sizeof(ipadState));
    for (int i = 0; i < 64; ++i) pad[i] = kBlock[i] ^ 0x36u;
    compress(ipadState, pad);

    uint32_t opadState[5];
    memcpy(opadState, kSha1Init, sizeof(opadState));
    for (int i = 0; i < 64; ++i) pad[i] = kBlock[i] ^ 0x5Cu;
    compress(opadState, pad);

    // Pre-padded 64-byte buffers for 20-byte U_j inner and outer hashes (64 + 20 = 84 bytes = 672 bits).
    uint8_t innerBlock[64];
    memset(innerBlock, 0, sizeof(innerBlock));
    innerBlock[20] = 0x80u;
    storeBe64(innerBlock + 56, 84ULL * 8ULL);

    uint8_t outerBlock[64];
    memset(outerBlock, 0, sizeof(outerBlock));
    outerBlock[20] = 0x80u;
    storeBe64(outerBlock + 56, 84ULL * 8ULL);

    const size_t numBlocks = (dkLen + 19u) / 20u;
    for (size_t blk = 1; blk <= numBlocks; ++blk) {
        // U_1 = HMAC(pass, salt || INT_32_BE(blk))
        uint32_t st[5];
        memcpy(st, ipadState, sizeof(st));

        size_t off = 0;
        while (off + 64u <= saltLen) {
            compress(st, salt + off);
            off += 64u;
        }

        uint8_t tail[64];
        size_t rem = saltLen - off;
        if (rem > 0u && salt != nullptr) memcpy(tail, salt + off, rem);
        uint8_t blkBe[4];
        storeBe32(blkBe, static_cast<uint32_t>(blk));
        for (int k = 0; k < 4; ++k) {
            tail[rem++] = blkBe[k];
            if (rem == 64u) {
                compress(st, tail);
                rem = 0u;
            }
        }
        tail[rem++] = 0x80u;
        if (rem > 56u) {
            memset(tail + rem, 0, 64u - rem);
            compress(st, tail);
            rem = 0u;
        }
        memset(tail + rem, 0, 56u - rem);
        storeBe64(tail + 56, (64ULL + static_cast<uint64_t>(saltLen) + 4ULL) * 8ULL);
        compress(st, tail);

        for (int k = 0; k < 5; ++k) storeBe32(outerBlock + k * 4, st[k]);
        memcpy(st, opadState, sizeof(st));
        compress(st, outerBlock);

        uint32_t acc[5] = {st[0], st[1], st[2], st[3], st[4]};
        uint32_t u[5]   = {st[0], st[1], st[2], st[3], st[4]};

        for (int32_t j = 1; j < iterations; ++j) {
            for (int k = 0; k < 5; ++k) storeBe32(innerBlock + k * 4, u[k]);
            memcpy(st, ipadState, sizeof(st));
            compress(st, innerBlock);

            for (int k = 0; k < 5; ++k) storeBe32(outerBlock + k * 4, st[k]);
            memcpy(u, opadState, sizeof(u));
            compress(u, outerBlock);

            acc[0] ^= u[0];
            acc[1] ^= u[1];
            acc[2] ^= u[2];
            acc[3] ^= u[3];
            acc[4] ^= u[4];
        }

        uint8_t digest[20];
        for (int k = 0; k < 5; ++k) storeBe32(digest + k * 4, acc[k]);

        size_t outOff = (blk - 1u) * 20u;
        size_t copyLen = std::min<size_t>(20u, dkLen - outOff);
        memcpy(outDk + outOff, digest, copyLen);
    }

    return true;
}

bool pbkdf2HmacSha256(const uint8_t* pass, size_t passLen,
                      const uint8_t* salt, size_t saltLen,
                      int32_t iterations, uint8_t* outDk, size_t dkLen) {
    if (iterations <= 0 || iterations > 0x100000 || dkLen == 0u || dkLen > 0x100000u ||
        outDk == nullptr) {
        return false;
    }

    const Sha256CompressFn compress = selectSha256Compress();

    uint8_t kBlock[64];
    memset(kBlock, 0, sizeof(kBlock));
    if (passLen > 64u) {
        sha256Hash(pass, passLen, kBlock, compress);
    } else if (passLen > 0u && pass != nullptr) {
        memcpy(kBlock, pass, passLen);
    }

    uint8_t pad[64];
    uint32_t ipadState[8];
    memcpy(ipadState, kSha256Init, sizeof(ipadState));
    for (int i = 0; i < 64; ++i) pad[i] = kBlock[i] ^ 0x36u;
    compress(ipadState, pad);

    uint32_t opadState[8];
    memcpy(opadState, kSha256Init, sizeof(opadState));
    for (int i = 0; i < 64; ++i) pad[i] = kBlock[i] ^ 0x5Cu;
    compress(opadState, pad);

    // Pre-padded 64-byte buffers for 32-byte U_j inner/outer hashes (64 + 32 = 96 bytes = 768 bits).
    uint8_t innerBlock[64];
    memset(innerBlock, 0, sizeof(innerBlock));
    innerBlock[32] = 0x80u;
    storeBe64(innerBlock + 56, 96ULL * 8ULL);

    uint8_t outerBlock[64];
    memset(outerBlock, 0, sizeof(outerBlock));
    outerBlock[32] = 0x80u;
    storeBe64(outerBlock + 56, 96ULL * 8ULL);

    const size_t numBlocks = (dkLen + 31u) / 32u;
    for (size_t blk = 1; blk <= numBlocks; ++blk) {
        uint32_t st[8];
        memcpy(st, ipadState, sizeof(st));

        size_t off = 0;
        while (off + 64u <= saltLen) {
            compress(st, salt + off);
            off += 64u;
        }

        uint8_t tail[64];
        size_t rem = saltLen - off;
        if (rem > 0u && salt != nullptr) memcpy(tail, salt + off, rem);
        uint8_t blkBe[4];
        storeBe32(blkBe, static_cast<uint32_t>(blk));
        for (int k = 0; k < 4; ++k) {
            tail[rem++] = blkBe[k];
            if (rem == 64u) {
                compress(st, tail);
                rem = 0u;
            }
        }
        tail[rem++] = 0x80u;
        if (rem > 56u) {
            memset(tail + rem, 0, 64u - rem);
            compress(st, tail);
            rem = 0u;
        }
        memset(tail + rem, 0, 56u - rem);
        storeBe64(tail + 56, (64ULL + static_cast<uint64_t>(saltLen) + 4ULL) * 8ULL);
        compress(st, tail);

        for (int k = 0; k < 8; ++k) storeBe32(outerBlock + k * 4, st[k]);
        memcpy(st, opadState, sizeof(st));
        compress(st, outerBlock);

        uint32_t acc[8];
        uint32_t u[8];
        memcpy(acc, st, sizeof(acc));
        memcpy(u, st, sizeof(u));

        for (int32_t j = 1; j < iterations; ++j) {
            for (int k = 0; k < 8; ++k) storeBe32(innerBlock + k * 4, u[k]);
            memcpy(st, ipadState, sizeof(st));
            compress(st, innerBlock);

            for (int k = 0; k < 8; ++k) storeBe32(outerBlock + k * 4, st[k]);
            memcpy(u, opadState, sizeof(u));
            compress(u, outerBlock);

            for (int k = 0; k < 8; ++k) acc[k] ^= u[k];
        }

        uint8_t digest[32];
        for (int k = 0; k < 8; ++k) storeBe32(digest + k * 4, acc[k]);

        size_t outOff = (blk - 1u) * 32u;
        size_t copyLen = std::min<size_t>(32u, dkLen - outOff);
        memcpy(outDk + outOff, digest, copyLen);
    }

    return true;
}

}  // namespace librespot
