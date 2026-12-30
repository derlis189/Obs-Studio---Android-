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
#include <unistd.h>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libswscale/swscale.h>
}

#include <algorithm>
#include <atomic>
#include <chrono>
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
constexpr uint16_t PTP_RC_SESSION_ALREADY_OPEN = 0x201E;

// Vendor LiveView opcodes
constexpr uint16_t NIKON_OC_START_LV       = 0x9201;
constexpr uint16_t NIKON_OC_END_LV         = 0x9202;
constexpr uint16_t NIKON_OC_GET_LV_IMG     = 0x9203;
constexpr uint16_t CANON_OC_SET_PROP_EX    = 0x9110;
constexpr uint16_t CANON_OC_SET_REMOTE     = 0x9114;
constexpr uint16_t CANON_OC_SET_EVENT      = 0x9115;
constexpr uint16_t CANON_OC_GET_VF_DATA    = 0x9153;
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

std::mutex g_ptp_mutex;
JavaVM *g_ptp_jvm = nullptr;
jclass g_ptp_host_class = nullptr;
jmethodID g_mid_ptp_list = nullptr;
jmethodID g_mid_ptp_start = nullptr;
jmethodID g_mid_ptp_stop = nullptr;
std::vector<obs_source_t *> g_ptp_sources;

struct PtpSession {
    std::atomic<bool> running{false};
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

