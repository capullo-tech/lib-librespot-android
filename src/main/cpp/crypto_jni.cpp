#include <jni.h>
#include <stdint.h>
#include <zlib.h>

#include <cstring>
#include <vector>

#include "aes_ctr.h"
#include "sha_hash.h"

namespace {

inline librespot::NativeAes128Key* aesKeyFromAddr(jlong addr) {
    return reinterpret_cast<librespot::NativeAes128Key*>(static_cast<uintptr_t>(addr));
}

static const int8_t kB64Lut[128] = {
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
    -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,62,-1,-1,-1,63,
    52,53,54,55,56,57,58,59,60,61,-1,-1,-1,-2,-1,-1,
    -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9,10,11,12,13,14,
    15,16,17,18,19,20,21,22,23,24,25,-1,-1,-1,-1,-1,
    -1,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,
    41,42,43,44,45,46,47,48,49,50,51,-1,-1,-1,-1,-1
};

void appendBase64Decoded(const char* src, size_t len, std::vector<uint8_t>* out) {
    uint32_t acc = 0;
    int bits = 0;
    for (size_t i = 0; i < len; ++i) {
        uint8_t c = static_cast<uint8_t>(src[i]);
        if (c >= 128u) continue;
        int8_t v = kB64Lut[c];
        if (v == -2) break;  // '=' padding
        if (v < 0) continue; // whitespace
        acc = (acc << 6) | static_cast<uint32_t>(v);
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out->push_back(static_cast<uint8_t>((acc >> bits) & 0xFFu));
        }
    }
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeDirectAddress(
        JNIEnv* env, jclass, jobject directBuf, jint minCapacity) {
    if (directBuf == nullptr || minCapacity <= 0) return 0;
    if (env->GetDirectBufferCapacity(directBuf) < minCapacity) return 0;
    void* ptr = env->GetDirectBufferAddress(directBuf);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ptr));
}

// --- AES-128-CTR JNI ---

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeHasHardwareAes(JNIEnv*, jclass) {
    return librespot::hasHardwareAes() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeAesExpandKey(
        JNIEnv* env, jclass, jlong keyAddr, jbyteArray rawKeyArr) {
    auto* k = aesKeyFromAddr(keyAddr);
    if (k == nullptr || rawKeyArr == nullptr || env->GetArrayLength(rawKeyArr) != 16) {
        return JNI_FALSE;
    }
    uint8_t raw[16];
    env->GetByteArrayRegion(rawKeyArr, 0, 16, reinterpret_cast<jbyte*>(raw));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
    k->expand(raw);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeAesCtrDecryptChunk(
        JNIEnv* env, jclass, jlong keyAddr, jint chunkIndex,
        jbyteArray srcArr, jbyteArray dstArr, jint len) {
    const auto* k = aesKeyFromAddr(keyAddr);
    if (k == nullptr || srcArr == nullptr || dstArr == nullptr || len < 0) {
        return JNI_FALSE;
    }
    if (len == 0) return JNI_TRUE;
    if (env->GetArrayLength(srcArr) < len || env->GetArrayLength(dstArr) < len) {
        return JNI_FALSE;
    }

    const bool sameArray = env->IsSameObject(srcArr, dstArr) == JNI_TRUE;
    if (sameArray) {
        auto* ptr = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(srcArr, nullptr));
        if (ptr == nullptr) return JNI_FALSE;
        librespot::aes128CtrSpotifyChunk(*k, chunkIndex, ptr, ptr, static_cast<size_t>(len));
        env->ReleasePrimitiveArrayCritical(srcArr, ptr, 0);
        return JNI_TRUE;
    }

    auto* src = static_cast<const uint8_t*>(env->GetPrimitiveArrayCritical(srcArr, nullptr));
    if (src == nullptr) return JNI_FALSE;
    auto* dst = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(dstArr, nullptr));
    if (dst == nullptr) {
        env->ReleasePrimitiveArrayCritical(srcArr, const_cast<uint8_t*>(src), JNI_ABORT);
        return JNI_FALSE;
    }
    librespot::aes128CtrSpotifyChunk(*k, chunkIndex, src, dst, static_cast<size_t>(len));
    env->ReleasePrimitiveArrayCritical(dstArr, dst, 0);
    env->ReleasePrimitiveArrayCritical(srcArr, const_cast<uint8_t*>(src), JNI_ABORT);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeAesCtrDecryptDirect(
        JNIEnv* env, jclass, jlong keyAddr, jint chunkIndex,
        jobject srcBuf, jobject dstBuf, jint len) {
    const auto* k = aesKeyFromAddr(keyAddr);
    if (k == nullptr || srcBuf == nullptr || dstBuf == nullptr || len < 0) {
        return JNI_FALSE;
    }
    if (len == 0) return JNI_TRUE;
    if (env->GetDirectBufferCapacity(srcBuf) < len || env->GetDirectBufferCapacity(dstBuf) < len) {
        return JNI_FALSE;
    }
    const auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuf));
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuf));
    if (src == nullptr || dst == nullptr) return JNI_FALSE;

    librespot::aes128CtrSpotifyChunk(*k, chunkIndex, src, dst, static_cast<size_t>(len));
    return JNI_TRUE;
}

