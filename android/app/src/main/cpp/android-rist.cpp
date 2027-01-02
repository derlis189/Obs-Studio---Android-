// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-rist.h"
#include "android-native-i18n.h"
#include "mobile-reconnect.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif

#include <obs-module.h>
#include <util/platform.h>
#include <android/log.h>

extern "C" {
#include <librist/librist.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

#include <pthread.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace {
constexpr const char *kTag = "ObsAndroidRist";
constexpr size_t kRistTsChunk = 1316; // 7 * 188-byte MPEG-TS packets

bool g_rist_registered = false;

std::string SafeStr(obs_data_t *s, const char *key)
{
    if (!s || !key) return {};
    const char *v = obs_data_get_string(s, key);
    return v ? std::string(v) : std::string();
}

std::string TrimWhitespace(const std::string &in)
{
    size_t start = 0;
    while (start < in.size() && (in[start] == ' ' || in[start] == '\t' || in[start] == '\r' || in[start] == '\n'))
        ++start;
    size_t end = in.size();
    while (end > start && (in[end - 1] == ' ' || in[end - 1] == '\t' || in[end - 1] == '\r' || in[end - 1] == '\n'))
        --end;
    return in.substr(start, end - start);
}

std::string NormalizeRistUrl(const std::string &raw)
{
    std::string s = TrimWhitespace(raw);
    if (s.empty()) return s;
    if (s.rfind("rist://", 0) != 0 && s.rfind("RIST://", 0) != 0) {
        s = "rist://" + s;
    } else if (s.rfind("RIST://", 0) == 0) {
        s = "rist://" + s.substr(7);
    }
    return s;
}

// Strip query parameters (which may contain ?secret=<psk>) before logging to logcat.
std::string SanitizeRistUrlForLog(const std::string &url)
{
    size_t q = url.find('?');
    if (q == std::string::npos) return url;
    return url.substr(0, q) + "?<redacted>";
}

enum rist_profile ProfileFromInt(int p)
{
    if (p == 0) return RIST_PROFILE_SIMPLE;
    if (p == 2) return RIST_PROFILE_ADVANCED;
    return RIST_PROFILE_MAIN;
}

speaker_layout ChannelsToObsSpeakers(int ch)
{
    switch (ch) {
    case 1: return SPEAKERS_MONO;
    case 2: return SPEAKERS_STEREO;
    case 3: return SPEAKERS_2POINT1;
    case 4: return SPEAKERS_4POINT0;
    case 5: return SPEAKERS_4POINT1;
    case 6: return SPEAKERS_5POINT1;
    default: return SPEAKERS_STEREO;
    }
}

void ApplyPeerOverrides(struct rist_peer_config *cfg, int buffer_ms, const std::string &secret, int key_size)
{
    if (!cfg) return;
    if (buffer_ms >= 50 && buffer_ms <= 10000) {
        cfg->recovery_length_min = uint32_t(buffer_ms);
        cfg->recovery_length_max = uint32_t(buffer_ms);
    }
    if (!secret.empty() && cfg->secret[0] == '\0') {
        std::strncpy(cfg->secret, secret.c_str(), sizeof(cfg->secret) - 1);
        cfg->secret[sizeof(cfg->secret) - 1] = '\0';
        cfg->key_size = (key_size == 256) ? 256 : 128;
    }
}

// ==================== 1. FUENTE RIST (RECEIVER -> VIDEO + AUDIO) ====================

struct RistSourceConfig {
    std::string url;
    int profile{1};
    int buffer_ms{500};
    std::string secret;
    int key_size{128};
    bool enable_audio{true};
    bool auto_reconnect{true};
};

struct RistSourceInstance {
    obs_source_t *source{};
    std::mutex cfg_mutex;
    RistSourceConfig cfg;
    std::atomic<bool> running{false};
    std::atomic<bool> connected{false};
    std::atomic<uint64_t> video_frames{0};
    std::atomic<uint64_t> audio_frames{0};
    std::atomic<int> last_width{0};
    std::atomic<int> last_height{0};
    std::atomic<int> last_audio_sr{0};
    std::atomic<int> last_audio_ch{0};
    std::atomic<int> reconnects{0};
    std::thread worker;
};

std::mutex g_rist_src_mutex;
std::vector<RistSourceInstance *> g_active_rist_sources;

struct RistAvioReadCtx {
    RistSourceInstance *inst;
    struct rist_ctx *ctx;
    std::vector<uint8_t> leftover;
    size_t leftover_off{0};
};

int RistAvioInterrupt(void *opaque)
{
    auto *inst = static_cast<RistSourceInstance *>(opaque);
    return (inst && !inst->running.load()) ? 1 : 0;
}

int RistAvioReadPacket(void *opaque, uint8_t *buf, int buf_size)
{
    auto *r = static_cast<RistAvioReadCtx *>(opaque);
    if (!r || !r->inst || !r->ctx || buf_size <= 0) return AVERROR_EOF;

    if (r->leftover_off < r->leftover.size()) {
        size_t avail = r->leftover.size() - r->leftover_off;
        size_t take = std::min(avail, size_t(buf_size));
        std::memcpy(buf, r->leftover.data() + r->leftover_off, take);
        r->leftover_off += take;
        if (r->leftover_off >= r->leftover.size()) {
            r->leftover.clear();
            r->leftover_off = 0;
        }
        return int(take);
    }

    int idle_polls = 0;
    while (r->inst->running.load()) {
        struct rist_data_block *block = nullptr;
        int ret = rist_receiver_data_read2(r->ctx, &block, 200);
        if (ret < 0) {
            return AVERROR(EIO);
        }
        if (ret == 0 || !block) {
            if (++idle_polls >= 40) { // ~8 seconds without packets -> trigger reconnect
                return AVERROR(ETIMEDOUT);
            }
            continue;
        }
        if (!block->payload || block->payload_len == 0) {
            rist_receiver_data_block_free2(&block);
            continue;
        }
        const auto *bytes = static_cast<const uint8_t *>(block->payload);
        size_t len = block->payload_len;
        size_t take = std::min(len, size_t(buf_size));
        std::memcpy(buf, bytes, take);
        if (len > take) {
            r->leftover.assign(bytes + take, bytes + len);
            r->leftover_off = 0;
        }
        rist_receiver_data_block_free2(&block);
        return int(take);
    }
    return AVERROR_EOF;
}

void SleepInterruptible(std::atomic<bool> &running, int total_ms)
{
    for (int elapsed = 0; elapsed < total_ms && running.load(); elapsed += 100) {
        std::this_thread::sleep_for(std::chrono::milliseconds(std::min(100, total_ms - elapsed)));
    }
}

void RistSourceWorkerLoop(RistSourceInstance *inst)
{
    pthread_setname_np(pthread_self(), "OBS-RistSrc");
    int fail_streak = 0;
    while (inst->running.load()) {
        RistSourceConfig cfg;
        {
            std::lock_guard<std::mutex> lock(inst->cfg_mutex);
            cfg = inst->cfg;
        }
        std::string url = NormalizeRistUrl(cfg.url);
        if (url.empty()) {
            inst->connected.store(false);
            SleepInterruptible(inst->running, 1000);
            continue;
        }
        const std::string safeUrl = SanitizeRistUrlForLog(url);

        struct rist_ctx *rctx = nullptr;
        if (rist_receiver_create(&rctx, ProfileFromInt(cfg.profile), nullptr) != 0 || !rctx) {
            inst->connected.store(false);
            __android_log_print(ANDROID_LOG_ERROR, kTag, "rist_receiver_create failed");
            if (!cfg.auto_reconnect) break;
            inst->reconnects.fetch_add(1, std::memory_order_relaxed);
            const int backoff_ms = (fail_streak == 0) ? 1500 : (fail_streak == 1 ? 3000 : 5000);
            if (fail_streak < 3) ++fail_streak;
            SleepInterruptible(inst->running, backoff_ms);
            continue;
        }

        struct rist_peer_config *peerCfg = nullptr;
        struct rist_peer *peer = nullptr;
        bool started = false;
        if (rist_parse_address2(url.c_str(), &peerCfg) == 0 && peerCfg) {
            ApplyPeerOverrides(peerCfg, cfg.buffer_ms, cfg.secret, cfg.key_size);
            if (rist_peer_create(rctx, &peer, peerCfg) == 0 && rist_start(rctx) == 0) {
                started = true;
            }
            rist_peer_config_free2(&peerCfg);
        }

        if (!started) {
            inst->connected.store(false);
            __android_log_print(ANDROID_LOG_WARN, kTag, "RIST receiver start failed for %s", safeUrl.c_str());
            rist_destroy(rctx);
            if (!cfg.auto_reconnect || !inst->running.load()) break;
            inst->reconnects.fetch_add(1, std::memory_order_relaxed);
            const int backoff_ms = (fail_streak == 0) ? 1500 : (fail_streak == 1 ? 3000 : 5000);
            if (fail_streak < 3) ++fail_streak;
            SleepInterruptible(inst->running, backoff_ms);
            continue;
        }

        inst->connected.store(true);
        const auto started_at = std::chrono::steady_clock::now();
        __android_log_print(ANDROID_LOG_INFO, kTag, "RIST receiver listening/connected: %s (profile=%d, buf=%dms)",
                            safeUrl.c_str(), cfg.profile, cfg.buffer_ms);

        RistAvioReadCtx ioCtx{inst, rctx, {}, 0};
        uint8_t *ioBuf = static_cast<uint8_t *>(av_malloc(32768));
        AVIOContext *avio = ioBuf
            ? avio_alloc_context(ioBuf, 32768, 0, &ioCtx, &RistAvioReadPacket, nullptr, nullptr)
            : nullptr;
        AVFormatContext *fmt = avformat_alloc_context();
        if (!avio || !fmt) {
            if (avio) { av_freep(&avio->buffer); avio_context_free(&avio); }
            else av_free(ioBuf);
            if (fmt) avformat_free_context(fmt);
            inst->connected.store(false);
            rist_destroy(rctx);
            break;
        }
        fmt->pb = avio;
        fmt->flags |= AVFMT_FLAG_CUSTOM_IO | AVFMT_FLAG_NOBUFFER;
        fmt->interrupt_callback.callback = &RistAvioInterrupt;
        fmt->interrupt_callback.opaque = inst;
        fmt->probesize = 512 * 1024;
        fmt->max_analyze_duration = 1500000;

        const AVInputFormat *tsFmt = av_find_input_format("mpegts");
        if (avformat_open_input(&fmt, nullptr, tsFmt, nullptr) == 0 &&
            avformat_find_stream_info(fmt, nullptr) >= 0) {
            int vIdx = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
            int aIdx = cfg.enable_audio ? av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, vIdx, nullptr, 0) : -1;

            AVCodecContext *vDec = nullptr;
            AVCodecContext *aDec = nullptr;
            SwsContext *sws = nullptr;
            SwrContext *swr = nullptr;
            int swsW = 0, swsH = 0, swsFmt = AV_PIX_FMT_NONE;
            int swrSr = 0, swrInCh = 0, swrOutCh = 0, swrFmt = AV_SAMPLE_FMT_NONE;
            uint64_t audio_ts_ns = 0;
            std::vector<uint8_t> i420Buf;

            if (vIdx >= 0) {
                const AVCodec *vc = avcodec_find_decoder(fmt->streams[vIdx]->codecpar->codec_id);
                if (vc) {
                    vDec = avcodec_alloc_context3(vc);
                    if (vDec) {
                        if (avcodec_parameters_to_context(vDec, fmt->streams[vIdx]->codecpar) >= 0) {
                            vDec->thread_count = 4;
                            vDec->flags |= AV_CODEC_FLAG_LOW_DELAY;
                            if (avcodec_open2(vDec, vc, nullptr) < 0) avcodec_free_context(&vDec);
                        } else {
                            avcodec_free_context(&vDec);
                        }
                    }
                }
            }
            if (aIdx >= 0) {
                const AVCodec *ac = avcodec_find_decoder(fmt->streams[aIdx]->codecpar->codec_id);
                if (ac) {
                    aDec = avcodec_alloc_context3(ac);
                    if (aDec) {
                        if (avcodec_parameters_to_context(aDec, fmt->streams[aIdx]->codecpar) >= 0) {
                            if (avcodec_open2(aDec, ac, nullptr) < 0) avcodec_free_context(&aDec);
                        } else {
                            avcodec_free_context(&aDec);
                        }
                    }
                }
            }

            AVPacket *pkt = av_packet_alloc();
            AVFrame *frm = av_frame_alloc();
            std::vector<float> ch0;
            std::vector<float> ch1;
            while (pkt && frm && inst->running.load() && av_read_frame(fmt, pkt) >= 0) {
                if (pkt->stream_index == vIdx && vDec) {
                    if (avcodec_send_packet(vDec, pkt) == 0) {
                        while (avcodec_receive_frame(vDec, frm) == 0 && inst->running.load()) {
                            int w = frm->width, h = frm->height;
                            if (w > 0 && h > 0 && inst->source) {
                                inst->last_width.store(w, std::memory_order_relaxed);
                                inst->last_height.store(h, std::memory_order_relaxed);
                                inst->video_frames.fetch_add(1, std::memory_order_relaxed);
                                obs_source_t *ref = obs_source_get_ref(inst->source);
                                if (ref) {
                                    if (obs_source_showing(ref)) {
                                        obs_source_frame of{};
                                        bool frameReady = false;
                                        if ((frm->format == AV_PIX_FMT_YUV420P || frm->format == AV_PIX_FMT_YUVJ420P) &&
                                            frm->data[0] && frm->data[1] && frm->data[2]) {
                                            of.data[0] = frm->data[0]; of.data[1] = frm->data[1]; of.data[2] = frm->data[2];
                                            of.linesize[0] = uint32_t(frm->linesize[0]);
                                            of.linesize[1] = uint32_t(frm->linesize[1]);
                                            of.linesize[2] = uint32_t(frm->linesize[2]);
                                            of.format = VIDEO_FORMAT_I420;
                                            frameReady = true;
                                        } else if (frm->format == AV_PIX_FMT_NV12 && frm->data[0] && frm->data[1]) {
                                            of.data[0] = frm->data[0]; of.data[1] = frm->data[1];
                                            of.linesize[0] = uint32_t(frm->linesize[0]);
                                            of.linesize[1] = uint32_t(frm->linesize[1]);
                                            of.format = VIDEO_FORMAT_NV12;
                                            frameReady = true;
                                        } else {
                                            const int cw = (w + 1) / 2;
                                            const int ch_h = (h + 1) / 2;
                                            const size_t ySize = size_t(w) * size_t(h);
                                            const size_t uvSize = size_t(cw) * size_t(ch_h);
                                            if (!sws || swsW != w || swsH != h || swsFmt != frm->format) {
                                                if (sws) sws_freeContext(sws);
                                                sws = sws_getContext(w, h, static_cast<AVPixelFormat>(frm->format),
                                                                     w, h, AV_PIX_FMT_YUV420P, SWS_BILINEAR,
                                                                     nullptr, nullptr, nullptr);
                                                swsW = w; swsH = h; swsFmt = frm->format;
                                                i420Buf.resize(ySize + uvSize * 2);
                                            }
                                            if (sws) {
                                                uint8_t *dst[3] = {
                                                    i420Buf.data(),
                                                    i420Buf.data() + ySize,
                                                    i420Buf.data() + ySize + uvSize
                                                };
                                                int dstStride[3] = {w, cw, cw};
                                                sws_scale(sws, frm->data, frm->linesize, 0, h, dst, dstStride);
                                                of.data[0] = dst[0]; of.data[1] = dst[1]; of.data[2] = dst[2];
                                                of.linesize[0] = uint32_t(dstStride[0]);
                                                of.linesize[1] = uint32_t(dstStride[1]);
                                                of.linesize[2] = uint32_t(dstStride[2]);
                                                of.format = VIDEO_FORMAT_I420;
                                                frameReady = true;
                                            }
                                        }
                                        if (frameReady) {
                                            of.width = uint32_t(w);
                                            of.height = uint32_t(h);
                                            of.timestamp = os_gettime_ns();
                                            bool full = (frm->color_range == AVCOL_RANGE_JPEG || frm->format == AV_PIX_FMT_YUVJ420P);
                                            of.full_range = full;
                                            video_format_get_parameters(h >= 720 ? VIDEO_CS_709 : VIDEO_CS_601,
                                                                        full ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL,
                                                                        of.color_matrix, of.color_range_min, of.color_range_max);
                                            obs_source_output_video(ref, &of);
                                        }
                                    }
                                    obs_source_release(ref);
                                }
                            }
                            av_frame_unref(frm);
                        }
                    }
                } else if (pkt->stream_index == aIdx && aDec) {
                    if (avcodec_send_packet(aDec, pkt) == 0) {
                        while (avcodec_receive_frame(aDec, frm) == 0 && inst->running.load()) {
                            int sr = frm->sample_rate > 0 ? frm->sample_rate : 48000;
                            int inCh = frm->ch_layout.nb_channels > 0 ? frm->ch_layout.nb_channels : 2;
                            int ch = std::clamp(inCh, 1, 2);
                            if (!swr || swrSr != sr || swrInCh != inCh || swrOutCh != ch || swrFmt != frm->format) {
                                if (swr) swr_free(&swr);
                                AVChannelLayout inLayout{};
                                AVChannelLayout outLayout{};
                                if (frm->ch_layout.nb_channels > 0) {
                                    av_channel_layout_copy(&inLayout, &frm->ch_layout);
                                } else {
                                    av_channel_layout_default(&inLayout, inCh);
                                }
                                av_channel_layout_default(&outLayout, ch);
                                swr_alloc_set_opts2(&swr, &outLayout, AV_SAMPLE_FMT_FLTP, 48000,
                                                    &inLayout, static_cast<AVSampleFormat>(frm->format), sr, 0, nullptr);
                                if (swr && swr_init(swr) < 0) swr_free(&swr);
                                av_channel_layout_uninit(&inLayout);
                                av_channel_layout_uninit(&outLayout);
                                swrSr = sr; swrInCh = inCh; swrOutCh = ch; swrFmt = frm->format;
                                audio_ts_ns = 0;
                            }
                            if (swr && frm->nb_samples > 0) {
                                int outSamples = int(av_rescale_rnd(swr_get_delay(swr, sr) + frm->nb_samples, 48000, sr, AV_ROUND_UP));
                                if (outSamples > 0) {
                                    if (ch0.size() < static_cast<size_t>(outSamples)) {
                                        ch0.resize(static_cast<size_t>(outSamples));
                                        ch1.resize(static_cast<size_t>(outSamples));
                                    }
                                    uint8_t *outPlanes[2] = {
                                        reinterpret_cast<uint8_t *>(ch0.data()),
                                        reinterpret_cast<uint8_t *>(ch1.data())
                                    };
                                    int got = swr_convert(swr, outPlanes, outSamples,
                                                          const_cast<const uint8_t **>(frm->extended_data), frm->nb_samples);
                                    if (got > 0) {
                                        const uint64_t now_ns = os_gettime_ns();
                                        if (audio_ts_ns == 0 ||
                                            audio_ts_ns + 150000000ULL < now_ns ||
                                            now_ns + 150000000ULL < audio_ts_ns) {
                                            audio_ts_ns = now_ns;
                                        }
                                        obs_source_audio oa{};
                                        oa.data[0] = outPlanes[0];
                                        if (ch > 1) oa.data[1] = outPlanes[1];
                                        oa.frames = uint32_t(got);
                                        oa.samples_per_sec = 48000;
                                        oa.format = AUDIO_FORMAT_FLOAT_PLANAR;
                                        oa.speakers = ChannelsToObsSpeakers(ch);
                                        oa.timestamp = audio_ts_ns;
                                        audio_ts_ns += (uint64_t(got) * 1000000000ULL) / 48000ULL;
                                        inst->last_audio_sr.store(48000, std::memory_order_relaxed);
                                        inst->last_audio_ch.store(ch, std::memory_order_relaxed);
                                        inst->audio_frames.fetch_add(1, std::memory_order_relaxed);
                                        obs_source_t *ref = obs_source_get_ref(inst->source);
                                        if (ref) {
                                            obs_source_output_audio(ref, &oa);
                                            obs_source_release(ref);
                                        }
                                    }
                                }
                            }
                            av_frame_unref(frm);
                        }
                    }
                }
                av_packet_unref(pkt);
            }
            av_frame_free(&frm);
            av_packet_free(&pkt);
            if (sws) sws_freeContext(sws);
            if (swr) swr_free(&swr);
            if (vDec) avcodec_free_context(&vDec);
            if (aDec) avcodec_free_context(&aDec);
        }

        if (fmt) {
            fmt->pb = nullptr;
            avformat_close_input(&fmt);
        }
        if (avio) {
            av_freep(&avio->buffer);
            avio_context_free(&avio);
        }
        inst->connected.store(false);
        rist_destroy(rctx);

        if (std::chrono::steady_clock::now() - started_at >= std::chrono::seconds(3)) {
            fail_streak = 0;
        }
        if (!inst->running.load() || !cfg.auto_reconnect) break;
        inst->reconnects.fetch_add(1, std::memory_order_relaxed);
        const int backoff_ms = (fail_streak == 0) ? 1200 : (fail_streak == 1 ? 2500 : 4000);
        if (fail_streak < 3) ++fail_streak;
        SleepInterruptible(inst->running, backoff_ms);
    }
    inst->connected.store(false);
}