    bool bulk_write(const uint8_t *data, size_t len, unsigned timeout_ms = 500) {
        size_t sent = 0;
        while (sent < len && running.load()) {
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
        return sent == len;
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

    bool read_container(uint16_t &out_type, uint16_t &out_code, std::vector<uint8_t> &payload, unsigned timeout_ms = 500) {
        uint8_t first[kMaxBulkChunk];
        int r = bulk_read_once(first, sizeof(first), timeout_ms);
        if (r < 12) return false;
        uint32_t total = 0;
#ifdef OBS_RUST_CORE
        if (!obs_rust_ptp_decode_header(first, size_t(r), &total, &out_type, &out_code)) return false;
#else
        total = rd32le(first);
        out_type = rd16le(first + 4);
        out_code = rd16le(first + 6);
        if (total < 12 || total > 16u * 1024u * 1024u) return false;
#endif
        const uint32_t payload_total = total - 12;
        payload.resize(payload_total);
        size_t got = size_t(r);
        size_t copied = 0;
        if (r > 12) {
            copied = std::min<size_t>(size_t(r - 12), size_t(payload_total));
            std::memcpy(payload.data(), first + 12, copied);
        }
        while (got < total && running.load()) {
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
                     std::vector<uint8_t> *recv_data, uint16_t &resp_code) {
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
        if (!bulk_write(cmd_stack, cmd_len)) return false;

        if (send_data && !send_data->empty()) {
            uint32_t dlen = 12 + uint32_t(send_data->size());
            scratch_tx.resize(dlen);
            wr32le(scratch_tx.data(), dlen);
            wr16le(scratch_tx.data() + 4, PTP_CONTAINER_DATA);
            wr16le(scratch_tx.data() + 6, opcode);
            wr32le(scratch_tx.data() + 8, tid);
            std::memcpy(scratch_tx.data() + 12, send_data->data(), send_data->size());
            if (!bulk_write(scratch_tx.data(), scratch_tx.size())) return false;
        }

        for (int tries = 0; tries < 2; ++tries) {
            uint16_t ctype = 0, ccode = 0;
            if (!read_container(ctype, ccode, scratch_rx)) return false;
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

    void deliver_jpeg(const std::vector<uint8_t> &buf) {
        if (buf.size() < 64) return;
        // Locate JPEG SOI (FF D8 FF) inside camera LiveView payload via Rust NEON scanner
        size_t soi = 0;
        bool found = false;
#ifdef OBS_RUST_CORE
        const intptr_t idx = obs_rust_ptp_find_jpeg_soi(buf.data(), buf.size(), 1024);
        if (idx >= 0) { soi = size_t(idx); found = true; }
#else
        const size_t scan_limit = std::min<size_t>(buf.size() - 2, 1024);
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
        const size_t jpg_len = buf.size() - soi;
        if (jpg_len < 64) return;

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
            obs_source_frame f{};
            f.width = uint32_t(w);
            f.height = uint32_t(h);
            f.format = VIDEO_FORMAT_I420;
            f.full_range = true;
            f.timestamp = os_gettime_ns();
            const bool bt709 = (av_frame->colorspace == AVCOL_SPC_BT709);
            video_format_get_parameters(bt709 ? VIDEO_CS_709 : VIDEO_CS_601, VIDEO_RANGE_FULL,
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
                if (!sws || sws_w != w || sws_h != h || sws_fmt != av_frame->format) {
                    if (sws) sws_freeContext(sws);
                    sws = sws_getContext(w, h, AVPixelFormat(av_frame->format), w, h, AV_PIX_FMT_YUV420P,
                                         SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
                    sws_w = w; sws_h = h; sws_fmt = av_frame->format;
                    i420_buf.resize(size_t(w) * h * 3 / 2);
                }
                if (!sws) continue;
                uint8_t *dst[3] = {
                    i420_buf.data(),
                    i420_buf.data() + size_t(w) * h,
                    i420_buf.data() + size_t(w) * h * 5 / 4
                };
                int dst_ls[3] = {w, w / 2, w / 2};
                sws_scale(sws, av_frame->data, av_frame->linesize, 0, h, dst, dst_ls);
                f.data[0] = dst[0]; f.data[1] = dst[1]; f.data[2] = dst[2];
                f.linesize[0] = uint32_t(w); f.linesize[1] = uint32_t(w / 2); f.linesize[2] = uint32_t(w / 2);
            }

            std::vector<obs_source_t *> refs;
            {
                std::lock_guard<std::mutex> lock(g_ptp_mutex);
                for (obs_source_t *s : g_ptp_sources) {
                    if (auto *r = obs_source_get_ref(s)) refs.push_back(r);
                }
            }
            for (obs_source_t *r : refs) {
                obs_source_output_video(r, &f);
                obs_source_release(r);
            }
            if (++frames == 1 || (frames % 150) == 0) {
                PTP_LOGI("PTP LiveView delivered frame #%llu (%dx%d vid=0x%04x)",
                         (unsigned long long)frames, w, h, vendor_id);
            }
        }
    }

    void run_loop() {
        uint16_t rc = 0;
        if (!transaction(PTP_OC_OPEN_SESSION, {1}, nullptr, nullptr, rc) ||
            (rc != PTP_RC_OK && rc != PTP_RC_SESSION_ALREADY_OPEN)) {
            PTP_LOGE("PTP OpenSession failed (rc=0x%04x vid=0x%04x)", rc, vendor_id);
            return;
        }
        PTP_LOGI("PTP session opened (vid=0x%04x epIn=0x%02x epOut=0x%02x)", vendor_id, ep_in, ep_out);

        if (vendor_id == kVendorNikon) {
            transaction(NIKON_OC_START_LV, {}, nullptr, nullptr, rc);
            PTP_LOGI("Nikon StartLiveView rc=0x%04x", rc);
        } else if (vendor_id == kVendorCanon) {
            transaction(CANON_OC_SET_REMOTE, {1}, nullptr, nullptr, rc);
            transaction(CANON_OC_SET_EVENT, {1}, nullptr, nullptr, rc);
            // Set Evf_OutputDevice (0xD1B0) = PC (2)
            std::vector<uint8_t> prop(12, 0);
            wr32le(prop.data(), 12);
            wr32le(prop.data() + 4, 0xD1B0u);
            wr32le(prop.data() + 8, 2u);
            transaction(CANON_OC_SET_PROP_EX, {}, &prop, nullptr, rc);
            PTP_LOGI("Canon EOS LiveView enabled rc=0x%04x", rc);
        } else if (vendor_id == kVendorSony) {
            transaction(SONY_OC_SDIO_CONNECT, {1, 0, 0}, nullptr, nullptr, rc);
            transaction(SONY_OC_SDIO_CONNECT, {2, 0, 0}, nullptr, nullptr, rc);
            std::vector<uint8_t> ext;
            transaction(SONY_OC_SDIO_GET_EXT, {0x00C8}, nullptr, &ext, rc);
            transaction(SONY_OC_SDIO_CONNECT, {3, 0, 0}, nullptr, nullptr, rc);
            PTP_LOGI("Sony SDIO LiveView connected rc=0x%04x", rc);
        } else {
            // Generic fallback: attempt Nikon-style LiveView start
            transaction(NIKON_OC_START_LV, {}, nullptr, nullptr, rc);
        }

        std::vector<uint8_t> payload;
        payload.reserve(256 * 1024);
        int consecutive_errors = 0;
        while (running.load()) {
            const auto t0 = std::chrono::steady_clock::now();
            payload.clear();
            bool ok = false;
            if (vendor_id == kVendorCanon) {
                ok = transaction(CANON_OC_GET_VF_DATA, {0x00100000u}, nullptr, &payload, rc);
            } else if (vendor_id == kVendorSony) {
                ok = transaction(PTP_OC_GET_OBJECT, {SONY_LV_OBJECT_HANDLE}, nullptr, &payload, rc);
            } else {
                ok = transaction(NIKON_OC_GET_LV_IMG, {}, nullptr, &payload, rc);
            }

            if (ok && rc == PTP_RC_OK && !payload.empty()) {
                consecutive_errors = 0;
                deliver_jpeg(payload);
                // Pace polling to <= 30 FPS to avoid overheating phone & DSLR sensor
                const auto elapsed = std::chrono::steady_clock::now() - t0;
                const auto budget = std::chrono::milliseconds(33);
                if (elapsed < budget) {
                    std::this_thread::sleep_for(budget - elapsed);
                }
            } else {
                if (++consecutive_errors > 40) {
                    PTP_LOGW("PTP LiveView stalled (rc=0x%04x); stopping worker", rc);
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(30));
            }
        }

        if (vendor_id == kVendorNikon) {
            transaction(NIKON_OC_END_LV, {}, nullptr, nullptr, rc);
        }
        transaction(PTP_OC_CLOSE_SESSION, {}, nullptr, nullptr, rc);

        if (sws) { sws_freeContext(sws); sws = nullptr; }
        if (av_frame) av_frame_free(&av_frame);
        if (av_pkt) av_packet_free(&av_pkt);
        if (mjpeg_ctx) avcodec_free_context(&mjpeg_ctx);
    }
};

PtpSession *g_ptp_session = nullptr;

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

void call_java_ptp_start(const std::string &device_id) {
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_ptp_mutex); jvm = g_ptp_jvm; cls = g_ptp_host_class; mid = g_mid_ptp_start; }
    if (!jvm || !cls || !mid) return;
    JniAttachGuard guard(jvm);
    if (!guard.env()) return;
    jstring jdev = guard.env()->NewStringUTF(device_id.c_str());
    guard.env()->CallStaticVoidMethod(cls, mid, jdev);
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

struct PtpSourceInst {
    obs_source_t *source{};
    std::string device_id{"default"};
    bool active{true};
    bool deactivate_when_hidden{false};
};

} // namespace

void android_ptp_register() {
    obs_source_info info{};
    info.id = "android_ptp_camera";
    info.type = OBS_SOURCE_TYPE_INPUT;
    info.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_DO_NOT_DUPLICATE;
    info.icon_type = OBS_ICON_TYPE_CAMERA;
    info.get_name = [](void *) { return NTR("Cámara DSLR / Mirrorless USB (PTP)", "Câmera DSLR / Mirrorless USB (PTP)", "USB DSLR / Mirrorless Camera (PTP)"); };
    info.get_defaults = [](obs_data_t *s) {
        obs_data_set_default_string(s, "device_id", "default");
        obs_data_set_default_bool(s, "enabled", true);
        obs_data_set_default_bool(s, "deactivate_when_hidden", false);
    };
    info.get_properties = [](void *) {
        obs_properties_t *p = obs_properties_create();
        std::string raw = call_java_list_ptp();
        const bool hasPtp = !raw.empty();
        auto *st = obs_properties_add_text(p, "ptp_status_info",
            hasPtp
                ? "DSLR / Mirrorless PTP detectada · Lista para LiveView USB."
                : "Sin cámara DSLR PTP conectada (Canon/Nikon/Sony en modo PC/PTP). Para webcams/capturadoras usa la fuente USB (UVC).",
            OBS_TEXT_INFO);
        obs_property_text_set_info_type(st, hasPtp ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_property_t *list = obs_properties_add_list(p, "device_id", "Cámara USB PTP (Canon / Nikon / Sony)",
                                                       OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
        obs_property_list_add_string(list, "Automática (primera DSLR USB)", "default");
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
        obs_properties_add_bool(p, "enabled", "Activar captura LiveView PTP");
        obs_properties_add_bool(p, "deactivate_when_hidden", "Desactivar LiveView PTP al cambiar de escena");
        return p;
    };
    info.create = [](obs_data_t *s, obs_source_t *src) -> void * {
        auto *inst = new PtpSourceInst{};
        inst->source = src;
        const char *dev = obs_data_get_string(s, "device_id");
        inst->device_id = (dev && *dev) ? dev : "default";
        inst->active = obs_data_get_bool(s, "enabled");
        inst->deactivate_when_hidden = obs_data_get_bool(s, "deactivate_when_hidden");
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            g_ptp_sources.push_back(src);
        }
        if (inst->active) call_java_ptp_start(inst->device_id);
        return inst;
    };
    info.update = [](void *data, obs_data_t *s) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        const char *dev = obs_data_get_string(s, "device_id");
        inst->device_id = (dev && *dev) ? dev : "default";
        inst->active = obs_data_get_bool(s, "enabled");
        inst->deactivate_when_hidden = obs_data_get_bool(s, "deactivate_when_hidden");
        if (inst->active) call_java_ptp_start(inst->device_id);
        else call_java_ptp_stop();
    };
    info.show = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        if (inst && inst->active) call_java_ptp_start(inst->device_id);
    };
    info.hide = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        if (!inst || !inst->deactivate_when_hidden) return;
        bool any_showing = false;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            for (obs_source_t *s : g_ptp_sources) {
                if (s && s != inst->source && obs_source_showing(s)) { any_showing = true; break; }
            }
        }
        if (!any_showing) call_java_ptp_stop();
    };
    info.destroy = [](void *data) {
        auto *inst = static_cast<PtpSourceInst *>(data);
        bool empty = false;
        {
            std::lock_guard<std::mutex> lock(g_ptp_mutex);
            g_ptp_sources.erase(std::remove(g_ptp_sources.begin(), g_ptp_sources.end(), inst->source), g_ptp_sources.end());
            empty = g_ptp_sources.empty();
        }
        if (empty) {
            call_java_ptp_stop();
            PtpSession *old = nullptr;
            {
                std::lock_guard<std::mutex> lock(g_ptp_mutex);
                old = detach_ptp_session_locked();
            }
            finish_stop_ptp_session(old);
        }
        delete inst;
    };
    obs_register_source(&info);
}

