#include <jni.h>
#include <stdint.h>

#include <algorithm>

#include "mixing_line.h"
#include "native_decoder.h"
#include "stream_reader.h"

namespace {

constexpr int32_t kMaxOutputBytes = 4096;  // Matches AudioSink block size

librespot::NativeDecoder* fromHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeDecoder*>(static_cast<uintptr_t>(handle));
}

librespot::NativeMixingLine* fromMixerHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeMixingLine*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        return JNI_ERR;
    }
    if (!librespot::StreamReader::cacheMethodIds(env)) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeOpen(
        JNIEnv* env, jclass, jint codecType, jobject javaDecoder,
        jint baseOffset, jint totalStreamSize, jfloat normalizationFactor,
        jint durationMs, jintArray outFormatInfo) {
    librespot::NativeDecoder* decoder = nullptr;
    switch (static_cast<librespot::CodecType>(codecType)) {
        case librespot::CodecType::VORBIS:
            decoder = librespot::createVorbisDecoder(
                    env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
            break;
        case librespot::CodecType::MP3:
            decoder = librespot::createMp3Decoder(
                    env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
            break;
        case librespot::CodecType::FLAC:
            decoder = librespot::createFlacDecoder(
                    env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
            break;
        default:
            return 0;
    }

    if (decoder == nullptr) return 0;

    if (!decoder->open(env, javaDecoder)) {
        decoder->close(env);
        delete decoder;
        return 0;
    }

    if (outFormatInfo != nullptr && env->GetArrayLength(outFormatInfo) >= 2) {
        jint info[2] = {decoder->sampleRate(), decoder->channels()};
        env->SetIntArrayRegion(outFormatInfo, 0, 2, info);
    }

    return static_cast<jlong>(reinterpret_cast<uintptr_t>(decoder));
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecode(
        JNIEnv* env, jclass, jlong handle, jobject javaDecoder,
        jbyteArray outPcmBytes, jint maxBytes) {
    auto* decoder = fromHandle(handle);
    if (decoder == nullptr || outPcmBytes == nullptr || maxBytes <= 0) {
        return -1;
    }

    const int32_t channels = decoder->channels();
    const int32_t frameBytes = channels * 2;
    if (frameBytes <= 0) return -1;

    int32_t cappedBytes = std::min<int32_t>(maxBytes, kMaxOutputBytes);
    int32_t maxFrames = cappedBytes / frameBytes;
    if (maxFrames <= 0) return 0;

    alignas(16) int16_t pcmScratch[kMaxOutputBytes / 2];
    int32_t frames = decoder->decode(env, javaDecoder, pcmScratch, maxFrames);
    if (frames <= 0) {
        return frames == 0 ? 0 : -1;
    }

    int32_t bytesProduced = frames * frameBytes;
    env->SetByteArrayRegion(outPcmBytes, 0, bytesProduced, reinterpret_cast<const jbyte*>(pcmScratch));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return bytesProduced;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeSeek(
        JNIEnv* env, jclass, jlong handle, jobject javaDecoder, jint positionMs) {
    auto* decoder = fromHandle(handle);
    if (decoder == nullptr) return JNI_FALSE;
    return decoder->seekMs(env, javaDecoder, positionMs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeGetTimeMs(
        JNIEnv*, jclass, jlong handle) {
    auto* decoder = fromHandle(handle);
    if (decoder == nullptr) return 0;
    return decoder->currentTimeMs();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeClose(
        JNIEnv* env, jclass, jlong handle) {
    auto* decoder = fromHandle(handle);
    if (decoder == nullptr) return;
    decoder->close(env);
    delete decoder;
}

// --- Direct NativeDecoder -> NativeMixingLine fast path (zero Java byte[] copy) ---

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecodeToMixer(
        JNIEnv* env, jclass, jlong decoderHandle, jobject javaDecoder,
        jlong mixerHandle, jint channelIdx, jint maxBytes) {
    auto* decoder = fromHandle(decoderHandle);
    auto* mixer = fromMixerHandle(mixerHandle);
    if (decoder == nullptr || mixer == nullptr || maxBytes <= 0) {
        return -1;
    }

    const int32_t channels = decoder->channels();
    const int32_t frameBytes = channels * 2;
    if (frameBytes <= 0) return -1;

    int32_t cappedBytes = std::min<int32_t>(maxBytes, kMaxOutputBytes);
    int32_t maxFrames = cappedBytes / frameBytes;
    if (maxFrames <= 0) return 0;

    alignas(16) int16_t pcmScratch[kMaxOutputBytes / 2];
    int32_t frames = decoder->decode(env, javaDecoder, pcmScratch, maxFrames);
    if (frames <= 0) {
        return frames == 0 ? 0 : -1;
    }

    int32_t bytesProduced = frames * frameBytes;
    if (!mixer->writeChannel(channelIdx, reinterpret_cast<const uint8_t*>(pcmScratch),
                             static_cast<size_t>(bytesProduced))) {
        return 0;
    }
    return bytesProduced;
}

// --- NativeMixingLine JNI entrypoints ---

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerCreate(
        JNIEnv*, jclass) {
    auto* mixer = new librespot::NativeMixingLine();
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(mixer));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerOpenChannel(
        JNIEnv*, jclass, jlong mixerHandle, jint ch) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->openChannel(ch);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerSetEnabled(
        JNIEnv*, jclass, jlong mixerHandle, jint ch, jboolean enabled, jint conversionMode) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) {
        mixer->setChannelEnabled(ch, enabled == JNI_TRUE,
                                 static_cast<librespot::ChannelConversion>(conversionMode));
    }
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerSetChannelGain(
        JNIEnv*, jclass, jlong mixerHandle, jint ch, jfloat gain) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->setChannelGain(ch, gain);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerSetGlobalGain(
        JNIEnv*, jclass, jlong mixerHandle, jfloat gain) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->setGlobalGain(gain);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerEmptyChannel(
        JNIEnv*, jclass, jlong mixerHandle, jint ch) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->emptyChannel(ch);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerClearChannel(
        JNIEnv*, jclass, jlong mixerHandle, jint ch) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->clearChannel(ch);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerWriteBytes(
        JNIEnv* env, jclass, jlong mixerHandle, jint ch,
        jbyteArray src, jint off, jint len) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer == nullptr || src == nullptr || len <= 0) return;

    constexpr jint kStackBuf = 4096;
    uint8_t tmp[kStackBuf];
    jint done = 0;
    while (done < len) {
        jint chunk = std::min<jint>(len - done, kStackBuf);
        env->GetByteArrayRegion(src, off + done, chunk, reinterpret_cast<jbyte*>(tmp));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
        }
        if (!mixer->writeChannel(ch, tmp, static_cast<size_t>(chunk))) {
            return;
        }
        done += chunk;
    }
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerReadDirect(
        JNIEnv* env, jclass, jlong mixerHandle, jobject directBuffer, jint maxBytes, jint frameSize) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer == nullptr || directBuffer == nullptr || maxBytes <= 0) return -1;

    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(directBuffer));
    jlong cap = env->GetDirectBufferCapacity(directBuffer);
    if (dst == nullptr || cap <= 0) return -1;

    size_t want = static_cast<size_t>(std::min<jlong>(maxBytes, cap));
    return mixer->readMixed(dst, want, frameSize);
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerReadBytes(
        JNIEnv* env, jclass, jlong mixerHandle, jbyteArray dst, jint off, jint len, jint frameSize) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer == nullptr || dst == nullptr || len <= 0) return -1;

    constexpr size_t kStackBuf = 4096;
    uint8_t tmp[kStackBuf];
    size_t want = std::min<size_t>(static_cast<size_t>(len), kStackBuf);
    int32_t got = mixer->readMixed(tmp, want, frameSize);
    if (got <= 0) return got;

    env->SetByteArrayRegion(dst, off, got, reinterpret_cast<const jbyte*>(tmp));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return got;
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerShutdown(
        JNIEnv*, jclass, jlong mixerHandle) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) mixer->shutdown();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerDestroy(
        JNIEnv*, jclass, jlong mixerHandle) {
    auto* mixer = fromMixerHandle(mixerHandle);
    delete mixer;
}

}  // extern "C"