void StopRistSourceWorker(RistSourceInstance *inst)
{
    if (!inst) return;
    inst->running.store(false);
    if (inst->worker.joinable()) inst->worker.join();
    inst->connected.store(false);
}

const char *rist_src_get_name(void *) { return NTR("Fuente RIST (Broadcast confiable)", "Fonte RIST (Broadcast confiável)", "RIST Source (Reliable Broadcast)"); }

void rist_src_get_defaults(obs_data_t *s)
{
    obs_data_set_default_string(s, "rist_url", "rist://@0.0.0.0:1968?buffer=500");
    obs_data_set_default_int(s, "rist_profile", 1);
    obs_data_set_default_int(s, "rist_buffer_ms", 500);
    obs_data_set_default_string(s, "rist_secret", "");
    obs_data_set_default_int(s, "rist_aes_bits", 128);
    obs_data_set_default_bool(s, "enable_audio", true);
    obs_data_set_default_bool(s, "reconnect", true);
}

obs_properties_t *rist_src_get_properties(void *)
{
    obs_properties_t *p = obs_properties_create();
    obs_properties_add_text(p, "info",
        NTR("Recibe video y audio RIST (Reliable Internet Stream Transport, VSF TR-06).\n"
            "- Listener: rist://@0.0.0.0:1968?buffer=500\n"
            "- Caller: rist://IP:1968?buffer=500",
            "Recebe vídeo e áudio RIST (Reliable Internet Stream Transport, VSF TR-06).\n"
            "- Listener: rist://@0.0.0.0:1968?buffer=500\n"
            "- Caller: rist://IP:1968?buffer=500",
            "Receives RIST video and audio (Reliable Internet Stream Transport, VSF TR-06).\n"
            "- Listener: rist://@0.0.0.0:1968?buffer=500\n"
            "- Caller: rist://IP:1968?buffer=500"),
        OBS_TEXT_INFO);
    obs_properties_add_text(p, "rist_url",
        NTR("URL RIST", "URL RIST", "RIST URL"), OBS_TEXT_DEFAULT);
    obs_property_t *prof = obs_properties_add_list(p, "rist_profile",
        NTR("Perfil RIST", "Perfil RIST", "RIST Profile"),
        OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(prof, "Simple (TR-06-1)", 0);
    obs_property_list_add_int(prof,
        NTR("Main (TR-06-2, encriptación y túnel)",
            "Main (TR-06-2, criptografia e túnel)",
            "Main (TR-06-2, encryption & tunneling)"), 1);
    obs_property_list_add_int(prof, "Advanced (TR-06-3)", 2);
    obs_properties_add_int(p, "rist_buffer_ms",
        NTR("Buffer de recuperación (ms)", "Buffer de recuperação (ms)", "Recovery Buffer (ms)"), 50, 4000, 50);
    obs_properties_add_text(p, "rist_secret",
        NTR("Clave PSK AES (opcional)", "Chave PSK AES (opcional)", "AES PSK Secret (optional)"), OBS_TEXT_PASSWORD);
    obs_property_t *aes = obs_properties_add_list(p, "rist_aes_bits",
        NTR("Cifrado AES", "Criptografia AES", "AES Encryption"),
        OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(aes, "AES-128", 128);
    obs_property_list_add_int(aes, "AES-256", 256);
    obs_properties_add_bool(p, "enable_audio",
        NTR("Activar audio RIST", "Ativar áudio RIST", "Enable RIST audio"));
    obs_properties_add_bool(p, "reconnect",
        NTR("Reconexión automática", "Reconexão automática", "Auto-reconnect"));
    return p;
}

void rist_src_update(void *data, obs_data_t *s)
{
    auto *inst = static_cast<RistSourceInstance *>(data);
    if (!inst || !s) return;
    StopRistSourceWorker(inst);
    bool shouldStart = false;
    {
        std::lock_guard<std::mutex> lock(inst->cfg_mutex);
        inst->cfg.url = SafeStr(s, "rist_url");
        inst->cfg.profile = int(obs_data_get_int(s, "rist_profile"));
        inst->cfg.buffer_ms = std::clamp(int(obs_data_get_int(s, "rist_buffer_ms")), 50, 4000);
        inst->cfg.secret = SafeStr(s, "rist_secret");
        inst->cfg.key_size = int(obs_data_get_int(s, "rist_aes_bits")) == 256 ? 256 : 128;
        inst->cfg.enable_audio = obs_data_get_bool(s, "enable_audio");
        inst->cfg.auto_reconnect = obs_data_get_bool(s, "reconnect");
        shouldStart = !TrimWhitespace(inst->cfg.url).empty();
    }
    if (shouldStart) {
        inst->running.store(true);
        inst->worker = std::thread(RistSourceWorkerLoop, inst);
    }
}

void *rist_src_create(obs_data_t *s, obs_source_t *source)
{
    auto *inst = new RistSourceInstance();
    inst->source = source;
    {
        std::lock_guard<std::mutex> lock(g_rist_src_mutex);
        g_active_rist_sources.push_back(inst);
    }
    rist_src_update(inst, s);
    return inst;
}

void rist_src_destroy(void *data)
{
    auto *inst = static_cast<RistSourceInstance *>(data);
    if (!inst) return;
    {
        std::lock_guard<std::mutex> lock(g_rist_src_mutex);
        auto it = std::find(g_active_rist_sources.begin(), g_active_rist_sources.end(), inst);
        if (it != g_active_rist_sources.end()) g_active_rist_sources.erase(it);
    }
    StopRistSourceWorker(inst);
    delete inst;
}

// ==================== 2. SALIDA RIST (OBS ENCODED OUTPUT) ====================

struct RistEncodedPkt {
    std::vector<uint8_t> data;
    int64_t pts{};
    int64_t dts{};
    int timebase_num{1};
    int timebase_den{90000};
    bool is_video{true};
    bool keyframe{false};
};

struct RistOutputInstance {
    obs_output_t *output{};
    std::string url;
    int profile{1};
    int buffer_ms{500};
    std::string secret;
    int key_size{128};
    int v_bitrate{3500000};

    std::atomic<bool> running{false};
    std::atomic<uint64_t> total_bytes{0};
    std::atomic<int> dropped_frames{0};
    std::thread sender_thread;

    std::mutex q_mutex;
    std::condition_variable q_cv;
    std::deque<RistEncodedPkt> queue;
    bool recovering{};
    bool waiting_for_keyframe{true};

    std::vector<uint8_t> v_extradata;
    std::vector<uint8_t> a_extradata;
    int width{1280};
    int height{720};
    int sample_rate{48000};
    int channels{2};
    bool has_audio{true};
    AVCodecID v_codec_id{AV_CODEC_ID_H264};
};

struct RistAvioWriteCtx {
    RistOutputInstance *out;
    struct rist_ctx *ctx;
    std::vector<uint8_t> pending;
};

int RistAvioWritePacket(void *opaque, const uint8_t *buf, int buf_size)
{
    auto *w = static_cast<RistAvioWriteCtx *>(opaque);
    if (!w || !w->out || !w->out->running.load() || !w->ctx) return AVERROR_EOF;
    if (buf_size <= 0) return 0;

    w->pending.insert(w->pending.end(), buf, buf + buf_size);
    size_t offset = 0;
    while (w->pending.size() - offset >= kRistTsChunk) {
        struct rist_data_block block{};
        block.payload = w->pending.data() + offset;
        block.payload_len = kRistTsChunk;
        block.ts_ntp = 0;
        int sent = rist_sender_data_write(w->ctx, &block);
        if (sent < 0) {
            return AVERROR(EIO);
        }
        w->out->total_bytes.fetch_add(uint64_t(kRistTsChunk), std::memory_order_relaxed);
        offset += kRistTsChunk;
    }
    if (offset > 0) {
        w->pending.erase(w->pending.begin(), w->pending.begin() + ptrdiff_t(offset));
    }
    return buf_size;
}

void RistOutputSenderLoop(RistOutputInstance *o)
{
    pthread_setname_np(pthread_self(), "OBS-RistOut");
    MobileReconnect retry;
    std::string url = NormalizeRistUrl(o->url);
    if (url.empty()) {
        obs_output_set_last_error(o->output, NTR(
            "URL RIST vacía (ej: rist://host:1968?buffer=500)",
            "URL RIST vazia (ex: rist://host:1968?buffer=500)",
            "Empty RIST URL (e.g. rist://host:1968?buffer=500)"));
        obs_output_signal_stop(o->output, OBS_OUTPUT_BAD_PATH);
        o->running.store(false);
        return;
    }
    const std::string safeUrl = SanitizeRistUrlForLog(url);

    bool ever_connected = false;
    while (o->running.load()) {
        struct rist_ctx *sctx = nullptr;
        if (rist_sender_create(&sctx, ProfileFromInt(o->profile), 0, nullptr) != 0 || !sctx) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "rist_sender_create failed");
            if (ever_connected) {
                retry.wait(o);
                continue;
            }
            obs_output_set_last_error(o->output, NTR(
                "No se pudo inicializar el emisor libRIST.",
                "Não foi possível inicializar o transmissor libRIST.",
                "Could not initialize libRIST sender."));
            obs_output_signal_stop(o->output, OBS_OUTPUT_CONNECT_FAILED);
            o->running.store(false);
            return;
        }

        struct rist_peer_config *peerCfg = nullptr;
        struct rist_peer *peer = nullptr;
        bool ok = false;
        if (rist_parse_address2(url.c_str(), &peerCfg) == 0 && peerCfg) {
            ApplyPeerOverrides(peerCfg, o->buffer_ms, o->secret, o->key_size);
            if (rist_peer_create(sctx, &peer, peerCfg) == 0 && rist_start(sctx) == 0) {
                ok = true;
            }
            rist_peer_config_free2(&peerCfg);
        }
        if (!ok) {
            rist_destroy(sctx);
            __android_log_print(ANDROID_LOG_ERROR, kTag, "RIST peer setup failed for %s", safeUrl.c_str());
            if (ever_connected) {
                retry.wait(o);
                continue;
            }
            obs_output_set_last_error(o->output, NTR(
                "URL RIST inválida o peer inaccesible.",
                "URL RIST inválida ou peer inacessível.",
                "Invalid RIST URL or unreachable peer."));
            obs_output_signal_stop(o->output, OBS_OUTPUT_CONNECT_FAILED);
            o->running.store(false);
            return;
        }
        ever_connected = true;

        __android_log_print(ANDROID_LOG_INFO, kTag, "RIST output started -> %s (profile=%d)",
                            safeUrl.c_str(), o->profile);

        std::vector<uint8_t> videoConfig, audioConfig;
        {
            std::unique_lock<std::mutex> lock(o->q_mutex);
            o->recovering = false;
            o->q_cv.wait(lock, [&] {
                return !o->running.load() ||
                    (!o->queue.empty() && !o->v_extradata.empty() && (!o->has_audio || !o->a_extradata.empty()));
            });
            if (!o->running.load()) {
                rist_destroy(sctx);
                break;
            }
            videoConfig = o->v_extradata;
            audioConfig = o->a_extradata;
        }

        RistAvioWriteCtx ioCtx{o, sctx, {}};
        uint8_t *ioBuf = static_cast<uint8_t *>(av_malloc(kRistTsChunk * 4));
        AVIOContext *avio = ioBuf
            ? avio_alloc_context(ioBuf, int(kRistTsChunk * 4), 1, &ioCtx, nullptr, &RistAvioWritePacket, nullptr)
            : nullptr;
        if (!avio) av_free(ioBuf);
        AVFormatContext *fmt = nullptr;
        avformat_alloc_output_context2(&fmt, nullptr, "mpegts", nullptr);
        bool muxOk = false;
        AVStream *vs = nullptr;
        AVStream *as = nullptr;

        if (avio && fmt) {
            fmt->pb = avio;
            fmt->flags |= AVFMT_FLAG_CUSTOM_IO | AVFMT_FLAG_FLUSH_PACKETS;

            vs = avformat_new_stream(fmt, nullptr);
            if (vs) {
                vs->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
                vs->codecpar->codec_id = o->v_codec_id;
                vs->codecpar->width = o->width;
                vs->codecpar->height = o->height;
                vs->codecpar->bit_rate = o->v_bitrate;
                vs->time_base = AVRational{1, 90000};
                if (!videoConfig.empty()) {
                    vs->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(videoConfig.size() + AV_INPUT_BUFFER_PADDING_SIZE));
                    if (vs->codecpar->extradata) std::memcpy(vs->codecpar->extradata, videoConfig.data(), videoConfig.size());
                    vs->codecpar->extradata_size = int(videoConfig.size());
                }
            }
            if (o->has_audio) {
                as = avformat_new_stream(fmt, nullptr);
                if (as) {
                    as->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
                    as->codecpar->codec_id = AV_CODEC_ID_AAC;
                    as->codecpar->sample_rate = o->sample_rate;
                    av_channel_layout_default(&as->codecpar->ch_layout, o->channels);
                    as->codecpar->bit_rate = 128000;
                    as->time_base = AVRational{1, 90000};
                    if (!audioConfig.empty()) {
                        as->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(audioConfig.size() + AV_INPUT_BUFFER_PADDING_SIZE));
                        if (as->codecpar->extradata) std::memcpy(as->codecpar->extradata, audioConfig.data(), audioConfig.size());
                        as->codecpar->extradata_size = int(audioConfig.size());
                    }
                }
            }
            AVDictionary *opts = nullptr;
            av_dict_set(&opts, "mpegts_flags", "resend_headers", 0);
            const bool audioReady = !o->has_audio || (as && as->codecpar->extradata);
            muxOk = vs && vs->codecpar->extradata && audioReady &&
                avformat_write_header(fmt, &opts) >= 0;
            av_dict_free(&opts);
        }

        bool waitedKey = false;
        AVPacket *avp = av_packet_alloc();
        while (o->running.load() && muxOk && avp) {
            RistEncodedPkt epkt;
            {
                std::unique_lock<std::mutex> lock(o->q_mutex);
                o->q_cv.wait_for(lock, std::chrono::milliseconds(150), [&]() {
                    return !o->running.load() || !o->queue.empty();
                });
                if (!o->running.load()) break;
                if (o->queue.empty()) continue;
                epkt = std::move(o->queue.front());
                o->queue.pop_front();
            }

            if (epkt.is_video && !waitedKey) {
                if (!epkt.keyframe) continue;
                waitedKey = true;
            }
            if (!waitedKey) continue;

            if (!epkt.is_video && !as) continue;
            av_packet_unref(avp);
            if (av_new_packet(avp, int(epkt.data.size())) == 0) {
                std::memcpy(avp->data, epkt.data.data(), epkt.data.size());
                AVStream *st = epkt.is_video ? vs : as;
                avp->stream_index = st->index;
                AVRational srcTb{epkt.timebase_num > 0 ? epkt.timebase_num : 1,
                                 epkt.timebase_den > 0 ? epkt.timebase_den : 90000};
                avp->pts = av_rescale_q(epkt.pts, srcTb, st->time_base);
                avp->dts = av_rescale_q(epkt.dts, srcTb, st->time_base);
                if (avp->dts > avp->pts) avp->dts = avp->pts;
                if (epkt.keyframe) avp->flags |= AV_PKT_FLAG_KEY;
                if (av_interleaved_write_frame(fmt, avp) < 0) {
                    __android_log_print(ANDROID_LOG_WARN, kTag, "RIST write error, restarting sender");
                    break;
                }
                if (epkt.is_video) retry.sentVideo();
            }
        }

        av_packet_free(&avp);
        if (fmt) {
            if (muxOk) av_write_trailer(fmt);
            fmt->pb = nullptr;
            avformat_free_context(fmt);
        }
        if (avio) {
            av_freep(&avio->buffer);
            avio_context_free(&avio);
        }
        rist_destroy(sctx);

        if (!o->running.load()) break;
        retry.wait(o);
    }
}

