#include "native_decoder.h"
#include "pcm_convert.h"

#include <ogg/ogg.h>
#include <vorbis/codec.h>

#include <algorithm>
#include <cstdlib>
#include <cstring>

namespace librespot {

namespace {

constexpr size_t kOggReadChunk = 4096;

class NativeVorbisDecoderImpl final : public NativeDecoder {
public:
    NativeVorbisDecoderImpl(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                            float normalizationFactor, int32_t durationMs)
            : NativeDecoder(env, baseOffset, totalStreamSize, normalizationFactor, durationMs) {}

    ~NativeVorbisDecoderImpl() override {
        destroyVorbis();
    }

    bool open(JNIEnv* env, jobject javaDecoder) override {
        if (!reader_.isValid()) return false;
        reader_.bind(env, javaDecoder);

        ogg_sync_init(&oy_);
        oyInit_ = true;

        vorbis_info_init(&vi_);
        vorbis_comment_init(&vc_);
        viInit_ = true;

        int headerPacket = 0;
        ogg_page og;
        ogg_packet op;

        while (headerPacket < 3) {
            int res = ogg_sync_pageout(&oy_, &og);
            if (res == 0) {
                if (feedSync(kOggReadChunk) <= 0) {
                    reader_.unbind();
                    return false;
                }
                continue;
            }
            if (res < 0) {
                continue;
            }

            if (headerPacket == 0) {
                serialno_ = ogg_page_serialno(&og);
                ogg_stream_init(&os_, serialno_);
                osInit_ = true;
            } else if (ogg_page_serialno(&og) != serialno_) {
                continue;
            }

            if (ogg_stream_pagein(&os_, &og) != 0) {
                reader_.unbind();
                return false;
            }

            while (headerPacket < 3) {
                int pr = ogg_stream_packetout(&os_, &op);
                if (pr == 0) break;
                if (pr < 0) {
                    reader_.unbind();
                    return false;
                }
                if (vorbis_synthesis_headerin(&vi_, &vc_, &op) < 0) {
                    reader_.unbind();
                    return false;
                }
                headerPacket++;
            }
        }

        if (vi_.rate <= 0 || vi_.channels <= 0 || vi_.channels > 8) {
            reader_.unbind();
            return false;
        }

        if (vorbis_synthesis_init(&vd_, &vi_) != 0) {
            reader_.unbind();
            return false;
        }
        vdInit_ = true;

        if (vorbis_block_init(&vd_, &vb_) != 0) {
            reader_.unbind();
            return false;
        }
        vbInit_ = true;

        sampleRate_ = static_cast<int32_t>(vi_.rate);
        channels_ = vi_.channels;
        scale_ = 32767.0f * normalizationFactor_;
        currentPcmFrame_ = 0;

        int64_t bufferedInSync = static_cast<int64_t>(oy_.fill - oy_.returned);
        dataStartOffset_ = std::max<int64_t>(0, reader_.tell() - bufferedInSync);

        reader_.unbind();
        return true;
    }

    int32_t decode(JNIEnv* env, jobject javaDecoder, int16_t* outPcm, int32_t maxFrames) override {
        if (eos_ || maxFrames <= 0) return 0;

        reader_.bind(env, javaDecoder);
        int32_t totalFrames = 0;

        while (totalFrames < maxFrames) {
            // 1. Drain any already-synthesized PCM samples first.
            float** pcm = nullptr;
            int avail = vorbis_synthesis_pcmout(&vd_, &pcm);
            if (avail > 0) {
                if (skipFramesRemaining_ > 0) {
                    int skip = static_cast<int>(std::min<int64_t>(avail, skipFramesRemaining_));
                    vorbis_synthesis_read(&vd_, skip);
                    currentPcmFrame_ += skip;
                    skipFramesRemaining_ -= skip;
                    continue;
                }

                int take = std::min<int>(avail, maxFrames - totalFrames);
                float_planar_to_s16_interleaved(
                        pcm, channels_, take, scale_, outPcm + totalFrames * channels_);
                vorbis_synthesis_read(&vd_, take);
                totalFrames += take;
                currentPcmFrame_ += take;
                continue;
            }

            // 2. Pull next packet from current Ogg stream.
            ogg_packet op;
            int pr = ogg_stream_packetout(&os_, &op);
            if (pr == 1) {
                if (vorbis_synthesis(&vb_, &op) == 0) {
                    vorbis_synthesis_blockin(&vd_, &vb_);
                }
                continue;
            }
            if (pr < 0) {
                // Hole in data; skip and keep going.
                continue;
            }

            if (pageEos_) {
                eos_ = true;
                break;
            }

            // 3. Pull next Ogg page.
            ogg_page og;
            int res = ogg_sync_pageout(&oy_, &og);
            if (res == 1) {
                if (ogg_page_serialno(&og) == serialno_) {
                    ogg_stream_pagein(&os_, &og);
                    if (ogg_page_eos(&og)) {
                        pageEos_ = true;
                    }
                }
                continue;
            }
            if (res < 0) {
                // Resync after seek or hole.
                continue;
            }

            // 4. Need more input bytes.
            size_t got = feedSync(kOggReadChunk);
            if (got == 0) {
                eos_ = true;
                break;
            }
        }

        reader_.unbind();
        if (reader_.hasIoError() && totalFrames == 0) {
            return -1;
        }
        return totalFrames;
    }