// --- Login5 Hashcash JNI ---

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeSolveHashcash(
        JNIEnv* env, jclass, jbyteArray prefixArr, jint lengthBits,
        jbyteArray seedArr, jbyteArray outSuffixArr) {
    if (prefixArr == nullptr || seedArr == nullptr || outSuffixArr == nullptr) return -1;
    jsize prefixLen = env->GetArrayLength(prefixArr);
    if (prefixLen < 0 || prefixLen > 256 ||
        env->GetArrayLength(seedArr) < 8 ||
        env->GetArrayLength(outSuffixArr) < 16) {
        return -1;
    }

    uint8_t prefix[256];
    if (prefixLen > 0) {
        env->GetByteArrayRegion(prefixArr, 0, prefixLen, reinterpret_cast<jbyte*>(prefix));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return -1; }
    }
    uint8_t seed[8];
    env->GetByteArrayRegion(seedArr, 0, 8, reinterpret_cast<jbyte*>(seed));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return -1; }

    uint8_t outSuffix[16];
    int32_t iters = librespot::solveLogin5Hashcash(
            prefix, static_cast<size_t>(prefixLen), lengthBits, seed, outSuffix);
    if (iters < 0) return -1;

    env->SetByteArrayRegion(outSuffixArr, 0, 16, reinterpret_cast<const jbyte*>(outSuffix));
    return iters;
}

// --- PBKDF2 JNI ---

JNIEXPORT jbyteArray JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativePbkdf2(
        JNIEnv* env, jclass, jint alg, jbyteArray passArr, jbyteArray saltArr,
        jint iterations, jint dkLen) {
    if (passArr == nullptr || saltArr == nullptr || iterations <= 0 || dkLen <= 0 || dkLen > 0x100000) {
        return nullptr;
    }
    jsize passLen = env->GetArrayLength(passArr);
    jsize saltLen = env->GetArrayLength(saltArr);
    if (passLen < 0 || saltLen < 0) return nullptr;

    jbyteArray outArr = env->NewByteArray(dkLen);
    if (outArr == nullptr) return nullptr;

    if (passLen <= 256 && saltLen <= 256 && dkLen <= 256) {
        uint8_t pass[256];
        uint8_t salt[256];
        uint8_t dk[256];
        if (passLen > 0) {
            env->GetByteArrayRegion(passArr, 0, passLen, reinterpret_cast<jbyte*>(pass));
            if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
        }
        if (saltLen > 0) {
            env->GetByteArrayRegion(saltArr, 0, saltLen, reinterpret_cast<jbyte*>(salt));
            if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
        }
        bool ok = false;
        if (alg == 1) {
            ok = librespot::pbkdf2HmacSha1(pass, static_cast<size_t>(passLen),
                                           salt, static_cast<size_t>(saltLen),
                                           iterations, dk, static_cast<size_t>(dkLen));
        } else if (alg == 256) {
            ok = librespot::pbkdf2HmacSha256(pass, static_cast<size_t>(passLen),
                                             salt, static_cast<size_t>(saltLen),
                                             iterations, dk, static_cast<size_t>(dkLen));
        }
        if (!ok) return nullptr;
        env->SetByteArrayRegion(outArr, 0, dkLen, reinterpret_cast<const jbyte*>(dk));
        return outArr;
    }

    auto* passPtr = passLen > 0 ? static_cast<const uint8_t*>(env->GetPrimitiveArrayCritical(passArr, nullptr)) : nullptr;
    auto* saltPtr = saltLen > 0 ? static_cast<const uint8_t*>(env->GetPrimitiveArrayCritical(saltArr, nullptr)) : nullptr;
    auto* dkPtr = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(outArr, nullptr));
    bool ok = false;
    if (dkPtr != nullptr && (passLen == 0 || passPtr != nullptr) && (saltLen == 0 || saltPtr != nullptr)) {
        if (alg == 1) {
            ok = librespot::pbkdf2HmacSha1(passPtr, static_cast<size_t>(passLen),
                                           saltPtr, static_cast<size_t>(saltLen),
                                           iterations, dkPtr, static_cast<size_t>(dkLen));
        } else if (alg == 256) {
            ok = librespot::pbkdf2HmacSha256(passPtr, static_cast<size_t>(passLen),
                                             saltPtr, static_cast<size_t>(saltLen),
                                             iterations, dkPtr, static_cast<size_t>(dkLen));
        }
    }
    if (dkPtr != nullptr) env->ReleasePrimitiveArrayCritical(outArr, dkPtr, ok ? 0 : JNI_ABORT);
    if (saltPtr != nullptr) env->ReleasePrimitiveArrayCritical(saltArr, const_cast<uint8_t*>(saltPtr), JNI_ABORT);
    if (passPtr != nullptr) env->ReleasePrimitiveArrayCritical(passArr, const_cast<uint8_t*>(passPtr), JNI_ABORT);

    return ok ? outArr : nullptr;
}