const char *rist_out_get_name(void *) { return "Android RIST Output"; }

void *rist_out_create(obs_data_t *s, obs_output_t *output)
{
    auto *o = new RistOutputInstance();
    o->output = output;
    if (s) {
        const char *u = obs_data_get_string(s, "url");
        if (!u || !*u) u = obs_data_get_string(s, "host");
        if (u) o->url = u;
        if (obs_data_has_user_value(s, "profile")) o->profile = int(obs_data_get_int(s, "profile"));
        if (obs_data_has_user_value(s, "buffer_ms"))
            o->buffer_ms = std::clamp(int(obs_data_get_int(s, "buffer_ms")), 50, 4000);
        const char *sec = obs_data_get_string(s, "secret");
        if (sec) o->secret = sec;
        if (obs_data_has_user_value(s, "key_size"))
            o->key_size = int(obs_data_get_int(s, "key_size")) == 256 ? 256 : 128;
        int br = int(obs_data_get_int(s, "bitrate_kbps")) * 1000;
        if (br >= 300000) o->v_bitrate = br;
    }
    return o;
}

void rist_out_stop_internal(RistOutputInstance *o)
{
    if (!o) return;
    {
        std::lock_guard<std::mutex> lock(o->q_mutex);
        o->running.store(false);
        o->recovering = false;
    }
    o->q_cv.notify_all();
    MobileReconnect::stopping();
    if (o->sender_thread.joinable()) o->sender_thread.join();
    std::lock_guard<std::mutex> lock(o->q_mutex);
    o->queue.clear();
    o->waiting_for_keyframe = true;
    o->v_extradata.clear();
    o->a_extradata.clear();
}