void android_ptp_shutdown() {
    call_java_ptp_stop();
    PtpSession *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        old = detach_ptp_session_locked();
        g_ptp_sources.clear();
    }
    finish_stop_ptp_session(old);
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
    g_mid_ptp_stop = env->GetStaticMethodID(g_ptp_host_class, "stopStatic", "()V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_mid_ptp_stop = nullptr; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_startPtpCapture(JNIEnv *, jclass, jint fd, jint vendorId, jint epIn, jint epOut, jint maxPkt) {
    AndroidCallbackScope callback;
    if (!callback || fd < 0 || epIn <= 0 || epOut <= 0) return JNI_FALSE;
    PtpSession *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        old = detach_ptp_session_locked();
    }
    finish_stop_ptp_session(old);
    auto *sess = new PtpSession();
    sess->fd = int(fd);
    sess->vendor_id = uint16_t(vendorId & 0xFFFF);
    sess->ep_in = uint8_t(epIn & 0xFF);
    sess->ep_out = uint8_t(epOut & 0xFF);
    sess->max_pkt = std::max(64, int(maxPkt));
    sess->running.store(true);
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        g_ptp_session = sess;
        sess->worker = std::thread([sess]() { sess->run_loop(); });
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_stopPtpCapture(JNIEnv *, jclass) {
    PtpSession *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ptp_mutex);
        old = detach_ptp_session_locked();
    }
    finish_stop_ptp_session(old);
}
