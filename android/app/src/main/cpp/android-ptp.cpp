// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-ptp.h"
#include "android-native-i18n.h"
#include "android-jni-guard.h"
#include "android-session-gate.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs-module.h>
#include <util/platform.h>
#include <android/log.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <errno.h>
#include <pthread.h>
#include <unistd.h>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libswscale/swscale.h>
}

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define PTP_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ObsUsbPtp", __VA_ARGS__)
#define PTP_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ObsUsbPtp", __VA_ARGS__)
#define PTP_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ObsUsbPtp", __VA_ARGS__)

namespace {
constexpr uint16_t kVendorCanon = 0x04A9;
constexpr uint16_t kVendorNikon = 0x04B0;
constexpr uint16_t kVendorSony  = 0x054C;

// Standard PTP container types (ISO 15740)
constexpr uint16_t PTP_CONTAINER_COMMAND  = 0x0001;
constexpr uint16_t PTP_CONTAINER_DATA     = 0x0002;
constexpr uint16_t PTP_CONTAINER_RESPONSE = 0x0003;

// Standard PTP opcodes & responses
constexpr uint16_t PTP_OC_OPEN_SESSION     = 0x1002;
constexpr uint16_t PTP_OC_CLOSE_SESSION    = 0x1003;
constexpr uint16_t PTP_OC_GET_OBJECT       = 0x1009;
constexpr uint16_t PTP_RC_OK               = 0x2001;
constexpr uint16_t PTP_RC_INVALID_OBJECT   = 0x2009;
constexpr uint16_t PTP_RC_DEVICE_BUSY      = 0x2019;
constexpr uint16_t PTP_RC_SESSION_ALREADY_OPEN = 0x201E;

// Vendor LiveView opcodes & responses
constexpr uint16_t NIKON_OC_START_LV       = 0x9201;
constexpr uint16_t NIKON_OC_END_LV         = 0x9202;
constexpr uint16_t NIKON_OC_GET_LV_IMG     = 0x9203;
constexpr uint16_t CANON_OC_SET_PROP_EX    = 0x9110;
constexpr uint16_t CANON_OC_SET_REMOTE     = 0x9114;
constexpr uint16_t CANON_OC_SET_EVENT      = 0x9115;
constexpr uint16_t CANON_OC_GET_EVENT      = 0x9116;
constexpr uint16_t CANON_OC_GET_VF_DATA    = 0x9153;
constexpr uint16_t CANON_RC_NOT_READY      = 0xA102;
constexpr uint16_t SONY_OC_SDIO_CONNECT    = 0x9201;
constexpr uint16_t SONY_OC_SDIO_GET_EXT    = 0x9202;
constexpr uint32_t SONY_LV_OBJECT_HANDLE   = 0xFFFFC002u;

// Linux devio.c MAX_USBFS_BUFFER_SIZE is 16384 bytes
constexpr size_t kMaxBulkChunk = 16384;

void wr16le(uint8_t *p, uint16_t v) { p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; }
void wr32le(uint8_t *p, uint32_t v) {
    p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; p[2] = (v >> 16) & 0xFF; p[3] = (v >> 24) & 0xFF;
}
uint16_t rd16le(const uint8_t *p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }
uint32_t rd32le(const uint8_t *p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}

const char *vendor_name(uint16_t vid) {
    switch (vid) {
    case kVendorCanon: return "Canon EOS";
    case kVendorNikon: return "Nikon";
    case kVendorSony:  return "Sony";
    default:           return "DSLR PTP";
    }
}

size_t find_jpeg_eoi_bounded(const uint8_t *data, size_t len) {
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

struct PtpSourceInst {
    obs_source_t *source{};
    std::string device_id{"default"};
    bool active{true};
    bool visible{false};
    bool deactivate_when_hidden{false};
    std::atomic<bool> flip_v{false};
};

std::mutex g_ptp_mutex;
JavaVM *g_ptp_jvm = nullptr;
jclass g_ptp_host_class = nullptr;
jmethodID g_mid_ptp_list = nullptr;
jmethodID g_mid_ptp_start = nullptr;
jmethodID g_mid_ptp_start_ex = nullptr;
jmethodID g_mid_ptp_stop = nullptr;
std::vector<PtpSourceInst *> g_ptp_instances;
std::mutex g_ptp_status_mutex;
std::string g_ptp_status_text;

void set_ptp_status(const std::string &s) {
    std::lock_guard<std::mutex> lk(g_ptp_status_mutex);
    g_ptp_status_text = s;
}

std::string get_ptp_status() {
    std::lock_guard<std::mutex> lk(g_ptp_status_mutex);
    return g_ptp_status_text;
}

struct PtpDeliveryTarget {
    obs_source_t *source{};
    bool flip_v{false};
};

struct PtpSession {
    std::atomic<bool> running{false};
    std::atomic<bool> alive{false};
    std::thread worker;
    int fd{-1};
    uint16_t vendor_id{0};
    uint8_t ep_in{0};
    uint8_t ep_out{0};
    int max_pkt{512};
    uint32_t tx_id{0};
    AVCodecContext *mjpeg_ctx{};
    AVFrame *av_frame{};
    AVPacket *av_pkt{};
    SwsContext *sws{};
    std::vector<uint8_t> i420_buf;
    std::vector<uint8_t> scratch_rx;
    std::vector<uint8_t> scratch_tx;
    int sws_w{0}, sws_h{0}, sws_fmt{-1};
    uint64_t frames{0};
    uint64_t fps_window_start_ns{0};
    uint64_t fps_window_frames{0};

    bool bulk_write(const uint8_t *data, size_t len, unsigned timeout_ms = 500, bool ignore_stop = false) {
        size_t sent = 0;
        while (sent < len && (ignore_stop || running.load())) {
            size_t chunk = std::min(kMaxBulkChunk, len - sent);
            usbdevfs_bulktransfer bt{};
            bt.ep = ep_out;
            bt.len = unsigned(chunk);
            bt.timeout = timeout_ms;
            bt.data = const_cast<uint8_t *>(data + sent);
            int r = ioctl(fd, USBDEVFS_BULK, &bt);
            if (r < 0) {
                if (errno == EINTR) continue;
                if (errno == EPIPE) { unsigned ep = ep_out; ioctl(fd, USBDEVFS_CLEAR_HALT, &ep); }
                return false;
            }
            sent += size_t(r);
            if (r == 0) break;
        }
        if (sent != len) return false;
        // Per ISO 15740 USB PTP, terminate an exact-multiple-of-wMaxPacketSize transfer with a ZLP.
        if (len > 0 && max_pkt > 0 && (len % size_t(max_pkt)) == 0) {
            usbdevfs_bulktransfer zlp{};
            zlp.ep = ep_out;
            zlp.len = 0;
            zlp.timeout = timeout_ms;
            zlp.data = nullptr;
            ioctl(fd, USBDEVFS_BULK, &zlp);
        }
        return true;
    }

    int bulk_read_once(uint8_t *dst, size_t max_len, unsigned timeout_ms = 500) {
        usbdevfs_bulktransfer bt{};
        bt.ep = ep_in;
        bt.len = unsigned(std::min(max_len, kMaxBulkChunk));
        bt.timeout = timeout_ms;
        bt.data = dst;
        for (;;) {
            int r = ioctl(fd, USBDEVFS_BULK, &bt);
            if (r < 0 && errno == EINTR) continue;
            if (r < 0 && errno == EPIPE) { unsigned ep = ep_in; ioctl(fd, USBDEVFS_CLEAR_HALT, &ep); }
            return r;
        }
    }

    bool read_container(uint16_t &out_type, uint16_t &out_code, uint32_t &out_tx_id,
                        std::vector<uint8_t> &payload, unsigned timeout_ms = 500, bool ignore_stop = false) {
        uint8_t first[kMaxBulkChunk];
        int r = 0;
        // Skip up to 2 trailing Zero-Length Packets (ZLP) that cameras emit after
        // DATA transfers whose byte length is an exact multiple of wMaxPacketSize (512/1024).
        for (int zlp_skip = 0; zlp_skip < 3; ++zlp_skip) {
            r = bulk_read_once(first, sizeof(first), timeout_ms);
            if (r != 0) break;
        }
        if (r < 0) return false;
        size_t got = size_t(r);
        while (got < 12 && (ignore_stop || running.load())) {
            int n = bulk_read_once(first + got, sizeof(first) - got, timeout_ms);
            if (n <= 0) return false;
            got += size_t(n);
        }
        if (got < 12) return false;

        uint32_t total = 0;
#ifdef OBS_RUST_CORE
        if (!obs_rust_ptp_decode_header(first, got, &total, &out_type, &out_code)) return false;
#else
        total = rd32le(first);
        out_type = rd16le(first + 4);
        out_code = rd16le(first + 6);
        if (total < 12 || total > 16u * 1024u * 1024u) return false;
#endif
        out_tx_id = rd32le(first + 8);
        const uint32_t payload_total = total - 12;
        payload.resize(payload_total);
        size_t copied = 0;
        if (got > 12) {
            copied = std::min<size_t>(got - 12, size_t(payload_total));
            std::memcpy(payload.data(), first + 12, copied);
        }
        while (got < total && (ignore_stop || running.load())) {
            size_t want = std::min(kMaxBulkChunk, size_t(payload_total) - copied);
            if (want == 0) break;
            int n = bulk_read_once(payload.data() + copied, want, timeout_ms);
            if (n <= 0) return false;
            copied += size_t(n);
            got += size_t(n);
        }
        payload.resize(copied);
        return got >= total;
    }

    bool transaction(uint16_t opcode, const std::vector<uint32_t> &params,
                     const std::vector<uint8_t> *send_data,
                     std::vector<uint8_t> *recv_data, uint16_t &resp_code,
                     unsigned timeout_ms = 500, bool ignore_stop = false) {
        resp_code = 0;
        uint32_t tid = ++tx_id;
        uint8_t cmd_stack[64];
        size_t cmd_len = 0;
#ifdef OBS_RUST_CORE
        cmd_len = obs_rust_ptp_encode_cmd(cmd_stack, sizeof(cmd_stack), opcode, tid,
                                          params.empty() ? nullptr : params.data(), params.size());
        if (cmd_len == 0) return false;
#else
        cmd_len = 12 + params.size() * 4;
        if (cmd_len > sizeof(cmd_stack)) return false;
        wr32le(cmd_stack, uint32_t(cmd_len));
        wr16le(cmd_stack + 4, PTP_CONTAINER_COMMAND);
        wr16le(cmd_stack + 6, opcode);
        wr32le(cmd_stack + 8, tid);
        for (size_t i = 0; i < params.size(); ++i) wr32le(cmd_stack + 12 + i * 4, params[i]);
#endif
        if (!bulk_write(cmd_stack, cmd_len, timeout_ms, ignore_stop)) return false;

        if (send_data && !send_data->empty()) {
            uint32_t dlen = 12 + uint32_t(send_data->size());
            scratch_tx.resize(dlen);
            wr32le(scratch_tx.data(), dlen);
            wr16le(scratch_tx.data() + 4, PTP_CONTAINER_DATA);
            wr16le(scratch_tx.data() + 6, opcode);
            wr32le(scratch_tx.data() + 8, tid);
            std::memcpy(scratch_tx.data() + 12, send_data->data(), send_data->size());
            if (!bulk_write(scratch_tx.data(), scratch_tx.size(), timeout_ms, ignore_stop)) return false;
        }

        // Allow draining up to 2 stale containers (older tx_id) before failing, plus DATA + RESPONSE.
        for (int tries = 0; tries < 4; ++tries) {
            uint16_t ctype = 0, ccode = 0;
            uint32_t ctid = 0;
            if (!read_container(ctype, ccode, ctid, scratch_rx, timeout_ms, ignore_stop)) return false;
            if (ctid != 0 && ctid < tid) {
                PTP_LOGW("PTP draining stale container type=%u code=0x%04x tid=%u (expected %u)",
                         ctype, ccode, ctid, tid);
                continue;
            }
            if (ctype == PTP_CONTAINER_DATA) {
                if (recv_data) recv_data->swap(scratch_rx);
                continue;
            }
            if (ctype == PTP_CONTAINER_RESPONSE) {
                resp_code = ccode;
                return true;
            }
        }
        return false;
    }

    void update_live_fps_status(int w, int h) {
        const uint64_t now = os_gettime_ns();
        if (fps_window_start_ns == 0) fps_window_start_ns = now;
        ++fps_window_frames;
        const uint64_t elapsed = now - fps_window_start_ns;
        if (elapsed < 2000000000ULL && frames > 1) return;
        const double fps = elapsed >= 500000000ULL
            ? double(fps_window_frames) * 1000000000.0 / double(elapsed)
            : 30.0;
        char buf[160];
        std::snprintf(buf, sizeof(buf), "%s · %s %dx%d @ %.1f fps",
                      NTR("Activa", "Ativa", "Active"),
                      vendor_name(vendor_id), w, h, fps);
        set_ptp_status(buf);
        if (elapsed >= 2000000000ULL) {
            fps_window_start_ns = now;
            fps_window_frames = 0;
        }
    }

    void deliver_jpeg(const std::vector<uint8_t> &buf) {
        if (buf.size() < 64) return;
        // Locate JPEG SOI (FF D8 FF) inside camera LiveView payload via Rust NEON scanner
        size_t soi = 0;
        bool found = false;
#ifdef OBS_RUST_CORE
        const intptr_t idx = obs_rust_ptp_find_jpeg_soi(buf.data(), buf.size(), 2048);
        if (idx >= 0) { soi = size_t(idx); found = true; }
#else
        const size_t scan_limit = std::min<size_t>(buf.size() - 2, 2048);
        for (size_t i = 0; i < scan_limit; ++i) {
            if (buf[i] == 0xFF && buf[i + 1] == 0xD8 && buf[i + 2] == 0xFF) {
                soi = i;
                found = true;
                break;
            }
        }
#endif
        if (!found) return;
        const uint8_t *jpg = buf.data() + soi;
        size_t jpg_len = buf.size() - soi;
        if (jpg_len < 64) return;
        // Trim any vendor trailing metadata/padding after post-SOS JPEG EOI (0xFF 0xD9)
        const size_t exact_eoi = find_jpeg_eoi_bounded(jpg, jpg_len);
        if (exact_eoi >= 64) {
            jpg_len = exact_eoi;
        }

        if (!mjpeg_ctx) {
            const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_MJPEG);
            if (!codec) return;
            mjpeg_ctx = avcodec_alloc_context3(codec);
            if (!mjpeg_ctx) return;
            mjpeg_ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
            mjpeg_ctx->flags2 |= AV_CODEC_FLAG2_FAST;
            mjpeg_ctx->thread_count = 1;
            if (avcodec_open2(mjpeg_ctx, codec, nullptr) < 0) {
                avcodec_free_context(&mjpeg_ctx);
                return;
            }
            av_frame = av_frame_alloc();
            av_pkt = av_packet_alloc();
        }
        av_pkt->data = const_cast<uint8_t *>(jpg);
        av_pkt->size = int(jpg_len);
        if (avcodec_send_packet(mjpeg_ctx, av_pkt) < 0) return;

        while (avcodec_receive_frame(mjpeg_ctx, av_frame) == 0) {
            const int w = av_frame->width, h = av_frame->height;
            if (w <= 0 || h <= 0) continue;
            const bool is_jpeg_fmt = (av_frame->format == AV_PIX_FMT_YUVJ420P ||
                                      av_frame->format == AV_PIX_FMT_YUVJ422P ||
                                      av_frame->format == AV_PIX_FMT_YUVJ444P);
            const bool full_range = (av_frame->color_range == AVCOL_RANGE_JPEG) ||
                                    (is_jpeg_fmt && av_frame->color_range != AVCOL_RANGE_MPEG);
            const bool bt709 = (av_frame->colorspace == AVCOL_SPC_BT709);

            obs_source_frame f{};
            f.width = uint32_t(w);
            f.height = uint32_t(h);
            f.format = VIDEO_FORMAT_I420;
            f.full_range = full_range;
            f.timestamp = os_gettime_ns();
            video_format_get_parameters(bt709 ? VIDEO_CS_709 : VIDEO_CS_601,
                                        full_range ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL,
                                        f.color_matrix, f.color_range_min, f.color_range_max);

            if (av_frame->format == AV_PIX_FMT_YUV420P || av_frame->format == AV_PIX_FMT_YUVJ420P) {
                f.data[0] = av_frame->data[0];
                f.data[1] = av_frame->data[1];
                f.data[2] = av_frame->data[2];
                f.linesize[0] = uint32_t(av_frame->linesize[0]);
                f.linesize[1] = uint32_t(av_frame->linesize[1]);
                f.linesize[2] = uint32_t(av_frame->linesize[2]);
            } else if (av_frame->format == AV_PIX_FMT_YUV422P || av_frame->format == AV_PIX_FMT_YUVJ422P) {
                // Deliver native 4:2:2 DSLR JPEG directly to libobs — skips CPU sws_scale!
                f.format = VIDEO_FORMAT_I422;
                f.data[0] = av_frame->data[0];
                f.data[1] = av_frame->data[1];
                f.data[2] = av_frame->data[2];
                f.linesize[0] = uint32_t(av_frame->linesize[0]);
                f.linesize[1] = uint32_t(av_frame->linesize[1]);
                f.linesize[2] = uint32_t(av_frame->linesize[2]);
            } else {
                const int ew = w & ~1;
                const int eh = h & ~1;
                if (ew < 2 || eh < 2) continue;
                if (!sws || sws_w != ew || sws_h != eh || sws_fmt != av_frame->format) {
                    if (sws) sws_freeContext(sws);
                    sws = sws_getContext(w, h, AVPixelFormat(av_frame->format), ew, eh, AV_PIX_FMT_YUV420P,
                                         SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
                    sws_w = ew; sws_h = eh; sws_fmt = av_frame->format;
                    i420_buf.resize(size_t(ew) * eh * 3 / 2);
                }
                if (!sws) continue;
                uint8_t *dst[3] = {
                    i420_buf.data(),
                    i420_buf.data() + size_t(ew) * eh,
                    i420_buf.data() + size_t(ew) * eh * 5 / 4
                };
                int dst_ls[3] = {ew, ew / 2, ew / 2};
                sws_scale(sws, av_frame->data, av_frame->linesize, 0, h, dst, dst_ls);
                f.width = uint32_t(ew);
                f.height = uint32_t(eh);
                f.data[0] = dst[0]; f.data[1] = dst[1]; f.data[2] = dst[2];
                f.linesize[0] = uint32_t(ew); f.linesize[1] = uint32_t(ew / 2); f.linesize[2] = uint32_t(ew / 2);
            }

            std::vector<PtpDeliveryTarget> targets;
            {
                std::lock_guard<std::mutex> lock(g_ptp_mutex);
                targets.reserve(g_ptp_instances.size());
                for (PtpSourceInst *inst : g_ptp_instances) {
                    if (!inst || !inst->source || !inst->active) continue;
                    if (auto *r = obs_source_get_ref(inst->source)) {
                        targets.push_back(PtpDeliveryTarget{r, inst->flip_v.load(std::memory_order_relaxed)});
                    }
                }
            }
            for (const auto &t : targets) {
                f.flip = t.flip_v;
                obs_source_output_video(t.source, &f);
                obs_source_release(t.source);
            }
            ++frames;
            update_live_fps_status(int(f.width), int(f.height));
            if (frames == 1 || (frames % 150) == 0) {
                PTP_LOGI("PTP LiveView delivered frame #%llu (%ux%u vid=0x%04x)",
                         (unsigned long long)frames, f.width, f.height, vendor_id);
            }
        }
    }

    void run_loop() {
        pthread_setname_np(pthread_self(), "OBS-PtpUsb");
        alive.store(true, std::memory_order_release);
        set_ptp_status(std::string(NTR("Conectando LiveView PTP (", "Conectando LiveView PTP (", "Connecting PTP LiveView ("))
                       + vendor_name(vendor_id) + ")...");

        uint16_t rc = 0;
        if (!transaction(PTP_OC_OPEN_SESSION, {1}, nullptr, nullptr, rc, 1000) ||
            (rc != PTP_RC_OK && rc != PTP_RC_SESSION_ALREADY_OPEN)) {
            PTP_LOGE("PTP OpenSession failed (rc=0x%04x vid=0x%04x)", rc, vendor_id);
            char err[128];
            std::snprintf(err, sizeof(err), "%s (rc=0x%04x)",
                          NTR("Error al abrir sesión PTP", "Erro ao abrir sessão PTP", "Failed to open PTP session"), rc);
            set_ptp_status(err);
            alive.store(false, std::memory_order_release);
            return;
        }
        PTP_LOGI("PTP session opened (vid=0x%04x epIn=0x%02x epOut=0x%02x maxPkt=%d)", vendor_id, ep_in, ep_out, max_pkt);

        if (vendor_id == kVendorNikon) {
            transaction(NIKON_OC_START_LV, {}, nullptr, nullptr, rc, 1500);
            PTP_LOGI("Nikon StartLiveView rc=0x%04x", rc);
        } else if (vendor_id == kVendorCanon) {
            transaction(CANON_OC_SET_REMOTE, {1}, nullptr, nullptr, rc, 1000);
            transaction(CANON_OC_SET_EVENT, {1}, nullptr, nullptr, rc, 1000);
            // Set Evf_OutputDevice (0xD1B0) = PC (2)
            std::vector<uint8_t> prop(12, 0);
            wr32le(prop.data(), 12);
            wr32le(prop.data() + 4, 0xD1B0u);
            wr32le(prop.data() + 8, 2u);
            transaction(CANON_OC_SET_PROP_EX, {}, &prop, nullptr, rc, 1000);
            std::vector<uint8_t> ev;
            transaction(CANON_OC_GET_EVENT, {}, nullptr, &ev, rc, 500);
            PTP_LOGI("Canon EOS LiveView enabled rc=0x%04x", rc);
        } else if (vendor_id == kVendorSony) {
            transaction(SONY_OC_SDIO_CONNECT, {1, 0, 0}, nullptr, nullptr, rc, 1000);
            transaction(SONY_OC_SDIO_CONNECT, {2, 0, 0}, nullptr, nullptr, rc, 1000);
            std::vector<uint8_t> ext;
            if (!transaction(SONY_OC_SDIO_GET_EXT, {0x00C8}, nullptr, &ext, rc, 1000) || rc != PTP_RC_OK) {
                transaction(SONY_OC_SDIO_GET_EXT, {0x012C}, nullptr, &ext, rc, 1000);
            }
            transaction(SONY_OC_SDIO_CONNECT, {3, 0, 0}, nullptr, nullptr, rc, 1000);
            PTP_LOGI("Sony SDIO LiveView connected rc=0x%04x", rc);
        } else {
            // Generic fallback: attempt Nikon-style LiveView start
            transaction(NIKON_OC_START_LV, {}, nullptr, nullptr, rc, 1000);
        }

        std::vector<uint8_t> payload;
        payload.reserve(256 * 1024);
        int consecutive_hard_errors = 0;
        int consecutive_busy = 0;
        uint64_t canon_event_tick = 0;
        while (running.load()) {
            const auto t0 = std::chrono::steady_clock::now();
            payload.clear();
            bool ok = false;
            if (vendor_id == kVendorCanon) {
                if ((++canon_event_tick % 45) == 0) {
                    std::vector<uint8_t> ev;
                    uint16_t ev_rc = 0;
                    transaction(CANON_OC_GET_EVENT, {}, nullptr, &ev, ev_rc, 250);
                }
                ok = transaction(CANON_OC_GET_VF_DATA, {0x00100000u}, nullptr, &payload, rc, 600);
            } else if (vendor_id == kVendorSony) {
                ok = transaction(PTP_OC_GET_OBJECT, {SONY_LV_OBJECT_HANDLE}, nullptr, &payload, rc, 600);
            } else {
                ok = transaction(NIKON_OC_GET_LV_IMG, {}, nullptr, &payload, rc, 600);
            }

            if (ok && rc == PTP_RC_OK && !payload.empty()) {
                consecutive_hard_errors = 0;
                consecutive_busy = 0;
                deliver_jpeg(payload);
                // Pace polling to <= 30 FPS to avoid overheating phone & DSLR sensor
                const auto elapsed = std::chrono::steady_clock::now() - t0;
                const auto budget = std::chrono::milliseconds(33);
                if (elapsed < budget) {
                    std::this_thread::sleep_for(budget - elapsed);
                }
            } else if (ok && (rc == CANON_RC_NOT_READY || rc == PTP_RC_DEVICE_BUSY ||
                              (vendor_id == kVendorSony && rc == PTP_RC_INVALID_OBJECT && frames == 0))) {
                // Normal transient "mirror lifting / next LiveView frame not ready yet"
                consecutive_hard_errors = 0;
                if (++consecutive_busy > 200) {
                    PTP_LOGW("PTP LiveView stayed busy/not-ready (rc=0x%04x); stopping worker", rc);
                    set_ptp_status(NTR("Cámara PTP ocupada o LiveView desactivado · Pulsa Reconectar",
                                       "Câmera PTP ocupada ou LiveView desativado · Toque em Reconectar",
                                       "PTP camera busy or LiveView inactive · Tap Reconnect"));
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(15));
            } else {
                if (++consecutive_hard_errors > 40) {
                    PTP_LOGW("PTP LiveView stalled (ok=%d rc=0x%04x); stopping worker", ok ? 1 : 0, rc);
                    char err[160];
                    std::snprintf(err, sizeof(err), "%s (rc=0x%04x)",
                                  NTR("Flujo PTP interrumpido · Pulsa Reconectar",
                                      "Fluxo PTP interrompido · Toque em Reconectar",
                                      "PTP stream stalled · Tap Reconnect"), rc);
                    set_ptp_status(err);
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(30));
            }
        }

        // Clean hardware teardown (pass ignore_stop=true so commands actually transmit after running=false!)
        if (vendor_id == kVendorNikon) {
            transaction(NIKON_OC_END_LV, {}, nullptr, nullptr, rc, 400, true);
        } else if (vendor_id == kVendorCanon) {
            std::vector<uint8_t> prop(12, 0);
            wr32le(prop.data(), 12);
            wr32le(prop.data() + 4, 0xD1B0u);
            wr32le(prop.data() + 8, 1u); // Restore camera TFT display
            transaction(CANON_OC_SET_PROP_EX, {}, &prop, nullptr, rc, 400, true);
            transaction(CANON_OC_SET_EVENT, {0}, nullptr, nullptr, rc, 400, true);
            transaction(CANON_OC_SET_REMOTE, {0}, nullptr, nullptr, rc, 400, true);
        }
        transaction(PTP_OC_CLOSE_SESSION, {}, nullptr, nullptr, rc, 400, true);

        if (sws) { sws_freeContext(sws); sws = nullptr; }
        if (av_frame) av_frame_free(&av_frame);
        if (av_pkt) av_packet_free(&av_pkt);
        if (mjpeg_ctx) avcodec_free_context(&mjpeg_ctx);
        alive.store(false, std::memory_order_release);
    }
};

PtpSession *g_ptp_session = nullptr;
std::mutex g_ptp_stop_mutex;

PtpSession *detach_ptp_session_locked() {
    PtpSession *old = g_ptp_session;
    g_ptp_session = nullptr;
    if (old) {
        old->running.store(false);
    }
    return old;
}

void finish_stop_ptp_session(PtpSession *old) {
    if (!old) return;
    old->running.store(false);
    if (old->worker.joinable()) old->worker.join();
    delete old;
}

void stop_active_ptp_session() {
    std::lock_guard<std::mutex> stop_lock(g_ptp_stop_mutex);
    PtpSession *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        old = detach_ptp_session_locked();
    }
    finish_stop_ptp_session(old);
}

std::string call_java_list_ptp() {
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_ptp_mutex); jvm = g_ptp_jvm; cls = g_ptp_host_class; mid = g_mid_ptp_list; }
    if (!jvm || !cls || !mid) return {};
    JniAttachGuard guard(jvm);
    if (!guard.env()) return {};
    auto jstr = static_cast<jstring>(guard.env()->CallStaticObjectMethod(cls, mid));
    if (guard.env()->ExceptionCheck()) { guard.env()->ExceptionClear(); return {}; }
    if (!jstr) return {};
    const char *utf = guard.env()->GetStringUTFChars(jstr, nullptr);
    std::string res = utf ? utf : "";
    if (utf) guard.env()->ReleaseStringUTFChars(jstr, utf);
    guard.env()->DeleteLocalRef(jstr);
    return res;
}

