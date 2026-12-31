#include "native_shannon.h"

#include <cstring>

namespace librespot {

namespace {

constexpr int kN = 16;
constexpr int kFold = kN;
constexpr uint32_t kInitKonst = 0x6996c53aU;
constexpr int kKeyP = 13;

inline uint32_t rotl32(uint32_t x, int k) {
    return (x << k) | (x >> (32 - k));
}

inline uint32_t sbox1(uint32_t i) {
    i ^= rotl32(i, 5) | rotl32(i, 7);
    i ^= rotl32(i, 19) | rotl32(i, 22);
    return i;
}

inline uint32_t sbox2(uint32_t i) {
    i ^= rotl32(i, 7) | rotl32(i, 22);
    i ^= rotl32(i, 5) | rotl32(i, 19);
    return i;
}

inline uint32_t loadLe32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

inline void storeLe32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFFU);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFFU);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFFU);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFFU);
}

inline void cycle(NativeShannonState* st) {
    uint32_t* R = st->R;
    const uint32_t base = st->rIdx;
    uint32_t t = R[(base + 12) & 15] ^ R[(base + 13) & 15] ^ st->konst;
    t = sbox1(t) ^ rotl32(R[base], 1);

    // O(1) ring advance replaces shifting 15 words every cycle
    R[base] = t;
    const uint32_t nextBase = (base + 1) & 15;
    st->rIdx = nextBase;

    t = sbox2(R[(nextBase + 2) & 15] ^ R[(nextBase + 15) & 15]);
    R[nextBase] ^= t;
    st->sbuf = t ^ R[(nextBase + 8) & 15] ^ R[(nextBase + 12) & 15];
}

inline void crcFunc(NativeShannonState* st, uint32_t word) {
    uint32_t* CRC = st->CRC;
    const uint32_t cBase = st->crcIdx;
    uint32_t t = CRC[cBase] ^ CRC[(cBase + 2) & 15] ^ CRC[(cBase + 15) & 15] ^ word;
    CRC[cBase] = t;
    st->crcIdx = (cBase + 1) & 15;
}

inline void macFunc(NativeShannonState* st, uint32_t word) {
    crcFunc(st, word);
    st->R[(st->rIdx + kKeyP) & 15] ^= word;
}

inline void diffuse(NativeShannonState* st) {
    for (int i = 0; i < kFold; ++i) {
        cycle(st);
    }
}

void loadKey(NativeShannonState* st, const uint8_t* key, size_t len) {
    size_t i = 0;
    for (; i + 4 <= len; i += 4) {
        st->R[(st->rIdx + kKeyP) & 15] ^= loadLe32(key + i);
        cycle(st);
    }

    if (i < len) {
        uint8_t extra[4] = {0, 0, 0, 0};
        for (size_t j = 0; i < len; ++i, ++j) {
            extra[j] = key[i];
        }
        st->R[(st->rIdx + kKeyP) & 15] ^= loadLe32(extra);
        cycle(st);
    }

    st->R[(st->rIdx + kKeyP) & 15] ^= static_cast<uint32_t>(len);
    cycle(st);

    // Save logical R[0..15] into CRC[0..15] with crcIdx = 0
    for (int k = 0; k < kN; ++k) {
        st->CRC[k] = st->R[(st->rIdx + k) & 15];
    }
    st->crcIdx = 0;

    diffuse(st);

    // Note: diffuse() runs exactly 16 cycles so rIdx returns to its pre-diffuse value!
    for (int k = 0; k < kN; ++k) {
        st->R[(st->rIdx + k) & 15] ^= st->CRC[k];
    }
}

}  // namespace

void shannonKey(NativeShannonState* st, const uint8_t* key, size_t keyLen) {
    st->R[0] = 1;
    st->R[1] = 1;
    for (int i = 2; i < kN; ++i) {
        st->R[i] = st->R[i - 1] + st->R[i - 2];
    }
    st->rIdx = 0;
    st->crcIdx = 0;
    st->konst = kInitKonst;

    loadKey(st, key, keyLen);
    st->konst = st->R[st->rIdx];
    for (int k = 0; k < kN; ++k) {
        st->initR[k] = st->R[(st->rIdx + k) & 15];
    }
    st->nbuf = 0;
    st->sbuf = 0;
    st->mbuf = 0;
}

void shannonNonce(NativeShannonState* st, const uint8_t* nonce, size_t nonceLen) {
    std::memcpy(st->R, st->initR, sizeof(st->R));
    st->rIdx = 0;
    st->crcIdx = 0;
    st->konst = kInitKonst;
    loadKey(st, nonce, nonceLen);
    st->konst = st->R[st->rIdx];
    st->nbuf = 0;
}

void shannonNonceU32Be(NativeShannonState* st, uint32_t nonce) {
    uint8_t nb[4] = {
            static_cast<uint8_t>((nonce >> 24) & 0xFFU),
            static_cast<uint8_t>((nonce >> 16) & 0xFFU),
            static_cast<uint8_t>((nonce >> 8) & 0xFFU),
            static_cast<uint8_t>(nonce & 0xFFU),
    };
    shannonNonce(st, nb, 4);
}

