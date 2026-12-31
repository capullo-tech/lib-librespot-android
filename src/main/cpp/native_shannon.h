#ifndef LIBRESPOT_NATIVE_SHANNON_H
#define LIBRESPOT_NATIVE_SHANNON_H

#include <stddef.h>
#include <stdint.h>

namespace librespot {

// Fixed-size Shannon cipher state stored inside a Java-owned DirectByteBuffer
// (GC-managed, zero native leak risk). Must fit within kShannonStateStride bytes.
struct alignas(16) NativeShannonState {
    uint32_t R[16];
    uint32_t CRC[16];
    uint32_t initR[16];
    uint32_t konst;
    uint32_t sbuf;
    uint32_t mbuf;
    uint32_t nbuf;
    uint32_t rIdx;
    uint32_t crcIdx;
};

static constexpr size_t kShannonStateStride = 256;
static_assert(sizeof(NativeShannonState) <= kShannonStateStride, "NativeShannonState exceeds stride");

void shannonKey(NativeShannonState* st, const uint8_t* key, size_t keyLen);
void shannonNonce(NativeShannonState* st, const uint8_t* nonce, size_t nonceLen);
void shannonNonceU32Be(NativeShannonState* st, uint32_t nonce);
void shannonStream(NativeShannonState* st, uint8_t* buf, size_t len);
void shannonMacOnly(NativeShannonState* st, const uint8_t* buf, size_t len);
void shannonEncrypt(NativeShannonState* st, uint8_t* buf, size_t len);
void shannonDecrypt(NativeShannonState* st, uint8_t* buf, size_t len);
void shannonFinish(NativeShannonState* st, uint8_t* macOut, size_t macLen);

}  // namespace librespot

#endif  // LIBRESPOT_NATIVE_SHANNON_H
