#ifndef LIBRESPOT_AES_CTR_H
#define LIBRESPOT_AES_CTR_H

#include <stddef.h>
#include <stdint.h>

namespace librespot {

// Pre-expanded AES-128 round keys (11 x 16 = 176 bytes).
// Stored in a 192-byte Java DirectByteBuffer so GC frees it automatically with zero leaks.
struct alignas(16) NativeAes128Key {
    uint8_t roundKeys[11][16];

    void expand(const uint8_t key[16]);
};

static_assert(sizeof(NativeAes128Key) <= 192, "NativeAes128Key must fit in 192-byte DirectByteBuffer");

// Returns true if this CPU supports hardware-accelerated AES (ARMv8 CE or x86_64 AES-NI).
bool hasHardwareAes();

// AES-128-CTR transform using Spotify's fixed AUDIO_AES_IV + chunkIndex * (CHUNK_SIZE / 16).
// Supports in-place (src == dst) and out-of-place (src != dst) decryption/encryption.
void aes128CtrSpotifyChunk(const NativeAes128Key& key, int32_t chunkIndex,
                           const uint8_t* src, uint8_t* dst, size_t len);

}  // namespace librespot

#endif  // LIBRESPOT_AES_CTR_H
