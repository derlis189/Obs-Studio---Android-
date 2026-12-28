// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-uvc.h"
#include "android-uvc-frame-rate.h"
#include "android-uvc-clock.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <android/log.h>
#include <jni.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <chrono>
#include "android-session-gate.h"
#include <unistd.h>
#include <errno.h>
#include <time.h>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>
#include <libswscale/swscale.h>
}

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <map>
#include <mutex>
#include <thread>
#include <vector>

#define UVC_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ObsUsbUvcNative", __VA_ARGS__)
#define UVC_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ObsUsbUvcNative", __VA_ARGS__)
#define UVC_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ObsUsbUvcNative", __VA_ARGS__)

namespace {

constexpr uint8_t USB_DT_INTERFACE = 0x04;
constexpr uint8_t USB_DT_ENDPOINT = 0x05;
constexpr uint8_t USB_DT_CS_INTERFACE = 0x24;
constexpr uint8_t USB_DT_SS_ENDPOINT_COMP = 0x30;
constexpr uint8_t USB_CLASS_VIDEO = 0x0E;
constexpr uint8_t UVC_SUBCLASS_VC = 0x01;
constexpr uint8_t UVC_SUBCLASS_VS = 0x02;
constexpr uint8_t VC_HEADER = 0x01;
constexpr uint8_t VS_FORMAT_UNCOMPRESSED = 0x04;
constexpr uint8_t VS_FRAME_UNCOMPRESSED = 0x05;
constexpr uint8_t VS_FORMAT_MJPEG = 0x06;
constexpr uint8_t VS_FRAME_MJPEG = 0x07;
constexpr uint8_t VS_FORMAT_FRAME_BASED = 0x10;
constexpr uint8_t VS_FRAME_FRAME_BASED = 0x11;
constexpr uint8_t VS_FORMAT_H264 = 0x13;
constexpr uint8_t VS_FRAME_H264 = 0x14;

constexpr uint8_t UVC_SET_CUR = 0x01;
constexpr uint8_t UVC_GET_CUR = 0x81;
constexpr uint8_t UVC_GET_DEF = 0x87;
constexpr uint16_t VS_PROBE_CONTROL = 0x0100;
constexpr uint16_t VS_COMMIT_CONTROL = 0x0200;

enum class UvcPixFmt { MJPEG, YUY2, NV12, UYVY, I420, H264, HEVC };

const char *pix_fmt_name(UvcPixFmt fmt) {
    switch (fmt) {
    case UvcPixFmt::MJPEG: return "MJPEG";
    case UvcPixFmt::YUY2: return "YUY2";
    case UvcPixFmt::NV12: return "NV12";
    case UvcPixFmt::UYVY: return "UYVY";
    case UvcPixFmt::I420: return "I420";
    case UvcPixFmt::H264: return "H264";
    case UvcPixFmt::HEVC: return "HEVC";
    }
    return "?";
}

struct UvcFrameDesc {
    uint8_t format_index{};
    uint8_t frame_index{};
    UvcPixFmt pix_fmt{UvcPixFmt::MJPEG};
    uint16_t width{};
    uint16_t height{};
    uint32_t frame_interval{};
    uint32_t max_frame_bytes{};
};

struct UvcAltSetting {
    uint8_t alt_num{};
    uint8_t endpoint{};
    bool is_iso{};
    bool is_superspeed{};
    uint32_t max_packet_size{};
    uint32_t raw_packet_size{};
};

struct UvcConfig {
    int vs_interface{-1};
    uint16_t bcd_uvc{0x0100};
    uint32_t clock_frequency{};
    UvcFrameDesc frame{};
    std::vector<UvcFrameDesc> all_frames;
    std::vector<UvcAltSetting> alts;
    bool valid{};
};

uint16_t rd16(const uint8_t *p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }
uint32_t rd32(const uint8_t *p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
void wr16(uint8_t *p, uint16_t v) { p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; }
void wr32(uint8_t *p, uint32_t v) {
    p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; p[2] = (v >> 16) & 0xFF; p[3] = (v >> 24) & 0xFF;
}
uint64_t now_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return uint64_t(ts.tv_sec) * 1000000000ULL + uint64_t(ts.tv_nsec);
}

bool match_fourcc(const uint8_t *p, const char fourcc[4]) {
    return p[0] == uint8_t(fourcc[0]) && p[1] == uint8_t(fourcc[1]) &&
           p[2] == uint8_t(fourcc[2]) && p[3] == uint8_t(fourcc[3]);
}

bool parse_guid_pix_fmt(const uint8_t *guid, UvcPixFmt &out) {
    if (match_fourcc(guid, "YUY2")) { out = UvcPixFmt::YUY2; return true; }
    if (match_fourcc(guid, "NV12")) { out = UvcPixFmt::NV12; return true; }
    if (match_fourcc(guid, "UYVY")) { out = UvcPixFmt::UYVY; return true; }
    if (match_fourcc(guid, "I420") || match_fourcc(guid, "IYUV")) { out = UvcPixFmt::I420; return true; }
    if (match_fourcc(guid, "MJPG")) { out = UvcPixFmt::MJPEG; return true; }
    if (match_fourcc(guid, "H264") || match_fourcc(guid, "h264") || match_fourcc(guid, "AVC1")) { out = UvcPixFmt::H264; return true; }
    if (match_fourcc(guid, "HEVC") || match_fourcc(guid, "H265") || match_fourcc(guid, "HVC1")) { out = UvcPixFmt::HEVC; return true; }
    return false;
}

bool is_compressed_fmt(UvcPixFmt fmt) {
    return fmt == UvcPixFmt::MJPEG || fmt == UvcPixFmt::H264 || fmt == UvcPixFmt::HEVC;
}

size_t expected_uncompressed_bytes(const UvcFrameDesc &f) {
    const size_t pixels = size_t(f.width) * size_t(f.height);
    switch (f.pix_fmt) {
    case UvcPixFmt::YUY2:
    case UvcPixFmt::UYVY:
        return pixels * 2;
    case UvcPixFmt::NV12:
    case UvcPixFmt::I420:
        return pixels * 3 / 2;
    case UvcPixFmt::MJPEG:
    case UvcPixFmt::H264:
    case UvcPixFmt::HEVC:
        return 0;
    }
    return 0;
}

UvcConfig parse_uvc_descriptors(const uint8_t *desc, size_t len, int target_height) {
    UvcConfig cfg{};
#ifdef OBS_RUST_CORE
    ObsRustUvcFrame rframes[128]{};
    ObsRustUvcAlt ralts[64]{};
    const ObsRustUvcParseResult r = obs_rust_uvc_parse_descriptors(
        desc, len, target_height, rframes, 128, ralts, 64);
    if (!r.valid || r.frame_count == 0 || r.alt_count == 0) {
        UVC_LOGW("parse_uvc_descriptors (rust) incomplete");
        return cfg;
    }
    auto map_pix = [](uint8_t code) -> UvcPixFmt {
        switch (code) {
        case 1: return UvcPixFmt::YUY2;
        case 2: return UvcPixFmt::UYVY;
        case 3: return UvcPixFmt::NV12;
        case 4: return UvcPixFmt::I420;
        case 5: return UvcPixFmt::H264;
        case 6: return UvcPixFmt::HEVC;
        default: return UvcPixFmt::MJPEG;
        }
    };
    cfg.vs_interface = r.vs_interface;
    cfg.bcd_uvc = r.bcd_uvc;
    cfg.clock_frequency = r.clock_frequency;
    cfg.all_frames.reserve(r.frame_count);
    for (uint32_t i = 0; i < r.frame_count; ++i) {
        UvcFrameDesc f{};
        f.format_index = rframes[i].format_index;
        f.frame_index = rframes[i].frame_index;
        f.pix_fmt = map_pix(rframes[i].pix_fmt);
        f.width = rframes[i].width;
        f.height = rframes[i].height;
        f.frame_interval = rframes[i].frame_interval;
        f.max_frame_bytes = rframes[i].max_frame_bytes;
        cfg.all_frames.push_back(f);
    }
    cfg.alts.reserve(r.alt_count);
    for (uint32_t i = 0; i < r.alt_count; ++i) {
        cfg.alts.push_back(UvcAltSetting{
            ralts[i].alt_setting,
            ralts[i].endpoint,
            ralts[i].is_iso != 0,
            ralts[i].is_superspeed != 0,
            ralts[i].max_packet_size,
            ralts[i].raw_packet_size,
        });
    }
    cfg.frame = cfg.all_frames[std::min<uint32_t>(r.chosen_frame_idx, r.frame_count - 1)];
    cfg.valid = true;
    UVC_LOGI("Parsed UVC (rust) bcd=0x%04x if=%d frames=%zu alts=%zu chosen fmt=%u(%s) frame=%u (%ux%u interval=%u fps=%.1f)",
             cfg.bcd_uvc, cfg.vs_interface, cfg.all_frames.size(), cfg.alts.size(),
             cfg.frame.format_index, pix_fmt_name(cfg.frame.pix_fmt),
             cfg.frame.frame_index, cfg.frame.width, cfg.frame.height, cfg.frame.frame_interval,
             10000000.0 / std::max<uint32_t>(cfg.frame.frame_interval, 1));
    return cfg;
#else
    struct VsCandidate {
        int if_num{-1};
        std::vector<UvcFrameDesc> frames;
        std::vector<UvcAltSetting> alts;
    };
    std::map<int, VsCandidate> candidates;
    int cur_vs_if = -1;
    int cur_alt = 0;
    bool in_vc = false;
    bool in_vs = false;
    uint8_t cur_fmt_idx = 0;
    UvcPixFmt cur_pix_fmt = UvcPixFmt::MJPEG;

    size_t pos = 0;
    while (pos + 2 <= len) {
        uint8_t bLen = desc[pos];
        uint8_t bType = desc[pos + 1];
        if (bLen < 2 || pos + bLen > len) break;

        if (bType == USB_DT_INTERFACE && bLen >= 9) {
            uint8_t if_num = desc[pos + 2];
            uint8_t alt_num = desc[pos + 3];
            uint8_t cls = desc[pos + 5];
            uint8_t sub = desc[pos + 6];
            in_vc = (cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VC);
            if (cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VS) {
                in_vs = true;
                if (cur_vs_if != int(if_num)) {
                    cur_fmt_idx = 0;
                }
                cur_vs_if = int(if_num);
                cur_alt = alt_num;
                candidates[cur_vs_if].if_num = cur_vs_if;
            } else {
                in_vs = false;
                cur_vs_if = -1;
            }
        } else if (in_vc && bType == USB_DT_CS_INTERFACE && bLen >= 5 && desc[pos + 2] == VC_HEADER) {
            cfg.bcd_uvc = rd16(desc + pos + 3);
            if (bLen >= 12) cfg.clock_frequency = rd32(desc + pos + 7);
        } else if (in_vs && cur_vs_if >= 0 && bType == USB_DT_CS_INTERFACE && bLen >= 4) {
            uint8_t subtype = desc[pos + 2];
            if (subtype == VS_FORMAT_MJPEG && bLen >= 6) {
                cur_fmt_idx = desc[pos + 3];
                cur_pix_fmt = UvcPixFmt::MJPEG;
            } else if (subtype == VS_FORMAT_H264 && bLen >= 6) {
                cur_fmt_idx = desc[pos + 3];
                cur_pix_fmt = UvcPixFmt::H264;
            } else if ((subtype == VS_FORMAT_UNCOMPRESSED || subtype == VS_FORMAT_FRAME_BASED) && bLen >= 21) {
                UvcPixFmt parsed{};
                if (parse_guid_pix_fmt(desc + pos + 5, parsed)) {
                    cur_fmt_idx = desc[pos + 3];
                    cur_pix_fmt = parsed;
                } else {
                    UVC_LOGI("Skipping unsupported UVC format subtype=0x%02x idx=%u fourcc=%c%c%c%c",
                             subtype, desc[pos + 3],
                             (desc[pos + 5] >= 32 && desc[pos + 5] < 127) ? desc[pos + 5] : '.',
                             (desc[pos + 6] >= 32 && desc[pos + 6] < 127) ? desc[pos + 6] : '.',
                             (desc[pos + 7] >= 32 && desc[pos + 7] < 127) ? desc[pos + 7] : '.',
                             (desc[pos + 8] >= 32 && desc[pos + 8] < 127) ? desc[pos + 8] : '.');
                    cur_fmt_idx = 0;
                }
            } else if ((subtype == VS_FRAME_MJPEG || subtype == VS_FRAME_UNCOMPRESSED || subtype == VS_FRAME_FRAME_BASED || subtype == VS_FRAME_H264)
                       && bLen >= 26 && cur_fmt_idx > 0) {
                UvcFrameDesc f{};
                f.format_index = cur_fmt_idx;
                f.frame_index = desc[pos + 3];
                f.pix_fmt = (subtype == VS_FRAME_MJPEG) ? UvcPixFmt::MJPEG
                          : (subtype == VS_FRAME_H264) ? UvcPixFmt::H264
                          : cur_pix_fmt;
                f.width = rd16(desc + pos + 5);
                f.height = rd16(desc + pos + 7);
                const bool frame_based = subtype == VS_FRAME_FRAME_BASED;
                f.max_frame_bytes = (frame_based || subtype == VS_FRAME_H264) ? 0 : rd32(desc + pos + 17);
                f.frame_interval = (subtype == VS_FRAME_H264 && bLen >= 20) ? rd32(desc + pos + 15)
                                  : frame_based ? rd32(desc + pos + 17) : rd32(desc + pos + 21);
                if (f.frame_interval == 0) f.frame_interval = 333333;
                if (subtype != VS_FRAME_H264)
                    f.frame_interval = android_uvc::select_frame_interval(desc + pos, bLen, frame_based,
                                                                           f.frame_interval);
                if (f.width >= 320 && f.height >= 240 && f.width <= 3840 && f.height <= 2160) {
                    candidates[cur_vs_if].frames.push_back(f);
                }
            }
        } else if (in_vs && cur_vs_if >= 0 && bType == USB_DT_ENDPOINT && bLen >= 7) {
            uint8_t ep = desc[pos + 2];
            uint8_t attr = desc[pos + 3] & 0x03;
            uint16_t raw_mps = rd16(desc + pos + 4);
            uint32_t mps = (attr == 1)
                ? ((raw_mps & 0x07FFu) * (1u + ((raw_mps >> 11) & 0x03u)))
                : (raw_mps & 0x07FFu);
            if ((ep & 0x80) && (attr == 1 || attr == 2) && mps > 0) {
                candidates[cur_vs_if].alts.push_back(
                    UvcAltSetting{uint8_t(cur_alt), ep, attr == 1, false, mps, raw_mps & 0x07FFu});
            }
        } else if (in_vs && cur_vs_if >= 0 && bType == USB_DT_SS_ENDPOINT_COMP && bLen >= 6) {
            auto &alts = candidates[cur_vs_if].alts;
            if (!alts.empty()) {
                auto &endpoint = alts.back();
                endpoint.is_superspeed = true;
                // SuperSpeed ISO companion: wBytesPerInterval gives bytes per service interval.
                if (endpoint.is_iso && rd16(desc + pos + 4) > 0) {
                    endpoint.max_packet_size = rd16(desc + pos + 4);
                }
            }
        }
        pos += bLen;
    }

    const VsCandidate *chosen_vs = nullptr;
    for (const auto &kv : candidates) {
        if (!kv.second.frames.empty() && !kv.second.alts.empty()) {
            chosen_vs = &kv.second;
            break;
        }
    }
    if (!chosen_vs) {
        UVC_LOGW("parse_uvc_descriptors incomplete: candidates=%zu", candidates.size());
        return cfg;
    }
    cfg.vs_interface = chosen_vs->if_num;
    cfg.all_frames = chosen_vs->frames;
    cfg.alts = chosen_vs->alts;

    long long tgt_h = (target_height >= 480 && target_height <= 1080) ? target_height : 720;
    long long tgt_w = (tgt_h == 480) ? 640 : (tgt_h == 1080 ? 1920 : 1280);
    uint64_t capacity = 0;
    for (const auto &alt : cfg.alts) {
        uint64_t alt_cap = 0;
        if (alt.is_iso) {
            alt_cap = uint64_t(alt.max_packet_size) * (alt.max_packet_size >= 1024 ? 8000ULL : 1000ULL);
        } else {
            // USB 3.0 SuperSpeed bulk (~400 MB/s usable) vs USB 2.0 High-Speed bulk (~40 MB/s usable)
            alt_cap = (alt.is_superspeed || alt.raw_packet_size >= 1024) ? 400000000ULL : 40000000ULL;
        }
        capacity = std::max(capacity, alt_cap);
    }

    auto score_frame = [&](const UvcFrameDesc &f) -> long long {
        long long diff = std::llabs(long(f.width) * f.height - tgt_w * tgt_h);
        long long aspect = std::llabs(long(f.width) * 9LL - long(f.height) * 16LL) * 400LL;
        long long over_1080 = (f.width > 1920 || f.height > 1080) ? 50000000000LL : 0;
        long long fmt_bonus = 0;
        switch (f.pix_fmt) {
        case UvcPixFmt::NV12:  fmt_bonus = 0; break;
        case UvcPixFmt::I420:  fmt_bonus = 20000; break;
        case UvcPixFmt::YUY2:  fmt_bonus = 30000; break;
        case UvcPixFmt::UYVY:  fmt_bonus = 35000; break;
        case UvcPixFmt::HEVC:  fmt_bonus = 45000; break;
        case UvcPixFmt::H264:  fmt_bonus = 48000; break;
        case UvcPixFmt::MJPEG: fmt_bonus = 60000; break;
        }
        if (!is_compressed_fmt(f.pix_fmt)) {
            uint64_t bytes_per_frame = expected_uncompressed_bytes(f);
            uint64_t required = bytes_per_frame * 10000000ULL / std::max<uint32_t>(f.frame_interval, 1);
            if (required > capacity * 9 / 10) fmt_bonus += 1000000000000LL;
        }
        // Prefer a fluid camera mode when matching resolution. A 1080p mode at 5 FPS
        // must not outrank an available 1080p MJPEG mode at 30 FPS just because YUY2
        // avoids a decode step.
        const long long fps_penalty = android_uvc::low_frame_rate_penalty(f.frame_interval);
        return diff + aspect + over_1080 + fmt_bonus + fps_penalty;
    };
    cfg.frame = *std::min_element(cfg.all_frames.begin(), cfg.all_frames.end(),
                                  [&](const UvcFrameDesc &a, const UvcFrameDesc &b) { return score_frame(a) < score_frame(b); });

    // Sort alt-settings: ISO ascending by packet size (smallest sufficient prevents ENOSPC), BULK after ISO
    std::sort(cfg.alts.begin(), cfg.alts.end(), [](const UvcAltSetting &a, const UvcAltSetting &b) {
        if (a.is_iso != b.is_iso) return a.is_iso;
        return a.max_packet_size < b.max_packet_size;
    });
    cfg.valid = true;
    UVC_LOGI("Parsed UVC bcd=0x%04x if=%d frames=%zu alts=%zu chosen fmt=%u(%s) frame=%u (%ux%u interval=%u fps=%.1f)",
             cfg.bcd_uvc, cfg.vs_interface, cfg.all_frames.size(), cfg.alts.size(),
             cfg.frame.format_index, pix_fmt_name(cfg.frame.pix_fmt),
             cfg.frame.frame_index, cfg.frame.width, cfg.frame.height, cfg.frame.frame_interval,
             10000000.0 / std::max<uint32_t>(cfg.frame.frame_interval, 1));
    return cfg;
#endif
}

bool uvc_ctrl(int fd, uint8_t req_type, uint8_t req, uint16_t val, uint16_t idx, uint8_t *buf, uint16_t len) {
    usbdevfs_ctrltransfer ctrl{};
    ctrl.bRequestType = req_type;
    ctrl.bRequest = req;
    ctrl.wValue = val;
    ctrl.wIndex = idx;
    ctrl.wLength = len;
    ctrl.timeout = 1500;
    ctrl.data = buf;
    return ioctl(fd, USBDEVFS_CONTROL, &ctrl) >= 0;
}

struct UvcSession {
    std::atomic<bool> running{false};
    std::thread worker;
    int fd{-1};
    UvcConfig cfg{};
    AVCodecContext *mjpeg_ctx{};
    AVCodecContext *sw_dec_ctx{};
    AMediaCodec *hw_dec{};
    bool hw_dec_failed{false};
    int hw_no_output_streak{0};
    int hw_stride{0}, hw_slice_height{0}, hw_color_fmt{21};
    int hw_crop_left{0}, hw_crop_top{0}, hw_width{0}, hw_height{0};
    AVFrame *av_frame{};
    AVPacket *av_pkt{};
    SwsContext *sws{};
    std::vector<uint8_t> i420_buf;
    std::vector<uint8_t> nv12_buf;
    std::vector<uint8_t> jpeg_fix;
    int sws_w{}, sws_h{}, sws_fmt{-1};
    uint64_t decoded_frames{0};
    uint64_t short_frames_logged{0};
    uint64_t fps_window_start_ns{0};
    uint64_t fps_window_frames{0};
    uint64_t frame_timestamp{};
    uint64_t last_frame_ns{0};
    bool frame_has_pts{false};
    uint32_t frame_pts{0};
    bool same_batch_hint{false};
    AndroidUvcClock clock;
#ifdef OBS_RUST_CORE
    ObsRustUvcSmoother ts_smoother{};
#endif

