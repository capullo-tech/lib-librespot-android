#ifndef LIBRESPOT_SHA_HASH_H
#define LIBRESPOT_SHA_HASH_H

#include <stddef.h>
#include <stdint.h>

namespace librespot {

// Solves Spotify Login5 Hashcash PoW challenge using SHA-1 (ARMv8 HW SHA-1 when available).
// Returns iteration count (>= 0) on success, or -1 on invalid arguments.
int32_t solveLogin5Hashcash(const uint8_t* prefix, size_t prefixLen, int32_t lengthBits,
                            const uint8_t seed8[8], uint8_t outSuffix16[16]);

// PBKDF2-HMAC-SHA1 (RFC 2898) with precomputed ipad/opad states.
bool pbkdf2HmacSha1(const uint8_t* pass, size_t passLen,
                    const uint8_t* salt, size_t saltLen,
                    int32_t iterations, uint8_t* outDk, size_t dkLen);

// PBKDF2-HMAC-SHA256 (RFC 2898) with precomputed ipad/opad states.
bool pbkdf2HmacSha256(const uint8_t* pass, size_t passLen,
                      const uint8_t* salt, size_t saltLen,
                      int32_t iterations, uint8_t* outDk, size_t dkLen);

}  // namespace librespot

#endif  // LIBRESPOT_SHA_HASH_H