void call_java_ptp_start(const std::string &device_id, bool force_reconnect = false) {
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr; jmethodID mid_ex = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        jvm = g_ptp_jvm; cls = g_ptp_host_class;
        mid = g_mid_ptp_start; mid_ex = g_mid_ptp_start_ex;
    }
    if (!jvm || !cls || (!mid && !mid_ex)) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    jstring jdev = guard.env()->NewStringUTF(device_id.c_str());
    if (mid_ex) {
        guard.env()->CallStaticVoidMethod(cls, mid_ex, jdev, force_reconnect ? JNI_TRUE : JNI_FALSE);
    } else {
        guard.env()->CallStaticVoidMethod(cls, mid, jdev);
    }
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
    guard.env()->DeleteLocalRef(jdev);
}

void call_java_ptp_stop() {
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_ptp_mutex); jvm = g_ptp_jvm; cls = g_ptp_host_class; mid = g_mid_ptp_stop; }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    guard.env()->CallStaticVoidMethod(cls, mid);
    if (guard.env()->ExceptionCheck()) guard.env()->ExceptionClear();
}

void sync_ptp_capture_state(bool force_reconnect = false, const std::string &override_dev = {}) {
    bool want_active = false;
    std::string chosen_dev = override_dev;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        for (PtpSourceInst *inst : g_ptp_instances) {
            if (!inst || !inst->active) continue;
            if (inst->visible || !inst->deactivate_when_hidden) {
                want_active = true;
                if (chosen_dev.empty()) chosen_dev = inst->device_id;
                if (inst->visible) {
                    chosen_dev = inst->device_id;
                    break;
                }
            }
        }
    }
    if (want_active) {
        call_java_ptp_start(chosen_dev.empty() ? "default" : chosen_dev, force_reconnect);
    } else {
        set_ptp_status({});
        call_java_ptp_stop();
    }
}

} // namespace