    // UVC Bulk payload framing state (USB UVC 1.1/1.5 spec §2.4.3.2)
    size_t bulk_payload_pos{0};
    bool bulk_payload_err{false};
    bool bulk_payload_eof{false};

    size_t max_frame_limit() const {
        size_t expected = expected_uncompressed_bytes(cfg.frame);
        return std::max<size_t>(16 * 1024 * 1024, expected * 2);
    }

    void note_delivered_frame()
    {
		const uint64_t now = now_ns();
		if (!fps_window_start_ns)
			fps_window_start_ns = now;
		++fps_window_frames;
		const uint64_t elapsed = now - fps_window_start_ns;
		if (elapsed < 2000000000ULL)
			return;
		UVC_LOGI("UVC delivered rate %.1f fps (%llu frames / %.2f s) mode=%s %ux%u",
			 double(fps_window_frames) * 1000000000.0 / double(elapsed),
			 (unsigned long long)fps_window_frames, double(elapsed) / 1000000000.0,
			 pix_fmt_name(cfg.frame.pix_fmt), cfg.frame.width, cfg.frame.height);
#ifdef OBS_RUST_CORE
		UVC_LOGI("UVC Rust TS smoother: period=%.2fms jitter=%.2fms realign(d=%llu g=%llu dr=%llu) drops=%llu pts_hz=%llu",
			 double(ts_smoother.active_period_ns) / 1e6,
			 double(ts_smoother.jitter_ema_ns) / 1e6,
			 (unsigned long long)ts_smoother.realign_discontinuity,
			 (unsigned long long)ts_smoother.realign_gap,
			 (unsigned long long)ts_smoother.realign_drift,
			 (unsigned long long)ts_smoother.lead_budget_drops,
			 (unsigned long long)ts_smoother.pts_clock_hz_ema);
#endif
		fps_window_start_ns = now;
		fps_window_frames = 0;
    }

