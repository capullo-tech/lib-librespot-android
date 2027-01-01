#include <jni.h>
#include <stdint.h>

#include <algorithm>
#include <string>
#include <utility>
#include <vector>

#include "mixing_line.h"
#include "native_cache.h"
#include "native_chunk_store.h"
#include "native_decoder.h"
#include "native_shannon.h"
#include "stream_reader.h"

namespace {

constexpr int32_t kMaxOutputBytes = 8192;  // Half of NativeRingBuffer::kCapacity (16 KB)

librespot::NativeDecoder* fromHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeDecoder*>(static_cast<uintptr_t>(handle));
}

librespot::NativeMixingLine* fromMixerHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeMixingLine*>(static_cast<uintptr_t>(handle));
}

librespot::NativeCacheJournal* fromJournalHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeCacheJournal*>(static_cast<uintptr_t>(handle));
}

librespot::NativeChunkStore* fromChunkStoreHandle(jlong handle) {
    return reinterpret_cast<librespot::NativeChunkStore*>(static_cast<uintptr_t>(handle));
}

librespot::NativeShannonState* shannonStateFromBuffer(JNIEnv* env, jobject stateBuf, jint stateOffset) {
    if (stateBuf == nullptr || stateOffset < 0) return nullptr;
    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(stateBuf));
    jlong cap = env->GetDirectBufferCapacity(stateBuf);
    if (base == nullptr || cap < static_cast<jlong>(stateOffset) + static_cast<jlong>(librespot::kShannonStateStride)) {
        return nullptr;
    }
    return reinterpret_cast<librespot::NativeShannonState*>(base + stateOffset);
}

