// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <android/hardware_buffer.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <graphics/graphics.h>
#include <cstdint>
#include <unordered_map>

enum class AndroidOesBlitMode {
    OpaqueLinear = 0,     // RGB with alpha=1.0, GL_LINEAR
    PreserveAlphaLinear,  // RGBA as-is, GL_LINEAR
    SideBySideAlphaPack,  // Left half RGB + right half alpha in R, GL_NEAREST
};

bool android_oes_ensure_ready();
void android_oes_shutdown();

struct AndroidAhbSink {
    static constexpr size_t kMaxCachedImages = 4;

    gs_texture_t *obs_tex{nullptr};
    uint32_t tex_w{0};
    uint32_t tex_h{0};
    GLuint fbo{0};
    GLuint oes_tex{0};
    bool fbo_ready{false};
    bool oes_params_set{false};
    bool logged_active{false};
    AndroidOesBlitMode last_filter_mode{AndroidOesBlitMode::OpaqueLinear};
    EGLDisplay cached_dpy{EGL_NO_DISPLAY};
    std::unordered_map<AHardwareBuffer *, EGLImageKHR> img_cache;

    void clear_img_cache();
    void destroy_gl_resources();

    // Blits an AHardwareBuffer into obs_tex (creating/resizing obs_tex as needed).
    // Caller must be on the OBS graphics thread (inside video_render / obs_enter_graphics).
    // Returns true if obs_tex is valid and updated.
    bool blit(AHardwareBuffer *ahb, uint32_t dst_w, uint32_t dst_h, AndroidOesBlitMode mode,
              bool transient_img = false);
};