void rist_out_destroy(void *data)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    if (!o) return;
    rist_out_stop_internal(o);
    delete o;
}

bool rist_out_start(void *data)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    if (!o) return false;
    rist_out_stop_internal(o);
    if (!obs_output_can_begin_data_capture(o->output, 0)) return false;
    if (!obs_output_initialize_encoders(o->output, 0)) return false;

    if (o->url.empty()) {
        if (obs_service_t *svc = obs_output_get_service(o->output)) {
            if (const char *u = obs_service_get_connect_info(svc, OBS_SERVICE_CONNECT_INFO_SERVER_URL); u && *u) {
                o->url = u;
            }
            if (o->secret.empty()) {
                if (const char *pw = obs_service_get_connect_info(svc, OBS_SERVICE_CONNECT_INFO_ENCRYPT_PASSPHRASE); pw && *pw) {
                    o->secret = pw;
                }
            }
        }
    }
    if (NormalizeRistUrl(o->url).empty()) {
        obs_output_set_last_error(o->output, NTR(
            "Configura una URL RIST válida (rist://host:puerto).",
            "Configure uma URL RIST válida (rist://host:porta).",
            "Configure a valid RIST URL (rist://host:port)."));
        return false;
    }

    obs_encoder_t *venc = obs_output_get_video_encoder(o->output);
    obs_encoder_t *aenc = obs_output_get_audio_encoder(o->output, 0);
    if (venc) {
        o->width = int(obs_encoder_get_width(venc));
        o->height = int(obs_encoder_get_height(venc));
        const char *codec = obs_encoder_get_codec(venc);
        if (codec && std::strcmp(codec, "hevc") == 0) o->v_codec_id = AV_CODEC_ID_HEVC;
        else if (codec && std::strcmp(codec, "av1") == 0) o->v_codec_id = AV_CODEC_ID_AV1;
        else o->v_codec_id = AV_CODEC_ID_H264;
        uint8_t *extra = nullptr;
        size_t extraLen = 0;
        if (obs_encoder_get_extra_data(venc, &extra, &extraLen) && extra && extraLen > 0) {
            o->v_extradata.assign(extra, extra + extraLen);
        }
    }
    o->has_audio = (aenc != nullptr);
    if (aenc) {
        o->sample_rate = int(obs_encoder_get_sample_rate(aenc));
        if (o->sample_rate <= 0) o->sample_rate = 48000;
        if (audio_t *aud = obs_output_audio(o->output)) {
            o->channels = std::clamp(int(audio_output_get_channels(aud)), 1, 2);
        }
        uint8_t *extra = nullptr;
        size_t extraLen = 0;
        if (obs_encoder_get_extra_data(aenc, &extra, &extraLen) && extra && extraLen > 0) {
            o->a_extradata.assign(extra, extra + extraLen);
        }
    }

    o->total_bytes.store(0);
    o->dropped_frames.store(0);
    o->waiting_for_keyframe = true;
    o->running.store(true);
    if (!obs_output_begin_data_capture(o->output, 0)) {
        o->running.store(false);
        return false;
    }
    o->sender_thread = std::thread(RistOutputSenderLoop, o);
    return true;
}

