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
#include <sys/resource.h>
#include <pthread.h>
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
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#define UVC_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ObsUsbUvcNative", __VA_ARGS__)
#define UVC_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ObsUsbUvcNative", __VA_ARGS__)
#define UVC_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ObsUsbUvcNative", __VA_ARGS__)

namespace {

constexpr uint8_t USB_DT_INTERFACE = 0x04;
constexpr uint8_t USB_DT_ENDPOINT = 0x05;
constexpr uint8_t USB_DT_CS_INTERFACE = 0x24;
constexpr uint8_t USB_DT_SS_ENDPOINT_COMP = 0x30;
constexpr uint8_t USB_DT_SSP_ISOC_ENDPOINT_COMP = 0x31;
constexpr int kPrefFmtAutoSharedHub = 10;
std::atomic<int> g_uvc_bus_devices{1};
constexpr uint8_t USB_CLASS_VIDEO = 0x0E;
constexpr uint8_t UVC_SUBCLASS_VC = 0x01;
constexpr uint8_t UVC_SUBCLASS_VS = 0x02;
constexpr uint8_t VC_HEADER = 0x01;
constexpr uint8_t VC_INPUT_TERMINAL = 0x02;
constexpr uint8_t VC_PROCESSING_UNIT = 0x05;
constexpr uint16_t ITT_CAMERA = 0x0201;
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
constexpr uint8_t UVC_GET_MIN = 0x82;
constexpr uint8_t UVC_GET_MAX = 0x83;
constexpr uint8_t UVC_GET_RES = 0x84;
constexpr uint8_t UVC_GET_DEF = 0x87;
constexpr uint16_t VS_PROBE_CONTROL = 0x0100;
constexpr uint16_t VS_COMMIT_CONTROL = 0x0200;

// UVC Processing Unit (PU) control selectors
constexpr uint8_t PU_BRIGHTNESS_CONTROL = 0x02;
constexpr uint8_t PU_CONTRAST_CONTROL = 0x03;
constexpr uint8_t PU_GAIN_CONTROL = 0x04;
constexpr uint8_t PU_POWER_LINE_FREQUENCY_CONTROL = 0x05;
constexpr uint8_t PU_SATURATION_CONTROL = 0x07;
constexpr uint8_t PU_SHARPNESS_CONTROL = 0x08;
constexpr uint8_t PU_WHITE_BALANCE_TEMPERATURE_CONTROL = 0x0A;
constexpr uint8_t PU_WHITE_BALANCE_TEMPERATURE_AUTO_CONTROL = 0x0B;

// UVC Camera Terminal (CT) control selectors
constexpr uint8_t CT_AE_MODE_CONTROL = 0x02;
constexpr uint8_t CT_EXPOSURE_TIME_ABSOLUTE_CONTROL = 0x04;
constexpr uint8_t CT_FOCUS_ABSOLUTE_CONTROL = 0x06;
constexpr uint8_t CT_FOCUS_AUTO_CONTROL = 0x08;
constexpr uint8_t CT_ZOOM_ABSOLUTE_CONTROL = 0x0B;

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
    int vc_interface{-1};
    int vs_interface{-1};
    uint16_t bcd_uvc{0x0100};
    uint8_t pu_unit_id{0};
    uint8_t ct_unit_id{0};
    uint32_t pu_controls{0};
    uint32_t ct_controls{0};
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
    if (match_fourcc(guid, "YUY2") || match_fourcc(guid, "YUYV")) { out = UvcPixFmt::YUY2; return true; }
    if (match_fourcc(guid, "NV12")) { out = UvcPixFmt::NV12; return true; }
    if (match_fourcc(guid, "UYVY") || match_fourcc(guid, "HDYC")) { out = UvcPixFmt::UYVY; return true; }
    if (match_fourcc(guid, "I420") || match_fourcc(guid, "IYUV")) { out = UvcPixFmt::I420; return true; }
    if (match_fourcc(guid, "MJPG") || match_fourcc(guid, "mjpg")) { out = UvcPixFmt::MJPEG; return true; }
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

bool uvc_is_strict_header(const uint8_t *pkt, size_t len) {
#ifdef OBS_RUST_CORE
    return obs_rust_uvc_is_strict_header(pkt, len);
#else
    if (!pkt || len < 2) return false;
    const size_t hl = pkt[0];
    const uint8_t bm = pkt[1];
    if ((bm & 0x80u) == 0 || (bm & 0x30u) != 0) return false;
    const size_t expected = 2u + ((bm & 0x04u) ? 4u : 0u) + ((bm & 0x08u) ? 6u : 0u);
    return hl == expected && hl <= len;
#endif
}

size_t uvc_find_jpeg_eoi(const uint8_t *data, size_t len) {
#ifdef OBS_RUST_CORE
    return obs_rust_uvc_find_jpeg_eoi(data, len);
#else
    if (!data || len < 4 || data[0] != 0xFF || data[1] != 0xD8) return 0;
    size_t pos = 2;
    bool in_scan = false;
    while (pos + 1 < len) {
        if (data[pos] != 0xFF) return 0;
        while (pos < len && data[pos] == 0xFF) ++pos;
        if (pos >= len) return 0;
        const uint8_t marker = data[pos++];
        if (marker == 0x00 || marker == 0x01 || marker == 0xD8 || (marker >= 0xD0 && marker <= 0xD7)) continue;
        if (marker == 0xD9) return 0;
        if (pos + 2 > len) return 0;
        const size_t seg_len = (size_t(data[pos]) << 8) | size_t(data[pos + 1]);
        if (seg_len < 2 || pos + seg_len > len) return 0;
        pos += seg_len;
        if (marker == 0xDA) { in_scan = true; break; }
    }
    if (!in_scan) return 0;
    while (pos + 1 < len) {
        if (data[pos] != 0xFF) { ++pos; continue; }
        const uint8_t next = data[pos + 1];
        if (next == 0x00 || next == 0x01 || (next >= 0xD0 && next <= 0xD7)) { pos += 2; continue; }
        if (next == 0xFF) { ++pos; continue; }
        if (next == 0xD9) return pos + 2;
        if (next == 0xDA || next == 0xC4 || next == 0xDB || next == 0xDD
            || (next >= 0xE0 && next <= 0xEF) || next == 0xFE) {
            if (pos + 4 > len) return 0;
            const size_t seg_len = (size_t(data[pos + 2]) << 8) | size_t(data[pos + 3]);
            if (seg_len < 2 || pos + 2 + seg_len > len) return 0;
            pos += 2 + seg_len;
            continue;
        }
        pos += 2;
    }
    return 0;
#endif
}

bool chunk_might_complete_eoi(const std::vector<uint8_t> &accum, size_t prev_sz) {
    if (accum.size() < 2) return false;
    const size_t start = prev_sz > 0 ? (prev_sz - 1) : 0;
    const uint8_t *p = accum.data();
    const size_t limit = accum.size() - 1;
    for (size_t i = start; i < limit; ++i) {
        if (p[i] == 0xFF && p[i + 1] == 0xD9) return true;
    }
    return false;
}

UvcConfig parse_uvc_descriptors(const uint8_t *desc, size_t len, int target_height, int target_fps, int prefer_fmt) {
    UvcConfig cfg{};
#ifdef OBS_RUST_CORE
    ObsRustUvcFrame rframes[128]{};
    ObsRustUvcAlt ralts[64]{};
    const ObsRustUvcParseResult r = obs_rust_uvc_parse_descriptors(
        desc, len, target_height, target_fps, prefer_fmt, rframes, 128, ralts, 64);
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
    cfg.vc_interface = r.vc_interface;
    cfg.vs_interface = r.vs_interface;
    cfg.bcd_uvc = r.bcd_uvc;
    cfg.pu_unit_id = r.pu_unit_id;
    cfg.ct_unit_id = r.ct_unit_id;
    cfg.pu_controls = r.pu_controls;
    cfg.ct_controls = r.ct_controls;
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
    UVC_LOGI("Parsed UVC (rust) bcd=0x%04x vc=%d vs=%d pu=%u(0x%x) ct=%u(0x%x) clk=%u frames=%zu alts=%zu chosen fmt=%u(%s) frame=%u (%ux%u interval=%u fps=%.1f)",
             cfg.bcd_uvc, cfg.vc_interface, cfg.vs_interface, cfg.pu_unit_id, cfg.pu_controls,
             cfg.ct_unit_id, cfg.ct_controls, cfg.clock_frequency,
             cfg.all_frames.size(), cfg.alts.size(),
             cfg.frame.format_index, pix_fmt_name(cfg.frame.pix_fmt),
             cfg.frame.frame_index, cfg.frame.width, cfg.frame.height, cfg.frame.frame_interval,
             10000000.0 / std::max<uint32_t>(cfg.frame.frame_interval, 1));
    return cfg;
#else
    struct VsCandidate {
        int if_num{-1};
        uint64_t max_pixels{0};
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
            if (in_vc && cfg.vc_interface < 0) cfg.vc_interface = int(if_num);
            if (cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VS) {
                in_vs = true;
                if (cur_vs_if != int(if_num)) cur_fmt_idx = 0;
                cur_vs_if = int(if_num);
                cur_alt = alt_num;
                candidates[cur_vs_if].if_num = cur_vs_if;
            } else {
                in_vs = false;
                cur_vs_if = -1;
            }
        } else if (in_vc && bType == USB_DT_CS_INTERFACE && bLen >= 5) {
            uint8_t st = desc[pos + 2];
            if (st == VC_HEADER) {
                cfg.bcd_uvc = rd16(desc + pos + 3);
                if (bLen >= 12) cfg.clock_frequency = rd32(desc + pos + 7);
            } else if (st == VC_INPUT_TERMINAL && bLen >= 15 && cfg.ct_unit_id == 0 && rd16(desc + pos + 4) == ITT_CAMERA) {
                cfg.ct_unit_id = desc[pos + 3];
                uint8_t csz = desc[pos + 14];
                for (uint8_t i = 0; i < std::min<uint8_t>(csz, 4) && 15 + i < bLen; ++i)
                    cfg.ct_controls |= uint32_t(desc[pos + 15 + i]) << (i * 8);
            } else if (st == VC_PROCESSING_UNIT && bLen >= 8 && cfg.pu_unit_id == 0) {
                cfg.pu_unit_id = desc[pos + 3];
                uint8_t csz = desc[pos + 7];
                for (uint8_t i = 0; i < std::min<uint8_t>(csz, 4) && 8 + i < bLen; ++i)
                    cfg.pu_controls |= uint32_t(desc[pos + 8 + i]) << (i * 8);
            }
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
                if (f.frame_interval == 0) f.frame_interval = (target_fps >= 50) ? 166666u : 333333u;
                if (subtype != VS_FRAME_H264)
                    f.frame_interval = android_uvc::select_frame_interval(desc + pos, bLen, frame_based,
                                                                           f.frame_interval, target_fps);
                if (f.width >= 320 && f.height >= 240 && f.width <= 3840 && f.height <= 2160) {
                    candidates[cur_vs_if].frames.push_back(f);
                    candidates[cur_vs_if].max_pixels = std::max(candidates[cur_vs_if].max_pixels, uint64_t(f.width) * f.height);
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
                if (endpoint.is_iso && rd16(desc + pos + 4) > 0) {
                    endpoint.max_packet_size = rd16(desc + pos + 4);
                }
            }
        } else if (in_vs && cur_vs_if >= 0 && bType == USB_DT_SSP_ISOC_ENDPOINT_COMP && bLen >= 8) {
            auto &alts = candidates[cur_vs_if].alts;
            if (!alts.empty()) {
                auto &endpoint = alts.back();
                endpoint.is_superspeed = true;
                if (endpoint.is_iso && rd32(desc + pos + 4) > 0) {
                    endpoint.max_packet_size = rd32(desc + pos + 4);
                }
            }
        }
        pos += bLen;
    }