    void deliver_nv12(const uint8_t *nv12, int w, int h, uint64_t ts) {
        last_frame_ns = now_ns();
        // Direct NV12 passthrough into libobs GPU shader (eliminates CPU sws_scale NV12->I420)
        android_uvc_deliver_nv12(nv12, nv12 + size_t(w) * h, uint32_t(w), uint32_t(w), uint32_t(h), ts);
        note_delivered_frame();
        if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
            UVC_LOGI("UVC delivered direct NV12 frame #%llu (%dx%d)", (unsigned long long)decoded_frames, w, h);
        }
    }

    void close_hw_decoder() {
        if (hw_dec) {
            AMediaCodec_stop(hw_dec);
            AMediaCodec_delete(hw_dec);
            hw_dec = nullptr;
        }
        if (sw_dec_ctx) {
            avcodec_free_context(&sw_dec_ctx);
        }
    }

    void read_hw_output_format() {
        if (!hw_dec) return;
        AMediaFormat *fmt = AMediaCodec_getOutputFormat(hw_dec);
        if (!fmt) return;
        int32_t w = 0, h = 0, stride = 0, slice = 0, cf = 21;
        int32_t cl = 0, ct = 0, cr = 0, cb = 0;
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &w);
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &h);
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_STRIDE, &stride);
        AMediaFormat_getInt32(fmt, "slice-height", &slice);
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, &cf);
        bool has_crop = AMediaFormat_getInt32(fmt, "crop-left", &cl) && AMediaFormat_getInt32(fmt, "crop-top", &ct)
            && AMediaFormat_getInt32(fmt, "crop-right", &cr) && AMediaFormat_getInt32(fmt, "crop-bottom", &cb);
        AMediaFormat_delete(fmt);
        hw_crop_left = has_crop ? cl : 0;
        hw_crop_top = has_crop ? ct : 0;
        hw_width = has_crop ? (cr - cl + 1) : (w > 0 ? w : int(cfg.frame.width));
        hw_height = has_crop ? (cb - ct + 1) : (h > 0 ? h : int(cfg.frame.height));
        hw_stride = stride > 0 ? stride : (w > 0 ? w : hw_width);
        hw_slice_height = slice > 0 ? slice : (h > 0 ? h : hw_height);
        hw_color_fmt = cf;
        UVC_LOGI("UVC HW decoder output format: %dx%d stride=%d slice=%d cf=0x%x crop=(%d,%d)",
                 hw_width, hw_height, hw_stride, hw_slice_height, hw_color_fmt, hw_crop_left, hw_crop_top);
    }

    bool ensure_hw_decoder(bool is_hevc) {
        if (hw_dec) return true;
        if (hw_dec_failed) return false;
        const char *mime = is_hevc ? "video/hevc" : "video/avc";
        hw_dec = AMediaCodec_createDecoderByType(mime);
        if (!hw_dec) { hw_dec_failed = true; return false; }
        AMediaFormat *fmt = AMediaFormat_new();
        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, int32_t(cfg.frame.width));
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, int32_t(cfg.frame.height));
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7F420888); // COLOR_FormatYUV420Flexible
        AMediaFormat_setInt32(fmt, "low-latency", 1);
        media_status_t st = AMediaCodec_configure(hw_dec, fmt, nullptr, nullptr, 0);
        if (st != AMEDIA_OK) {
            AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 21); // NV12 fallback
            st = AMediaCodec_configure(hw_dec, fmt, nullptr, nullptr, 0);
        }
        AMediaFormat_delete(fmt);
        if (st != AMEDIA_OK || AMediaCodec_start(hw_dec) != AMEDIA_OK) {
            AMediaCodec_delete(hw_dec);
            hw_dec = nullptr;
            hw_dec_failed = true;
            UVC_LOGW("UVC HW %s MediaCodec init failed; falling back to FFmpeg SW", mime);
            return false;
        }
        hw_width = int(cfg.frame.width);
        hw_height = int(cfg.frame.height);
        hw_stride = hw_width;
        hw_slice_height = hw_height;
        UVC_LOGI("UVC HW AMediaCodec decoder active: %s (%ux%u)", mime, cfg.frame.width, cfg.frame.height);
        return true;
    }

    void decode_av_frame(AVFrame *f, uint64_t ts) {
        int w = f->width, h = f->height;
        if (w <= 0 || h <= 0) return;
        last_frame_ns = now_ns();
        if (f->format == AV_PIX_FMT_YUV420P || f->format == AV_PIX_FMT_YUVJ420P) {
            android_uvc_deliver_i420(f->data[0], f->data[1], f->data[2],
                                     uint32_t(f->linesize[0]), uint32_t(f->linesize[1]),
                                     uint32_t(f->linesize[2]), uint32_t(w), uint32_t(h), ts);
            note_delivered_frame();
        } else if (f->format == AV_PIX_FMT_YUV422P || f->format == AV_PIX_FMT_YUVJ422P) {
            // Deliver native 4:2:2 MJPEG directly to libobs GPU shader — skips CPU sws_scale!
            android_uvc_deliver_i422(f->data[0], f->data[1], f->data[2],
                                     uint32_t(f->linesize[0]), uint32_t(f->linesize[1]),
                                     uint32_t(f->linesize[2]), uint32_t(w), uint32_t(h), ts);
            note_delivered_frame();
        } else if (f->format == AV_PIX_FMT_NV12) {
            android_uvc_deliver_nv12(f->data[0], f->data[1], uint32_t(f->linesize[0]),
                                     uint32_t(w), uint32_t(h), ts);
            note_delivered_frame();
        } else {
            if (!sws || sws_w != w || sws_h != h || sws_fmt != f->format) {
                if (sws) sws_freeContext(sws);
                sws = sws_getContext(w, h, AVPixelFormat(f->format), w, h, AV_PIX_FMT_YUV420P,
                                     SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
                sws_w = w; sws_h = h; sws_fmt = f->format;
                i420_buf.resize(size_t(w) * h * 3 / 2);
            }
            if (sws) {
                uint8_t *dst[3] = {
                    i420_buf.data(),
                    i420_buf.data() + size_t(w) * h,
                    i420_buf.data() + size_t(w) * h * 5 / 4
                };
                int dst_stride[3] = {w, w / 2, w / 2};
                sws_scale(sws, f->data, f->linesize, 0, h, dst, dst_stride);
                android_uvc_deliver_i420(dst[0], dst[1], dst[2], uint32_t(w), uint32_t(w / 2), uint32_t(w / 2),
                                         uint32_t(w), uint32_t(h), ts);
                note_delivered_frame();
            }
        }
        if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
            UVC_LOGI("UVC delivered %s frame #%llu (%dx%d fmt=%d)",
                     pix_fmt_name(cfg.frame.pix_fmt), (unsigned long long)decoded_frames, w, h, f->format);
        }
    }

    void decode_compressed_video(const std::vector<uint8_t> &frame_data, uint64_t ts, bool is_hevc) {
        if (ensure_hw_decoder(is_hevc)) {
            ssize_t in_idx = AMediaCodec_dequeueInputBuffer(hw_dec, 10000);
            if (in_idx >= 0) {
                size_t cap = 0;
                uint8_t *dst = AMediaCodec_getInputBuffer(hw_dec, size_t(in_idx), &cap);
                if (dst && frame_data.size() <= cap) {
                    std::memcpy(dst, frame_data.data(), frame_data.size());
                    AMediaCodec_queueInputBuffer(hw_dec, size_t(in_idx), 0, frame_data.size(), ts / 1000ULL, 0);
                } else {
                    AMediaCodec_queueInputBuffer(hw_dec, size_t(in_idx), 0, 0, 0, 0);
                }
            }
            bool got_output = false;
            for (int iter = 0; iter < 4; ++iter) {
                AMediaCodecBufferInfo info{};
                ssize_t out_idx = AMediaCodec_dequeueOutputBuffer(hw_dec, &info, iter == 0 ? 4000 : 0);
                if (out_idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                    read_hw_output_format();
                    continue;
                }
                if (out_idx < 0) break;
                got_output = true;
                hw_no_output_streak = 0;
                size_t out_len = 0;
                uint8_t *buf = AMediaCodec_getOutputBuffer(hw_dec, size_t(out_idx), &out_len);
                if (buf && info.size > 0 && hw_width > 0 && hw_height > 0) {
                    const uint64_t out_ts = info.presentationTimeUs > 0
                        ? uint64_t(info.presentationTimeUs) * 1000ULL : ts;
                    const uint8_t *base = buf + info.offset;
                    const size_t avail = size_t(info.size);
                    const int stride = std::max(hw_stride, hw_width);
                    const int slice = std::max(hw_slice_height, hw_height);
                    const bool is_planar = (hw_color_fmt == 19);
                    if (is_planar && avail >= size_t(stride) * slice * 3 / 2) {
                        const uint8_t *y = base + size_t(hw_crop_top) * stride + hw_crop_left;
                        const int cs = stride / 2;
                        const int ch = slice / 2;
                        const uint8_t *u = base + size_t(stride) * slice + size_t(hw_crop_top / 2) * cs + (hw_crop_left / 2);
                        const uint8_t *v = base + size_t(stride) * slice + size_t(cs) * ch + size_t(hw_crop_top / 2) * cs + (hw_crop_left / 2);
                        last_frame_ns = now_ns();
                        android_uvc_deliver_i420(y, u, v, uint32_t(stride), uint32_t(cs), uint32_t(cs),
                                                 uint32_t(hw_width), uint32_t(hw_height), out_ts);
                        note_delivered_frame();
                        if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
                            UVC_LOGI("UVC HW %s delivered I420 frame #%llu (%dx%d)",
                                     is_hevc ? "HEVC" : "H264", (unsigned long long)decoded_frames, hw_width, hw_height);
                        }
                    } else if (avail >= size_t(stride) * slice + size_t(stride) * (hw_height / 2)) {
#ifdef OBS_RUST_CORE
                        if (hw_crop_left > 0 || hw_crop_top > 0) {
                            const size_t y_bytes = size_t(hw_width) * size_t(hw_height);
                            nv12_buf.resize(y_bytes + y_bytes / 2);
                            if (obs_rust_nv12_crop_copy(
                                    base, avail, uint32_t(stride), uint32_t(slice),
                                    uint32_t(hw_crop_left), uint32_t(hw_crop_top),
                                    uint32_t(hw_width), uint32_t(hw_height),
                                    nv12_buf.data(), uint32_t(hw_width),
                                    nv12_buf.data() + y_bytes, uint32_t(hw_width))) {
                                last_frame_ns = now_ns();
                                android_uvc_deliver_nv12(nv12_buf.data(), nv12_buf.data() + y_bytes,
                                                         uint32_t(hw_width), uint32_t(hw_width), uint32_t(hw_height), out_ts);
                                note_delivered_frame();
                            }
                        } else {
                            const uint8_t *y = base;
                            const uint8_t *uv = base + size_t(stride) * slice;
                            last_frame_ns = now_ns();
                            android_uvc_deliver_nv12(y, uv, uint32_t(stride), uint32_t(hw_width), uint32_t(hw_height), out_ts);
                            note_delivered_frame();
                        }
#else
                        const uint8_t *y = base + size_t(hw_crop_top) * stride + hw_crop_left;
                        const uint8_t *uv = base + size_t(stride) * slice + size_t(hw_crop_top / 2) * stride + (hw_crop_left & ~1);
                        last_frame_ns = now_ns();
                        android_uvc_deliver_nv12(y, uv, uint32_t(stride), uint32_t(hw_width), uint32_t(hw_height), out_ts);
                        note_delivered_frame();
#endif
                        if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
                            UVC_LOGI("UVC HW %s delivered NV12 frame #%llu (%dx%d)",
                                     is_hevc ? "HEVC" : "H264", (unsigned long long)decoded_frames, hw_width, hw_height);
                        }
                    }
                }
                AMediaCodec_releaseOutputBuffer(hw_dec, size_t(out_idx), false);
            }
            if (!got_output && ++hw_no_output_streak > 45) {
                UVC_LOGW("UVC HW %s MediaCodec stalled (%d frames without output); failing over to FFmpeg SW",
                         is_hevc ? "HEVC" : "H264", hw_no_output_streak);
                AMediaCodec_stop(hw_dec);
                AMediaCodec_delete(hw_dec);
                hw_dec = nullptr;
                hw_dec_failed = true;
                hw_no_output_streak = 0;
            } else {
                return;
            }
        }
        if (!sw_dec_ctx) {
            const AVCodec *codec = avcodec_find_decoder(is_hevc ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
            if (!codec) return;
            sw_dec_ctx = avcodec_alloc_context3(codec);
            if (!sw_dec_ctx) return;
            sw_dec_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
            if (avcodec_open2(sw_dec_ctx, codec, nullptr) < 0) { avcodec_free_context(&sw_dec_ctx); return; }
            if (!av_frame) av_frame = av_frame_alloc();
            if (!av_pkt) av_pkt = av_packet_alloc();
        }
        av_pkt->data = const_cast<uint8_t *>(frame_data.data());
        av_pkt->size = int(frame_data.size());
        if (avcodec_send_packet(sw_dec_ctx, av_pkt) < 0) return;
        while (avcodec_receive_frame(sw_dec_ctx, av_frame) == 0) {
            decode_av_frame(av_frame, ts);
        }
    }

    void decode_and_deliver(const std::vector<uint8_t> &frame_data) {
        if (frame_data.size() < 16) return;
        const uint64_t arrival_ns = now_ns();
        last_frame_ns = arrival_ns;
        const bool had_pts = frame_has_pts;
        const uint32_t dev_pts = frame_pts;
        const bool batch_hint = same_batch_hint;
        frame_has_pts = false;
#ifdef OBS_RUST_CORE
        const bool is_interframe = (cfg.frame.pix_fmt == UvcPixFmt::H264 || cfg.frame.pix_fmt == UvcPixFmt::HEVC);
        bool drop_excess = false;
        uint64_t ts = obs_rust_uvc_smoother_step(
            &ts_smoother, arrival_ns, had_pts, dev_pts, cfg.clock_frequency, batch_hint, true,
            is_interframe ? nullptr : &drop_excess);
        if (!is_interframe && drop_excess) {
            return;
        }
#else
        uint64_t ts = frame_timestamp ? frame_timestamp : arrival_ns;
#endif
        if (cfg.frame.pix_fmt == UvcPixFmt::YUY2) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns = now_ns();
                android_uvc_deliver_yuy2(frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
                note_delivered_frame();
                if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
                    UVC_LOGI("UVC delivered YUY2 frame #%llu (%ux%u bytes=%zu)",
                             (unsigned long long)decoded_frames, cfg.frame.width, cfg.frame.height, frame_data.size());
                }
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short YUY2 frame: got=%zu expected=%zu (%ux%u)",
                         frame_data.size(), expected, cfg.frame.width, cfg.frame.height);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::UYVY) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns = now_ns();
                android_uvc_deliver_uyvy(frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
                note_delivered_frame();
                if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
                    UVC_LOGI("UVC delivered UYVY frame #%llu (%ux%u bytes=%zu)",
                             (unsigned long long)decoded_frames, cfg.frame.width, cfg.frame.height, frame_data.size());
                }
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short UYVY frame: got=%zu expected=%zu (%ux%u)",
                         frame_data.size(), expected, cfg.frame.width, cfg.frame.height);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::NV12) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 3 / 2;
            if (frame_data.size() >= expected) {
                deliver_nv12(frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short NV12 frame: got=%zu expected=%zu (%ux%u)",
                         frame_data.size(), expected, cfg.frame.width, cfg.frame.height);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::I420) {
            const size_t y_bytes = size_t(cfg.frame.width) * cfg.frame.height;
            const size_t uv_bytes = y_bytes / 4;
            const size_t expected = y_bytes + uv_bytes * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns = now_ns();
                android_uvc_deliver_i420(frame_data.data(),
                                         frame_data.data() + y_bytes,
                                         frame_data.data() + y_bytes + uv_bytes,
                                         cfg.frame.width, cfg.frame.width / 2, cfg.frame.width / 2,
                                         cfg.frame.width, cfg.frame.height, ts);
                note_delivered_frame();
                if (++decoded_frames == 1 || (decoded_frames % 150) == 0) {
                    UVC_LOGI("UVC delivered direct I420 frame #%llu (%ux%u)",
                             (unsigned long long)decoded_frames, cfg.frame.width, cfg.frame.height);
                }
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short I420 frame: got=%zu expected=%zu (%ux%u)",
                         frame_data.size(), expected, cfg.frame.width, cfg.frame.height);
            }
            return;
        }

        if (cfg.frame.pix_fmt == UvcPixFmt::H264 || cfg.frame.pix_fmt == UvcPixFmt::HEVC) {
            decode_compressed_video(frame_data, ts, cfg.frame.pix_fmt == UvcPixFmt::HEVC);
            return;
        }

        // MJPEG: locate JPEG SOI (0xFF 0xD8) and ensure EOI (0xFF 0xD9)
        const uint8_t *jpg_ptr = nullptr;
        size_t jpg_len = 0;
        bool needs_eoi = false;