    bool seekMs(JNIEnv* env, jobject javaDecoder, int32_t positionMs) override {
        if (positionMs < 0) positionMs = 0;

        reader_.bind(env, javaDecoder);
        eos_ = false;
        pageEos_ = false;
        skipFramesRemaining_ = 0;

        if (positionMs == 0) {
            bool ok = reader_.seekAbsolute(dataStartOffset_);
            resetDecoderState();
            currentPcmFrame_ = 0;
            reader_.unbind();
            return ok;
        }

        const int64_t targetPcm = (static_cast<int64_t>(positionMs) * sampleRate_) / 1000LL;
        const int64_t streamEnd = std::max<int64_t>(dataStartOffset_, reader_.size() - 1);
        int64_t lo = dataStartOffset_;
        int64_t hi = streamEnd;
        int64_t loGranule = 0;
        int64_t hiGranule = (durationMs_ > 0)
                ? (static_cast<int64_t>(durationMs_) * sampleRate_) / 1000LL
                : -1;

        // Track the latest page whose end granulepos <= targetPcm.
        // Starting decoding right after that page guarantees we land at bestBeforeGranule <= targetPcm.
        int64_t bestBeforeOffset = dataStartOffset_;
        int64_t bestBeforeGranule = 0;

        int64_t guess;
        if (durationMs_ > 0 && hiGranule > 0) {
            // Bias slightly earlier (~500ms, NOT a percentage of duration) so long podcasts/audiobooks
            // land inside the target 128 KB CDN chunk on the very first probe.
            int64_t biasedTarget = std::max<int64_t>(0, targetPcm - sampleRate_ / 2);
            double ratio = static_cast<double>(biasedTarget) / static_cast<double>(hiGranule);
            if (ratio < 0.0) ratio = 0.0;
            if (ratio > 0.995) ratio = 0.995;
            guess = dataStartOffset_ + static_cast<int64_t>(ratio * static_cast<double>(hi - dataStartOffset_));
        } else {
            guess = lo + (hi - lo) / 2;
        }

        // Fast-forwarding <= 500ms in RAM (~2ms) beats an extra ~200ms CDN chunk round-trip.
        const int64_t fastForwardThreshold = sampleRate_ / 2;

        for (int iter = 0; iter < 8; ++iter) {
            if (guess < lo) guess = lo;
            if (guess > hi) guess = hi;

            int64_t pageGranule = -1;
            int64_t pageStartOffset = guess;
            int64_t pageEndOffset = guess;
            if (!probePageAt(guess, &pageGranule, &pageStartOffset, &pageEndOffset)) {
                hi = guess;
                hiGranule = -1;
                if (hi - lo <= 2048) break;
                guess = lo + (hi - lo) / 2;
                continue;
            }

            if (pageGranule <= targetPcm) {
                if (pageGranule >= bestBeforeGranule) {
                    bestBeforeGranule = pageGranule;
                    bestBeforeOffset = pageEndOffset;
                }
                if (targetPcm - pageGranule <= fastForwardThreshold) {
                    break;
                }
                lo = std::max(lo + 1, pageEndOffset);
                loGranule = pageGranule;
            } else {
                hi = std::min(guess, pageStartOffset);
                hiGranule = pageGranule;
            }

            if (hi - lo <= 2048) {
                break;
            }

            // Secant / linear interpolation between (lo, loGranule) and (hi, hiGranule)
            // avoids jumping across uncached CDN chunks on long podcasts & tracks.
            if (hiGranule > loGranule && targetPcm >= loGranule && targetPcm <= hiGranule) {
                int64_t biased = std::max<int64_t>(loGranule, targetPcm - sampleRate_ / 4);
                double frac = static_cast<double>(biased - loGranule) /
                              static_cast<double>(hiGranule - loGranule);
                int64_t span = hi - lo;
                int64_t margin = std::max<int64_t>(1, span / 16);
                int64_t interp = lo + static_cast<int64_t>(frac * static_cast<double>(span));
                guess = std::min(hi - margin, std::max(lo + margin, interp));
            } else {
                guess = lo + (hi - lo) / 2;
            }
        }

        bool ok = reader_.seekAbsolute(bestBeforeOffset);
        resetDecoderState();
        currentPcmFrame_ = bestBeforeGranule;
        int64_t delta = targetPcm - bestBeforeGranule;
        // Cap sample-accurate fast-forward at 4 seconds to bound latency on unusual streams.
        skipFramesRemaining_ = std::min<int64_t>(std::max<int64_t>(0, delta),
                static_cast<int64_t>(sampleRate_) * 4LL);

        reader_.unbind();
        return ok;
    }

