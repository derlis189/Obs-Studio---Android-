// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstdint>
#include <cstddef>
#include <string>

struct AndroidUvcControls {
    bool enabled{false};
    bool wb_auto{true};
    int wb_temp{4600};      // Kelvin 2800..6500
    bool exp_auto{true};
    int exp_abs{50};        // 1..100 normalized
    int brightness{0};      // -100..100 normalized
    int contrast{0};        // -100..100 normalized
    int saturation{0};      // -100..100 normalized
    int sharpness{0};       // -100..100 normalized
    int gain{-1};           // -1 = unchanged, 0..100 normalized
    int power_line{-1};     // -1 = unchanged, 0=Off, 1=50Hz, 2=60Hz
    bool focus_auto{true};
    int focus_abs{50};      // 0..100 normalized
    int zoom_abs{0};        // 0..100 normalized
};

void android_uvc_deliver_yuy2(const char *session_key, const uint8_t *data, uint32_t width, uint32_t height, uint64_t timestamp_ns);
void android_uvc_deliver_uyvy(const char *session_key, const uint8_t *data, uint32_t width, uint32_t height, uint64_t timestamp_ns);
void android_uvc_deliver_nv12(const char *session_key, const uint8_t *y, const uint8_t *uv, uint32_t stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709);
void android_uvc_deliver_i420(const char *session_key, const uint8_t *y, const uint8_t *u, const uint8_t *v,
                              uint32_t y_stride, uint32_t u_stride, uint32_t v_stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709);
void android_uvc_deliver_i422(const char *session_key, const uint8_t *y, const uint8_t *u, const uint8_t *v,
                              uint32_t y_stride, uint32_t u_stride, uint32_t v_stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709);
void android_uvc_apply_controls(const std::string &session_key, const AndroidUvcControls &ctrl);
std::string android_uvc_get_status(const std::string &session_key);
void android_uvc_stop_all();