bool toStdString(JNIEnv* env, jstring jstr, std::string& out) {
    if (jstr == nullptr) return false;
    const char* utf = env->GetStringUTFChars(jstr, nullptr);
    if (utf == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    out.assign(utf);
    env->ReleaseStringUTFChars(jstr, utf);
    return true;
}

void writeMd5IfRequested(JNIEnv* env, jbyteArray outMd5, const uint8_t* data, size_t len) {
    if (outMd5 == nullptr || env->GetArrayLength(outMd5) < 16) return;
    uint8_t digest[16];
    librespot::nativeComputeMd5(data, len, digest);
    env->SetByteArrayRegion(outMd5, 0, 16, reinterpret_cast<const jbyte*>(digest));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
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
        jlong chunkStoreHandle, jint baseOffset, jint totalStreamSize,
        jfloat normalizationFactor, jint durationMs, jintArray outFormatInfo) {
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
        case librespot::CodecType::AAC:
            decoder = librespot::createAacDecoder(
                    env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
            break;
        default:
            return 0;
    }

    if (decoder == nullptr) return 0;

    if (chunkStoreHandle != 0) {
        decoder->attachChunkStore(fromChunkStoreHandle(chunkStoreHandle));
    }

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

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecodePacked(
        JNIEnv* env, jclass, jlong handle, jobject javaDecoder,
        jbyteArray outPcmBytes, jint maxBytes) {
    jint bytes = Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecode(
            env, nullptr, handle, javaDecoder, outPcmBytes, maxBytes);
    if (bytes <= 0) return static_cast<jlong>(bytes);
    auto* decoder = fromHandle(handle);
    uint64_t timeMs = static_cast<uint32_t>(decoder->currentTimeMs());
    return static_cast<jlong>((timeMs << 32) | static_cast<uint32_t>(bytes));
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

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecodeToMixerPacked(
        JNIEnv* env, jclass, jlong decoderHandle, jobject javaDecoder,
        jlong mixerHandle, jint channelIdx, jint maxBytes) {
    jint bytes = Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeDecodeToMixer(
            env, nullptr, decoderHandle, javaDecoder, mixerHandle, channelIdx, maxBytes);
    if (bytes <= 0) return static_cast<jlong>(bytes);
    auto* decoder = fromHandle(decoderHandle);
    uint64_t timeMs = static_cast<uint32_t>(decoder->currentTimeMs());
    return static_cast<jlong>((timeMs << 32) | static_cast<uint32_t>(bytes));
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
                                 static_cast<librespot::ChannelConversion>(conversionMode), 0, 0);
    }
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeMixerSetChannelFormat(
        JNIEnv*, jclass, jlong mixerHandle, jint ch, jboolean enabled, jint conversionMode,
        jint inSampleRate, jint outSampleRate) {
    auto* mixer = fromMixerHandle(mixerHandle);
    if (mixer != nullptr) {
        mixer->setChannelEnabled(ch, enabled == JNI_TRUE,
                                 static_cast<librespot::ChannelConversion>(conversionMode),
                                 inSampleRate, outSampleRate);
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

// --- Native mmap CacheJournal JNI entrypoints ---

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalOpen(
        JNIEnv* env, jclass, jstring journalPath) {
    std::string path;
    if (!toStdString(env, journalPath, path)) return 0;
    auto* journal = librespot::NativeCacheJournal::open(path);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(journal));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalClose(
        JNIEnv*, jclass, jlong handle) {
    auto* journal = fromJournalHandle(handle);
    if (journal == nullptr) return;
    journal->close();
    delete journal;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalCreateIfNeeded(
        JNIEnv* env, jclass, jlong handle, jstring streamId) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return JNI_FALSE;
    return journal->createIfNeeded(id) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalCreateOrGetSlot(
        JNIEnv* env, jclass, jlong handle, jstring streamId) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return -1;
    return journal->createOrGetSlot(id);
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalHasChunk(
        JNIEnv* env, jclass, jlong handle, jstring streamId, jint chunkIndex) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return -1;
    return journal->hasChunk(id, chunkIndex);
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalHasChunkAtSlot(
        JNIEnv*, jclass, jlong handle, jint slot, jint chunkIndex) {
    auto* journal = fromJournalHandle(handle);
    if (journal == nullptr) return -1;
    return journal->hasChunkAtSlot(slot, chunkIndex);
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalSetChunk(
        JNIEnv* env, jclass, jlong handle, jstring streamId, jint chunkIndex, jboolean val) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return JNI_FALSE;
    return journal->setChunk(id, chunkIndex, val == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalSetChunkAtSlot(
        JNIEnv*, jclass, jlong handle, jint slot, jint chunkIndex, jboolean val) {
    auto* journal = fromJournalHandle(handle);
    if (journal == nullptr) return JNI_FALSE;
    return journal->setChunkAtSlot(slot, chunkIndex, val == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalGetHeaderHex(
        JNIEnv* env, jclass, jlong handle, jstring streamId, jint headerId) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return nullptr;
    std::string hex;
    if (!journal->getHeaderHex(id, static_cast<uint8_t>(headerId & 0xFF), hex)) {
        return nullptr;
    }
    return env->NewStringUTF(hex.c_str());
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalSetHeaderHex(
        JNIEnv* env, jclass, jlong handle, jstring streamId, jint headerId, jstring hexValue) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    std::string hex;
    if (journal == nullptr || !toStdString(env, streamId, id) || !toStdString(env, hexValue, hex)) {
        return JNI_FALSE;
    }
    return journal->setHeaderHex(id, static_cast<uint8_t>(headerId & 0xFF), hex) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalGetAllHeadersHex(
        JNIEnv* env, jclass, jlong handle, jstring streamId) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return nullptr;

    std::vector<std::pair<uint8_t, std::string>> headers;
    if (!journal->getAllHeadersHex(id, headers)) return nullptr;

    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;

    // Alternating pairs: [id_decimal_str, hex_value_str, ...]
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(headers.size() * 2), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (arr == nullptr) return nullptr;

    for (size_t i = 0; i < headers.size(); ++i) {
        std::string idStr = std::to_string(static_cast<int>(headers[i].first));
        jstring jId = env->NewStringUTF(idStr.c_str());
        jstring jHex = env->NewStringUTF(headers[i].second.c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i * 2), jId);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i * 2 + 1), jHex);
        env->DeleteLocalRef(jId);
        env->DeleteLocalRef(jHex);
    }
    return arr;
}

JNIEXPORT jobjectArray JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalGetEntries(
        JNIEnv* env, jclass, jlong handle) {
    auto* journal = fromJournalHandle(handle);
    if (journal == nullptr) return nullptr;

    std::vector<std::string> entries = journal->getEntries();
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;

    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(entries.size()), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (arr == nullptr) return nullptr;

    for (size_t i = 0; i < entries.size(); ++i) {
        jstring s = env->NewStringUTF(entries[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeJournalRemove(
        JNIEnv* env, jclass, jlong handle, jstring streamId) {
    auto* journal = fromJournalHandle(handle);
    std::string id;
    if (journal == nullptr || !toStdString(env, streamId, id)) return JNI_FALSE;
    return journal->remove(id) ? JNI_TRUE : JNI_FALSE;
}

// --- Native POSIX Cache File I/O + MD5 JNI entrypoints ---

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileOpen(
        JNIEnv* env, jclass, jstring path) {
    std::string p;
    if (!toStdString(env, path, p)) return -1;
    return librespot::nativeCacheFileOpen(p);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileClose(
        JNIEnv*, jclass, jint fd) {
    librespot::nativeCacheFileClose(fd);
}

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileLength(
        JNIEnv*, jclass, jint fd) {
    return librespot::nativeCacheFileLength(fd);
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileReadChunkDirect(
        JNIEnv* env, jclass, jint fd, jint chunkIndex, jint chunkSize,
        jobject directDst, jint len, jbyteArray outMd5) {
    if (directDst == nullptr || len <= 0) return -1;
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(directDst));
    jlong cap = env->GetDirectBufferCapacity(directDst);
    if (dst == nullptr || cap < len) return -1;

    int32_t read = librespot::nativeCacheFileReadChunk(fd, chunkIndex, chunkSize, dst, len);
    if (read > 0 && outMd5 != nullptr) {
        writeMd5IfRequested(env, outMd5, dst, static_cast<size_t>(read));
    }
    return read;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileWriteChunkDirect(
        JNIEnv* env, jclass, jint fd, jint chunkIndex, jint chunkSize,
        jobject directSrc, jint len, jbyteArray outMd5) {
    if (directSrc == nullptr || len <= 0) return JNI_FALSE;
    auto* src = static_cast<const uint8_t*>(env->GetDirectBufferAddress(directSrc));
    jlong cap = env->GetDirectBufferCapacity(directSrc);
    if (src == nullptr || cap < len) return JNI_FALSE;

    if (!librespot::nativeCacheFileWriteChunk(fd, chunkIndex, chunkSize, src, len)) {
        return JNI_FALSE;
    }
    if (outMd5 != nullptr) {
        writeMd5IfRequested(env, outMd5, src, static_cast<size_t>(len));
    }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileReadChunkBytes(
        JNIEnv* env, jclass, jint fd, jint chunkIndex, jint chunkSize,
        jbyteArray dst, jint len, jbyteArray outMd5) {
    if (dst == nullptr || len <= 0 || env->GetArrayLength(dst) < len) return -1;
    std::vector<uint8_t> tmp(static_cast<size_t>(len));
    int32_t read = librespot::nativeCacheFileReadChunk(fd, chunkIndex, chunkSize, tmp.data(), len);
    if (read <= 0) return read;

    env->SetByteArrayRegion(dst, 0, read, reinterpret_cast<const jbyte*>(tmp.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    if (outMd5 != nullptr) {
        writeMd5IfRequested(env, outMd5, tmp.data(), static_cast<size_t>(read));
    }
    return read;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCacheFileWriteChunkBytes(
        JNIEnv* env, jclass, jint fd, jint chunkIndex, jint chunkSize,
        jbyteArray src, jint len, jbyteArray outMd5) {
    if (src == nullptr || len <= 0 || env->GetArrayLength(src) < len) return JNI_FALSE;
    std::vector<uint8_t> tmp(static_cast<size_t>(len));
    env->GetByteArrayRegion(src, 0, len, reinterpret_cast<jbyte*>(tmp.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    if (!librespot::nativeCacheFileWriteChunk(fd, chunkIndex, chunkSize, tmp.data(), len)) {
        return JNI_FALSE;
    }
    if (outMd5 != nullptr) {
        writeMd5IfRequested(env, outMd5, tmp.data(), static_cast<size_t>(len));
    }
    return JNI_TRUE;
}

// --- NativeChunkStore JNI entrypoints ---

JNIEXPORT jlong JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreCreate(
        JNIEnv*, jclass, jint totalSize, jint chunkSize, jint maxResidentSlabs) {
    auto* store = librespot::NativeChunkStore::create(totalSize, chunkSize, maxResidentSlabs);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(store));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreShutdown(
        JNIEnv*, jclass, jlong handle) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->shutdown();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreRelease(
        JNIEnv*, jclass, jlong handle) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->release();
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreAcquireSlab(
        JNIEnv*, jclass, jlong handle) {
    auto* store = fromChunkStoreHandle(handle);
    return store != nullptr ? store->acquireSlab() : -1;
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreReleaseSlab(
        JNIEnv*, jclass, jlong handle, jint slabId) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->releaseSlab(slabId);
}

JNIEXPORT jobject JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreGetSlabBuffer(
        JNIEnv* env, jclass, jlong handle, jint slabId) {
    auto* store = fromChunkStoreHandle(handle);
    if (store == nullptr) return nullptr;
    int32_t cap = 0;
    uint8_t* ptr = store->slabData(slabId, &cap);
    if (ptr == nullptr || cap <= 0) return nullptr;
    return env->NewDirectByteBuffer(ptr, static_cast<jlong>(cap));
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStorePublishSlab(
        JNIEnv*, jclass, jlong handle, jint chunkIndex, jint slabId, jint dataLen, jboolean cachedOnDisk) {
    auto* store = fromChunkStoreHandle(handle);
    if (store == nullptr) return -1;
    return store->publishSlab(chunkIndex, slabId, dataLen, cachedOnDisk == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreMarkCachedOnDisk(
        JNIEnv*, jclass, jlong handle, jint chunkIndex) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->markCachedOnDisk(chunkIndex);
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreIsAvailable(
        JNIEnv*, jclass, jlong handle, jint chunkIndex) {
    auto* store = fromChunkStoreHandle(handle);
    return (store != nullptr && store->isAvailable(chunkIndex)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreTryMarkRequested(
        JNIEnv*, jclass, jlong handle, jint chunkIndex) {
    auto* store = fromChunkStoreHandle(handle);
    return (store != nullptr && store->tryMarkRequested(chunkIndex)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreTryMarkPrefetch(
        JNIEnv*, jclass, jlong handle, jint startChunk, jint maxAhead, jint eligibleMask) {
    auto* store = fromChunkStoreHandle(handle);
    if (store == nullptr) return 0;
    return static_cast<jint>(store->tryMarkPrefetch(startChunk, maxAhead, static_cast<uint32_t>(eligibleMask)));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreClearOnError(
        JNIEnv*, jclass, jlong handle, jint chunkIndex) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->clearChunkOnError(chunkIndex);
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreSetWaitForChunk(
        JNIEnv*, jclass, jlong handle, jint chunkIndex) {
    auto* store = fromChunkStoreHandle(handle);
    if (store != nullptr) store->setWaitForChunk(chunkIndex);
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreReadBytes(
        JNIEnv* env, jclass, jlong handle, jint chunkIndex, jint chunkOffset,
        jbyteArray dst, jint dstOff, jint len) {
    auto* store = fromChunkStoreHandle(handle);
    if (store == nullptr || dst == nullptr || len <= 0) return -1;

    constexpr int32_t kStackBuf = 16 * 1024;
    uint8_t tmp[kStackBuf];
    int32_t total = 0;
    int32_t curOff = chunkOffset;
    while (total < len) {
        int32_t want = std::min<int32_t>(len - total, kStackBuf);
        int32_t got = store->readResident(chunkIndex, curOff, tmp, want, nullptr);
        if (got <= 0) {
            return total > 0 ? total : got;
        }
        env->SetByteArrayRegion(dst, dstOff + total, got, reinterpret_cast<const jbyte*>(tmp));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return -1;
        }
        total += got;
        curOff += got;
        if (got < want) break;  // Reached end of this chunk
    }
    return total;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeChunkStoreResidentCount(
        JNIEnv*, jclass, jlong handle) {
    auto* store = fromChunkStoreHandle(handle);
    return store != nullptr ? store->residentCount() : 0;
}

// --- Native Shannon + CipherPair JNI entrypoints ---

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonKey(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray key) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || key == nullptr) return;
    jsize len = env->GetArrayLength(key);
    if (len < 0) return;
    uint8_t stackKey[64];
    std::vector<uint8_t> heapKey;
    uint8_t* ptr = stackKey;
    if (static_cast<size_t>(len) > sizeof(stackKey)) {
        heapKey.resize(static_cast<size_t>(len));
        ptr = heapKey.data();
    }
    if (len > 0) {
        env->GetByteArrayRegion(key, 0, len, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    }
    librespot::shannonKey(st, ptr, static_cast<size_t>(len));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonNonce(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray nonce) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || nonce == nullptr) return;
    jsize len = env->GetArrayLength(nonce);
    if (len < 0) return;
    uint8_t stackNonce[32];
    std::vector<uint8_t> heapNonce;
    uint8_t* ptr = stackNonce;
    if (static_cast<size_t>(len) > sizeof(stackNonce)) {
        heapNonce.resize(static_cast<size_t>(len));
        ptr = heapNonce.data();
    }
    if (len > 0) {
        env->GetByteArrayRegion(nonce, 0, len, reinterpret_cast<jbyte*>(ptr));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    }
    librespot::shannonNonce(st, ptr, static_cast<size_t>(len));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonStream(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray buf, jint len) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || buf == nullptr || len <= 0) return;
    constexpr jint kStack = 4096;
    uint8_t stackBuf[kStack];
    std::vector<uint8_t> heapBuf;
    uint8_t* ptr = stackBuf;
    if (len > kStack) {
        heapBuf.resize(static_cast<size_t>(len));
        ptr = heapBuf.data();
    }
    env->GetByteArrayRegion(buf, 0, len, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    librespot::shannonStream(st, ptr, static_cast<size_t>(len));
    env->SetByteArrayRegion(buf, 0, len, reinterpret_cast<const jbyte*>(ptr));
    if (env->ExceptionCheck()) env->ExceptionClear();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonMacOnly(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray buf, jint len) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || buf == nullptr || len <= 0) return;
    constexpr jint kStack = 4096;
    uint8_t stackBuf[kStack];
    std::vector<uint8_t> heapBuf;
    uint8_t* ptr = stackBuf;
    if (len > kStack) {
        heapBuf.resize(static_cast<size_t>(len));
        ptr = heapBuf.data();
    }
    env->GetByteArrayRegion(buf, 0, len, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    librespot::shannonMacOnly(st, ptr, static_cast<size_t>(len));
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonEncrypt(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray buf, jint len) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || buf == nullptr || len <= 0) return;
    constexpr jint kStack = 4096;
    uint8_t stackBuf[kStack];
    std::vector<uint8_t> heapBuf;
    uint8_t* ptr = stackBuf;
    if (len > kStack) {
        heapBuf.resize(static_cast<size_t>(len));
        ptr = heapBuf.data();
    }
    env->GetByteArrayRegion(buf, 0, len, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    librespot::shannonEncrypt(st, ptr, static_cast<size_t>(len));
    env->SetByteArrayRegion(buf, 0, len, reinterpret_cast<const jbyte*>(ptr));
    if (env->ExceptionCheck()) env->ExceptionClear();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonDecrypt(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray buf, jint len) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || buf == nullptr || len <= 0) return;
    constexpr jint kStack = 4096;
    uint8_t stackBuf[kStack];
    std::vector<uint8_t> heapBuf;
    uint8_t* ptr = stackBuf;
    if (len > kStack) {
        heapBuf.resize(static_cast<size_t>(len));
        ptr = heapBuf.data();
    }
    env->GetByteArrayRegion(buf, 0, len, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return; }
    librespot::shannonDecrypt(st, ptr, static_cast<size_t>(len));
    env->SetByteArrayRegion(buf, 0, len, reinterpret_cast<const jbyte*>(ptr));
    if (env->ExceptionCheck()) env->ExceptionClear();
}

JNIEXPORT void JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeShannonFinish(
        JNIEnv* env, jclass, jobject stateBuf, jint stateOffset, jbyteArray macOut, jint len) {
    auto* st = shannonStateFromBuffer(env, stateBuf, stateOffset);
    if (st == nullptr || macOut == nullptr || len <= 0) return;
    uint8_t stackMac[32];
    std::vector<uint8_t> heapMac;
    uint8_t* ptr = stackMac;
    if (static_cast<size_t>(len) > sizeof(stackMac)) {
        heapMac.resize(static_cast<size_t>(len));
        ptr = heapMac.data();
    }
    librespot::shannonFinish(st, ptr, static_cast<size_t>(len));
    env->SetByteArrayRegion(macOut, 0, len, reinterpret_cast<const jbyte*>(ptr));
    if (env->ExceptionCheck()) env->ExceptionClear();
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCipherPairEncryptPacket(
        JNIEnv* env, jclass, jobject stateBuf, jint nonce, jbyte cmd,
        jbyteArray payload, jint payloadLen, jbyteArray outFrame) {
    auto* sendSt = shannonStateFromBuffer(env, stateBuf, 0);
    if (sendSt == nullptr || outFrame == nullptr || payloadLen < 0 || payloadLen > 65535) {
        return JNI_FALSE;
    }
    const jint frameLen = 3 + payloadLen + 4;
    if (env->GetArrayLength(outFrame) < frameLen) return JNI_FALSE;
    if (payloadLen > 0 && payload == nullptr) return JNI_FALSE;

    librespot::shannonNonceU32Be(sendSt, static_cast<uint32_t>(nonce));

    // Process in 4 KB stack chunks: zero C++ heap allocs and zero ART GetPrimitiveArrayCritical mutator locks.
    constexpr jint kChunk = 4096;
    uint8_t stackBuf[kChunk + 7];
    if (frameLen <= kChunk + 7) {
        stackBuf[0] = static_cast<uint8_t>(cmd);
        stackBuf[1] = static_cast<uint8_t>((payloadLen >> 8) & 0xFF);
        stackBuf[2] = static_cast<uint8_t>(payloadLen & 0xFF);
        if (payloadLen > 0) {
            env->GetByteArrayRegion(payload, 0, payloadLen, reinterpret_cast<jbyte*>(stackBuf + 3));
            if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
        }
        librespot::shannonEncrypt(sendSt, stackBuf, static_cast<size_t>(3 + payloadLen));
        librespot::shannonFinish(sendSt, stackBuf + 3 + payloadLen, 4);
        env->SetByteArrayRegion(outFrame, 0, frameLen, reinterpret_cast<const jbyte*>(stackBuf));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
        return JNI_TRUE;
    }

    // Large payload (> 4 KB): chunked stack processing with zero heap allocation
    uint8_t hdr[3] = {
            static_cast<uint8_t>(cmd),
            static_cast<uint8_t>((payloadLen >> 8) & 0xFF),
            static_cast<uint8_t>(payloadLen & 0xFF)
    };
    librespot::shannonEncrypt(sendSt, hdr, 3);
    env->SetByteArrayRegion(outFrame, 0, 3, reinterpret_cast<const jbyte*>(hdr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }

    jint off = 0;
    while (off < payloadLen) {
        jint n = std::min<jint>(kChunk, payloadLen - off);
        env->GetByteArrayRegion(payload, off, n, reinterpret_cast<jbyte*>(stackBuf));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
        librespot::shannonEncrypt(sendSt, stackBuf, static_cast<size_t>(n));
        env->SetByteArrayRegion(outFrame, 3 + off, n, reinterpret_cast<const jbyte*>(stackBuf));
        if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
        off += n;
    }

    uint8_t mac[4];
    librespot::shannonFinish(sendSt, mac, 4);
    env->SetByteArrayRegion(outFrame, 3 + payloadLen, 4, reinterpret_cast<const jbyte*>(mac));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCipherPairDecryptHeader(
        JNIEnv* env, jclass, jobject stateBuf, jint nonce, jbyteArray header3) {
    auto* recvSt = shannonStateFromBuffer(
            env, stateBuf, static_cast<jint>(librespot::kShannonStateStride));
    if (recvSt == nullptr || header3 == nullptr) return -1;

    uint8_t hdr[3];
    env->GetByteArrayRegion(header3, 0, 3, reinterpret_cast<jbyte*>(hdr));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return -1; }

    librespot::shannonNonceU32Be(recvSt, static_cast<uint32_t>(nonce));
    librespot::shannonDecrypt(recvSt, hdr, 3);

    return (static_cast<jint>(hdr[0]) << 16) |
           (static_cast<jint>(hdr[1]) << 8) |
           static_cast<jint>(hdr[2]);
}

JNIEXPORT jboolean JNICALL
Java_xyz_gianlu_librespot_audio_decoders_NativeDecoders_nativeCipherPairDecryptPayloadAndVerifyMac(
        JNIEnv* env, jclass, jobject stateBuf, jbyteArray payload, jint payloadLen, jbyteArray wireMac4) {
    auto* recvSt = shannonStateFromBuffer(
            env, stateBuf, static_cast<jint>(librespot::kShannonStateStride));
    if (recvSt == nullptr || wireMac4 == nullptr || payloadLen < 0) return JNI_FALSE;

    if (payloadLen > 0) {
        if (payload == nullptr) return JNI_FALSE;
        constexpr jint kStack = 4096;
        uint8_t stackBuf[kStack];
        jint off = 0;
        while (off < payloadLen) {
            jint n = std::min<jint>(kStack, payloadLen - off);
            env->GetByteArrayRegion(payload, off, n, reinterpret_cast<jbyte*>(stackBuf));
            if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
            librespot::shannonDecrypt(recvSt, stackBuf, static_cast<size_t>(n));
            env->SetByteArrayRegion(payload, off, n, reinterpret_cast<const jbyte*>(stackBuf));
            if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
            off += n;
        }
    }

    uint8_t wireMac[4];
    env->GetByteArrayRegion(wireMac4, 0, 4, reinterpret_cast<jbyte*>(wireMac));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }

    uint8_t expectedMac[4];
    librespot::shannonFinish(recvSt, expectedMac, 4);

    // Constant-time 4-byte MAC comparison
    uint8_t diff = static_cast<uint8_t>(
            (wireMac[0] ^ expectedMac[0]) |
            (wireMac[1] ^ expectedMac[1]) |
            (wireMac[2] ^ expectedMac[2]) |
            (wireMac[3] ^ expectedMac[3]));
    return diff == 0 ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