    const VsCandidate *chosen_vs = nullptr;
    for (const auto &kv : candidates) {
        if (!kv.second.frames.empty() && !kv.second.alts.empty()) {
            if (!chosen_vs || kv.second.max_pixels > chosen_vs->max_pixels ||
                (kv.second.max_pixels == chosen_vs->max_pixels && kv.second.frames.size() > chosen_vs->frames.size())) {
                chosen_vs = &kv.second;
            }
        }
    }
    if (!chosen_vs) {
        UVC_LOGW("parse_uvc_descriptors incomplete: candidates=%zu", candidates.size());
        return cfg;
    }
    cfg.vs_interface = chosen_vs->if_num;
    cfg.all_frames = chosen_vs->frames;
    cfg.alts = chosen_vs->alts;

    long long tgt_h = (target_height >= 240 && target_height <= 2160) ? target_height : 720;
    long long tgt_w = (tgt_h == 480) ? 640 : (tgt_h == 720) ? 1280 : (tgt_h == 1080) ? 1920 : (tgt_h == 1440) ? 2560 : (tgt_h == 2160) ? 3840 : (tgt_h * 16 / 9);
    uint64_t capacity = 0;
    for (const auto &alt : cfg.alts) {
        uint64_t alt_cap = alt.is_iso
            ? uint64_t(alt.max_packet_size) * (alt.max_packet_size >= 1024 ? 8000ULL : 1000ULL)
            : ((alt.is_superspeed || alt.raw_packet_size >= 1024) ? 400000000ULL : 28000000ULL);
        capacity = std::max(capacity, alt_cap);
    }

    auto score_frame = [&](const UvcFrameDesc &f) -> long long {
        long long diff = std::llabs(long(f.width) * f.height - tgt_w * tgt_h);
        long long aspect = tgt_h >= 720
            ? std::llabs(long(f.width) * 9LL - long(f.height) * 16LL) * 400LL
            : std::llabs(long(f.width) * 3LL - long(f.height) * 4LL) * 100LL;
        long long over_cap = (tgt_h <= 1080 && (f.width > 1920 || f.height > 1080)) ? 50000000000LL
                           : (tgt_h <= 1440 && (f.width > 2560 || f.height > 1440)) ? 50000000000LL : 0;
        long long fmt_bonus = 0;
        if (prefer_fmt == 1) fmt_bonus = (f.pix_fmt == UvcPixFmt::MJPEG) ? 0 : 50000000LL;
        else if (prefer_fmt == 2) fmt_bonus = (f.pix_fmt == UvcPixFmt::YUY2) ? 0 : (f.pix_fmt == UvcPixFmt::UYVY) ? 5000 : (!is_compressed_fmt(f.pix_fmt) ? 15000 : 50000000LL);
        else if (prefer_fmt == 3) fmt_bonus = (f.pix_fmt == UvcPixFmt::NV12) ? 0 : (f.pix_fmt == UvcPixFmt::I420) ? 10000 : 50000000LL;
        else if (prefer_fmt == 4) fmt_bonus = (f.pix_fmt == UvcPixFmt::H264 || f.pix_fmt == UvcPixFmt::HEVC) ? 0 : 50000000LL;
        else if (prefer_fmt == kPrefFmtAutoSharedHub) {
            switch (f.pix_fmt) {
            case UvcPixFmt::MJPEG: fmt_bonus = 0; break;
            case UvcPixFmt::HEVC:  fmt_bonus = 5000; break;
            case UvcPixFmt::H264:  fmt_bonus = 10000; break;
            case UvcPixFmt::NV12:  fmt_bonus = 100000000LL; break;
            case UvcPixFmt::I420:  fmt_bonus = 100020000LL; break;
            case UvcPixFmt::YUY2:  fmt_bonus = 100030000LL; break;
            case UvcPixFmt::UYVY:  fmt_bonus = 100035000LL; break;
            }
        } else {
            switch (f.pix_fmt) {
            case UvcPixFmt::NV12:  fmt_bonus = 0; break;
            case UvcPixFmt::I420:  fmt_bonus = 20000; break;
            case UvcPixFmt::YUY2:  fmt_bonus = 30000; break;
            case UvcPixFmt::UYVY:  fmt_bonus = 35000; break;
            case UvcPixFmt::HEVC:  fmt_bonus = 45000; break;
            case UvcPixFmt::H264:  fmt_bonus = 48000; break;
            case UvcPixFmt::MJPEG: fmt_bonus = 60000; break;
            }
        }
        if (!is_compressed_fmt(f.pix_fmt)) {
            uint64_t bytes_per_frame = expected_uncompressed_bytes(f);
            uint64_t required = bytes_per_frame * 10000000ULL / std::max<uint32_t>(f.frame_interval, 1);
            if (required > capacity * 9 / 10) fmt_bonus += 1000000000000LL;
        }
        return diff + aspect + over_cap + fmt_bonus + android_uvc::low_frame_rate_penalty(f.frame_interval, target_fps);
    };
    cfg.frame = *std::min_element(cfg.all_frames.begin(), cfg.all_frames.end(),
                                  [&](const UvcFrameDesc &a, const UvcFrameDesc &b) { return score_frame(a) < score_frame(b); });

    std::sort(cfg.alts.begin(), cfg.alts.end(), [](const UvcAltSetting &a, const UvcAltSetting &b) {
        if (a.is_iso != b.is_iso) return a.is_iso;
        return a.max_packet_size < b.max_packet_size;
    });
    cfg.valid = true;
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
    ctrl.timeout = 800;
    ctrl.data = buf;
    return ioctl(fd, USBDEVFS_CONTROL, &ctrl) >= 0;
}

struct QueuedFrame {
    std::vector<uint8_t> data;
    uint64_t ts{0};
};

struct UvcSession {
    std::string session_key;
    std::atomic<bool> running{false};
    std::thread worker;
    std::thread dec_worker;
    int fd{-1};
    UvcConfig cfg{};
    std::mutex ctrl_mutex;

    // Async decode handoff (decouples CPU MJPEG decode from USB ISO URB reaping)
    std::mutex dec_mutex;
    std::condition_variable dec_cv;
    std::vector<uint8_t> pending_buf;
    std::vector<uint8_t> spare_buf;
    std::deque<QueuedFrame> interframe_q;
    uint64_t pending_ts{0};
    bool pending_ready{false};
    bool decode_stop{false};
    std::atomic<uint64_t> dec_drops{0};

    // Decoder state (owned exclusively by dec_worker)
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

    // Telemetry & timing
    std::atomic<uint64_t> decoded_frames{0};
    std::atomic<uint64_t> iso_pkt_errors{0};
    std::atomic<uint64_t> last_frame_ns{0};
    std::atomic<double> measured_fps{0.0};
    uint64_t short_frames_logged{0};
    uint64_t fps_window_start_ns{0};
    uint64_t fps_window_frames{0};
    uint64_t last_stats_log_ns{0};
    uint64_t frame_timestamp{};
    bool frame_has_pts{false};
    uint32_t frame_pts{0};
    bool same_batch_hint{false};
    bool iso_frame_corrupted{false};
    AndroidUvcClock clock;
#ifdef OBS_RUST_CORE
    ObsRustUvcSmoother ts_smoother{};
#endif

    // Status string (protected by status_mutex)
    std::mutex status_mutex;
    std::string status_text;

    // UVC Bulk payload framing state (USB UVC 1.1/1.5 spec §2.4.3.2)
    size_t bulk_payload_pos{0};
    bool bulk_payload_err{false};
    bool bulk_payload_eof{false};
    bool bulk_mjpeg_locked{false};
    uint64_t bulk_short_eofs_ignored{0};

    void set_status(const std::string &s) {
        std::lock_guard<std::mutex> lk(status_mutex);
        status_text = s;
    }

    std::string get_status() {
        std::lock_guard<std::mutex> lk(status_mutex);
        return status_text;
    }

    size_t max_frame_limit() const {
        size_t expected = expected_uncompressed_bytes(cfg.frame);
        return std::max<size_t>(16 * 1024 * 1024, expected * 2);
    }

    // ---- UVC Hardware Controls (Processing Unit & Camera Terminal) ----
    bool set_ctrl_u8(uint8_t unit_id, uint8_t cs, uint8_t val) {
        if (unit_id == 0 || cfg.vc_interface < 0 || fd < 0) return false;
        uint16_t wval = uint16_t(cs) << 8;
        uint16_t widx = (uint16_t(unit_id) << 8) | uint16_t(cfg.vc_interface & 0xFF);
        return uvc_ctrl(fd, 0x21, UVC_SET_CUR, wval, widx, &val, 1);
    }