void shannonStream(NativeShannonState* st, uint8_t* buf, size_t n) {
    size_t i = 0;
    while (st->nbuf != 0 && n != 0) {
        buf[i++] ^= static_cast<uint8_t>(st->sbuf & 0xFFU);
        st->sbuf >>= 8;
        st->nbuf -= 8;
        --n;
    }

    while (n >= 4) {
        cycle(st);
        uint32_t w = loadLe32(buf + i) ^ st->sbuf;
        storeLe32(buf + i, w);
        i += 4;
        n -= 4;
    }

    if (n != 0) {
        cycle(st);
        st->nbuf = 32;
        while (st->nbuf != 0 && n != 0) {
            buf[i++] ^= static_cast<uint8_t>(st->sbuf & 0xFFU);
            st->sbuf >>= 8;
            st->nbuf -= 8;
            --n;
        }
    }
}

void shannonMacOnly(NativeShannonState* st, const uint8_t* buf, size_t n) {
    size_t i = 0;
    if (st->nbuf != 0) {
        while (st->nbuf != 0 && n != 0) {
            st->mbuf ^= static_cast<uint32_t>(buf[i++]) << (32 - st->nbuf);
            st->nbuf -= 8;
            --n;
        }
        if (st->nbuf != 0) return;
        macFunc(st, st->mbuf);
    }

    while (n >= 4) {
        cycle(st);
        macFunc(st, loadLe32(buf + i));
        i += 4;
        n -= 4;
    }

    if (n != 0) {
        cycle(st);
        st->mbuf = 0;
        st->nbuf = 32;
        while (st->nbuf != 0 && n != 0) {
            st->mbuf ^= static_cast<uint32_t>(buf[i++]) << (32 - st->nbuf);
            st->nbuf -= 8;
            --n;
        }
    }
}

void shannonEncrypt(NativeShannonState* st, uint8_t* buf, size_t n) {
    size_t i = 0;
    if (st->nbuf != 0) {
        while (st->nbuf != 0 && n != 0) {
            const uint32_t shift = 32 - st->nbuf;
            st->mbuf ^= static_cast<uint32_t>(buf[i]) << shift;
            buf[i] ^= static_cast<uint8_t>((st->sbuf >> shift) & 0xFFU);
            ++i;
            st->nbuf -= 8;
            --n;
        }
        if (st->nbuf != 0) return;
        macFunc(st, st->mbuf);
    }

    while (n >= 4) {
        cycle(st);
        uint32_t t = loadLe32(buf + i);
        macFunc(st, t);
        storeLe32(buf + i, t ^ st->sbuf);
        i += 4;
        n -= 4;
    }

    if (n != 0) {
        cycle(st);
        st->mbuf = 0;
        st->nbuf = 32;
        while (st->nbuf != 0 && n != 0) {
            const uint32_t shift = 32 - st->nbuf;
            st->mbuf ^= static_cast<uint32_t>(buf[i]) << shift;
            buf[i] ^= static_cast<uint8_t>((st->sbuf >> shift) & 0xFFU);
            ++i;
            st->nbuf -= 8;
            --n;
        }
    }
}

void shannonDecrypt(NativeShannonState* st, uint8_t* buf, size_t n) {
    size_t i = 0;
    if (st->nbuf != 0) {
        while (st->nbuf != 0 && n != 0) {
            const uint32_t shift = 32 - st->nbuf;
            buf[i] ^= static_cast<uint8_t>((st->sbuf >> shift) & 0xFFU);
            st->mbuf ^= static_cast<uint32_t>(buf[i]) << shift;
            ++i;
            st->nbuf -= 8;
            --n;
        }
        if (st->nbuf != 0) return;
        macFunc(st, st->mbuf);
    }

    while (n >= 4) {
        cycle(st);
        uint32_t t = loadLe32(buf + i) ^ st->sbuf;
        macFunc(st, t);
        storeLe32(buf + i, t);
        i += 4;
        n -= 4;
    }

    if (n != 0) {
        cycle(st);
        st->mbuf = 0;
        st->nbuf = 32;
        while (st->nbuf != 0 && n != 0) {
            const uint32_t shift = 32 - st->nbuf;
            buf[i] ^= static_cast<uint8_t>((st->sbuf >> shift) & 0xFFU);
            st->mbuf ^= static_cast<uint32_t>(buf[i]) << shift;
            ++i;
            st->nbuf -= 8;
            --n;
        }
    }
}

void shannonFinish(NativeShannonState* st, uint8_t* macOut, size_t n) {
    if (st->nbuf != 0) {
        macFunc(st, st->mbuf);
    }

    cycle(st);
    st->R[(st->rIdx + kKeyP) & 15] ^= (kInitKonst ^ (st->nbuf << 3));
    st->nbuf = 0;

    for (int j = 0; j < kN; ++j) {
        st->R[(st->rIdx + j) & 15] ^= st->CRC[(st->crcIdx + j) & 15];
    }
    diffuse(st);

    size_t i = 0;
    while (n > 0) {
        cycle(st);
        if (n >= 4) {
            storeLe32(macOut + i, st->sbuf);
            n -= 4;
            i += 4;
        } else {
            for (size_t j = 0; j < n; ++j) {
                macOut[i + j] = static_cast<uint8_t>((st->sbuf >> (j * 8)) & 0xFFU);
            }
            break;
        }
    }
}

}  // namespace librespot