// --- Fused Base64 + GZIP inflate JNI ---

JNIEXPORT jbyteArray JNICALL
Java_xyz_gianlu_librespot_crypto_NativeCrypto_nativeBase64Gunzip(
        JNIEnv* env, jclass, jobjectArray partsArr) {
    if (partsArr == nullptr) return nullptr;
    jsize count = env->GetArrayLength(partsArr);
    if (count <= 0) return env->NewByteArray(0);

    std::vector<uint8_t> gz;
    gz.reserve(1024);
    for (jsize i = 0; i < count; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(partsArr, i));
        if (jstr == nullptr) continue;
        const char* utf = env->GetStringUTFChars(jstr, nullptr);
        if (utf != nullptr) {
            jsize ulen = env->GetStringUTFLength(jstr);
            gz.reserve(gz.size() + static_cast<size_t>(ulen) * 3u / 4u + 4u);
            appendBase64Decoded(utf, static_cast<size_t>(ulen), &gz);
            env->ReleaseStringUTFChars(jstr, utf);
        }
        env->DeleteLocalRef(jstr);
    }

    if (gz.empty()) return env->NewByteArray(0);

    z_stream zs{};
    if (inflateInit2(&zs, 16 + MAX_WBITS) != Z_OK) {
        return nullptr;
    }

    zs.next_in = gz.data();
    zs.avail_in = static_cast<uInt>(gz.size());

    size_t estOut = gz.size() * 3u;
    if (gz.size() >= 18u) {
        uint32_t isize = static_cast<uint32_t>(gz[gz.size() - 4])
                       | (static_cast<uint32_t>(gz[gz.size() - 3]) << 8)
                       | (static_cast<uint32_t>(gz[gz.size() - 2]) << 16)
                       | (static_cast<uint32_t>(gz[gz.size() - 1]) << 24);
        if (isize > 0 && isize <= 4u * 1024u * 1024u) {
            estOut = isize;
        }
    }

    constexpr size_t kMaxInflateBytes = 32u * 1024u * 1024u;
    std::vector<uint8_t> out(estOut > 256u ? estOut : 256u);
    size_t totalOut = 0;
    int ret = Z_OK;
    while (true) {
        if (totalOut == out.size()) {
            size_t nextSize = out.size() * 2u;
            if (nextSize > kMaxInflateBytes) {
                inflateEnd(&zs);
                return nullptr;
            }
            out.resize(nextSize);
        }
        zs.next_out = out.data() + totalOut;
        zs.avail_out = static_cast<uInt>(out.size() - totalOut);
        ret = inflate(&zs, Z_NO_FLUSH);
        totalOut = out.size() - zs.avail_out;
        if (ret == Z_STREAM_END) {
            if (zs.avail_in >= 2u && zs.next_in[0] == 0x1fu && zs.next_in[1] == 0x8bu) {
                if (inflateReset(&zs) != Z_OK) {
                    inflateEnd(&zs);
                    return nullptr;
                }
                continue;
            }
            break;
        }
        if (ret != Z_OK) {
            inflateEnd(&zs);
            return nullptr;
        }
        if (zs.avail_in == 0 && zs.avail_out > 0) {
            inflateEnd(&zs);
            return nullptr;
        }
    }
    inflateEnd(&zs);

    jbyteArray outArr = env->NewByteArray(static_cast<jsize>(totalOut));
    if (outArr != nullptr && totalOut > 0) {
        env->SetByteArrayRegion(outArr, 0, static_cast<jsize>(totalOut),
                                reinterpret_cast<const jbyte*>(out.data()));
    }
    return outArr;
}

}  // extern "C"