    void close(JNIEnv* env) override {
        destroyVorbis();
        NativeDecoder::close(env);
    }

private:
    size_t feedSync(size_t bytes) {
        char* buf = ogg_sync_buffer(&oy_, static_cast<long>(bytes));
        if (buf == nullptr) return 0;
        size_t got = reader_.read(buf, bytes);
        if (got > 0) {
            ogg_sync_wrote(&oy_, static_cast<long>(got));
        }
        return got;
    }

    void resetDecoderState() {
        if (oyInit_) ogg_sync_reset(&oy_);
        if (osInit_) ogg_stream_reset(&os_);
        if (vdInit_) vorbis_synthesis_restart(&vd_);
    }

    // Seek to byteOffset and scan up to 64 KB for the first complete Ogg page with valid granulepos.
    // Returns the page's end granulepos and exact start/end byte offsets.
    bool probePageAt(int64_t byteOffset, int64_t* outGranule, int64_t* outPageStartOffset, int64_t* outPageEndOffset) {
        if (!reader_.seekAbsolute(byteOffset)) return false;
        ogg_sync_reset(&oy_);

        ogg_page og;
        size_t scanned = 0;
        constexpr size_t kMaxScan = 64 * 1024;

        while (scanned < kMaxScan) {
            int res = ogg_sync_pageout(&oy_, &og);
            if (res == 1) {
                if (ogg_page_serialno(&og) == serialno_) {
                    int64_t g = ogg_page_granulepos(&og);
                    if (g >= 0) {
                        *outGranule = g;
                        int64_t unconsumed = static_cast<int64_t>(oy_.fill - oy_.returned);
                        int64_t endOff = std::max<int64_t>(dataStartOffset_, reader_.tell() - unconsumed);
                        int64_t pageBytes = og.header_len + og.body_len;
                        *outPageEndOffset = endOff;
                        *outPageStartOffset = std::max<int64_t>(dataStartOffset_, endOff - pageBytes);
                        return true;
                    }
                }
                continue;
            }
            if (res < 0) continue;

            size_t got = feedSync(kOggReadChunk);
            if (got == 0) return false;
            scanned += got;
        }
        return false;
    }

    void destroyVorbis() {
        if (vbInit_) {
            vorbis_block_clear(&vb_);
            vbInit_ = false;
        }
        if (vdInit_) {
            vorbis_dsp_clear(&vd_);
            vdInit_ = false;
        }
        if (viInit_) {
            vorbis_comment_clear(&vc_);
            vorbis_info_clear(&vi_);
            viInit_ = false;
        }
        if (osInit_) {
            ogg_stream_clear(&os_);
            osInit_ = false;
        }
        if (oyInit_) {
            ogg_sync_clear(&oy_);
            oyInit_ = false;
        }
    }

    ogg_sync_state oy_{};
    ogg_stream_state os_{};
    vorbis_info vi_{};
    vorbis_comment vc_{};
    vorbis_dsp_state vd_{};
    vorbis_block vb_{};

    bool oyInit_ = false;
    bool osInit_ = false;
    bool viInit_ = false;
    bool vdInit_ = false;
    bool vbInit_ = false;

    int serialno_ = 0;
    float scale_ = 32767.0f;
    int64_t dataStartOffset_ = 0;
    int64_t skipFramesRemaining_ = 0;
    bool eos_ = false;
    bool pageEos_ = false;
};

}  // namespace

NativeDecoder* createVorbisDecoder(JNIEnv* env, int32_t baseOffset, int32_t totalStreamSize,
                                   float normalizationFactor, int32_t durationMs) {
    return new NativeVorbisDecoderImpl(env, baseOffset, totalStreamSize, normalizationFactor, durationMs);
}

}  // namespace librespot