#ifdef OBS_RUST_CORE
        const ObsRustJpegBounds jb = obs_rust_uvc_find_jpeg_bounds(frame_data.data(), frame_data.size(), 512);
        if (!jb.valid) return;
        jpg_ptr = frame_data.data() + jb.offset;
        jpg_len = jb.len;
        needs_eoi = (jb.needs_eoi != 0);
#else
        size_t soi = 0;
        bool found_soi = false;
        size_t search_lim = std::min<size_t>(frame_data.size() - 1, 512);
        for (size_t i = 0; i < search_lim; ++i) {
            if (frame_data[i] == 0xFF && frame_data[i + 1] == 0xD8) { soi = i; found_soi = true; break; }
        }
        if (!found_soi) return;
        jpg_ptr = frame_data.data() + soi;
        jpg_len = frame_data.size() - soi;
        if (jpg_len < 64) return;
        needs_eoi = !(jpg_ptr[jpg_len - 2] == 0xFF && jpg_ptr[jpg_len - 1] == 0xD9);
#endif
        if (needs_eoi) {
            jpeg_fix.assign(jpg_ptr, jpg_ptr + jpg_len);
            jpeg_fix.push_back(0xFF);
            jpeg_fix.push_back(0xD9);
            jpg_ptr = jpeg_fix.data();
            jpg_len = jpeg_fix.size();
        }

        if (!mjpeg_ctx) {
            const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_MJPEG);
            if (!codec) return;
            mjpeg_ctx = avcodec_alloc_context3(codec);
            if (!mjpeg_ctx) return;
            mjpeg_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
            mjpeg_ctx->thread_count = 2;
            mjpeg_ctx->thread_type = FF_THREAD_SLICE;
            if (avcodec_open2(mjpeg_ctx, codec, nullptr) < 0) {
                avcodec_free_context(&mjpeg_ctx);
                return;
            }
            av_frame = av_frame_alloc();
            av_pkt = av_packet_alloc();
        }
        av_pkt->data = const_cast<uint8_t *>(jpg_ptr);
        av_pkt->size = int(jpg_len);
        if (avcodec_send_packet(mjpeg_ctx, av_pkt) < 0) return;
        while (avcodec_receive_frame(mjpeg_ctx, av_frame) == 0) {
            decode_av_frame(av_frame, ts);
        }
    }

    void process_iso_payload(const uint8_t *pkt, size_t len, std::vector<uint8_t> &accum, int &last_fid) {
#ifdef OBS_RUST_CORE
        const ObsRustUvcPayloadHdr h = obs_rust_uvc_parse_payload_hdr(pkt, len, 0);
        if (!h.valid) return;
        if (h.err) {
            accum.clear();
            frame_has_pts = false;
            obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
            return;
        }
        const int fid = int(h.fid);
        const bool eof = (h.eof != 0);
        if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
            decode_and_deliver(accum);
            accum.clear();
        }
        last_fid = fid;
        if (h.has_pts) {
            frame_has_pts = true;
            frame_pts = h.pts;
        }
        if (h.payload_len > 0) {
            const size_t limit = max_frame_limit();
            if (accum.size() + h.payload_len <= limit) {
                accum.insert(accum.end(), pkt + h.payload_off, pkt + h.payload_off + h.payload_len);
            } else {
                accum.clear();
            }
        }
        if (eof && !accum.empty()) {
            decode_and_deliver(accum);
            accum.clear();
        }