void android_ptp_register() {
    obs_source_info info{};
    info.id = "android_ptp_camera";
    info.type = OBS_SOURCE_TYPE_INPUT;
    info.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_DO_NOT_DUPLICATE;
    info.icon_type = OBS_ICON_TYPE_CAMERA;
    info.get_name = [](void *) {
        return NTR("Cámara DSLR / Mirrorless USB (PTP)",
                   "Câmera DSLR / Mirrorless USB (PTP)",
                   "USB DSLR / Mirrorless Camera (PTP)");
    };
    info.get_defaults = [](obs_data_t *s) {
        obs_data_set_default_string(s, "device_id", "default");
        obs_data_set_default_bool(s, "enabled", true);
        obs_data_set_default_bool(s, "ptp_flip_v", false);
        obs_data_set_default_bool(s, "deactivate_when_hidden", false);
    };
    info.get_properties = [](void *data) {
        obs_properties_t *p = obs_properties_create();
        std::string raw = call_java_list_ptp();
        const bool hasPtp = !raw.empty();
        std::string liveStatus = get_ptp_status();
        std::string statusMsg = !liveStatus.empty()
            ? liveStatus
            : (hasPtp
                ? std::string(NTR("DSLR / Mirrorless PTP detectada · Lista para LiveView USB.",
                                  "DSLR / Mirrorless PTP detectada · Pronta para LiveView USB.",
                                  "PTP DSLR / Mirrorless detected · Ready for USB LiveView."))
                : std::string(NTR("Sin cámara DSLR PTP conectada (Canon/Nikon/Sony en modo PC/PTP). Para webcams/capturadoras usa la fuente USB (UVC).",
                                  "Nenhuma câmera DSLR PTP conectada (Canon/Nikon/Sony em modo PC/PTP). Para webcams/placas de captura use a fonte USB (UVC).",
                                  "No PTP DSLR camera connected (Canon/Nikon/Sony in PC/PTP mode). For webcams/capture cards use the USB (UVC) source.")));
        auto *st = obs_properties_add_text(p, "ptp_status_info", statusMsg.c_str(), OBS_TEXT_INFO);
        const bool isNormal = hasPtp || liveStatus.rfind("Activa", 0) == 0 ||
                              liveStatus.rfind("Ativa", 0) == 0 || liveStatus.rfind("Active", 0) == 0;
        obs_property_text_set_info_type(st, isNormal ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_properties_add_button(p, "ptp_reconnect_btn",
            NTR("Reconectar / Pedir permiso USB", "Reconectar / Pedir permissão USB", "Reconnect / Request USB permission"),
            [](obs_properties_t *, obs_property_t *, void *btnData) {
                auto *inst = static_cast<PtpSourceInst *>(btnData);
                std::string dev = "default";
                if (inst) {
                    std::lock_guard<std::mutex> lock(g_ptp_mutex);
                    inst->active = true;
                    dev = inst->device_id;
                }
                sync_ptp_capture_state(true, dev);
                return true;
            });
        obs_property_t *list = obs_properties_add_list(p, "device_id",
            NTR("Cámara USB PTP (Canon / Nikon / Sony)",
                "Câmera USB PTP (Canon / Nikon / Sony)",
                "USB PTP Camera (Canon / Nikon / Sony)"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
        obs_property_list_add_string(list,
            NTR("Automática (primera DSLR USB)",
                "Automática (primeira DSLR USB)",
                "Automatic (first USB DSLR)"),
            "default");
        size_t pos = 0;
        while (pos < raw.size()) {
            size_t nl = raw.find('\n', pos);
            std::string line = (nl == std::string::npos) ? raw.substr(pos) : raw.substr(pos, nl - pos);
            pos = (nl == std::string::npos) ? raw.size() : nl + 1;
            size_t tab = line.find('\t');
            if (tab != std::string::npos && tab > 0) {
                obs_property_list_add_string(list, line.substr(tab + 1).c_str(), line.substr(0, tab).c_str());
            }
        }
        (void)data;
        obs_properties_add_bool(p, "enabled",
            NTR("Activar captura LiveView PTP", "Ativar captura LiveView PTP", "Enable PTP LiveView capture"));
        obs_properties_add_bool(p, "ptp_flip_v",
            NTR("Voltear verticalmente", "Inverter verticalmente", "Flip vertically"));
        obs_properties_add_bool(p, "deactivate_when_hidden",
            NTR("Desactivar LiveView PTP al cambiar de escena",
                "Desativar LiveView PTP ao trocar de cena",
                "Deactivate PTP LiveView when hidden"));
        return p;
    };
    info.create = [](obs_data_t *s, obs_source_t *src) -> void * {
        auto *inst = new PtpSourceInst{};
        inst->source = src;
        const char *dev = obs_data_get_string(s, "device_id");
        inst->device_id = (dev && *dev) ? dev : "default";
        inst->active = obs_data_get_bool(s, "enabled");
        inst->visible = obs_source_showing(src);
        inst->deactivate_when_hidden = obs_data_get_bool(s, "deactivate_when_hidden");
        inst->flip_v.store(obs_data_get_bool(s, "ptp_flip_v"), std::memory_order_relaxed);
        obs_source_set_async_unbuffered(src, true);
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            g_ptp_instances.push_back(inst);
        }
        sync_ptp_capture_state(false);
        return inst;
    };
    info.update = [](void *data, obs_data_t *s) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        if (!inst) return;
        const char *dev = obs_data_get_string(s, "device_id");
        const std::string next_dev = (dev && *dev) ? dev : "default";
        bool dev_changed = false;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            dev_changed = (inst->device_id != next_dev);
            inst->device_id = next_dev;
            inst->active = obs_data_get_bool(s, "enabled");
            inst->deactivate_when_hidden = obs_data_get_bool(s, "deactivate_when_hidden");
            inst->flip_v.store(obs_data_get_bool(s, "ptp_flip_v"), std::memory_order_relaxed);
        }
        sync_ptp_capture_state(dev_changed);
    };
    info.show = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        if (!inst) return;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            inst->visible = true;
        }
        sync_ptp_capture_state(false);
    };
    info.hide = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        if (!inst) return;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            inst->visible = false;
        }
        sync_ptp_capture_state(false);
    };
    info.destroy = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        bool empty = false;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            g_ptp_instances.erase(std::remove(g_ptp_instances.begin(), g_ptp_instances.end(), inst), g_ptp_instances.end());
            empty = g_ptp_instances.empty();
        }
        if (empty) {
            set_ptp_status({});
            stop_active_ptp_session();
            call_java_ptp_stop();
        } else {
            sync_ptp_capture_state(false);
        }
        delete inst;
    };
    obs_register_source(&info);
}

