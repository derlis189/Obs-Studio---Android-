// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <android/hardware_buffer.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <graphics/graphics.h>
#include <cstdint>
#include <list>
#include <unordered_map>

enum class AndroidOesBlitMode {
    OpaqueLinear = 0,     // RGB with alpha=1.0, GL_LINEAR
    PreserveAlphaLinear,  // RGBA as-is, GL_LINEAR
    SideBySideAlphaPack,  // Left half RGB + right half alpha in R, GL_NEAREST
    VerticalDualBgAlpha,  // Top half over black + bottom half over white -> straight RGBA, GL_NEAREST
    ChromaKeyAlpha,       // Live page with reserved key color #0102fd -> transparent, GL_NEAREST
};

enum class AndroidOesColorFix {
    None = 0,
    SwapRB = 1,
    SwapUV = 2,
};

bool android_oes_ensure_ready();
void android_oes_shutdown();
uint64_t android_ahb_cache_key(AHardwareBuffer *ahb);

struct AndroidAhbSink {
    // Bounded to match typical ImageReader pool size so closing a reader never strands excess Gralloc buffers.
    static constexpr size_t kMaxCachedImages = 4;

    struct CachedImage {
        uint64_t key{0};
        AHardwareBuffer *ahb{nullptr};
        EGLImageKHR img{EGL_NO_IMAGE_KHR};
    };

    gs_texture_t *obs_tex{nullptr};
    uint32_t tex_w{0};
    uint32_t tex_h{0};
    GLuint fbo{0};
    GLuint oes_tex{0};
    bool fbo_ready{false};
    bool oes_params_set{false};
    bool logged_active{false};
    bool logged_ahb_format{false};
    AndroidOesBlitMode last_filter_mode{AndroidOesBlitMode::OpaqueLinear};
    EGLDisplay cached_dpy{EGL_NO_DISPLAY};
    std::list<CachedImage> img_lru;
    std::unordered_map<uint64_t, std::list<CachedImage>::iterator> img_index;

    void clear_img_cache();
    void release_imports();
    void destroy_gl_resources();

    // Blits an AHardwareBuffer into obs_tex (creating/resizing obs_tex as needed).
    // Caller must be on the OBS graphics thread (inside video_render / obs_enter_graphics).
    // Returns true if obs_tex is valid and updated.
    bool blit(AHardwareBuffer *ahb, uint32_t dst_w, uint32_t dst_h, AndroidOesBlitMode mode,
              bool transient_img = false, AndroidOesColorFix color_fix = AndroidOesColorFix::None);

    // Blits an already-updated GL_TEXTURE_EXTERNAL_OES texture (e.g. Android SurfaceTexture)
    // using its 4x4 column-major transform matrix into obs_tex.
    bool blit_external_tex(GLuint external_oes_tex, uint32_t dst_w, uint32_t dst_h,
                           const float tex_matrix[16],
                           AndroidOesColorFix color_fix = AndroidOesColorFix::None);
};