#else
        if (len < 2) return;
        uint8_t hdr_len = pkt[0];
        uint8_t bm = pkt[1];
        if (hdr_len < 2 || hdr_len > len) return;
        if (bm & 0x40) {
            accum.clear();
            return;
        }
        int fid = bm & 0x01;
        bool eof = (bm & 0x02) != 0;
        if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
            decode_and_deliver(accum);
            accum.clear();
        }
        last_fid = fid;
        if ((bm & 0x04) && hdr_len >= 6) {
            frame_timestamp = clock.timestamp(rd32(pkt + 2), cfg.clock_frequency, now_ns());
        }
        if (len > hdr_len) {
            const size_t limit = max_frame_limit();
            if (accum.size() + (len - hdr_len) <= limit) {
                accum.insert(accum.end(), pkt + hdr_len, pkt + len);
            } else {
                accum.clear();
            }
        }
        if (eof && !accum.empty()) {
            decode_and_deliver(accum);
            accum.clear();
        }
#endif
    }

    // Spec-compliant UVC Bulk payload reassembly:
    // Each bulk payload begins with ONE UVC header and continues across raw bulk URBs without
    // per-URB headers until a short/zero-length packet or dwMaxPayloadTransferSize is reached.
    void process_bulk_chunk(const uint8_t *pkt, size_t len, bool short_pkt,
                            uint32_t max_payload, std::vector<uint8_t> &accum, int &last_fid) {
        if (len == 0) {
            if (bulk_payload_eof && !bulk_payload_err && !accum.empty()) {
                decode_and_deliver(accum);
                accum.clear();
            }
            bulk_payload_pos = 0;
            bulk_payload_err = false;
            bulk_payload_eof = false;
            return;
        }

        const size_t limit = max_frame_limit();
        if (bulk_payload_pos == 0) {
            if (len < 2) return;
#ifdef OBS_RUST_CORE
            const ObsRustUvcPayloadHdr h = obs_rust_uvc_parse_payload_hdr(pkt, len, 32);
            if (!h.valid) {
                if (!accum.empty() && accum.size() + len <= limit) {
                    accum.insert(accum.end(), pkt, pkt + len);
                }
                if (short_pkt) {
                    bulk_payload_pos = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = false;
                }
                return;
            }
            if (h.err) {
                bulk_payload_err = true;
                bulk_payload_eof = false;
                frame_has_pts = false;
                accum.clear();
                obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
            } else {
                bulk_payload_err = false;
                const int fid = int(h.fid);
                const bool eof = (h.eof != 0);
                if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
                    decode_and_deliver(accum);
                    accum.clear();
                }
                last_fid = fid;
                bulk_payload_eof = eof;
                if (h.has_pts) {
                    frame_has_pts = true;
                    frame_pts = h.pts;
                }
                if (h.payload_len > 0) {
                    if (accum.size() + h.payload_len <= limit) {
                        accum.insert(accum.end(), pkt + h.payload_off, pkt + h.payload_off + h.payload_len);
                    } else {
                        accum.clear();
                        bulk_payload_err = true;
                    }
                }
            }
            bulk_payload_pos = len;
#else
            uint8_t hdr_len = pkt[0];
            uint8_t bm = pkt[1];
            const bool valid_hdr = (hdr_len >= 2 && hdr_len <= 32 && hdr_len <= len);
            if (!valid_hdr) {
                // Resync gracefully if a device started mid-payload without an initial ZLP
                if (!accum.empty() && accum.size() + len <= limit) {
                    accum.insert(accum.end(), pkt, pkt + len);
                }
                if (short_pkt) {
                    bulk_payload_pos = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = false;
                }
                return;
            }
            if (bm & 0x40) {
                bulk_payload_err = true;
                bulk_payload_eof = false;
                accum.clear();
            } else {
                bulk_payload_err = false;
                int fid = bm & 0x01;
                bool eof = (bm & 0x02) != 0;
                if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
                    decode_and_deliver(accum);
                    accum.clear();
                }
                last_fid = fid;
                bulk_payload_eof = eof;
                if ((bm & 0x04) && hdr_len >= 6) {
                    frame_timestamp = clock.timestamp(rd32(pkt + 2), cfg.clock_frequency, now_ns());
                }
                if (len > hdr_len) {
                    if (accum.size() + (len - hdr_len) <= limit) {
                        accum.insert(accum.end(), pkt + hdr_len, pkt + len);
                    } else {
                        accum.clear();
                        bulk_payload_err = true;
                    }
                }
            }
            bulk_payload_pos = len;
