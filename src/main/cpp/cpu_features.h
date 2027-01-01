#ifndef LIBRESPOT_CPU_FEATURES_H
#define LIBRESPOT_CPU_FEATURES_H

#include <stdint.h>

#if defined(__aarch64__) && defined(__linux__)
#include <sys/auxv.h>
#ifndef HWCAP_AES
#define HWCAP_AES (1 << 3)
#endif
#ifndef HWCAP_SHA1
#define HWCAP_SHA1 (1 << 5)
#endif
#ifndef HWCAP_SHA2
#define HWCAP_SHA2 (1 << 6)
#endif
#endif

namespace librespot {

struct CpuFeatures {
    bool aes = false;
    bool sha1 = false;
    bool sha256 = false;
};

inline const CpuFeatures& getCpuFeatures() {
    static const CpuFeatures features = []() {
        CpuFeatures f;
#if defined(__aarch64__) && defined(__linux__)
        unsigned long hwcap = getauxval(AT_HWCAP);
        f.aes = (hwcap & HWCAP_AES) != 0;
        f.sha1 = (hwcap & HWCAP_SHA1) != 0;
        f.sha256 = (hwcap & HWCAP_SHA2) != 0;
#elif defined(__x86_64__)
        __builtin_cpu_init();
        f.aes = __builtin_cpu_supports("aes") != 0;
#endif
        return f;
    }();
    return features;
}

}  // namespace librespot

#endif  // LIBRESPOT_CPU_FEATURES_H
