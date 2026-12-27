#include <jni.h>
#include <stdint.h>

#include <algorithm>

#include "native_decoder.h"
#include "stream_reader.h"

namespace {

constexpr int32_t kMaxOutputBytes = 4096;  // <= MixingLine CircularBuffer (8192 bytes)

librespot::NativeDecoder* fromHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeDecoder*>(static_cast<uintptr_t>(handle));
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

}  // extern "C"