#endif
        } else {
            if (!bulk_payload_err) {
                if (accum.size() + len <= limit) {
                    accum.insert(accum.end(), pkt, pkt + len);
                } else {
                    accum.clear();
                    bulk_payload_err = true;
                }
            }
            bulk_payload_pos += len;
        }

        const bool payload_done = short_pkt || (max_payload > 0 && bulk_payload_pos >= max_payload);
        if (payload_done) {
            if (bulk_payload_eof && !bulk_payload_err && !accum.empty()) {
                decode_and_deliver(accum);
                accum.clear();
            }
            bulk_payload_pos = 0;
            bulk_payload_err = false;
            bulk_payload_eof = false;
        } else if (bulk_payload_eof && !bulk_payload_err && !is_compressed_fmt(cfg.frame.pix_fmt)) {
            const size_t expected = expected_uncompressed_bytes(cfg.frame);
            if (expected > 0 && accum.size() >= expected) {
                decode_and_deliver(accum);
                accum.clear();
                bulk_payload_pos = 0;
                bulk_payload_eof = false;
            }
        }
    }

    static bool drain_cancelled_urbs(int fd, int &in_flight) {
        if (in_flight <= 0) return true;
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(1500);
        while (in_flight > 0) {
            usbdevfs_urb *completed = nullptr;
            if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &completed) == 0) {
                if (in_flight > 0) --in_flight;
                continue;
            }
            if (errno == EINTR) continue;
            if (errno == ENODEV || errno == EBADF) {
                in_flight = 0;
                return true;
            }
            if (errno != EAGAIN) break;
            const auto now = std::chrono::steady_clock::now();
            if (now >= deadline) break;
            const int rem_ms = int(std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count());
            pollfd wait{fd, POLLOUT | POLLERR, 0};
            poll(&wait, 1, std::clamp(rem_ms, 1, 25));
        }
        return in_flight <= 0;
    }

    template <typename T1, typename T2>
    static void quarantine_unreaped(T1 &a, T2 &b) {
        // Kernel still holds DMA pointers to these URBs/buffers; never free them while fd is alive.
        UVC_LOGE("UVC: unreaped URBs remained after cancel timeout; quarantining buffers to prevent UAF");
        new T1(std::move(a));
        new T2(std::move(b));
    }

    void sync_negotiated_frame(uint8_t fmt_idx, uint8_t frame_idx, uint32_t interval) {
        if (fmt_idx == 0 || frame_idx == 0) return;
        for (const auto &f : cfg.all_frames) {
            if (f.format_index == fmt_idx && f.frame_index == frame_idx) {
                if (cfg.frame.format_index != f.format_index || cfg.frame.frame_index != f.frame_index) {
                    UVC_LOGI("UVC device negotiated different format/frame: fmt=%u(%s) frame=%u (%ux%u)",
                             f.format_index, pix_fmt_name(f.pix_fmt), f.frame_index, f.width, f.height);
                }
                cfg.frame = f;
                if (interval > 0) cfg.frame.frame_interval = interval;
                return;
            }
        }
    }

    void run_loop() {
        bool has_iso = false;
        for (const auto &a : cfg.alts) if (a.is_iso) { has_iso = true; break; }

        constexpr uint64_t kWatchdogStallNs = 4500000000ULL;
        constexpr int kMaxWatchdogRestarts = 4;
        int watchdog_restarts = 0;

        while (running.load()) {
            bool stalled_restart = false;
            bool device_gone = false;

        if (has_iso) {
            usbdevfs_setinterface idle_if{unsigned(cfg.vs_interface), 0};
            ioctl(fd, USBDEVFS_SETINTERFACE, &idle_if);
        } else if (!cfg.alts.empty()) {
            unsigned ep = cfg.alts.front().endpoint;
            ioctl(fd, USBDEVFS_CLEAR_HALT, &ep);
        }

        // UVC 1.5 extends PROBE/COMMIT to 48 bytes; UVC 1.1 uses 34; UVC 1.0 uses 26.
        uint8_t probe[48]{};
        uint16_t init_len = cfg.bcd_uvc >= 0x0150 ? 48 : cfg.bcd_uvc >= 0x0110 ? 34 : 26;
        uint16_t candidates[4] = {init_len, 34, 26, 48};
        uint16_t probe_len = init_len;

        auto fill_probe = [&]() {
            std::memset(probe, 0, sizeof(probe));
            wr16(probe + 0, 0x0001); // bmHint: dwFrameInterval
            probe[2] = cfg.frame.format_index;
            probe[3] = cfg.frame.frame_index;
            wr32(probe + 4, cfg.frame.frame_interval);
        };

        bool negotiated = false;
        for (uint16_t length : candidates) {
            probe_len = length;
            // Optional GET_DEF warm-up (some Elgato/UVC 1.5 bridges expect a GET before SET_CUR)
            std::memset(probe, 0, sizeof(probe));
            uvc_ctrl(fd, 0xA1, UVC_GET_DEF, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
            fill_probe();
            if (uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len)
                && uvc_ctrl(fd, 0xA1, UVC_GET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len)) {
                // Second probe round-trip with returned parameters (matches Linux uvcvideo)
                uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
                uvc_ctrl(fd, 0xA1, UVC_GET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
                negotiated = true;
                break;
            }
        }
        if (!negotiated) { UVC_LOGE("UVC PROBE failed (bcd=0x%04x errno=%d)", cfg.bcd_uvc, errno); break; }

        if (probe_len >= 34 && rd32(probe + 26) > 0) cfg.clock_frequency = rd32(probe + 26);
        uint32_t max_frame_sz = rd32(probe + 18);
        uint32_t max_payload = rd32(probe + 22);
        sync_negotiated_frame(probe[2], probe[3], rd32(probe + 4));

        if (!uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_COMMIT_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len)) {
            UVC_LOGE("UVC VS_COMMIT_CONTROL failed (len=%u): errno=%d", probe_len, errno);
            break;
        }
        const uint32_t negotiated_interval = rd32(probe + 4);
#ifdef OBS_RUST_CORE
        obs_rust_uvc_smoother_configure(
            &ts_smoother, negotiated_interval > 0 ? negotiated_interval : cfg.frame.frame_interval);
#endif
        UVC_LOGI("UVC committed (len=%u) fmt=%u(%s) frame=%u (%ux%u) interval=%u fps=%.1f maxFrame=%u maxPayload=%u",
                 probe_len, cfg.frame.format_index, pix_fmt_name(cfg.frame.pix_fmt),
                 cfg.frame.frame_index, cfg.frame.width, cfg.frame.height, negotiated_interval,
                 10000000.0 / std::max<uint32_t>(negotiated_interval, 1), max_frame_sz, max_payload);

        std::vector<uint8_t> accum;
        size_t init_cap = is_compressed_fmt(cfg.frame.pix_fmt)
            ? 256 * 1024
            : std::max<size_t>(expected_uncompressed_bytes(cfg.frame), max_frame_sz);
        accum.reserve(std::min<size_t>(init_cap, max_frame_limit()));
        int last_fid = -1;
        bool switched_iso_alt = false;
        last_frame_ns = now_ns();

        if (has_iso) {
            std::vector<UvcAltSetting> iso_alts;
            for (const auto &a : cfg.alts) if (a.is_iso) iso_alts.push_back(a);
            int chosen_idx = int(iso_alts.size()) - 1;
            if (max_payload > 0) {
                for (int i = 0; i < int(iso_alts.size()); ++i) {
                    if (iso_alts[i].max_packet_size >= max_payload) { chosen_idx = i; break; }
                }
            }

            constexpr int kNumUrbs = 8;
            std::vector<std::vector<uint8_t>> buffers;
            std::vector<std::vector<uint8_t>> urb_mem;
            UvcAltSetting active_alt{};
            int submitted = 0;
            int packets_per_urb = 16;

            for (int try_idx = chosen_idx; try_idx >= 0 && submitted == 0; --try_idx) {
                active_alt = iso_alts[try_idx];
                usbdevfs_setinterface set_if{unsigned(cfg.vs_interface), unsigned(active_alt.alt_num)};
                if (ioctl(fd, USBDEVFS_SETINTERFACE, &set_if) < 0) {
                    UVC_LOGW("SETINTERFACE alt=%u failed errno=%d", active_alt.alt_num, errno);
                    continue;
                }
                switched_iso_alt = (active_alt.alt_num != 0);
                const size_t pkt_sz = active_alt.max_packet_size;
                packets_per_urb = pkt_sz > 3072 ? std::clamp<int>(int(65536 / pkt_sz), 2, 16) : 16;
                const size_t urb_buf_sz = pkt_sz * size_t(packets_per_urb);
                const size_t urb_struct_sz = sizeof(usbdevfs_urb) + size_t(packets_per_urb) * sizeof(usbdevfs_iso_packet_desc);
                buffers.assign(kNumUrbs, std::vector<uint8_t>(urb_buf_sz));
                urb_mem.assign(kNumUrbs, std::vector<uint8_t>(urb_struct_sz));
                submitted = 0;
                for (int i = 0; i < kNumUrbs; ++i) {
                    auto *u = reinterpret_cast<usbdevfs_urb *>(urb_mem[i].data());
                    std::memset(u, 0, urb_struct_sz);
                    u->type = USBDEVFS_URB_TYPE_ISO;
                    u->endpoint = active_alt.endpoint;
                    u->flags = USBDEVFS_URB_ISO_ASAP;
                    u->buffer = buffers[i].data();
                    u->buffer_length = int(urb_buf_sz);
                    u->number_of_packets = packets_per_urb;
                    u->usercontext = reinterpret_cast<void *>(uintptr_t(i));
                    for (int p = 0; p < packets_per_urb; ++p) u->iso_frame_desc[p].length = unsigned(pkt_sz);
                    if (ioctl(fd, USBDEVFS_SUBMITURB, u) == 0) {
                        submitted++;
                    } else if (errno == ENOSPC || errno == ENOMEM || errno == EINVAL) {
                        UVC_LOGW("SUBMITURB ISO errno=%d on alt=%u mps=%u pkts=%d, stepping down",
                                 errno, active_alt.alt_num, active_alt.max_packet_size, packets_per_urb);
                        for (int j = 0; j < i; ++j) ioctl(fd, USBDEVFS_DISCARDURB, urb_mem[j].data());
                        if (!drain_cancelled_urbs(fd, submitted)) {
                            quarantine_unreaped(buffers, urb_mem);
                        }
                        submitted = 0;
                        break;
                    }
                }
            }
            UVC_LOGI("UVC ISO streaming active: alt=%u ep=0x%02x submitted=%d/%d mps=%u pkts=%d",
                     active_alt.alt_num, active_alt.endpoint, submitted, kNumUrbs, active_alt.max_packet_size, packets_per_urb);
            const size_t pkt_sz = active_alt.max_packet_size;
            while (running.load() && submitted > 0) {
                usbdevfs_urb *reaped = nullptr;
                if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                    if (errno == EINTR) continue;
                    if (errno == ENODEV || errno == EBADF) { device_gone = true; break; }
                    if (errno == EAGAIN) {
                        pollfd wait{fd, POLLOUT | POLLERR, 0};
                        poll(&wait, 1, 50);
                        if (running.load() && now_ns() - last_frame_ns > kWatchdogStallNs) {
                            UVC_LOGW("UVC ISO watchdog: no frames for >4.5s; restarting UVC stream");
                            stalled_restart = true;
                            break;
                        }
                    } else break;
                    continue;
                }
                if (!reaped) continue;
                bool owned = false;
                for (const auto &um : urb_mem) {
                    if (reaped == reinterpret_cast<const usbdevfs_urb *>(um.data())) { owned = true; break; }
                }
                if (!owned) continue;
                auto *base = static_cast<const uint8_t *>(reaped->buffer);
                const uint64_t frames_before_urb = decoded_frames;
                for (int p = 0; p < reaped->number_of_packets; ++p) {
                    const auto &d = reaped->iso_frame_desc[p];
                    if (d.status == 0 && d.actual_length > 0) {
                        same_batch_hint = (decoded_frames > frames_before_urb);
                        process_iso_payload(base + size_t(p) * pkt_sz, d.actual_length, accum, last_fid);
                    }
                }
                same_batch_hint = false;
#ifdef OBS_RUST_CORE
                if (running.load() && obs_rust_uvc_smoother_check_stall(&ts_smoother, now_ns(), kWatchdogStallNs)) {
                    UVC_LOGW("UVC ISO Rust stall watchdog triggered (>4.5s); restarting stream");
                    obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
                    stalled_restart = true;
                    break;
                }
#endif
                if (running.load()) {
                    for (int p = 0; p < reaped->number_of_packets; ++p) {
                        reaped->iso_frame_desc[p].length = unsigned(pkt_sz);
                        reaped->iso_frame_desc[p].actual_length = 0;
                        reaped->iso_frame_desc[p].status = 0;
                    }
                    if (ioctl(fd, USBDEVFS_SUBMITURB, reaped) < 0) submitted--;
                } else {
                    submitted--;
                }
            }
            for (size_t i = 0; i < urb_mem.size(); ++i) {
                ioctl(fd, USBDEVFS_DISCARDURB, urb_mem[i].data());
            }
            if (!drain_cancelled_urbs(fd, submitted)) {
                quarantine_unreaped(buffers, urb_mem);
            }
        } else {
            // UVC BULK streaming (Elgato Cam Link 4K, HD60 S+, HD60 X, Game Capture Neo, etc.)
            // IMPORTANT:
            // 1) Never call SET_INTERFACE(0) AFTER VS_COMMIT_CONTROL on alt-0 bulk interfaces (resets/halts stream).
            // 2) Never call USBDEVFS_BULK with len > 16384 (Linux kernel devio.c MAX_USBFS_BUFFER_SIZE returns EINVAL).
            // Use async queued USBDEVFS_URB_TYPE_BULK URBs sized <= 16384 for full USB 3.0 throughput without EINVAL.
            const auto &bulk_alt = cfg.alts.front();
            if (bulk_alt.alt_num != 0) {
                usbdevfs_setinterface set_if{unsigned(cfg.vs_interface), unsigned(bulk_alt.alt_num)};
                ioctl(fd, USBDEVFS_SETINTERFACE, &set_if);
                switched_iso_alt = true;
            }
            const size_t w_mps = std::max<size_t>(bulk_alt.raw_packet_size ? bulk_alt.raw_packet_size : 512, 64);
            size_t urb_buf_sz = 16384;
            if (max_payload >= w_mps && max_payload < urb_buf_sz) {
                urb_buf_sz = ((max_payload + w_mps - 1) / w_mps) * w_mps;
            } else {
                urb_buf_sz = (urb_buf_sz / w_mps) * w_mps;
            }
            if (urb_buf_sz < w_mps) urb_buf_sz = w_mps;

            constexpr int kBulkUrbs = 16;
            std::vector<std::vector<uint8_t>> buffers(kBulkUrbs, std::vector<uint8_t>(urb_buf_sz));
            std::vector<usbdevfs_urb> urbs(kBulkUrbs);
            int submitted = 0;
            for (int i = 0; i < kBulkUrbs; ++i) {
                auto &u = urbs[i];
                std::memset(&u, 0, sizeof(u));
                u.type = USBDEVFS_URB_TYPE_BULK;
                u.endpoint = bulk_alt.endpoint;
                u.buffer = buffers[i].data();
                u.buffer_length = int(urb_buf_sz);
                u.usercontext = reinterpret_cast<void *>(uintptr_t(i));
                if (ioctl(fd, USBDEVFS_SUBMITURB, &u) == 0) {
                    submitted++;
                } else {
                    UVC_LOGW("SUBMITURB BULK[%d] failed errno=%d (ep=0x%02x len=%zu)",
                             i, errno, bulk_alt.endpoint, urb_buf_sz);
                    break;
                }
            }
            UVC_LOGI("UVC BULK async streaming active: ep=0x%02x submitted=%d/%d urb_sz=%zu max_payload=%u ss=%d",
                     bulk_alt.endpoint, submitted, kBulkUrbs, urb_buf_sz, max_payload, bulk_alt.is_superspeed ? 1 : 0);

            bulk_payload_pos = 0;
            bulk_payload_err = false;
            bulk_payload_eof = false;
            uint64_t bulk_pkts = 0;
            uint64_t bulk_errs = 0;

            while (running.load() && submitted > 0) {
                usbdevfs_urb *reaped = nullptr;
                if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                    if (errno == EINTR) continue;
                    if (errno == ENODEV || errno == EBADF) { device_gone = true; break; }
                    if (errno == EAGAIN) {
                        pollfd wait{fd, POLLOUT | POLLERR, 0};
                        poll(&wait, 1, 50);
                        if (running.load() && now_ns() - last_frame_ns > kWatchdogStallNs) {
                            UVC_LOGW("UVC BULK watchdog: no frames for >4.5s; restarting UVC stream");
                            stalled_restart = true;
                            break;
                        }
                    } else {
                        UVC_LOGW("REAPURBNDELAY BULK errno=%d", errno);
                        break;
                    }
                    continue;
                }
                if (!reaped) continue;
                if (reaped < urbs.data() || reaped >= urbs.data() + urbs.size()) continue;

                const int st = reaped->status;
                const int alen = reaped->actual_length;
                if (st == 0 || ((st == -EOVERFLOW || st == -EREMOTEIO) && alen > 0)) {
                    ++bulk_pkts;
                    if (bulk_pkts == 1 && alen >= 2) {
                        auto *p = static_cast<const uint8_t *>(reaped->buffer);
                        UVC_LOGI("UVC BULK first packet: len=%d hdr=%u bm=0x%02x", alen, p[0], p[1]);
                    }
                    const bool short_pkt = (alen < reaped->buffer_length);
                    process_bulk_chunk(static_cast<const uint8_t *>(reaped->buffer), size_t(std::max(0, alen)),
                                       short_pkt, max_payload, accum, last_fid);
                } else if (st == -ENODEV || st == -ESHUTDOWN) {
                    UVC_LOGI("UVC BULK device disconnected (status=%d)", st);
                    device_gone = true;
                    submitted--;
                    break;
                } else {
                    if (++bulk_errs <= 5) {
                        UVC_LOGW("UVC BULK URB status=%d actual=%d", st, alen);
                    }
                    if (st == -EPIPE) {
                        unsigned ep = bulk_alt.endpoint;
                        ioctl(fd, USBDEVFS_CLEAR_HALT, &ep);
                    }
                    bulk_payload_pos = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = false;
                }

                if (running.load()) {
                    reaped->status = 0;
                    reaped->actual_length = 0;
                    if (ioctl(fd, USBDEVFS_SUBMITURB, reaped) < 0) {
                        UVC_LOGW("Resubmit BULK URB failed errno=%d", errno);
                        submitted--;
                    }
                } else {
                    submitted--;
                }
            }
            for (int i = 0; i < kBulkUrbs; ++i) {
                ioctl(fd, USBDEVFS_DISCARDURB, &urbs[i]);
            }
            if (!drain_cancelled_urbs(fd, submitted)) {
                quarantine_unreaped(buffers, urbs);
            }
        }

        if (switched_iso_alt) {
            usbdevfs_setinterface reset_if{unsigned(cfg.vs_interface), 0};
            ioctl(fd, USBDEVFS_SETINTERFACE, &reset_if);
        }

        if (!running.load() || device_gone || !stalled_restart || ++watchdog_restarts > kMaxWatchdogRestarts) {
            break;
        }
        UVC_LOGW("UVC watchdog recovery attempt %d/%d", watchdog_restarts, kMaxWatchdogRestarts);
        close_hw_decoder();
        hw_dec_failed = false;
        std::this_thread::sleep_for(std::chrono::milliseconds(150));
        }

        close_hw_decoder();
        if (sws) { sws_freeContext(sws); sws = nullptr; }
        if (av_frame) { av_frame_free(&av_frame); }
        if (av_pkt) { av_packet_free(&av_pkt); }
        if (mjpeg_ctx) { avcodec_free_context(&mjpeg_ctx); }
    }
};