void android_ptp_shutdown() {
    set_ptp_status({});
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        g_ptp_instances.clear();
    }
    stop_active_ptp_session();
    call_java_ptp_stop();
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_registerPtpHost(JNIEnv *env, jclass, jclass hostClass) {
    std::lock_guard<std::mutex> lock(g_ptp_mutex);
    if (g_ptp_host_class) return;
    env->GetJavaVM(&g_ptp_jvm);
    g_ptp_host_class = static_cast<jclass>(env->NewGlobalRef(hostClass));
    if (!g_ptp_host_class) return;
    g_mid_ptp_list = env->GetStaticMethodID(g_ptp_host_class, "listPtpDevicesStatic", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_mid_ptp_list = nullptr; }
    g_mid_ptp_start = env->GetStaticMethodID(g_ptp_host_class, "startStatic", "(Ljava/lang/String;)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_mid_ptp_start = nullptr; }
    g_mid_ptp_start_ex = env->GetStaticMethodID(g_ptp_host_class, "startStatic", "(Ljava/lang/String;Z)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_mid_ptp_start_ex = nullptr; }
    g_mid_ptp_stop = env->GetStaticMethodID(g_ptp_host_class, "stopStatic", "()V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_mid_ptp_stop = nullptr; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_startPtpCapture(JNIEnv *, jclass, jint fd, jint vendorId, jint epIn, jint epOut, jint maxPkt) {
    AndroidCallbackScope callback;
    if (!callback || fd < 0 || epIn <= 0 || epOut <= 0) return JNI_FALSE;
    stop_active_ptp_session();
    auto *sess = new PtpSession();
    sess->fd = int(fd);
    sess->vendor_id = uint16_t(vendorId & 0xFFFF);
    sess->ep_in = uint8_t(epIn & 0xFF);
    sess->ep_out = uint8_t(epOut & 0xFF);
    sess->max_pkt = std::max(64, int(maxPkt));
    sess->running.store(true);
    sess->alive.store(true);
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        g_ptp_session = sess;
        sess->worker = std::thread([sess]() { sess->run_loop(); });
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_stopPtpCapture(JNIEnv *, jclass) {
    stop_active_ptp_session();
    set_ptp_status({});
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_isPtpCaptureRunning(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_ptp_mutex);
    return (g_ptp_session && g_ptp_session->running.load() && g_ptp_session->alive.load(std::memory_order_acquire))
        ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_getPtpStatus(JNIEnv *env, jclass) {
    std::string st = get_ptp_status();
    return env->NewStringUTF(st.c_str());
}