    bool set_ctrl_norm_i16(uint8_t unit_id, uint8_t cs, int norm, bool signed_range) {
        if (unit_id == 0 || cfg.vc_interface < 0 || fd < 0) return false;
        uint16_t wval = uint16_t(cs) << 8;
        uint16_t widx = (uint16_t(unit_id) << 8) | uint16_t(cfg.vc_interface & 0xFF);
        uint8_t bmin[2]{}, bmax[2]{}, bdef[2]{};
        if (!uvc_ctrl(fd, 0xA1, UVC_GET_MIN, wval, widx, bmin, 2)) return false;
        if (!uvc_ctrl(fd, 0xA1, UVC_GET_MAX, wval, widx, bmax, 2)) return false;
        const bool has_def = uvc_ctrl(fd, 0xA1, UVC_GET_DEF, wval, widx, bdef, 2);

        int32_t mn = signed_range ? int16_t(rd16(bmin)) : int32_t(rd16(bmin));
        int32_t mx = signed_range ? int16_t(rd16(bmax)) : int32_t(rd16(bmax));
        if (mx <= mn) return false;
        int32_t def_v = has_def ? (signed_range ? int16_t(rd16(bdef)) : int32_t(rd16(bdef))) : ((mn + mx) / 2);

        int32_t target = def_v;
        if (signed_range) {
            // norm in [-100..100], 0 maps to hardware default
            const int n = std::clamp(norm, -100, 100);
            if (n < 0) target = def_v + int32_t((int64_t(def_v - mn) * n) / 100);
            else if (n > 0) target = def_v + int32_t((int64_t(mx - def_v) * n) / 100);
        } else {
            // norm in [0..100]
            const int n = std::clamp(norm, 0, 100);
            target = mn + int32_t((int64_t(mx - mn) * n) / 100);
        }
        target = std::clamp(target, mn, mx);
        uint8_t out[2]{};
        wr16(out, uint16_t(target & 0xFFFF));
        return uvc_ctrl(fd, 0x21, UVC_SET_CUR, wval, widx, out, 2);
    }

    void apply_controls(const AndroidUvcControls &c) {
        std::lock_guard<std::mutex> lk(ctrl_mutex);
        if (!running.load() || fd < 0 || cfg.vc_interface < 0) return;

        // Power-line anti-flicker (50/60 Hz) can be applied independently even when custom image controls are off
        if (c.power_line >= 0 && cfg.pu_unit_id > 0 && (cfg.pu_controls & (1u << 10))) {
            set_ctrl_u8(cfg.pu_unit_id, PU_POWER_LINE_FREQUENCY_CONTROL, uint8_t(std::clamp(c.power_line, 0, 2)));
        }
        if (!c.enabled) return;

        if (cfg.pu_unit_id > 0) {
            // Brightness (bit 0, signed -100..100 around default)
            if (cfg.pu_controls & (1u << 0))
                set_ctrl_norm_i16(cfg.pu_unit_id, PU_BRIGHTNESS_CONTROL, c.brightness, true);
            // Contrast (bit 1, mapped around default with -100..100)
            if (cfg.pu_controls & (1u << 1))
                set_ctrl_norm_i16(cfg.pu_unit_id, PU_CONTRAST_CONTROL, c.contrast, true);
            // Saturation (bit 3)
            if (cfg.pu_controls & (1u << 3))
                set_ctrl_norm_i16(cfg.pu_unit_id, PU_SATURATION_CONTROL, c.saturation, true);
            // Sharpness (bit 4)
            if (cfg.pu_controls & (1u << 4))
                set_ctrl_norm_i16(cfg.pu_unit_id, PU_SHARPNESS_CONTROL, c.sharpness, true);
            // Gain (bit 9, unsigned 0..100 if >= 0)
            if (c.gain >= 0 && (cfg.pu_controls & (1u << 9)))
                set_ctrl_norm_i16(cfg.pu_unit_id, PU_GAIN_CONTROL, c.gain, false);
            // White Balance Auto (bit 12) + Manual Kelvin Temperature (bit 6)
            if (cfg.pu_controls & (1u << 12)) {
                set_ctrl_u8(cfg.pu_unit_id, PU_WHITE_BALANCE_TEMPERATURE_AUTO_CONTROL, c.wb_auto ? 1 : 0);
            }
            if (!c.wb_auto && (cfg.pu_controls & (1u << 6))) {
                uint16_t wval = uint16_t(PU_WHITE_BALANCE_TEMPERATURE_CONTROL) << 8;
                uint16_t widx = (uint16_t(cfg.pu_unit_id) << 8) | uint16_t(cfg.vc_interface & 0xFF);
                uint8_t bmin[2]{}, bmax[2]{};
                int32_t mn = 2800, mx = 6500;
                if (uvc_ctrl(fd, 0xA1, UVC_GET_MIN, wval, widx, bmin, 2)) mn = rd16(bmin);
                if (uvc_ctrl(fd, 0xA1, UVC_GET_MAX, wval, widx, bmax, 2)) mx = rd16(bmax);
                uint8_t out[2]{};
                wr16(out, uint16_t(std::clamp(c.wb_temp, mn, mx)));
                uvc_ctrl(fd, 0x21, UVC_SET_CUR, wval, widx, out, 2);
            }
        }

        if (cfg.ct_unit_id > 0) {
            // Auto Exposure Mode (bit 1) + Exposure Time Absolute (bit 3)
            if (cfg.ct_controls & (1u << 1)) {
                uint16_t wval = uint16_t(CT_AE_MODE_CONTROL) << 8;
                uint16_t widx = (uint16_t(cfg.ct_unit_id) << 8) | uint16_t(cfg.vc_interface & 0xFF);
                uint8_t modes = 0x0A; // default fallback: Aperture Priority + Auto
                uvc_ctrl(fd, 0xA1, UVC_GET_RES, wval, widx, &modes, 1);
                uint8_t target_mode = c.exp_auto
                    ? ((modes & 0x08) ? 0x08 : (modes & 0x02) ? 0x02 : 0x08)
                    : ((modes & 0x01) ? 0x01 : 0x01);
                set_ctrl_u8(cfg.ct_unit_id, CT_AE_MODE_CONTROL, target_mode);
            }
            if (!c.exp_auto && (cfg.ct_controls & (1u << 3))) {
                uint16_t wval = uint16_t(CT_EXPOSURE_TIME_ABSOLUTE_CONTROL) << 8;
                uint16_t widx = (uint16_t(cfg.ct_unit_id) << 8) | uint16_t(cfg.vc_interface & 0xFF);
                uint8_t bmin[4]{}, bmax[4]{};
                if (uvc_ctrl(fd, 0xA1, UVC_GET_MIN, wval, widx, bmin, 4) &&
                    uvc_ctrl(fd, 0xA1, UVC_GET_MAX, wval, widx, bmax, 4)) {
                    uint32_t mn = std::max<uint32_t>(1, rd32(bmin));
                    uint32_t mx = std::max<uint32_t>(mn + 1, std::min<uint32_t>(rd32(bmax), 2500u));
                    // Logarithmic curve for smooth perceptual shutter response across [mn..mx]
                    const double frac = std::clamp(c.exp_abs, 1, 100) / 100.0;
                    const double val = double(mn) * std::pow(double(mx) / double(mn), frac);
                    uint8_t out[4]{};
                    wr32(out, uint32_t(std::clamp<double>(val, double(mn), double(mx))));
                    uvc_ctrl(fd, 0x21, UVC_SET_CUR, wval, widx, out, 4);
                }
            }
            // Focus Auto (bit 17) + Focus Absolute (bit 5)
            if (cfg.ct_controls & (1u << 17)) {
                set_ctrl_u8(cfg.ct_unit_id, CT_FOCUS_AUTO_CONTROL, c.focus_auto ? 1 : 0);
            }
            if (!c.focus_auto && (cfg.ct_controls & (1u << 5))) {
                set_ctrl_norm_i16(cfg.ct_unit_id, CT_FOCUS_ABSOLUTE_CONTROL, c.focus_abs, false);
            }
            // Zoom Absolute (bit 9)
            if (cfg.ct_controls & (1u << 9)) {
                set_ctrl_norm_i16(cfg.ct_unit_id, CT_ZOOM_ABSOLUTE_CONTROL, c.zoom_abs, false);
            }
        }
    }

    void note_delivered_frame() {
        const uint64_t now = now_ns();
        if (!fps_window_start_ns) fps_window_start_ns = now;
        ++fps_window_frames;
        const uint64_t elapsed = now - fps_window_start_ns;
        if (elapsed < 2000000000ULL) return;
        const double fps = double(fps_window_frames) * 1000000000.0 / double(elapsed);
        measured_fps.store(fps, std::memory_order_relaxed);
        char sbuf[128];
        std::snprintf(sbuf, sizeof(sbuf), "Activa · %s %ux%u @ %.1f fps",
                      pix_fmt_name(cfg.frame.pix_fmt), cfg.frame.width, cfg.frame.height, fps);
        set_status(sbuf);

        // Throttle logcat stats to once every 30s (instead of every 2s) to avoid logcat spam
        if (last_stats_log_ns == 0 || (now - last_stats_log_ns) >= 30000000000ULL) {
            last_stats_log_ns = now;
#ifdef OBS_RUST_CORE
            const uint64_t eff_hz = cfg.clock_frequency >= 1000 ? uint64_t(cfg.clock_frequency) : ts_smoother.pts_clock_hz_ema;
            UVC_LOGI("UVC [%s] %.1f fps mode=%s %ux%u jitter=%.2fms realign(d=%llu g=%llu dr=%llu) drops=%llu dec_drops=%llu iso_errs=%llu pts_hz=%llu",
                     session_key.c_str(), fps, pix_fmt_name(cfg.frame.pix_fmt),
                     cfg.frame.width, cfg.frame.height,
                     double(ts_smoother.jitter_ema_ns) / 1e6,
                     (unsigned long long)ts_smoother.realign_discontinuity,
                     (unsigned long long)ts_smoother.realign_gap,
                     (unsigned long long)ts_smoother.realign_drift,
                     (unsigned long long)ts_smoother.lead_budget_drops,
                     (unsigned long long)dec_drops.load(std::memory_order_relaxed),
                     (unsigned long long)iso_pkt_errors.load(std::memory_order_relaxed),
                     (unsigned long long)eff_hz);
#else
            UVC_LOGI("UVC [%s] %.1f fps mode=%s %ux%u iso_errs=%llu",
                     session_key.c_str(), fps, pix_fmt_name(cfg.frame.pix_fmt),
                     cfg.frame.width, cfg.frame.height,
                     (unsigned long long)iso_pkt_errors.load(std::memory_order_relaxed));
#endif
        }
        fps_window_start_ns = now;
        fps_window_frames = 0;
    }