std::mutex g_uvc_mutex;
UvcSession *g_uvc_session = nullptr;

} // namespace

namespace {
void stop_uvc_locked() {
    auto *old = g_uvc_session;
    g_uvc_session = nullptr;
    if (old) {
        old->running.store(false);
        if (old->worker.joinable()) old->worker.join();
        delete old;
    }
}
}

void android_uvc_stop_all() {
    std::lock_guard<std::mutex> lock(g_uvc_mutex);
    stop_uvc_locked();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_startUvcCapture(JNIEnv *env, jclass, jint fd, jbyteArray rawDescriptors, jint targetHeight) {
    AndroidCallbackScope callback;
    if (!callback) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(g_uvc_mutex);
    stop_uvc_locked();
    if (fd < 0 || !rawDescriptors) return JNI_FALSE;
    jsize len = env->GetArrayLength(rawDescriptors);
    if (len <= 0) return JNI_FALSE;
    std::vector<uint8_t> desc(static_cast<size_t>(len));
    env->GetByteArrayRegion(rawDescriptors, 0, len, reinterpret_cast<jbyte *>(desc.data()));

    UvcConfig cfg = parse_uvc_descriptors(desc.data(), desc.size(), int(targetHeight));
    if (!cfg.valid) return JNI_FALSE;

    auto *sess = new UvcSession();
    sess->fd = fd;
    sess->cfg = cfg;
    sess->running.store(true);
    sess->worker = std::thread([sess]() { sess->run_loop(); });
    g_uvc_session = sess;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_stopUvcCapture(JNIEnv *, jclass) {
    android_uvc_stop_all();
}