void rist_out_stop(void *data, uint64_t)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    if (!o) return;
    obs_output_end_data_capture(o->output);
    rist_out_stop_internal(o);
}

void rist_out_encoded_packet(void *data, struct encoder_packet *packet)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    if (!o || !packet || !packet->data || packet->size == 0 || !o->running.load()) return;

    std::lock_guard<std::mutex> lock(o->q_mutex);
    if (o->v_extradata.empty()) {
        obs_encoder_t *venc = obs_output_get_video_encoder(o->output);
        uint8_t *extra = nullptr;
        size_t extraLen = 0;
        if (venc && obs_encoder_get_extra_data(venc, &extra, &extraLen) && extra && extraLen > 0) {
            o->v_extradata.assign(extra, extra + extraLen);
        }
    }
    if (o->a_extradata.empty()) {
        obs_encoder_t *aenc = obs_output_get_audio_encoder(o->output, 0);
        uint8_t *extra = nullptr;
        size_t extraLen = 0;
        if (aenc && obs_encoder_get_extra_data(aenc, &extra, &extraLen) && extra && extraLen > 0) {
            o->a_extradata.assign(extra, extra + extraLen);
        }
    }

    if (o->recovering || !o->running.load()) return;
    if (o->queue.size() >= 180) {
        for (const auto &item : o->queue)
            if (item.is_video) o->dropped_frames.fetch_add(1, std::memory_order_relaxed);
        o->queue.clear();
        o->waiting_for_keyframe = true;
    }
    if (o->waiting_for_keyframe) {
        if (packet->type != OBS_ENCODER_VIDEO || !packet->keyframe || o->v_extradata.empty()) return;
        o->waiting_for_keyframe = false;
    }

    RistEncodedPkt ep;
    ep.is_video = (packet->type == OBS_ENCODER_VIDEO);
    ep.keyframe = packet->keyframe;
    if (ep.is_video && ep.keyframe && !o->v_extradata.empty() && o->v_codec_id != AV_CODEC_ID_AV1) {
#ifdef OBS_RUST_CORE
        const bool hasConfig = obs_rust_annexb_has_config_nal(
            packet->data, packet->size, o->v_codec_id == AV_CODEC_ID_HEVC);
#else
        const bool hasConfig = (packet->size > 4 && packet->data[0] == 0 && packet->data[1] == 0 &&
                       ((packet->data[2] == 1 && (packet->data[3] & 0x1F) == 7) ||
                        (packet->data[2] == 0 && packet->data[3] == 1 && (packet->data[4] & 0x1F) == 7)));
#endif
        if (!hasConfig) {
            ep.data.reserve(o->v_extradata.size() + packet->size);
            ep.data.insert(ep.data.end(), o->v_extradata.begin(), o->v_extradata.end());
        }
    }
    ep.data.insert(ep.data.end(), packet->data, packet->data + packet->size);
    ep.pts = packet->pts;
    ep.dts = packet->dts;
    ep.timebase_num = packet->timebase_num > 0 ? packet->timebase_num : 1;
    ep.timebase_den = packet->timebase_den > 0 ? packet->timebase_den : 90000;
    o->queue.push_back(std::move(ep));
    o->q_cv.notify_one();
}