    void deliver_nv12(const uint8_t *nv12, int w, int h, uint64_t ts) {
        last_frame_ns.store(now_ns(), std::memory_order_relaxed);
        android_uvc_deliver_nv12(session_key.c_str(), nv12, nv12 + size_t(w) * h,
                                 uint32_t(w), uint32_t(w), uint32_t(h), ts, false, h >= 720);
        note_delivered_frame();
        const uint64_t n = decoded_frames.fetch_add(1, std::memory_order_relaxed) + 1;
        if (n == 1) {
            UVC_LOGI("UVC [%s] first direct NV12 frame (%dx%d)", session_key.c_str(), w, h);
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
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7F420888);
        AMediaFormat_setInt32(fmt, "low-latency", 1);
        media_status_t st = AMediaCodec_configure(hw_dec, fmt, nullptr, nullptr, 0);
        if (st != AMEDIA_OK) {
            AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, 21);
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
        const int w = f->width, h = f->height;
        if (w <= 0 || h <= 0) return;
        last_frame_ns.store(now_ns(), std::memory_order_relaxed);

        // Accurate colorimetry:
        // - Standard JFIF MJPEG (YUVJ422P/YUVJ420P) uses BT.601 full-range unless BT.709 is explicitly signaled.
        // - H.264/HEVC SW (YUV420P) uses partial range (MPEG) unless JPEG range is explicitly signaled.
        const bool is_jpeg_fmt =
            (f->format == AV_PIX_FMT_YUVJ420P || f->format == AV_PIX_FMT_YUVJ422P || f->format == AV_PIX_FMT_YUVJ444P);
        const bool full_range = (f->color_range == AVCOL_RANGE_JPEG) || (is_jpeg_fmt && f->color_range != AVCOL_RANGE_MPEG);
        bool bt709 = false;
        if (f->colorspace == AVCOL_SPC_BT709) {
            bt709 = true;
        } else if (f->colorspace == AVCOL_SPC_BT470BG || f->colorspace == AVCOL_SPC_SMPTE170M) {
            bt709 = false;
        } else {
            bt709 = !is_jpeg_fmt && (h >= 720);
        }

        if (f->format == AV_PIX_FMT_YUV420P || f->format == AV_PIX_FMT_YUVJ420P) {
            android_uvc_deliver_i420(session_key.c_str(), f->data[0], f->data[1], f->data[2],
                                     uint32_t(f->linesize[0]), uint32_t(f->linesize[1]),
                                     uint32_t(f->linesize[2]), uint32_t(w), uint32_t(h), ts, full_range, bt709);
            note_delivered_frame();
        } else if (f->format == AV_PIX_FMT_YUV422P || f->format == AV_PIX_FMT_YUVJ422P) {
            android_uvc_deliver_i422(session_key.c_str(), f->data[0], f->data[1], f->data[2],
                                     uint32_t(f->linesize[0]), uint32_t(f->linesize[1]),
                                     uint32_t(f->linesize[2]), uint32_t(w), uint32_t(h), ts, full_range, bt709);
            note_delivered_frame();
        } else if (f->format == AV_PIX_FMT_NV12) {
            android_uvc_deliver_nv12(session_key.c_str(), f->data[0], f->data[1], uint32_t(f->linesize[0]),
                                     uint32_t(w), uint32_t(h), ts, full_range, bt709);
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
                android_uvc_deliver_i420(session_key.c_str(), dst[0], dst[1], dst[2],
                                         uint32_t(w), uint32_t(w / 2), uint32_t(w / 2),
                                         uint32_t(w), uint32_t(h), ts, full_range, bt709);
                note_delivered_frame();
            }
        }
        const uint64_t n = decoded_frames.fetch_add(1, std::memory_order_relaxed) + 1;
        if (n == 1) {
            UVC_LOGI("UVC [%s] first %s frame delivered (%dx%d fmt=%d full=%d bt709=%d)",
                     session_key.c_str(), pix_fmt_name(cfg.frame.pix_fmt), w, h, f->format,
                     full_range ? 1 : 0, bt709 ? 1 : 0);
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
                    const bool bt709 = hw_height >= 720;
                    if (is_planar && avail >= size_t(stride) * slice * 3 / 2) {
                        const uint8_t *y = base + size_t(hw_crop_top) * stride + hw_crop_left;
                        const int cs = stride / 2;
                        const int ch = slice / 2;
                        const uint8_t *u = base + size_t(stride) * slice + size_t(hw_crop_top / 2) * cs + (hw_crop_left / 2);
                        const uint8_t *v = base + size_t(stride) * slice + size_t(cs) * ch + size_t(hw_crop_top / 2) * cs + (hw_crop_left / 2);
                        last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                        android_uvc_deliver_i420(session_key.c_str(), y, u, v, uint32_t(stride), uint32_t(cs), uint32_t(cs),
                                                 uint32_t(hw_width), uint32_t(hw_height), out_ts, false, bt709);
                        note_delivered_frame();
                        decoded_frames.fetch_add(1, std::memory_order_relaxed);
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
                                last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                                android_uvc_deliver_nv12(session_key.c_str(), nv12_buf.data(), nv12_buf.data() + y_bytes,
                                                         uint32_t(hw_width), uint32_t(hw_width), uint32_t(hw_height), out_ts, false, bt709);
                                note_delivered_frame();
                                decoded_frames.fetch_add(1, std::memory_order_relaxed);
                            }
                        } else {
                            last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                            android_uvc_deliver_nv12(session_key.c_str(), base, base + size_t(stride) * slice,
                                                     uint32_t(stride), uint32_t(hw_width), uint32_t(hw_height), out_ts, false, bt709);
                            note_delivered_frame();
                            decoded_frames.fetch_add(1, std::memory_order_relaxed);
                        }
#else
                        const uint8_t *y = base + size_t(hw_crop_top) * stride + hw_crop_left;
                        const uint8_t *uv = base + size_t(stride) * slice + size_t(hw_crop_top / 2) * stride + (hw_crop_left & ~1);
                        last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                        android_uvc_deliver_nv12(session_key.c_str(), y, uv, uint32_t(stride), uint32_t(hw_width), uint32_t(hw_height), out_ts, false, bt709);
                        note_delivered_frame();
                        decoded_frames.fetch_add(1, std::memory_order_relaxed);
#endif
                    }
                }
                AMediaCodec_releaseOutputBuffer(hw_dec, size_t(out_idx), false);
            }
            if (!got_output && ++hw_no_output_streak > 45) {
                UVC_LOGW("UVC HW %s MediaCodec stalled; failing over to FFmpeg SW", is_hevc ? "HEVC" : "H264");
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
            sw_dec_ctx->thread_count = 2;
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

    // Runs exclusively on dec_worker ("OBS-UvcDec", nice 0) so CPU MJPEG decoding and 4MB frame copies
    // never stall USB ISO/Bulk URB reaping.
    void decode_frame_payload(const std::vector<uint8_t> &frame_data, uint64_t ts) {
        if (frame_data.size() < 16) return;
        if (cfg.frame.pix_fmt == UvcPixFmt::YUY2) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                android_uvc_deliver_yuy2(session_key.c_str(), frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
                note_delivered_frame();
                if (decoded_frames.fetch_add(1, std::memory_order_relaxed) == 0) {
                    UVC_LOGI("UVC [%s] first YUY2 frame (%ux%u)", session_key.c_str(), cfg.frame.width, cfg.frame.height);
                }
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short YUY2 frame: got=%zu expected=%zu", frame_data.size(), expected);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::UYVY) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                android_uvc_deliver_uyvy(session_key.c_str(), frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
                note_delivered_frame();
                decoded_frames.fetch_add(1, std::memory_order_relaxed);
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short UYVY frame: got=%zu expected=%zu", frame_data.size(), expected);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::NV12) {
            size_t expected = size_t(cfg.frame.width) * cfg.frame.height * 3 / 2;
            if (frame_data.size() >= expected) {
                deliver_nv12(frame_data.data(), cfg.frame.width, cfg.frame.height, ts);
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short NV12 frame: got=%zu expected=%zu", frame_data.size(), expected);
            }
            return;
        }
        if (cfg.frame.pix_fmt == UvcPixFmt::I420) {
            const size_t y_bytes = size_t(cfg.frame.width) * cfg.frame.height;
            const size_t uv_bytes = y_bytes / 4;
            const size_t expected = y_bytes + uv_bytes * 2;
            if (frame_data.size() >= expected) {
                last_frame_ns.store(now_ns(), std::memory_order_relaxed);
                android_uvc_deliver_i420(session_key.c_str(), frame_data.data(),
                                         frame_data.data() + y_bytes,
                                         frame_data.data() + y_bytes + uv_bytes,
                                         cfg.frame.width, cfg.frame.width / 2, cfg.frame.width / 2,
                                         cfg.frame.width, cfg.frame.height, ts, false, cfg.frame.height >= 720);
                note_delivered_frame();
                decoded_frames.fetch_add(1, std::memory_order_relaxed);
            } else if (++short_frames_logged <= 5) {
                UVC_LOGW("UVC short I420 frame: got=%zu expected=%zu", frame_data.size(), expected);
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
            mjpeg_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
            mjpeg_ctx->thread_count = 1; // FFmpeg mjpeg does not support slice threading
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

    void decode_loop() {
        pthread_setname_np(pthread_self(), "OBS-UvcDec");
        setpriority(PRIO_PROCESS, 0, 0); // Normal CPU priority (never inherit UI nice -10)
        std::vector<uint8_t> work_buf;
        for (;;) {
            uint64_t ts = 0;
            bool got_frame = false;
            {
                std::unique_lock<std::mutex> lk(dec_mutex);
                dec_cv.wait(lk, [&]() { return decode_stop || pending_ready || !interframe_q.empty(); });
                if (decode_stop && !pending_ready && interframe_q.empty()) break;
                if (!interframe_q.empty()) {
                    work_buf.swap(interframe_q.front().data);
                    ts = interframe_q.front().ts;
                    interframe_q.pop_front();
                    got_frame = true;
                } else if (pending_ready) {
                    work_buf.swap(pending_buf);
                    ts = pending_ts;
                    pending_ready = false;
                    got_frame = true;
                }
            }
            if (got_frame && running.load()) {
                decode_frame_payload(work_buf, ts);
                // Recycle buffer capacity back to USB thread to eliminate per-frame malloc/free
                work_buf.clear();
                std::lock_guard<std::mutex> lk(dec_mutex);
                if (spare_buf.capacity() < work_buf.capacity()) {
                    spare_buf.swap(work_buf);
                }
            }
        }
        close_hw_decoder();
        if (sws) { sws_freeContext(sws); sws = nullptr; }
        if (av_frame) av_frame_free(&av_frame);
        if (av_pkt) av_packet_free(&av_pkt);
        if (mjpeg_ctx) avcodec_free_context(&mjpeg_ctx);
    }

    // Called on USB reap thread: runs fast timestamp smoothing (<50ns) and hands off buffer to dec_worker (<5us).
    void submit_frame_async(std::vector<uint8_t> &accum) {
        if (accum.size() < 16) { accum.clear(); return; }
        const uint64_t arrival_ns = now_ns();
        last_frame_ns.store(arrival_ns, std::memory_order_relaxed);
        const bool had_pts = frame_has_pts;
        const uint32_t dev_pts = frame_pts;
        const bool batch_hint = same_batch_hint;
        frame_has_pts = false;

        const bool is_interframe = (cfg.frame.pix_fmt == UvcPixFmt::H264 || cfg.frame.pix_fmt == UvcPixFmt::HEVC);
#ifdef OBS_RUST_CORE
        bool drop_excess = false;
        uint64_t ts = obs_rust_uvc_smoother_step(
            &ts_smoother, arrival_ns, had_pts, dev_pts, cfg.clock_frequency, batch_hint, true,
            is_interframe ? nullptr : &drop_excess);
        if (!is_interframe && drop_excess) {
            accum.clear();
            return;
        }
#else
        uint64_t ts = frame_timestamp ? frame_timestamp : arrival_ns;
#endif
        {
            std::lock_guard<std::mutex> lk(dec_mutex);
            if (is_interframe) {
                if (interframe_q.size() >= 4) {
                    interframe_q.pop_front();
                    dec_drops.fetch_add(1, std::memory_order_relaxed);
                }
                QueuedFrame qf{};
                qf.data.swap(accum);
                qf.ts = ts;
                interframe_q.push_back(std::move(qf));
                if (spare_buf.capacity() > accum.capacity()) accum.swap(spare_buf);
                accum.clear();
            } else {
                if (pending_ready) {
                    dec_drops.fetch_add(1, std::memory_order_relaxed);
                }
                pending_buf.swap(accum);
                pending_ts = ts;
                pending_ready = true;
                if (spare_buf.capacity() > accum.capacity()) accum.swap(spare_buf);
                accum.clear();
            }
        }
        dec_cv.notify_one();
    }

    void process_iso_payload(const uint8_t *pkt, size_t len, std::vector<uint8_t> &accum, int &last_fid) {
#ifdef OBS_RUST_CORE
        const ObsRustUvcPayloadHdr h = obs_rust_uvc_parse_payload_hdr(pkt, len, 0);
        if (!h.valid) return;
        if (h.err) {
            accum.clear();
            iso_frame_corrupted = true;
            frame_has_pts = false;
            obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
            return;
        }
        const int fid = int(h.fid);
        const bool eof = (h.eof != 0);
        if (last_fid >= 0 && fid != last_fid) {
            if (!iso_frame_corrupted && !accum.empty()) {
                submit_frame_async(accum);
            } else {
                accum.clear();
            }
            iso_frame_corrupted = false;
        }
        last_fid = fid;
        if (iso_frame_corrupted) return;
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
                iso_frame_corrupted = true;
            }
        }
        if (eof && !iso_frame_corrupted && !accum.empty()) {
            const size_t expected = expected_uncompressed_bytes(cfg.frame);
            if (expected > 0) {
                if (accum.size() >= expected) {
                    submit_frame_async(accum);
                }
            } else if (cfg.frame.pix_fmt != UvcPixFmt::MJPEG || accum.size() >= 64) {
                submit_frame_async(accum);
            }
        }
#else
        if (len < 2) return;
        uint8_t hdr_len = pkt[0];
        uint8_t bm = pkt[1];
        if (hdr_len < 2 || hdr_len > len) return;
        if (bm & 0x40) { accum.clear(); iso_frame_corrupted = true; return; }
        int fid = bm & 0x01;
        bool eof = (bm & 0x02) != 0;
        if (last_fid >= 0 && fid != last_fid) {
            if (!iso_frame_corrupted && !accum.empty()) submit_frame_async(accum);
            else accum.clear();
            iso_frame_corrupted = false;
        }
        last_fid = fid;
        if (iso_frame_corrupted) return;
        if ((bm & 0x04) && hdr_len >= 6) {
            frame_timestamp = clock.timestamp(rd32(pkt + 2), cfg.clock_frequency, now_ns());
        }
        if (len > hdr_len) {
            const size_t limit = max_frame_limit();
            if (accum.size() + (len - hdr_len) <= limit) {
                accum.insert(accum.end(), pkt + hdr_len, pkt + len);
            } else {
                accum.clear();
                iso_frame_corrupted = true;
            }
        }
        if (eof && !iso_frame_corrupted && !accum.empty()) {
            const size_t expected = expected_uncompressed_bytes(cfg.frame);
            if (expected > 0) {
                if (accum.size() >= expected) submit_frame_async(accum);
            } else if (cfg.frame.pix_fmt != UvcPixFmt::MJPEG || accum.size() >= 64) {
                submit_frame_async(accum);
            }
        }
#endif
    }

    void process_bulk_chunk(const uint8_t *pkt, size_t len, bool short_pkt,
                            uint32_t max_payload, std::vector<uint8_t> &accum, int &last_fid) {
        const size_t limit = max_frame_limit();
        const size_t expected_uncomp = expected_uncompressed_bytes(cfg.frame);

        if (len == 0) {
            if (cfg.frame.pix_fmt == UvcPixFmt::MJPEG) {
                if (bulk_mjpeg_locked && accum.size() >= 64) {
                    const size_t eoi_end = uvc_find_jpeg_eoi(accum.data(), accum.size());
                    if (eoi_end >= 64) {
                        accum.resize(eoi_end);
                        submit_frame_async(accum);
                        bulk_mjpeg_locked = false;
                        bulk_payload_eof = false;
                        bulk_payload_err = false;
                    }
                }
                if (!bulk_mjpeg_locked || !bulk_payload_eof) {
                    bulk_payload_pos = 0;
                    bulk_payload_err = false;
                    if (!bulk_mjpeg_locked) bulk_payload_eof = false;
                }
                return;
            }
            if (bulk_payload_eof && !bulk_payload_err && !accum.empty()) {
                if (expected_uncomp == 0 || accum.size() >= expected_uncomp) {
                    if (expected_uncomp > 0 && accum.size() > expected_uncomp) accum.resize(expected_uncomp);
                    submit_frame_async(accum);
                    bulk_payload_eof = false;
                }
            }
            bulk_payload_pos = 0;
            bulk_payload_err = false;
            if (accum.empty()) bulk_payload_eof = false;
            return;
        }

        // Dedicated SOI -> post-SOS EOI Bulk reassembler for MJPEG cameras such as Sony a6700
        // (ILCE-6700), which start a large MJPEG frame with `02 83 FF D8` (EOF=1 on the first
        // 16 KB Android URB) followed by raw 16 KB continuation URBs until `FF D9`.
        if (cfg.frame.pix_fmt == UvcPixFmt::MJPEG) {
            size_t scan_from = accum.size();
            auto parse_strict = [&](size_t &hdr_off, size_t &pay_len, int &fid,
                                    bool &eof, bool &err, bool &has_pts, uint32_t &pts) -> bool {
                if (!uvc_is_strict_header(pkt, len)) return false;
                const uint8_t hl = pkt[0];
                const uint8_t bm = pkt[1];
                hdr_off = hl;
                pay_len = len - hl;
                fid = bm & 0x01;
                eof = (bm & 0x02) != 0;
                err = (bm & 0x40) != 0;
                has_pts = ((bm & 0x04) != 0) && hl >= 6;
                pts = has_pts ? rd32(pkt + 2) : 0;
                return true;
            };

            size_t hdr_off = 0, pay_len = 0;
            int fid = 0;
            bool eof = false, err = false, has_pts = false;
            uint32_t pts = 0;
            const bool strict_hdr = parse_strict(hdr_off, pay_len, fid, eof, err, has_pts, pts);
            const bool hdr_starts_soi = strict_hdr && !err && pay_len >= 2
                && pkt[hdr_off] == 0xFF && pkt[hdr_off + 1] == 0xD8;
            const bool raw_starts_soi = !strict_hdr && len >= 2 && pkt[0] == 0xFF && pkt[1] == 0xD8;

            if (!bulk_mjpeg_locked) {
                if (hdr_starts_soi) {
                    accum.clear();
                    scan_from = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = eof;
                    last_fid = fid;
                    if (has_pts) {
                        frame_has_pts = true;
                        frame_pts = pts;
#ifndef OBS_RUST_CORE
                        frame_timestamp = clock.timestamp(pts, cfg.clock_frequency, now_ns());
#endif
                    }
                    if (pay_len <= limit) {
                        accum.insert(accum.end(), pkt + hdr_off, pkt + len);
                        bulk_mjpeg_locked = true;
                    }
                    bulk_payload_pos = len;
                } else if (raw_starts_soi) {
                    accum.clear();
                    scan_from = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = false;
                    if (len <= limit) {
                        accum.insert(accum.end(), pkt, pkt + len);
                        bulk_mjpeg_locked = true;
                    }
                    bulk_payload_pos = len;
                } else if (strict_hdr && !err) {
                    last_fid = fid;
                    bulk_payload_eof = eof;
                    if (has_pts) {
                        frame_has_pts = true;
                        frame_pts = pts;
#ifndef OBS_RUST_CORE
                        frame_timestamp = clock.timestamp(pts, cfg.clock_frequency, now_ns());
#endif
                    }
                    for (size_t k = hdr_off; k + 1 < len && k < hdr_off + 64; ++k) {
                        if (pkt[k] == 0xFF && pkt[k + 1] == 0xD8) {
                            accum.assign(pkt + k, pkt + len);
                            scan_from = 0;
                            bulk_mjpeg_locked = true;
                            break;
                        }
                    }
                    bulk_payload_pos = len;
                } else {
                    bulk_payload_pos = 0;
                    return;
                }
            } else {
                // Already locked onto an active MJPEG frame
                if (hdr_starts_soi) {
                    // Previous frame missed EOI; flush if substantial, then start new frame cleanly
                    if (accum.size() >= 1024 && !bulk_payload_err) {
                        submit_frame_async(accum);
                    } else {
                        accum.clear();
                    }
                    scan_from = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = eof;
                    last_fid = fid;
                    if (has_pts) {
                        frame_has_pts = true;
                        frame_pts = pts;
#ifndef OBS_RUST_CORE
                        frame_timestamp = clock.timestamp(pts, cfg.clock_frequency, now_ns());
#endif
                    }
                    if (pay_len <= limit) {
                        accum.insert(accum.end(), pkt + hdr_off, pkt + len);
                        bulk_mjpeg_locked = true;
                    } else {
                        bulk_mjpeg_locked = false;
                    }
                    bulk_payload_pos = len;
                } else if (bulk_payload_pos == 0 && !bulk_payload_eof && strict_hdr) {
                    // Multi-payload Bulk MJPEG camera: previous payload ended cleanly with EOF=0,
                    // so this chunk begins a continuation UVC payload with its own strict header.
                    if (err) {
                        accum.clear();
                        bulk_mjpeg_locked = false;
                        bulk_payload_err = true;
                        bulk_payload_eof = false;
                        frame_has_pts = false;
#ifdef OBS_RUST_CORE
                        obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
#endif
                        return;
                    }
                    if (last_fid >= 0 && fid != last_fid) {
                        if (accum.size() >= 1024) submit_frame_async(accum);
                        else accum.clear();
                        scan_from = 0;
                        bulk_mjpeg_locked = false;
                    }
                    last_fid = fid;
                    bulk_payload_eof = eof;
                    if (has_pts) {
                        frame_has_pts = true;
                        frame_pts = pts;
#ifndef OBS_RUST_CORE
                        frame_timestamp = clock.timestamp(pts, cfg.clock_frequency, now_ns());
#endif
                    }
                    if (pay_len > 0) {
                        if (accum.size() + pay_len <= limit) {
                            accum.insert(accum.end(), pkt + hdr_off, pkt + len);
                            if (!bulk_mjpeg_locked && accum.size() >= 2 && accum[0] == 0xFF && accum[1] == 0xD8) {
                                bulk_mjpeg_locked = true;
                            }
                        } else {
                            accum.clear();
                            bulk_mjpeg_locked = false;
                            bulk_payload_err = true;
                        }
                    }
                    bulk_payload_pos = len;
                } else {
                    // Raw continuation URB of active MJPEG frame (e.g., Sony a6700 16 KB split Bulk chunks)
                    if (accum.size() + len <= limit) {
                        accum.insert(accum.end(), pkt, pkt + len);
                    } else {
                        accum.clear();
                        bulk_mjpeg_locked = false;
                        bulk_payload_err = true;
                    }
                    bulk_payload_pos += len;
                }
            }

            // Publish immediately once a real post-SOS JPEG EOI (`0xFF 0xD9`) completes
            if (bulk_mjpeg_locked && accum.size() >= 64 && chunk_might_complete_eoi(accum, scan_from)) {
                const size_t eoi_end = uvc_find_jpeg_eoi(accum.data(), accum.size());
                if (eoi_end >= 64) {
                    accum.resize(eoi_end);
                    submit_frame_async(accum);
                    bulk_mjpeg_locked = false;
                    bulk_payload_pos = 0;
                    bulk_payload_err = false;
                    bulk_payload_eof = false;
                    return;
                }
            }

            const bool payload_done = short_pkt || (max_payload > 0 && bulk_payload_pos >= max_payload);
            if (payload_done) {
                if (bulk_payload_eof && bulk_mjpeg_locked) {
                    // Defer premature EOF on incomplete MJPEG (Sony a6700 sets EOF=1 on the first 16 KB URB)
                    if (++bulk_short_eofs_ignored == 1) {
                        UVC_LOGI("UVC [%s] Bulk MJPEG deferred premature EOF (accum=%zu maxPayload=%u); waiting for JPEG EOI",
                                 session_key.c_str(), accum.size(), max_payload);
                    }
                }
                if (!bulk_payload_eof) {
                    bulk_payload_pos = 0;
                }
            }
            return;
        }

        // Uncompressed (NV12/YUY2/UYVY/I420) and H264/HEVC Bulk framing
        if (bulk_payload_pos == 0) {
            if (len < 2) return;
            const bool mid_uncomp = (expected_uncomp > 0 && !accum.empty() && accum.size() < expected_uncomp);
            const bool header_ok = mid_uncomp
                ? uvc_is_strict_header(pkt, len)
                : (pkt[0] >= 2 && pkt[0] <= 32 && size_t(pkt[0]) <= len);
#ifdef OBS_RUST_CORE
            const ObsRustUvcPayloadHdr h = header_ok
                ? obs_rust_uvc_parse_payload_hdr(pkt, len, 32)
                : ObsRustUvcPayloadHdr{};
            if (!h.valid) {
                if (!accum.empty() && accum.size() + len <= limit) {
                    accum.insert(accum.end(), pkt, pkt + len);
                }
                bulk_payload_pos += len;
            } else if (h.err) {
                bulk_payload_err = true;
                bulk_payload_eof = false;
                frame_has_pts = false;
                accum.clear();
                obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
                bulk_payload_pos = len;
            } else {
                bulk_payload_err = false;
                const int fid = int(h.fid);
                const bool eof = (h.eof != 0);
                if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
                    if (expected_uncomp == 0 || accum.size() >= expected_uncomp) {
                        if (expected_uncomp > 0 && accum.size() > expected_uncomp) accum.resize(expected_uncomp);
                        submit_frame_async(accum);
                    } else {
                        accum.clear();
                    }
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
                bulk_payload_pos = len;
            }
#else
            if (!header_ok) {
                if (!accum.empty() && accum.size() + len <= limit) accum.insert(accum.end(), pkt, pkt + len);
                bulk_payload_pos += len;
            } else {
                uint8_t hdr_len = pkt[0];
                uint8_t bm = pkt[1];
                if (bm & 0x40) {
                    bulk_payload_err = true; bulk_payload_eof = false; accum.clear();
                } else {
                    bulk_payload_err = false;
                    int fid = bm & 0x01;
                    bool eof = (bm & 0x02) != 0;
                    if (last_fid >= 0 && fid != last_fid && !accum.empty()) {
                        if (expected_uncomp == 0 || accum.size() >= expected_uncomp) {
                            if (expected_uncomp > 0 && accum.size() > expected_uncomp) accum.resize(expected_uncomp);
                            submit_frame_async(accum);
                        } else {
                            accum.clear();
                        }
                    }
                    last_fid = fid;
                    bulk_payload_eof = eof;
                    if ((bm & 0x04) && hdr_len >= 6) {
                        frame_timestamp = clock.timestamp(rd32(pkt + 2), cfg.clock_frequency, now_ns());
                    }
                    if (len > hdr_len) {
                        if (accum.size() + (len - hdr_len) <= limit) accum.insert(accum.end(), pkt + hdr_len, pkt + len);
                        else { accum.clear(); bulk_payload_err = true; }
                    }
                }
                bulk_payload_pos = len;
            }
#endif
        } else {
            if (!bulk_payload_err) {
                if (accum.size() + len <= limit) accum.insert(accum.end(), pkt, pkt + len);
                else { accum.clear(); bulk_payload_err = true; }
            }
            bulk_payload_pos += len;
        }

        if (expected_uncomp > 0 && bulk_payload_eof && !bulk_payload_err && accum.size() >= expected_uncomp) {
            accum.resize(expected_uncomp);
            submit_frame_async(accum);
            bulk_payload_pos = 0;
            bulk_payload_err = false;
            bulk_payload_eof = false;
            return;
        }

        const bool payload_done = short_pkt || (max_payload > 0 && bulk_payload_pos >= max_payload);
        if (payload_done) {
            if (bulk_payload_eof && !bulk_payload_err && !accum.empty()) {
                if (expected_uncomp == 0 || accum.size() >= expected_uncomp) {
                    if (expected_uncomp > 0 && accum.size() > expected_uncomp) accum.resize(expected_uncomp);
                    submit_frame_async(accum);
                    bulk_payload_eof = false;
                } else {
                    // Defer premature EOF on incomplete uncompressed Bulk frame until full frame arrives
                    if (++bulk_short_eofs_ignored == 1) {
                        UVC_LOGI("UVC [%s] Bulk uncompressed deferred premature EOF (accum=%zu expected=%zu)",
                                 session_key.c_str(), accum.size(), expected_uncomp);
                    }
                }
            }
            bulk_payload_pos = 0;
            bulk_payload_err = false;
            if (accum.empty()) bulk_payload_eof = false;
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
            if (errno == ENODEV || errno == EBADF) { in_flight = 0; return true; }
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

    void run_loop(const AndroidUvcControls &initial_controls) {
        pthread_setname_np(pthread_self(), "OBS-UvcUsb");
        setpriority(PRIO_PROCESS, 0, -2); // Mildly elevated for ISO URB reaping; never UI nice -10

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

            uint8_t probe[48]{};
            uint16_t init_len = cfg.bcd_uvc >= 0x0150 ? 48 : cfg.bcd_uvc >= 0x0110 ? 34 : 26;
            uint16_t candidates[4] = {init_len, 34, 26, 48};
            uint16_t probe_len = init_len;

            auto fill_probe = [&]() {
                std::memset(probe, 0, sizeof(probe));
                wr16(probe + 0, 0x0001);
                probe[2] = cfg.frame.format_index;
                probe[3] = cfg.frame.frame_index;
                wr32(probe + 4, cfg.frame.frame_interval);
            };

            bool negotiated = false;
            {
                std::lock_guard<std::mutex> lk(ctrl_mutex);
                for (uint16_t length : candidates) {
                    probe_len = length;
                    std::memset(probe, 0, sizeof(probe));
                    uvc_ctrl(fd, 0xA1, UVC_GET_DEF, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
                    fill_probe();
                    if (uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len)
                        && uvc_ctrl(fd, 0xA1, UVC_GET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len)) {
                        uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
                        uvc_ctrl(fd, 0xA1, UVC_GET_CUR, VS_PROBE_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
                        negotiated = true;
                        break;
                    }
                }
            }
            if (!negotiated) {
                UVC_LOGE("UVC [%s] PROBE failed (bcd=0x%04x errno=%d)", session_key.c_str(), cfg.bcd_uvc, errno);
                set_status("Error de negociación UVC (PROBE)");
                break;
            }

            if (probe_len >= 34 && rd32(probe + 26) > 0) cfg.clock_frequency = rd32(probe + 26);
            uint32_t max_frame_sz = rd32(probe + 18);
            uint32_t max_payload = rd32(probe + 22);
            sync_negotiated_frame(probe[2], probe[3], rd32(probe + 4));

            bool committed = false;
            {
                std::lock_guard<std::mutex> lk(ctrl_mutex);
                committed = uvc_ctrl(fd, 0x21, UVC_SET_CUR, VS_COMMIT_CONTROL, uint16_t(cfg.vs_interface), probe, probe_len);
            }
            if (!committed) {
                UVC_LOGE("UVC [%s] VS_COMMIT_CONTROL failed (len=%u): errno=%d", session_key.c_str(), probe_len, errno);
                set_status("Error al iniciar flujo UVC (COMMIT)");
                break;
            }
            const uint32_t negotiated_interval = rd32(probe + 4);
#ifdef OBS_RUST_CORE
            obs_rust_uvc_smoother_configure(
                &ts_smoother, negotiated_interval > 0 ? negotiated_interval : cfg.frame.frame_interval);
#endif
            const double neg_fps = 10000000.0 / std::max<uint32_t>(negotiated_interval, 1);
            UVC_LOGI("UVC [%s] committed (len=%u) fmt=%u(%s) frame=%u (%ux%u) interval=%u fps=%.1f maxFrame=%u maxPayload=%u",
                     session_key.c_str(), probe_len, cfg.frame.format_index, pix_fmt_name(cfg.frame.pix_fmt),
                     cfg.frame.frame_index, cfg.frame.width, cfg.frame.height, negotiated_interval,
                     neg_fps, max_frame_sz, max_payload);
            {
                char sbuf[128];
                std::snprintf(sbuf, sizeof(sbuf), "Conectada · %s %ux%u @ %.0f fps",
                              pix_fmt_name(cfg.frame.pix_fmt), cfg.frame.width, cfg.frame.height, neg_fps);
                set_status(sbuf);
            }

            // Apply initial UVC hardware controls right after COMMIT
            if (initial_controls.enabled || initial_controls.power_line >= 0) {
                apply_controls(initial_controls);
            }

            std::vector<uint8_t> accum;
            size_t init_cap = is_compressed_fmt(cfg.frame.pix_fmt)
                ? 256 * 1024
                : std::max<size_t>(expected_uncompressed_bytes(cfg.frame), max_frame_sz);
            accum.reserve(std::min<size_t>(init_cap, max_frame_limit()));
            int last_fid = -1;
            iso_frame_corrupted = false;
            bool switched_iso_alt = false;
            const uint64_t frames_before = decoded_frames.load(std::memory_order_relaxed);
            last_frame_ns.store(now_ns(), std::memory_order_relaxed);

            if (has_iso) {
                std::vector<UvcAltSetting> iso_alts;
                for (const auto &a : cfg.alts) if (a.is_iso) iso_alts.push_back(a);
                int chosen_idx = int(iso_alts.size()) - 1;
                if (max_payload > 0) {
                    for (int i = 0; i < int(iso_alts.size()); ++i) {
                        if (iso_alts[i].max_packet_size >= max_payload) { chosen_idx = i; break; }
                    }
                }
                const int bus_devs = g_uvc_bus_devices.load(std::memory_order_relaxed);
                const bool shared_bus = bus_devs >= 2;
                if (shared_bus && is_compressed_fmt(cfg.frame.pix_fmt) && chosen_idx >= 0 && !iso_alts[chosen_idx].is_superspeed) {
                    // On a shared USB 2.0 hub with >=2 capture cards, 3072 B/uframe reserves ~62% of the bus
                    // and starves the second card (ENOSPC / stalls). Cap compressed ISO alt to <=1024 B/uframe
                    // (65 Mbps, plenty for 1080p30 MJPEG) or <=1536 B/uframe for 1080p60 so 2-3 cards coexist.
                    const uint32_t target_mps = (cfg.frame.height >= 1080 && neg_fps >= 45.0) ? 1536u : 1024u;
                    for (int i = 0; i < chosen_idx; ++i) {
                        if (iso_alts[i].max_packet_size >= target_mps) {
                            UVC_LOGI("UVC [%s] shared-bus USB2 cap: alt=%u (mps=%u) instead of alt=%u (mps=%u, maxPayload=%u, busDevices=%d)",
                                     session_key.c_str(), iso_alts[i].alt_num, iso_alts[i].max_packet_size,
                                     iso_alts[chosen_idx].alt_num, iso_alts[chosen_idx].max_packet_size,
                                     max_payload, bus_devs);
                            chosen_idx = i;
                            break;
                        }
                    }
                }

                // Keep each ISO URB <= 24 KB (8 pkts) or 12 KB (4 pkts) so Linux devio.c kmalloc
                // never fails with ENOMEM (errno=12) on fragmented Android RAM, while keeping 24-32 ms
                // of total ring headroom across 24-32 URBs. Never step down alt below max_payload
                // due to ENOMEM before shrinking packets_per_urb!
                std::vector<std::vector<uint8_t>> buffers;
                std::vector<std::vector<uint8_t>> urb_mem;
                UvcAltSetting active_alt{};
                int submitted = 0;
                int num_urbs_target = 24;
                int packets_per_urb = 8;

                for (int try_idx = chosen_idx; try_idx >= 0 && submitted == 0; --try_idx) {
                    active_alt = iso_alts[try_idx];
                    usbdevfs_setinterface set_if{unsigned(cfg.vs_interface), unsigned(active_alt.alt_num)};
                    if (ioctl(fd, USBDEVFS_SETINTERFACE, &set_if) < 0) {
                        UVC_LOGW("SETINTERFACE alt=%u failed errno=%d", active_alt.alt_num, errno);
                        continue;
                    }
                    switched_iso_alt = (active_alt.alt_num != 0);
                    const size_t pkt_sz = active_alt.max_packet_size;
                    const int pkt_candidates[3] = {
                        pkt_sz > 3072 ? std::clamp<int>(int(24576 / pkt_sz), 2, 8) : 8,
                        pkt_sz > 3072 ? std::clamp<int>(int(12288 / pkt_sz), 1, 4) : 4,
                        2
                    };
                    for (int pc_idx = 0; pc_idx < 3 && submitted == 0; ++pc_idx) {
                        packets_per_urb = pkt_candidates[pc_idx];
                        if (pc_idx > 0 && packets_per_urb == pkt_candidates[pc_idx - 1]) continue;
                        // Maintain >= 24ms ring buffer (192 microframes) regardless of packets_per_urb
                        num_urbs_target = std::clamp<int>((192 + packets_per_urb - 1) / packets_per_urb, 16, 48);
                        const size_t urb_buf_sz = pkt_sz * size_t(packets_per_urb);
                        const size_t urb_struct_sz = sizeof(usbdevfs_urb) + size_t(packets_per_urb) * sizeof(usbdevfs_iso_packet_desc);
                        buffers.assign(size_t(num_urbs_target), std::vector<uint8_t>(urb_buf_sz));
                        urb_mem.assign(size_t(num_urbs_target), std::vector<uint8_t>(urb_struct_sz));
                        submitted = 0;
                        bool hit_enospc = false;
                        for (int i = 0; i < num_urbs_target; ++i) {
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
                            } else if (errno == ENOMEM || errno == ENOSPC || errno == EINVAL) {
                                const int err = errno;
                                const int min_keep = std::max(8, 128 / std::max(packets_per_urb, 1));
                                if (submitted >= min_keep) {
                                    // Enough URBs accepted for >= 16ms ring buffer on this exact alt
                                    break;
                                }
                                UVC_LOGW("SUBMITURB ISO errno=%d on alt=%u mps=%u pkts=%d (submitted=%d), adjusting",
                                         err, active_alt.alt_num, active_alt.max_packet_size, packets_per_urb, submitted);
                                for (int j = 0; j < i; ++j) ioctl(fd, USBDEVFS_DISCARDURB, urb_mem[j].data());
                                if (!drain_cancelled_urbs(fd, submitted)) {
                                    quarantine_unreaped(buffers, urb_mem);
                                }
                                submitted = 0;
                                if (err == ENOSPC) { hit_enospc = true; break; }
                                break; // Try smaller packets_per_urb on SAME alt before stepping down alt
                            }
                        }
                        if (hit_enospc) break; // Bandwidth exhausted -> try lower alt
                    }
                }
                if (submitted == 0) {
                    UVC_LOGE("UVC [%s] failed to submit any ISO URB (USB bus bandwidth exhausted; busDevices=%d)",
                             session_key.c_str(), bus_devs);
                    set_status("Sin ancho de banda USB suficiente · Usa formato MJPEG o baja a 720p");
                    stalled_restart = false;
                } else {
                    UVC_LOGI("UVC [%s] ISO streaming active: alt=%u ep=0x%02x submitted=%d/%d mps=%u pkts=%d busDevices=%d",
                             session_key.c_str(), active_alt.alt_num, active_alt.endpoint,
                             submitted, num_urbs_target, active_alt.max_packet_size, packets_per_urb, bus_devs);
                }
                const size_t pkt_sz = active_alt.max_packet_size;
                while (running.load() && submitted > 0) {
                    usbdevfs_urb *reaped = nullptr;
                    if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                        if (errno == EINTR) continue;
                        if (errno == ENODEV || errno == EBADF) { device_gone = true; break; }
                        if (errno == EAGAIN) {
                            pollfd wait{fd, POLLOUT | POLLERR, 0};
                            poll(&wait, 1, 50);
                            if (running.load() && now_ns() - last_frame_ns.load(std::memory_order_relaxed) > kWatchdogStallNs) {
                                UVC_LOGW("UVC [%s] ISO watchdog: no frames for >4.5s; restarting", session_key.c_str());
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
                    uint64_t frames_in_urb = 0;
                    for (int p = 0; p < reaped->number_of_packets; ++p) {
                        const auto &d = reaped->iso_frame_desc[p];
                        if (d.status != 0) {
                            // Discard corrupted in-progress frame when an ISO microframe fails
                            iso_pkt_errors.fetch_add(1, std::memory_order_relaxed);
                            if (!accum.empty()) {
                                accum.clear();
                                iso_frame_corrupted = true;
#ifdef OBS_RUST_CORE
                                obs_rust_uvc_smoother_mark_discontinuity(&ts_smoother);
#endif
                            }
                            continue;
                        }
                        if (d.actual_length > 0) {
                            const size_t prev_sz = accum.size();
                            same_batch_hint = (frames_in_urb > 0);
                            process_iso_payload(base + size_t(p) * pkt_sz, d.actual_length, accum, last_fid);
                            if (prev_sz > 0 && accum.empty()) ++frames_in_urb;
                        }
                    }
                    same_batch_hint = false;
#ifdef OBS_RUST_CORE
                    if (running.load() && obs_rust_uvc_smoother_check_stall(&ts_smoother, now_ns(), kWatchdogStallNs)) {
                        UVC_LOGW("UVC [%s] ISO Rust stall watchdog (>4.5s); restarting", session_key.c_str());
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
                    if (ioctl(fd, USBDEVFS_SUBMITURB, &u) == 0) submitted++;
                    else { UVC_LOGW("SUBMITURB BULK[%d] failed errno=%d", i, errno); break; }
                }
                UVC_LOGI("UVC [%s] BULK async streaming active: ep=0x%02x submitted=%d/%d urb_sz=%zu ss=%d maxPayload=%u",
                         session_key.c_str(), bulk_alt.endpoint, submitted, kBulkUrbs, urb_buf_sz,
                         bulk_alt.is_superspeed ? 1 : 0, max_payload);

                bulk_payload_pos = 0;
                bulk_payload_err = false;
                bulk_payload_eof = false;
                bulk_mjpeg_locked = false;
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
                            if (running.load() && now_ns() - last_frame_ns.load(std::memory_order_relaxed) > kWatchdogStallNs) {
                                UVC_LOGW("UVC [%s] BULK watchdog: no frames for >4.5s; restarting", session_key.c_str());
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
                            UVC_LOGI("UVC BULK first packet: len=%d maxPayload=%u bytes=%02x %02x %02x %02x %02x %02x %02x %02x",
                                     alen, max_payload,
                                     p[0], p[1],
                                     alen > 2 ? p[2] : 0, alen > 3 ? p[3] : 0,
                                     alen > 4 ? p[4] : 0, alen > 5 ? p[5] : 0,
                                     alen > 6 ? p[6] : 0, alen > 7 ? p[7] : 0);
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
                        if (++bulk_errs <= 5) UVC_LOGW("UVC BULK URB status=%d actual=%d", st, alen);
                        if (st == -EPIPE) { unsigned ep = bulk_alt.endpoint; ioctl(fd, USBDEVFS_CLEAR_HALT, &ep); }
                        bulk_payload_pos = 0;
                        bulk_payload_err = false;
                        bulk_payload_eof = false;
                        bulk_mjpeg_locked = false;
                        accum.clear();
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

            if (decoded_frames.load(std::memory_order_relaxed) - frames_before >= 5) {
                watchdog_restarts = 0;
            }
            if (!running.load() || device_gone || !stalled_restart || ++watchdog_restarts > kMaxWatchdogRestarts) {
                break;
            }
            UVC_LOGW("UVC [%s] watchdog recovery attempt %d/%d", session_key.c_str(), watchdog_restarts, kMaxWatchdogRestarts);
            std::this_thread::sleep_for(std::chrono::milliseconds(150));
        }
    }
};

std::mutex g_uvc_mutex;
std::unordered_map<std::string, UvcSession *> g_uvc_sessions;
std::unordered_map<std::string, AndroidUvcControls> g_uvc_pending_controls;

void stop_session_ptr(UvcSession *old) {
    if (!old) return;
    old->running.store(false);
    if (old->worker.joinable()) old->worker.join();
    {
        std::lock_guard<std::mutex> lk(old->dec_mutex);
        old->decode_stop = true;
    }
    old->dec_cv.notify_all();
    if (old->dec_worker.joinable()) old->dec_worker.join();
    delete old;
}

std::string jni_str(JNIEnv *env, jstring s) {
    if (!s) return "default";
    const char *utf = env->GetStringUTFChars(s, nullptr);
    std::string out = (utf && *utf) ? std::string(utf) : std::string("default");
    if (utf) env->ReleaseStringUTFChars(s, utf);
    return out;
}

} // namespace

static bool uvc_key_matches(const std::string &req_key, const std::string &sess_key, size_t total_sessions) {
    if (req_key == sess_key) return true;
    if (req_key.empty() || req_key == "default") return true;
    if (total_sessions == 1 && req_key.rfind("/dev/bus/usb/", 0) == 0) return true;
    // Match bare usb:VID:PID (len==13) against a suffixed session key, or allow prefix fallback
    // only when a single session is active; never cross-match two distinct suffixed devices!
    if (req_key.rfind("usb:", 0) == 0 && sess_key.rfind("usb:", 0) == 0 && req_key.size() >= 13 && sess_key.size() >= 13) {
        const bool same_vidpid = (req_key.compare(0, 13, sess_key, 0, 13) == 0);
        if (same_vidpid && (req_key.size() == 13 || sess_key.size() == 13 || total_sessions <= 1)) {
            return true;
        }
    }
    return false;
}

void android_uvc_apply_controls(const std::string &session_key, const AndroidUvcControls &ctrl) {
    std::lock_guard<std::mutex> lock(g_uvc_mutex);
    const std::string key = session_key.empty() ? "default" : session_key;
    g_uvc_pending_controls[key] = ctrl;
    for (auto &kv : g_uvc_sessions) {
        if (kv.second && uvc_key_matches(key, kv.first, g_uvc_sessions.size())) {
            kv.second->apply_controls(ctrl);
        }
    }
}

std::string android_uvc_get_status(const std::string &session_key) {
    std::lock_guard<std::mutex> lock(g_uvc_mutex);
    const std::string key = session_key.empty() ? "default" : session_key;
    for (auto &kv : g_uvc_sessions) {
        if (kv.second && uvc_key_matches(key, kv.first, g_uvc_sessions.size())) {
            return kv.second->get_status();
        }
    }
    return {};
}

void android_uvc_stop_all() {
    std::vector<UvcSession *> to_stop;
    {
        std::lock_guard<std::mutex> lock(g_uvc_mutex);
        to_stop.reserve(g_uvc_sessions.size());
        for (auto &kv : g_uvc_sessions) {
            if (kv.second) to_stop.push_back(kv.second);
        }
        g_uvc_sessions.clear();
    }
    for (UvcSession *s : to_stop) stop_session_ptr(s);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setUvcBusDeviceCount(JNIEnv *, jclass, jint count) {
    g_uvc_bus_devices.store(std::max<int>(1, int(count)), std::memory_order_relaxed);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_org_obsandroid_port_NativeBridge_probeUvcInterfaces(JNIEnv *env, jclass, jbyteArray rawDescriptors) {
    jint out[2] = {-1, -1};
    if (rawDescriptors) {
        jsize len = env->GetArrayLength(rawDescriptors);
        if (len > 0) {
            std::vector<uint8_t> desc(static_cast<size_t>(len));
            env->GetByteArrayRegion(rawDescriptors, 0, len, reinterpret_cast<jbyte *>(desc.data()));
#ifdef OBS_RUST_CORE
            int32_t vc = -1, vs = -1;
            if (obs_rust_uvc_probe_interfaces(desc.data(), desc.size(), &vc, &vs) != 0) {
                out[0] = vc;
                out[1] = vs;
            }
#else
            UvcConfig cfg = parse_uvc_descriptors(desc.data(), desc.size(), 720, 30, 0);
            if (cfg.valid) {
                out[0] = cfg.vc_interface;
                out[1] = cfg.vs_interface;
            }
#endif
        }
    }
    jintArray arr = env->NewIntArray(2);
    if (arr) env->SetIntArrayRegion(arr, 0, 2, out);
    return arr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_startUvcSession(JNIEnv *env, jclass, jstring jSessionKey, jint fd,
                                                      jbyteArray rawDescriptors, jint targetHeight,
                                                      jint targetFps, jint preferFmt) {
    AndroidCallbackScope callback;
    if (!callback) return JNI_FALSE;
    if (fd < 0 || !rawDescriptors) return JNI_FALSE;
    const std::string key = jni_str(env, jSessionKey);
    jsize len = env->GetArrayLength(rawDescriptors);
    if (len <= 0) return JNI_FALSE;
    std::vector<uint8_t> desc(static_cast<size_t>(len));
    env->GetByteArrayRegion(rawDescriptors, 0, len, reinterpret_cast<jbyte *>(desc.data()));

    const int bus_devs = g_uvc_bus_devices.load(std::memory_order_relaxed);
    const int effective_prefer_fmt = (preferFmt == 0 && bus_devs >= 2) ? kPrefFmtAutoSharedHub : int(preferFmt);
    UvcConfig cfg = parse_uvc_descriptors(desc.data(), desc.size(), int(targetHeight), int(targetFps), effective_prefer_fmt);
    if (!cfg.valid) return JNI_FALSE;

    UvcSession *old = nullptr;
    AndroidUvcControls init_ctrl{};
    {
        std::lock_guard<std::mutex> lock(g_uvc_mutex);
        auto it = g_uvc_sessions.find(key);
        if (it != g_uvc_sessions.end()) {
            old = it->second;
            g_uvc_sessions.erase(it);
        }
        const size_t total_expected = std::max<size_t>(1, std::max<size_t>(g_uvc_sessions.size() + 1, size_t(bus_devs)));
        for (const auto &ckv : g_uvc_pending_controls) {
            if (uvc_key_matches(ckv.first, key, total_expected)) {
                init_ctrl = ckv.second;
                if (ckv.first == key) break;
            }
        }
    }
    stop_session_ptr(old);

    auto *sess = new UvcSession();
    sess->session_key = key;
    sess->fd = fd;
    sess->cfg = std::move(cfg);
    sess->running.store(true);
    sess->set_status("Iniciando flujo USB UVC...");
    sess->dec_worker = std::thread([sess]() { sess->decode_loop(); });
    sess->worker = std::thread([sess, init_ctrl]() { sess->run_loop(init_ctrl); });
    {
        std::lock_guard<std::mutex> lock(g_uvc_mutex);
        g_uvc_sessions[key] = sess;
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_stopUvcSession(JNIEnv *env, jclass, jstring jSessionKey) {
    const std::string key = jni_str(env, jSessionKey);
    UvcSession *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_uvc_mutex);
        auto it = g_uvc_sessions.find(key);
        if (it != g_uvc_sessions.end()) {
            old = it->second;
            g_uvc_sessions.erase(it);
        }
    }
    stop_session_ptr(old);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_startUvcCapture(JNIEnv *env, jclass cls, jint fd, jbyteArray rawDescriptors, jint targetHeight) {
    jstring defKey = env->NewStringUTF("default");
    jboolean ok = Java_org_obsandroid_port_NativeBridge_startUvcSession(env, cls, defKey, fd, rawDescriptors, targetHeight, 30, 0);
    if (defKey) env->DeleteLocalRef(defKey);
    return ok;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_stopUvcCapture(JNIEnv *, jclass) {
    android_uvc_stop_all();
}
