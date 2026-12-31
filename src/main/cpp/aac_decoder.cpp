#include "native_decoder.h"
#include "pcm_convert.h"

#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace librespot {

namespace {

constexpr const char* kLogTag = "NativeAacDecoder";
constexpr int32_t kMaxChannels = 8;
constexpr int32_t kPcmEncoding16Bit = 2;   // AudioFormat.ENCODING_PCM_16BIT
constexpr int32_t kPcmEncodingFloat = 4;   // AudioFormat.ENCODING_PCM_FLOAT
constexpr uint32_t kMaxSampleBytes = 512 * 1024;

constexpr int32_t kAdtsSampleRates[16] = {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350, 0, 0, 0
};

inline uint16_t readBe16(const uint8_t* p) {
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

inline uint32_t readBe32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

inline uint64_t readBe64(const uint8_t* p) {
    return (static_cast<uint64_t>(readBe32(p)) << 32) | readBe32(p + 4);
}

inline constexpr uint32_t fourcc(char a, char b, char c, char d) {
    return (static_cast<uint32_t>(static_cast<uint8_t>(a)) << 24) |
           (static_cast<uint32_t>(static_cast<uint8_t>(b)) << 16) |
           (static_cast<uint32_t>(static_cast<uint8_t>(c)) << 8) |
           static_cast<uint32_t>(static_cast<uint8_t>(d));
}

struct Mp4Sample {
    int64_t offset;
    uint32_t size;
    int64_t ptsTicks;
    uint32_t durationTicks;
};

struct SttsEntry {
    uint32_t count;
    uint32_t delta;
};

struct StscEntry {
    uint32_t firstChunk;
    uint32_t samplesPerChunk;
};

struct BoxHeader {
    int64_t boxStart;
    int64_t payloadStart;
    int64_t boxEnd;
    uint32_t type;
};

bool readBoxHeader(StreamReader& reader, int64_t offset, int64_t containerEnd, BoxHeader& out) {
    if (offset < 0 || offset + 8 > containerEnd) return false;
    if (!reader.seekAbsolute(offset)) return false;

    uint8_t hdr[8];
    if (reader.read(hdr, 8) != 8) return false;

    uint64_t size = readBe32(hdr);
    uint32_t type = readBe32(hdr + 4);
    int64_t payloadStart = offset + 8;

    if (size == 1) {
        if (offset + 16 > containerEnd) return false;
        uint8_t ext[8];
        if (reader.read(ext, 8) != 8) return false;
        size = readBe64(ext);
        payloadStart = offset + 16;
    } else if (size == 0) {
        size = static_cast<uint64_t>(containerEnd - offset);
    }

    if (size < static_cast<uint64_t>(payloadStart - offset)) return false;
    int64_t boxEnd = offset + static_cast<int64_t>(size);
    if (boxEnd > containerEnd) boxEnd = containerEnd;

    out.boxStart = offset;
    out.payloadStart = payloadStart;
    out.boxEnd = boxEnd;
    out.type = type;
    return true;
}

// Parse ISO 14496-1 descriptor length (up to 4 bytes with MSB continuation flag).
bool readDescriptorLength(const uint8_t* data, size_t len, size_t& pos, size_t& outLen) {
    size_t value = 0;
    for (int i = 0; i < 4; ++i) {
        if (pos >= len) return false;
        uint8_t b = data[pos++];
        value = (value << 7) | (b & 0x7FU);
        if ((b & 0x80U) == 0) {
            outLen = value;
            return true;
        }
    }
    return false;
}

// Extract DecoderSpecificInfo (AudioSpecificConfig) from an MP4 'esds' box payload.
bool extractAudioSpecificConfigFromEsds(const uint8_t* data, size_t len, std::vector<uint8_t>& outCsd) {
    if (len < 6) return false;
    size_t pos = 4;  // Skip FullBox version (1) + flags (3)

    // Expect ES_DescrTag (0x03)
    if (pos >= len || data[pos] != 0x03) return false;
    ++pos;
    size_t esLen = 0;
    if (!readDescriptorLength(data, len, pos, esLen)) return false;
    size_t esEnd = std::min(len, pos + esLen);

    if (pos + 3 > esEnd) return false;
    uint8_t flags = data[pos + 2];
    pos += 3;  // ES_ID (2) + flags (1)
    if (flags & 0x80U) pos += 2;  // streamDependenceFlag -> dependsOn_ES_ID
    if (flags & 0x40U) {          // URL_Flag
        if (pos >= esEnd) return false;
        uint8_t urlLen = data[pos++];
        pos += urlLen;
    }
    if (flags & 0x20U) pos += 2;  // OCRstreamFlag -> OCR_ES_Id

    // Walk child descriptors inside ES_Descriptor looking for DecoderConfigDescrTag (0x04)
    while (pos < esEnd) {
        uint8_t tag = data[pos++];
        size_t dLen = 0;
        if (!readDescriptorLength(data, esEnd, pos, dLen)) return false;
        size_t dEnd = std::min(esEnd, pos + dLen);

        if (tag == 0x04) {
            // DecoderConfigDescriptor: 13-byte fixed header
            if (pos + 13 > dEnd) return false;
            pos += 13;
            while (pos < dEnd) {
                uint8_t subTag = data[pos++];
                size_t subLen = 0;
                if (!readDescriptorLength(data, dEnd, pos, subLen)) return false;
                size_t subEnd = std::min(dEnd, pos + subLen);
                if (subTag == 0x05 && subEnd > pos) {
                    outCsd.assign(data + pos, data + subEnd);
                    return true;
                }
                pos = subEnd;
            }
            return false;
        }
        pos = dEnd;
    }
    return false;
}

class NativeAacDecoderImpl final : public NativeDecoder {
public:
    NativeAacDecoderImpl(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                         float normalizationFactor, int32_t durationMs)
            : NativeDecoder(env, baseOffset, totalStreamSize, normalizationFactor, durationMs) {}

    ~NativeAacDecoderImpl() override {
        destroyCodec();
    }

    bool open(JNIEnv* env, jobject javaDecoder) override {
        if (!reader_.isValid()) return false;
        reader_.bind(env, javaDecoder);

        bool parsed = detectAndParseContainer();
        if (!parsed || csd0_.empty() || containerSampleRate_ <= 0 || containerChannels_ <= 0) {
            __android_log_print(ANDROID_LOG_WARN, kLogTag,
                                "Failed parsing AAC/MP4 container (parsed=%d csd=%zu sr=%d ch=%d)",
                                parsed ? 1 : 0, csd0_.size(), containerSampleRate_, containerChannels_);
            reader_.unbind();
            return false;
        }

        if (!initMediaCodec()) {
            destroyCodec();
            reader_.unbind();
            return false;
        }

        // Prime decoder with initial frames to discover true output sample rate & channel count
        // (essential for HE-AAC v1/v2 SBR/PS and xHE-AAC USAC where container reports base rate).
        if (!primeOutputFormat()) {
            // Fall back to container values if priming produced no format-change (e.g. tiny clip)
            if (sampleRate_ <= 0) sampleRate_ = containerSampleRate_;
            if (channels_ <= 0) channels_ = containerChannels_;
        }

        if (sampleRate_ <= 0 || channels_ <= 0 || channels_ > kMaxChannels) {
            destroyCodec();
            reader_.unbind();
            return false;
        }

        currentPcmFrame_ = 0;
        reader_.unbind();
        return true;
    }

    int32_t decode(JNIEnv* env, jobject javaDecoder, int16_t* outPcm, int32_t maxFrames) override {
        if (codec_ == nullptr || maxFrames <= 0) return 0;

        reader_.bind(env, javaDecoder);
        int32_t totalOutFrames = 0;

        // First drain any buffered PCM frames from previous MediaCodec output buffer / priming
        totalOutFrames += drainPendingPcm(outPcm, maxFrames);

        int idleLoops = 0;
        while (totalOutFrames < maxFrames && !outputEof_) {
            bool fed = false;
            // Keep MediaCodec's async input pipeline full without blocking
            while (!inputEof_ && feedOneInputBuffer(0)) {
                fed = true;
                if (reader_.hasIoError()) {
                    reader_.unbind();
                    return totalOutFrames > 0 ? totalOutFrames : -1;
                }
            }

            AMediaCodecBufferInfo info{};
            const int64_t outTimeoutUs = (totalOutFrames == 0) ? 2000 : 0;
            ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, outTimeoutUs);

            if (outIdx >= 0) {
                idleLoops = 0;
                size_t outBufSize = 0;
                uint8_t* outBuf = AMediaCodec_getOutputBuffer(codec_, static_cast<size_t>(outIdx), &outBufSize);
                if (outBuf != nullptr && info.size > 0 &&
                    static_cast<size_t>(info.offset + info.size) <= outBufSize) {
                    consumeCodecOutput(outBuf + info.offset, static_cast<size_t>(info.size),
                                       outPcm, maxFrames, totalOutFrames);
                }
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);

                if ((info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputEof_ = true;
                }
            } else if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                idleLoops = 0;
                updateOutputFormatFromCodec();
            } else if (outIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
                if (totalOutFrames > 0) {
                    // Return what we already have immediately to keep latency low
                    break;
                }
                if (!inputEof_ && !fed) {
                    fed = feedOneInputBuffer(2000);
                    if (reader_.hasIoError()) {
                        reader_.unbind();
                        return -1;
                    }
                }
                if (!fed && ++idleLoops > 250) {
                    break;
                }
            } else if (outIdx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                idleLoops = 0;
            } else {
                // Fatal MediaCodec error
                __android_log_print(ANDROID_LOG_ERROR, kLogTag,
                                    "AMediaCodec_dequeueOutputBuffer error: %zd", outIdx);
                reader_.unbind();
                return totalOutFrames > 0 ? totalOutFrames : -1;
            }
        }

        currentPcmFrame_ += totalOutFrames;
        reader_.unbind();
        return totalOutFrames;
    }