uint64_t rist_out_get_total_bytes(void *data)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    return o ? o->total_bytes.load(std::memory_order_relaxed) : 0;
}

int rist_out_get_dropped_frames(void *data)
{
    auto *o = static_cast<RistOutputInstance *>(data);
    return o ? o->dropped_frames.load(std::memory_order_relaxed) : 0;
}

} // namespace

void android_rist_register()
{
    if (g_rist_registered) return;
    g_rist_registered = true;

    obs_source_info srcInfo{};
    srcInfo.id = "android_rist_source";
    srcInfo.type = OBS_SOURCE_TYPE_INPUT;
    srcInfo.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO;
    srcInfo.get_name = rist_src_get_name;
    srcInfo.create = rist_src_create;
    srcInfo.destroy = rist_src_destroy;
    srcInfo.get_defaults = rist_src_get_defaults;
    srcInfo.get_properties = rist_src_get_properties;
    srcInfo.update = rist_src_update;
    obs_register_source(&srcInfo);

    obs_output_info outInfo{};
    outInfo.id = "android_rist_output";
    outInfo.flags = OBS_OUTPUT_AV | OBS_OUTPUT_ENCODED | OBS_OUTPUT_SERVICE;
    outInfo.protocols = "RIST";
    outInfo.encoded_video_codecs = "h264;hevc;av1";
    outInfo.encoded_audio_codecs = "aac";
    outInfo.get_name = rist_out_get_name;
    outInfo.create = rist_out_create;
    outInfo.destroy = rist_out_destroy;
    outInfo.start = rist_out_start;
    outInfo.stop = rist_out_stop;
    outInfo.encoded_packet = rist_out_encoded_packet;
    outInfo.get_total_bytes = rist_out_get_total_bytes;
    outInfo.get_dropped_frames = rist_out_get_dropped_frames;
    obs_register_output(&outInfo);

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Registered android_rist_source + android_rist_output (libRIST %s)",
                        librist_version());
}

void android_rist_shutdown()
{
    // Individual RIST outputs/sources clean up on obs_output_destroy / obs_source_destroy.
}

extern "C" size_t android_rist_diagnostics_json(char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap < 4) return 0;
    std::ostringstream oss;
    {
        std::lock_guard<std::mutex> lock(g_rist_src_mutex);
        oss << "{\"activeSources\":" << g_active_rist_sources.size() << ",\"sources\":[";
        bool first = true;
        for (RistSourceInstance *inst : g_active_rist_sources) {
            if (!inst) continue;
            if (!first) oss << ',';
            first = false;
            int profile = 1, bufferMs = 500, keySize = 128;
            bool encrypted = false, listener = false, audioEn = false, autoRec = false;
            {
                std::lock_guard<std::mutex> cfgLock(inst->cfg_mutex);
                profile = inst->cfg.profile;
                bufferMs = inst->cfg.buffer_ms;
                keySize = inst->cfg.key_size;
                encrypted = !inst->cfg.secret.empty() || inst->cfg.url.find("secret=") != std::string::npos;
                listener = inst->cfg.url.find("://@") != std::string::npos;
                audioEn = inst->cfg.enable_audio;
                autoRec = inst->cfg.auto_reconnect;
            }
            oss << "{\"mode\":\"" << (listener ? "listener" : "caller")
                << "\",\"profile\":" << profile
                << ",\"bufferMs\":" << bufferMs
                << ",\"encrypted\":" << (encrypted ? "true" : "false")
                << ",\"aesBits\":" << (encrypted ? keySize : 0)
                << ",\"audioEnabled\":" << (audioEn ? "true" : "false")
                << ",\"autoReconnect\":" << (autoRec ? "true" : "false")
                << ",\"connected\":" << (inst->connected.load(std::memory_order_relaxed) ? "true" : "false")
                << ",\"width\":" << inst->last_width.load(std::memory_order_relaxed)
                << ",\"height\":" << inst->last_height.load(std::memory_order_relaxed)
                << ",\"audioSr\":" << inst->last_audio_sr.load(std::memory_order_relaxed)
                << ",\"audioCh\":" << inst->last_audio_ch.load(std::memory_order_relaxed)
                << ",\"videoFrames\":" << inst->video_frames.load(std::memory_order_relaxed)
                << ",\"audioFrames\":" << inst->audio_frames.load(std::memory_order_relaxed)
                << ",\"reconnects\":" << inst->reconnects.load(std::memory_order_relaxed) << '}';
        }
        oss << "]}";
    }
    const std::string s = oss.str();
    const size_t n = std::min(s.size(), out_cap - 1);
    std::memcpy(out_buf, s.data(), n);
    out_buf[n] = '\0';
    return n;
}