    bool seekMs(JNIEnv* env, jobject javaDecoder, int32_t positionMs) override {
        if (codec_ == nullptr) return false;
        if (positionMs < 0) positionMs = 0;

        reader_.bind(env, javaDecoder);

        pendingPcm_.clear();
        pendingReadPos_ = 0;
        inputEof_ = false;
        outputEof_ = false;
        discardFramesAfterSeek_ = 0;

        if (AMediaCodec_flush(codec_) != AMEDIA_OK) {
            reader_.unbind();
            return false;
        }

        bool ok = false;
        if (mode_ == ContainerMode::MP4) {
            ok = seekMp4(positionMs);
        } else if (mode_ == ContainerMode::ADTS) {
            ok = seekAdts(positionMs);
        }

        if (ok) {
            currentPcmFrame_ = (static_cast<int64_t>(positionMs) * sampleRate_) / 1000LL;
        }

        reader_.unbind();
        return ok;
    }

    void close(JNIEnv* env) override {
        destroyCodec();
        NativeDecoder::close(env);
    }

private:
    enum class ContainerMode {
        NONE,
        MP4,
        ADTS,
    };

    void destroyCodec() {
        if (codec_ != nullptr) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
        }
    }

    bool detectAndParseContainer() {
        const int64_t totalSize = reader_.size();
        if (totalSize < 12) return false;

        if (!reader_.seekAbsolute(0)) return false;
        uint8_t probe[12];
        if (reader_.read(probe, 12) != 12) return false;

        // Check for MP4 / ISOBMFF top-level boxes ('ftyp', 'moov', 'mdat', 'free', 'wide', 'styp')
        uint32_t boxType = readBe32(probe + 4);
        if (boxType == fourcc('f', 't', 'y', 'p') ||
            boxType == fourcc('m', 'o', 'o', 'v') ||
            boxType == fourcc('m', 'd', 'a', 't') ||
            boxType == fourcc('s', 't', 'y', 'p') ||
            boxType == fourcc('f', 'r', 'e', 'e') ||
            boxType == fourcc('w', 'i', 'd', 'e')) {
            mode_ = ContainerMode::MP4;
            return parseMp4(totalSize);
        }

        // Check for raw ADTS AAC (optionally preceded by an ID3v2 tag)
        int64_t adtsOffset = 0;
        if (probe[0] == 'I' && probe[1] == 'D' && probe[2] == '3') {
            uint32_t id3Size = (static_cast<uint32_t>(probe[6] & 0x7F) << 21) |
                               (static_cast<uint32_t>(probe[7] & 0x7F) << 14) |
                               (static_cast<uint32_t>(probe[8] & 0x7F) << 7) |
                               static_cast<uint32_t>(probe[9] & 0x7F);
            adtsOffset = 10 + static_cast<int64_t>(id3Size);
            if (adtsOffset + 7 > totalSize) return false;
            if (!reader_.seekAbsolute(adtsOffset)) return false;
            if (reader_.read(probe, 7) != 7) return false;
        }

        if (isValidAdtsHeader(probe)) {
            mode_ = ContainerMode::ADTS;
            return parseAdtsHeader(probe, adtsOffset);
        }

        return false;
    }

    static bool isValidAdtsHeader(const uint8_t* h) {
        if (h[0] != 0xFF || (h[1] & 0xF6) != 0xF0) return false;
        int freqIdx = (h[2] >> 2) & 0x0F;
        if (kAdtsSampleRates[freqIdx] <= 0) return false;
        int frameLen = ((h[3] & 0x03) << 11) | (h[4] << 3) | ((h[5] >> 5) & 0x07);
        int hdrLen = (h[1] & 0x01) ? 7 : 9;
        return frameLen > hdrLen && frameLen <= 16384;
    }

    bool parseAdtsHeader(const uint8_t* h, int64_t startOffset) {
        int profile = (h[2] >> 6) & 0x03;
        int freqIdx = (h[2] >> 2) & 0x0F;
        int chanCfg = ((h[2] & 0x01) << 2) | ((h[3] >> 6) & 0x03);
        int sr = kAdtsSampleRates[freqIdx];
        if (sr <= 0 || chanCfg <= 0) return false;

        int aot = profile + 1;  // 2 = AAC-LC
        csd0_.resize(2);
        csd0_[0] = static_cast<uint8_t>((aot << 3) | ((freqIdx >> 1) & 0x07));
        csd0_[1] = static_cast<uint8_t>(((freqIdx & 0x01) << 7) | ((chanCfg & 0x0F) << 3));

        adtsProfile_ = profile;
        adtsFreqIdx_ = freqIdx;
        adtsChanCfg_ = chanCfg;
        adtsStartOffset_ = startOffset;
        adtsPos_ = startOffset;
        adtsFrameIndex_ = 0;

        containerSampleRate_ = sr;
        containerChannels_ = (chanCfg == 7) ? 8 : chanCfg;
        timescale_ = sr;
        maxSampleSize_ = 16384;
        return reader_.seekAbsolute(startOffset);
    }

    bool parseMp4(int64_t totalSize) {
        int64_t offset = 0;
        bool foundMoov = false;
        std::vector<int64_t> moofOffsets;

        while (offset + 8 <= totalSize) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, offset, totalSize, box)) break;

            if (box.type == fourcc('m', 'o', 'o', 'v')) {
                foundMoov = parseMoov(box.payloadStart, box.boxEnd);
            } else if (box.type == fourcc('m', 'o', 'o', 'f')) {
                moofOffsets.push_back(box.boxStart);
            }

            if (box.boxEnd <= offset) break;
            offset = box.boxEnd;
        }

        if (!foundMoov) return false;

        // Fragmented MP4 support: if moov had 0 samples in stsz, parse all moof boxes
        if (samples_.empty() && !moofOffsets.empty()) {
            fragmented_ = true;
            int64_t runningPts = 0;
            for (int64_t moofStart : moofOffsets) {
                BoxHeader moof{};
                if (!readBoxHeader(reader_, moofStart, totalSize, moof)) break;
                parseMoof(moof.boxStart, moof.payloadStart, moof.boxEnd, runningPts);
            }
        }

        sampleIndex_ = 0;
        return !samples_.empty();
    }

    bool parseMoov(int64_t start, int64_t end) {
        int64_t pos = start;
        bool gotAudioTrack = false;

        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;

            if (box.type == fourcc('t', 'r', 'a', 'k') && !gotAudioTrack) {
                gotAudioTrack = parseTrak(box.payloadStart, box.boxEnd);
            } else if (box.type == fourcc('m', 'v', 'e', 'x')) {
                parseMvex(box.payloadStart, box.boxEnd);
            }

            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }

        return gotAudioTrack;
    }

    void parseMvex(int64_t start, int64_t end) {
        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;
            if (box.type == fourcc('t', 'r', 'e', 'x') && box.boxEnd - box.payloadStart >= 24) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t buf[24];
                    if (reader_.read(buf, 24) == 24) {
                        uint32_t trackId = readBe32(buf + 4);
                        if (audioTrackId_ == 0 || trackId == audioTrackId_) {
                            trexDefaultDuration_ = readBe32(buf + 12);
                            trexDefaultSize_ = readBe32(buf + 16);
                        }
                    }
                }
            }
            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    bool parseTrak(int64_t start, int64_t end) {
        uint32_t trackId = 0;
        uint32_t timescale = 0;
        std::vector<uint8_t> trackCsd;
        int32_t trackSr = 0;
        int32_t trackCh = 0;
        std::vector<SttsEntry> stts;
        std::vector<StscEntry> stsc;
        uint32_t uniformSampleSize = 0;
        uint32_t sampleCount = 0;
        std::vector<uint32_t> sampleSizes;
        std::vector<int64_t> chunkOffsets;

        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;

            if (box.type == fourcc('t', 'k', 'h', 'd') && box.boxEnd - box.payloadStart >= 24) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t buf[24];
                    if (reader_.read(buf, 24) == 24) {
                        uint8_t ver = buf[0];
                        trackId = (ver == 1) ? readBe32(buf + 20) : readBe32(buf + 12);
                    }
                }
            } else if (box.type == fourcc('m', 'd', 'i', 'a')) {
                parseMdia(box.payloadStart, box.boxEnd, timescale, trackCsd, trackSr, trackCh,
                          stts, stsc, uniformSampleSize, sampleCount, sampleSizes, chunkOffsets);
            }

            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }

        if (trackCsd.empty() || trackSr <= 0 || trackCh <= 0) {
            return false;  // Not an AAC audio track
        }

        audioTrackId_ = trackId;
        timescale_ = (timescale > 0) ? timescale : static_cast<uint32_t>(trackSr);
        csd0_ = std::move(trackCsd);
        containerSampleRate_ = trackSr;
        containerChannels_ = trackCh;

        // Build flat sample table if non-fragmented
        if (sampleCount > 0 && !chunkOffsets.empty() && !stsc.empty()) {
            buildMp4SampleTable(stts, stsc, uniformSampleSize, sampleCount, sampleSizes, chunkOffsets);
        }

        return true;
    }

    void parseMdia(int64_t start, int64_t end,
                   uint32_t& timescale, std::vector<uint8_t>& csd, int32_t& sr, int32_t& ch,
                   std::vector<SttsEntry>& stts, std::vector<StscEntry>& stsc,
                   uint32_t& uniformSampleSize, uint32_t& sampleCount,
                   std::vector<uint32_t>& sampleSizes, std::vector<int64_t>& chunkOffsets) {
        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;

            if (box.type == fourcc('m', 'd', 'h', 'd') && box.boxEnd - box.payloadStart >= 24) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t buf[24];
                    if (reader_.read(buf, 24) == 24) {
                        uint8_t ver = buf[0];
                        timescale = (ver == 1) ? readBe32(buf + 20) : readBe32(buf + 12);
                    }
                }
            } else if (box.type == fourcc('m', 'i', 'n', 'f')) {
                parseMinf(box.payloadStart, box.boxEnd, csd, sr, ch,
                          stts, stsc, uniformSampleSize, sampleCount, sampleSizes, chunkOffsets);
            }

            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    void parseMinf(int64_t start, int64_t end,
                   std::vector<uint8_t>& csd, int32_t& sr, int32_t& ch,
                   std::vector<SttsEntry>& stts, std::vector<StscEntry>& stsc,
                   uint32_t& uniformSampleSize, uint32_t& sampleCount,
                   std::vector<uint32_t>& sampleSizes, std::vector<int64_t>& chunkOffsets) {
        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;
            if (box.type == fourcc('s', 't', 'b', 'l')) {
                parseStbl(box.payloadStart, box.boxEnd, csd, sr, ch,
                          stts, stsc, uniformSampleSize, sampleCount, sampleSizes, chunkOffsets);
            }
            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    void parseStbl(int64_t start, int64_t end,
                   std::vector<uint8_t>& csd, int32_t& sr, int32_t& ch,
                   std::vector<SttsEntry>& stts, std::vector<StscEntry>& stsc,
                   uint32_t& uniformSampleSize, uint32_t& sampleCount,
                   std::vector<uint32_t>& sampleSizes, std::vector<int64_t>& chunkOffsets) {
        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;

            if (box.type == fourcc('s', 't', 's', 'd')) {
                parseStsd(box.payloadStart, box.boxEnd, csd, sr, ch);
            } else if (box.type == fourcc('s', 't', 't', 's') && box.boxEnd - box.payloadStart >= 8) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t hdr[8];
                    if (reader_.read(hdr, 8) == 8) {
                        uint32_t count = readBe32(hdr + 4);
                        uint32_t maxEntries = static_cast<uint32_t>((box.boxEnd - box.payloadStart - 8) / 8);
                        count = std::min(count, maxEntries);
                        stts.resize(count);
                        std::vector<uint8_t> raw(static_cast<size_t>(count) * 8);
                        if (count > 0 && reader_.read(raw.data(), raw.size()) == raw.size()) {
                            for (uint32_t i = 0; i < count; ++i) {
                                stts[i].count = readBe32(raw.data() + i * 8);
                                stts[i].delta = readBe32(raw.data() + i * 8 + 4);
                            }
                        }
                    }
                }
            } else if (box.type == fourcc('s', 't', 's', 'c') && box.boxEnd - box.payloadStart >= 8) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t hdr[8];
                    if (reader_.read(hdr, 8) == 8) {
                        uint32_t count = readBe32(hdr + 4);
                        uint32_t maxEntries = static_cast<uint32_t>((box.boxEnd - box.payloadStart - 8) / 12);
                        count = std::min(count, maxEntries);
                        stsc.resize(count);
                        std::vector<uint8_t> raw(static_cast<size_t>(count) * 12);
                        if (count > 0 && reader_.read(raw.data(), raw.size()) == raw.size()) {
                            for (uint32_t i = 0; i < count; ++i) {
                                stsc[i].firstChunk = readBe32(raw.data() + i * 12);
                                stsc[i].samplesPerChunk = readBe32(raw.data() + i * 12 + 4);
                            }
                        }
                    }
                }
            } else if (box.type == fourcc('s', 't', 's', 'z') && box.boxEnd - box.payloadStart >= 12) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t hdr[12];
                    if (reader_.read(hdr, 12) == 12) {
                        uniformSampleSize = readBe32(hdr + 4);
                        sampleCount = readBe32(hdr + 8);
                        if (uniformSampleSize == 0 && sampleCount > 0) {
                            uint32_t maxEntries = static_cast<uint32_t>((box.boxEnd - box.payloadStart - 12) / 4);
                            sampleCount = std::min(sampleCount, maxEntries);
                            sampleSizes.resize(sampleCount);
                            std::vector<uint8_t> raw(static_cast<size_t>(sampleCount) * 4);
                            if (reader_.read(raw.data(), raw.size()) == raw.size()) {
                                for (uint32_t i = 0; i < sampleCount; ++i) {
                                    sampleSizes[i] = readBe32(raw.data() + i * 4);
                                }
                            }
                        }
                    }
                }
            } else if (box.type == fourcc('s', 't', 'c', 'o') && box.boxEnd - box.payloadStart >= 8) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t hdr[8];
                    if (reader_.read(hdr, 8) == 8) {
                        uint32_t count = readBe32(hdr + 4);
                        uint32_t maxEntries = static_cast<uint32_t>((box.boxEnd - box.payloadStart - 8) / 4);
                        count = std::min(count, maxEntries);
                        chunkOffsets.resize(count);
                        std::vector<uint8_t> raw(static_cast<size_t>(count) * 4);
                        if (count > 0 && reader_.read(raw.data(), raw.size()) == raw.size()) {
                            for (uint32_t i = 0; i < count; ++i) {
                                chunkOffsets[i] = static_cast<int64_t>(readBe32(raw.data() + i * 4));
                            }
                        }
                    }
                }
            } else if (box.type == fourcc('c', 'o', '6', '4') && box.boxEnd - box.payloadStart >= 8) {
                if (reader_.seekAbsolute(box.payloadStart)) {
                    uint8_t hdr[8];
                    if (reader_.read(hdr, 8) == 8) {
                        uint32_t count = readBe32(hdr + 4);
                        uint32_t maxEntries = static_cast<uint32_t>((box.boxEnd - box.payloadStart - 8) / 8);
                        count = std::min(count, maxEntries);
                        chunkOffsets.resize(count);
                        std::vector<uint8_t> raw(static_cast<size_t>(count) * 8);
                        if (count > 0 && reader_.read(raw.data(), raw.size()) == raw.size()) {
                            for (uint32_t i = 0; i < count; ++i) {
                                chunkOffsets[i] = static_cast<int64_t>(readBe64(raw.data() + i * 8));
                            }
                        }
                    }
                }
            }

            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    void parseStsd(int64_t start, int64_t end,
                   std::vector<uint8_t>& csd, int32_t& sr, int32_t& ch) {
        if (end - start < 8) return;
        if (!reader_.seekAbsolute(start)) return;
        uint8_t hdr[8];
        if (reader_.read(hdr, 8) != 8) return;
        uint32_t entryCount = readBe32(hdr + 4);

        int64_t pos = start + 8;
        for (uint32_t e = 0; e < entryCount && pos + 8 <= end; ++e) {
            BoxHeader entry{};
            if (!readBoxHeader(reader_, pos, end, entry)) break;

            if (entry.type == fourcc('m', 'p', '4', 'a') && entry.boxEnd - entry.payloadStart >= 28) {
                // AudioSampleEntry: 6 reserved + 2 data_ref_idx + 8 reserved + 2 ch + 2 sampleSize + 4 pre/res + 4 sr(16.16)
                if (reader_.seekAbsolute(entry.payloadStart)) {
                    uint8_t ae[28];
                    if (reader_.read(ae, 28) == 28) {
                        ch = static_cast<int32_t>(readBe16(ae + 16));
                        sr = static_cast<int32_t>(readBe32(ae + 24) >> 16);
                    }
                }
                int64_t childPos = entry.payloadStart + 28;
                // Handle QuickTime version 1/2 sound sample descriptions if present
                while (childPos + 8 <= entry.boxEnd) {
                    BoxHeader child{};
                    if (!readBoxHeader(reader_, childPos, entry.boxEnd, child)) break;
                    if (child.type == fourcc('e', 's', 'd', 's')) {
                        size_t esdsLen = static_cast<size_t>(child.boxEnd - child.payloadStart);
                        if (esdsLen > 0 && esdsLen <= 4096) {
                            std::vector<uint8_t> esdsBuf(esdsLen);
                            if (reader_.seekAbsolute(child.payloadStart) &&
                                reader_.read(esdsBuf.data(), esdsLen) == esdsLen) {
                                extractAudioSpecificConfigFromEsds(esdsBuf.data(), esdsLen, csd);
                            }
                        }
                    }
                    if (child.boxEnd <= childPos) break;
                    childPos = child.boxEnd;
                }
            }

            if (entry.boxEnd <= pos) break;
            pos = entry.boxEnd;
        }
    }

    void buildMp4SampleTable(const std::vector<SttsEntry>& stts,
                             const std::vector<StscEntry>& stsc,
                             uint32_t uniformSampleSize,
                             uint32_t sampleCount,
                             const std::vector<uint32_t>& sampleSizes,
                             const std::vector<int64_t>& chunkOffsets) {
        samples_.clear();
        samples_.reserve(sampleCount);

        size_t sttsIdx = 0;
        uint32_t sttsRemaining = stts.empty() ? 0 : stts[0].count;
        uint32_t curDelta = stts.empty() ? 1024 : stts[0].delta;
        int64_t curPts = 0;

        uint32_t sampleIdx = 0;
        for (size_t chunkIdx = 0; chunkIdx < chunkOffsets.size() && sampleIdx < sampleCount; ++chunkIdx) {
            uint32_t chunkNum1Based = static_cast<uint32_t>(chunkIdx + 1);
            // Find active stsc run for this chunk
            uint32_t samplesInChunk = 0;
            for (size_t r = 0; r < stsc.size(); ++r) {
                if (stsc[r].firstChunk <= chunkNum1Based) {
                    samplesInChunk = stsc[r].samplesPerChunk;
                } else {
                    break;
                }
            }

            int64_t offset = chunkOffsets[chunkIdx];
            for (uint32_t s = 0; s < samplesInChunk && sampleIdx < sampleCount; ++s, ++sampleIdx) {
                uint32_t sz = (uniformSampleSize != 0) ? uniformSampleSize : sampleSizes[sampleIdx];
                if (sz > maxSampleSize_) maxSampleSize_ = sz;

                while (sttsRemaining == 0 && sttsIdx + 1 < stts.size()) {
                    ++sttsIdx;
                    sttsRemaining = stts[sttsIdx].count;
                    curDelta = stts[sttsIdx].delta;
                }
                if (sttsRemaining > 0) --sttsRemaining;

                samples_.push_back(Mp4Sample{offset, sz, curPts, curDelta});
                offset += static_cast<int64_t>(sz);
                curPts += static_cast<int64_t>(curDelta);
            }
        }
    }

    void parseMoof(int64_t moofStart, int64_t start, int64_t end, int64_t& runningPts) {
        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;
            if (box.type == fourcc('t', 'r', 'a', 'f')) {
                parseTraf(moofStart, box.payloadStart, box.boxEnd, runningPts);
            }
            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    void parseTraf(int64_t moofStart, int64_t start, int64_t end, int64_t& runningPts) {
        uint32_t trackId = 0;
        int64_t baseDataOffset = moofStart;
        uint32_t defaultDuration = trexDefaultDuration_;
        uint32_t defaultSize = trexDefaultSize_;

        int64_t pos = start;
        while (pos + 8 <= end) {
            BoxHeader box{};
            if (!readBoxHeader(reader_, pos, end, box)) break;

            if (box.type == fourcc('t', 'f', 'h', 'd') && box.boxEnd - box.payloadStart >= 8) {
                size_t len = static_cast<size_t>(box.boxEnd - box.payloadStart);
                if (len <= 64 && reader_.seekAbsolute(box.payloadStart)) {
                    std::vector<uint8_t> buf(len);
                    if (reader_.read(buf.data(), len) == len) {
                        uint32_t flags = readBe32(buf.data()) & 0x00FFFFFFU;
                        trackId = readBe32(buf.data() + 4);
                        size_t p = 8;
                        if ((flags & 0x000001U) && p + 8 <= len) {
                            baseDataOffset = static_cast<int64_t>(readBe64(buf.data() + p));
                            p += 8;
                        }
                        if ((flags & 0x000002U) && p + 4 <= len) p += 4;  // sample_description_index
                        if ((flags & 0x000008U) && p + 4 <= len) {
                            defaultDuration = readBe32(buf.data() + p);
                            p += 4;
                        }
                        if ((flags & 0x000010U) && p + 4 <= len) {
                            defaultSize = readBe32(buf.data() + p);
                        }
                    }
                }
            } else if (box.type == fourcc('t', 'f', 'd', 't') && box.boxEnd - box.payloadStart >= 8) {
                if (trackId == 0 || audioTrackId_ == 0 || trackId == audioTrackId_) {
                    size_t len = static_cast<size_t>(box.boxEnd - box.payloadStart);
                    if (len <= 16 && reader_.seekAbsolute(box.payloadStart)) {
                        uint8_t buf[16];
                        if (reader_.read(buf, len) == len) {
                            uint8_t ver = buf[0];
                            if (ver == 1 && len >= 12) {
                                runningPts = static_cast<int64_t>(readBe64(buf + 4));
                            } else if (ver == 0 && len >= 8) {
                                runningPts = static_cast<int64_t>(readBe32(buf + 4));
                            }
                        }
                    }
                }
            } else if (box.type == fourcc('t', 'r', 'u', 'n') && box.boxEnd - box.payloadStart >= 8) {
                if (trackId == 0 || audioTrackId_ == 0 || trackId == audioTrackId_) {
                    size_t len = static_cast<size_t>(box.boxEnd - box.payloadStart);
                    std::vector<uint8_t> buf(len);
                    if (reader_.seekAbsolute(box.payloadStart) && reader_.read(buf.data(), len) == len) {
                        uint32_t flags = readBe32(buf.data()) & 0x00FFFFFFU;
                        uint32_t count = readBe32(buf.data() + 4);
                        size_t p = 8;
                        int64_t dataOffset = baseDataOffset;
                        if ((flags & 0x000001U) && p + 4 <= len) {
                            dataOffset += static_cast<int32_t>(readBe32(buf.data() + p));
                            p += 4;
                        }
                        if ((flags & 0x000004U) && p + 4 <= len) p += 4;  // first_sample_flags

                        int64_t curOffset = dataOffset;
                        for (uint32_t i = 0; i < count; ++i) {
                            uint32_t dur = defaultDuration;
                            uint32_t sz = defaultSize;
                            if ((flags & 0x000100U) && p + 4 <= len) {
                                dur = readBe32(buf.data() + p);
                                p += 4;
                            }
                            if ((flags & 0x000200U) && p + 4 <= len) {
                                sz = readBe32(buf.data() + p);
                                p += 4;
                            }
                            if ((flags & 0x000400U) && p + 4 <= len) p += 4;  // sample_flags
                            if ((flags & 0x000800U) && p + 4 <= len) p += 4;  // sample_cto
                            if (sz > maxSampleSize_) maxSampleSize_ = sz;

                            samples_.push_back(Mp4Sample{curOffset, sz, runningPts, dur});
                            curOffset += static_cast<int64_t>(sz);
                            runningPts += static_cast<int64_t>(dur);
                        }
                    }
                }
            }

            if (box.boxEnd <= pos) break;
            pos = box.boxEnd;
        }
    }

    bool initMediaCodec() {
        codec_ = AMediaCodec_createDecoderByType("audio/mp4a-latm");
        if (codec_ == nullptr) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "AMediaCodec_createDecoderByType failed");
            return false;
        }

        AMediaFormat* fmt = AMediaFormat_new();
        if (fmt == nullptr) return false;

        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "audio/mp4a-latm");
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, containerSampleRate_);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, containerChannels_);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE,
                              static_cast<int32_t>(std::max<uint32_t>(maxSampleSize_, 65536)));
        AMediaFormat_setBuffer(fmt, "csd-0", csd0_.data(), csd0_.size());

        media_status_t st = AMediaCodec_configure(codec_, fmt, nullptr, nullptr, 0);
        AMediaFormat_delete(fmt);
        if (st != AMEDIA_OK) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "AMediaCodec_configure failed: %d", st);
            return false;
        }

        st = AMediaCodec_start(codec_);
        if (st != AMEDIA_OK) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "AMediaCodec_start failed: %d", st);
            return false;
        }

        return true;
    }

    void updateOutputFormatFromCodec() {
        AMediaFormat* outFmt = AMediaCodec_getOutputFormat(codec_);
        if (outFmt == nullptr) return;

        int32_t sr = 0;
        int32_t ch = 0;
        int32_t enc = kPcmEncoding16Bit;
        if (AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &sr) && sr > 0) {
            sampleRate_ = sr;
        }
        if (AMediaFormat_getInt32(outFmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &ch) && ch > 0) {
            channels_ = ch;
        }
        if (AMediaFormat_getInt32(outFmt, "pcm-encoding", &enc)) {
            pcmEncoding_ = enc;
        }
        AMediaFormat_delete(outFmt);
    }

    bool primeOutputFormat() {
        bool gotFormat = false;
        for (int iter = 0; iter < 32 && !gotFormat && !outputEof_; ++iter) {
            if (!inputEof_) {
                feedOneInputBuffer(10000);
                if (reader_.hasIoError()) return false;
            }

            AMediaCodecBufferInfo info{};
            ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec_, &info, 20000);
            if (outIdx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                updateOutputFormatFromCodec();
                gotFormat = (sampleRate_ > 0 && channels_ > 0);
            } else if (outIdx >= 0) {
                if (sampleRate_ <= 0 || channels_ <= 0) {
                    updateOutputFormatFromCodec();
                    if (sampleRate_ <= 0) sampleRate_ = containerSampleRate_;
                    if (channels_ <= 0) channels_ = containerChannels_;
                }
                size_t outBufSize = 0;
                uint8_t* outBuf = AMediaCodec_getOutputBuffer(codec_, static_cast<size_t>(outIdx), &outBufSize);
                if (outBuf != nullptr && info.size > 0 &&
                    static_cast<size_t>(info.offset + info.size) <= outBufSize) {
                    appendToPendingPcm(outBuf + info.offset, static_cast<size_t>(info.size));
                }
                AMediaCodec_releaseOutputBuffer(codec_, static_cast<size_t>(outIdx), false);
                if ((info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputEof_ = true;
                }
                gotFormat = true;
            } else if (outIdx < 0 && outIdx != AMEDIACODEC_INFO_TRY_AGAIN_LATER &&
                       outIdx != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                return false;
            }
        }
        return gotFormat;
    }

    bool readNextAccessUnit(std::vector<uint8_t>& outUnit, int64_t& outPtsUs) {
        if (mode_ == ContainerMode::MP4) {
            if (sampleIndex_ >= samples_.size()) return false;
            const Mp4Sample& s = samples_[sampleIndex_++];
            if (s.size == 0 || s.size > kMaxSampleBytes) {
                outUnit.clear();
                outPtsUs = (timescale_ > 0) ? (s.ptsTicks * 1000000LL) / timescale_ : 0;
                return true;
            }
            if (!reader_.seekAbsolute(s.offset)) return false;
            outUnit.resize(s.size);
            if (reader_.read(outUnit.data(), s.size) != s.size) return false;
            outPtsUs = (timescale_ > 0) ? (s.ptsTicks * 1000000LL) / timescale_ : 0;
            return true;
        }

        if (mode_ == ContainerMode::ADTS) {
            if (!reader_.seekAbsolute(adtsPos_)) return false;
            uint8_t hdr[9];
            if (reader_.read(hdr, 7) != 7) return false;
            if (!isValidAdtsHeader(hdr)) return false;

            const bool noCrc = (hdr[1] & 0x01) != 0;
            const int hdrLen = noCrc ? 7 : 9;
            if (!noCrc && reader_.read(hdr + 7, 2) != 2) return false;

            const int frameLen = ((hdr[3] & 0x03) << 11) | (hdr[4] << 3) | ((hdr[5] >> 5) & 0x07);
            const int payloadLen = frameLen - hdrLen;
            if (payloadLen <= 0 || static_cast<uint32_t>(payloadLen) > kMaxSampleBytes) return false;

            outUnit.resize(static_cast<size_t>(payloadLen));
            if (reader_.read(outUnit.data(), static_cast<size_t>(payloadLen)) != static_cast<size_t>(payloadLen)) {
                return false;
            }

            adtsPos_ += frameLen;
            outPtsUs = (containerSampleRate_ > 0)
                    ? (adtsFrameIndex_ * 1024LL * 1000000LL) / containerSampleRate_
                    : 0;
            ++adtsFrameIndex_;
            return true;
        }

        return false;
    }

    bool feedOneInputBuffer(int64_t timeoutUs) {
        ssize_t inIdx = AMediaCodec_dequeueInputBuffer(codec_, timeoutUs);
        if (inIdx < 0) return false;

        int64_t ptsUs = 0;
        bool hasUnit = readNextAccessUnit(inputUnitBuf_, ptsUs);
        if (!hasUnit) {
            inputEof_ = true;
            AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(inIdx), 0, 0, 0,
                                         AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
            return true;
        }

        size_t inBufSize = 0;
        uint8_t* inBuf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(inIdx), &inBufSize);
        if (inBuf == nullptr || inputUnitBuf_.size() > inBufSize) {
            AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(inIdx), 0, 0, ptsUs, 0);
            return false;
        }

        if (!inputUnitBuf_.empty()) {
            std::memcpy(inBuf, inputUnitBuf_.data(), inputUnitBuf_.size());
        }
        AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(inIdx), 0,
                                     inputUnitBuf_.size(), ptsUs, 0);
        return true;
    }

    void appendToPendingPcm(const uint8_t* raw, size_t byteCount) {
        if (channels_ <= 0) return;
        const size_t bytesPerSample = (pcmEncoding_ == kPcmEncodingFloat) ? 4 : 2;
        const size_t sampleCount = byteCount / bytesPerSample;
        if (sampleCount == 0) return;

        // Compact pending buffer if fully consumed
        if (pendingReadPos_ >= pendingPcm_.size()) {
            pendingPcm_.clear();
            pendingReadPos_ = 0;
        }

        const size_t oldSize = pendingPcm_.size();
        pendingPcm_.resize(oldSize + sampleCount);
        int16_t* dst = pendingPcm_.data() + oldSize;

        if (pcmEncoding_ == kPcmEncodingFloat) {
            float_interleaved_to_s16(reinterpret_cast<const float*>(raw),
                                     static_cast<int32_t>(sampleCount),
                                     32767.0f * normalizationFactor_, dst);
        } else {
            const auto* src16 = reinterpret_cast<const int16_t*>(raw);
            if (normalizationFactor_ == 1.0f) {
                std::memcpy(dst, src16, sampleCount * sizeof(int16_t));
            } else {
                const float gain = normalizationFactor_;
                for (size_t i = 0; i < sampleCount; ++i) {
                    float v = static_cast<float>(src16[i]) * gain;
                    if (v > 32767.0f) v = 32767.0f;
                    else if (v < -32768.0f) v = -32768.0f;
                    dst[i] = static_cast<int16_t>(std::lrintf(v));
                }
            }
        }

        // Discard seek pre-roll frames if requested
        if (discardFramesAfterSeek_ > 0) {
            size_t availFrames = (pendingPcm_.size() - pendingReadPos_) / static_cast<size_t>(channels_);
            size_t drop = std::min<size_t>(availFrames, static_cast<size_t>(discardFramesAfterSeek_));
            pendingReadPos_ += drop * static_cast<size_t>(channels_);
            discardFramesAfterSeek_ -= static_cast<int32_t>(drop);
            if (pendingReadPos_ >= pendingPcm_.size()) {
                pendingPcm_.clear();
                pendingReadPos_ = 0;
            }
        }
    }

    int32_t drainPendingPcm(int16_t* outPcm, int32_t maxFrames) {
        if (pendingReadPos_ >= pendingPcm_.size() || channels_ <= 0) return 0;
        const size_t ch = static_cast<size_t>(channels_);
        const size_t availFrames = (pendingPcm_.size() - pendingReadPos_) / ch;
        const size_t takeFrames = std::min<size_t>(availFrames, static_cast<size_t>(maxFrames));
        if (takeFrames == 0) return 0;

        std::memcpy(outPcm, pendingPcm_.data() + pendingReadPos_, takeFrames * ch * sizeof(int16_t));
        pendingReadPos_ += takeFrames * ch;
        if (pendingReadPos_ >= pendingPcm_.size()) {
            pendingPcm_.clear();
            pendingReadPos_ = 0;
        }
        return static_cast<int32_t>(takeFrames);
    }

    void consumeCodecOutput(const uint8_t* raw, size_t byteCount,
                            int16_t* outPcm, int32_t maxFrames, int32_t& totalOutFrames) {
        // Fast direct copy path when pending is empty, no seek discard, S16LE, gain=1.0
        if (pendingReadPos_ >= pendingPcm_.size() && discardFramesAfterSeek_ == 0 &&
            pcmEncoding_ == kPcmEncoding16Bit && normalizationFactor_ == 1.0f && channels_ > 0) {
            const size_t ch = static_cast<size_t>(channels_);
            const size_t totalFrames = byteCount / (ch * sizeof(int16_t));
            const size_t room = static_cast<size_t>(maxFrames - totalOutFrames);
            const size_t directFrames = std::min(totalFrames, room);
            if (directFrames > 0) {
                std::memcpy(outPcm + static_cast<size_t>(totalOutFrames) * ch,
                            raw, directFrames * ch * sizeof(int16_t));
                totalOutFrames += static_cast<int32_t>(directFrames);
            }
            if (directFrames < totalFrames) {
                appendToPendingPcm(raw + directFrames * ch * sizeof(int16_t),
                                   (totalFrames - directFrames) * ch * sizeof(int16_t));
            }
            return;
        }

        appendToPendingPcm(raw, byteCount);
        totalOutFrames += drainPendingPcm(outPcm + static_cast<size_t>(totalOutFrames) * static_cast<size_t>(channels_),
                                          maxFrames - totalOutFrames);
    }

    bool seekMp4(int32_t positionMs) {
        if (samples_.empty() || timescale_ == 0) return false;
        const int64_t targetTicks = (static_cast<int64_t>(positionMs) * timescale_) / 1000LL;

        auto it = std::upper_bound(samples_.begin(), samples_.end(), targetTicks,
                                   [](int64_t ticks, const Mp4Sample& s) {
                                       return ticks < s.ptsTicks;
                                   });
        size_t idx = (it == samples_.begin()) ? 0 : static_cast<size_t>((it - samples_.begin()) - 1);

        // Pre-roll 1 AAC frame for click-free MDCT overlap-add after flush
        if (idx > 0) {
            const uint32_t prevDurTicks = samples_[idx - 1].durationTicks;
            sampleIndex_ = idx - 1;
            if (sampleRate_ > 0 && timescale_ > 0) {
                discardFramesAfterSeek_ = static_cast<int32_t>(
                        (static_cast<int64_t>(prevDurTicks) * sampleRate_) / timescale_);
            }
        } else {
            sampleIndex_ = 0;
        }
        return true;
    }

    bool seekAdts(int32_t positionMs) {
        if (positionMs <= 0 || durationMs_ <= 0) {
            adtsPos_ = adtsStartOffset_;
            adtsFrameIndex_ = 0;
            return reader_.seekAbsolute(adtsStartOffset_);
        }

        const int64_t dataBytes = reader_.size() - adtsStartOffset_;
        if (dataBytes <= 0) return false;
        int64_t est = adtsStartOffset_ +
                      static_cast<int64_t>((static_cast<double>(positionMs) / durationMs_) * dataBytes);
        est = std::clamp<int64_t>(est, adtsStartOffset_, reader_.size() - 7);

        // Scan up to 16 KB from estimated offset for a verified ADTS sync header
        if (!reader_.seekAbsolute(est)) return false;
        uint8_t scan[16384];
        size_t got = reader_.read(scan, sizeof(scan));
        for (size_t i = 0; i + 7 <= got; ++i) {
            if (!isValidAdtsHeader(scan + i)) continue;
            int profile = (scan[i + 2] >> 6) & 0x03;
            int freqIdx = (scan[i + 2] >> 2) & 0x0F;
            int chanCfg = ((scan[i + 2] & 0x01) << 2) | ((scan[i + 3] >> 6) & 0x03);
            if (profile != adtsProfile_ || freqIdx != adtsFreqIdx_ || chanCfg != adtsChanCfg_) {
                continue;
            }
            int frameLen = ((scan[i + 3] & 0x03) << 11) | (scan[i + 4] << 3) | ((scan[i + 5] >> 5) & 0x07);
            // Verify next frame sync if within scan window
            if (i + static_cast<size_t>(frameLen) + 2 <= got) {
                if (scan[i + frameLen] != 0xFF || (scan[i + frameLen + 1] & 0xF6) != 0xF0) {
                    continue;
                }
            }
            adtsPos_ = est + static_cast<int64_t>(i);
            adtsFrameIndex_ = (static_cast<int64_t>(positionMs) * containerSampleRate_) / (1000LL * 1024LL);
            return reader_.seekAbsolute(adtsPos_);
        }

        // Fallback: rewind to start
        adtsPos_ = adtsStartOffset_;
        adtsFrameIndex_ = 0;
        return reader_.seekAbsolute(adtsStartOffset_);
    }

    AMediaCodec* codec_ = nullptr;
    ContainerMode mode_ = ContainerMode::NONE;
    int32_t pcmEncoding_ = kPcmEncoding16Bit;

    // Container metadata
    std::vector<uint8_t> csd0_;
    int32_t containerSampleRate_ = 0;
    int32_t containerChannels_ = 0;
    uint32_t timescale_ = 0;
    uint32_t maxSampleSize_ = 0;

    // MP4 / fMP4 state
    uint32_t audioTrackId_ = 0;
    uint32_t trexDefaultDuration_ = 1024;
    uint32_t trexDefaultSize_ = 0;
    bool fragmented_ = false;
    std::vector<Mp4Sample> samples_;
    size_t sampleIndex_ = 0;

    // ADTS state
    int adtsProfile_ = 0;
    int adtsFreqIdx_ = 0;
    int adtsChanCfg_ = 0;
    int64_t adtsStartOffset_ = 0;
    int64_t adtsPos_ = 0;
    int64_t adtsFrameIndex_ = 0;

    // Decode state
    bool inputEof_ = false;
    bool outputEof_ = false;
    int32_t discardFramesAfterSeek_ = 0;
    std::vector<uint8_t> inputUnitBuf_;
    std::vector<int16_t> pendingPcm_;
    size_t pendingReadPos_ = 0;
};

}  // namespace

NativeDecoder* createAacDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                float normalizationFactor, int32_t durationMs) {
    return new NativeAacDecoderImpl(env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
}

}  // namespace librespot
