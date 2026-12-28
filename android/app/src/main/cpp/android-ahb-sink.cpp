// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-ahb-sink.h"
#include <GLES2/gl2ext.h>
#include <dlfcn.h>
#include <util/base.h>
#ifndef GL_FRAMEBUFFER_SRGB
#define GL_FRAMEBUFFER_SRGB 0x8DB9
#endif

namespace {

using PFN_eglGetNativeClientBufferANDROID =
    EGLClientBuffer(EGLAPIENTRYP)(const struct AHardwareBuffer *buffer);
using PFN_eglCreateImageKHR =
    EGLImageKHR(EGLAPIENTRYP)(EGLDisplay dpy, EGLContext ctx, EGLenum target,
                              EGLClientBuffer buffer, const EGLint *attrib_list);
using PFN_eglDestroyImageKHR =
    EGLBoolean(EGLAPIENTRYP)(EGLDisplay dpy, EGLImageKHR image);
using PFN_glEGLImageTargetTexture2DOES = void (*)(GLenum target, void *image);

struct OesRuntime {
    bool initialized{false};
    bool supported{false};
    PFN_eglGetNativeClientBufferANDROID get_native_client_buffer{};
    PFN_eglCreateImageKHR create_image{};
    PFN_eglDestroyImageKHR destroy_image{};
    PFN_glEGLImageTargetTexture2DOES image_target_tex2d{};
    GLuint prog_opaque{0};
    GLuint prog_alpha{0};
    GLuint prog_alpha_pack{0};
    GLuint prog_dual_bg{0};
    GLuint prog_chroma_key{0};
    GLuint vao{0};
};

OesRuntime g_rt;

constexpr const char *kOesVS = R"(#version 300 es
out vec2 v_uv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0,
                    (gl_VertexID == 2) ? 3.0 : -1.0);
    gl_Position = vec4(pos, 0.0, 1.0);
    v_uv = pos * 0.5 + 0.5;
}
)";

constexpr const char *kOesOpaqueFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(u_tex, v_uv).rgb, 1.0);
}
)";

constexpr const char *kOesAlphaFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
out vec4 fragColor;
void main() {
    fragColor = texture(u_tex, v_uv);
}
)";

constexpr const char *kOesAlphaPackFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
out vec4 fragColor;
void main() {
    vec2 rgb_uv = vec2(v_uv.x * 0.5, v_uv.y);
    vec2 a_uv = vec2(0.5 + v_uv.x * 0.5, v_uv.y);
    vec3 rgb = texture(u_tex, rgb_uv).rgb;
    float a = texture(u_tex, a_uv).r;
    fragColor = vec4(rgb, a);
}
)";

constexpr const char *kOesVerticalDualBgFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
out vec4 fragColor;
void main() {
    vec2 b_uv = vec2(v_uv.x, v_uv.y * 0.5);
    vec2 w_uv = vec2(v_uv.x, 0.5 + v_uv.y * 0.5);
    vec3 b = texture(u_tex, b_uv).rgb;
    vec3 w = texture(u_tex, w_uv).rgb;
    float inv_a = clamp(dot(max(w - b, vec3(0.0)), vec3(1.0 / 3.0)), 0.0, 1.0);
    float a = 1.0 - inv_a;
    vec3 rgb = (a > 0.004) ? clamp(b / a, 0.0, 1.0) : vec3(0.0);
    fragColor = vec4(rgb, a);
}
)";

constexpr const char *kOesChromaKeyFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
out vec4 fragColor;
void main() {
    vec4 c = texture(u_tex, v_uv);
    vec3 d = abs(c.rgb - vec3(1.0 / 255.0, 2.0 / 255.0, 253.0 / 255.0));
    if (max(d.r, max(d.g, d.b)) < 0.01) {
        fragColor = vec4(0.0);
    } else {
        fragColor = vec4(c.rgb, 1.0);
    }
}
)";

GLuint compile_shader(GLenum type, const char *src) {
    GLuint sh = glCreateShader(type);
    if (!sh) return 0;
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {};
        glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
        blog(LOG_ERROR, "[android-ahb-sink] GLES shader error: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

GLuint link_program(GLuint vs, const char *fs_src) {
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!fs) return 0;
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512] = {};
        glGetProgramInfoLog(prog, sizeof(log), nullptr, log);
        blog(LOG_ERROR, "[android-ahb-sink] GLES link error: %s", log);
        glDeleteProgram(prog);
        return 0;
    }
    GLint loc = glGetUniformLocation(prog, "u_tex");
    if (loc >= 0) {
        GLint prev = 0;
        glGetIntegerv(GL_CURRENT_PROGRAM, &prev);
        glUseProgram(prog);
        glUniform1i(loc, 0);
        glUseProgram(GLuint(prev));
    }
    return prog;
}

GLuint program_for_mode(AndroidOesBlitMode mode) {
    switch (mode) {
    case AndroidOesBlitMode::PreserveAlphaLinear:
        return g_rt.prog_alpha;
    case AndroidOesBlitMode::SideBySideAlphaPack:
        return g_rt.prog_alpha_pack;
    case AndroidOesBlitMode::VerticalDualBgAlpha:
        return g_rt.prog_dual_bg;
    case AndroidOesBlitMode::ChromaKeyAlpha:
        return g_rt.prog_chroma_key;
    case AndroidOesBlitMode::OpaqueLinear:
    default:
        return g_rt.prog_opaque;
    }
}

} // namespace

bool android_oes_ensure_ready() {
    if (g_rt.initialized) return g_rt.supported;
    g_rt.initialized = true;
    g_rt.get_native_client_buffer =
        reinterpret_cast<PFN_eglGetNativeClientBufferANDROID>(
            eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    g_rt.create_image =
        reinterpret_cast<PFN_eglCreateImageKHR>(eglGetProcAddress("eglCreateImageKHR"));
    g_rt.destroy_image =
        reinterpret_cast<PFN_eglDestroyImageKHR>(eglGetProcAddress("eglDestroyImageKHR"));
    g_rt.image_target_tex2d =
        reinterpret_cast<PFN_glEGLImageTargetTexture2DOES>(
            eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (!g_rt.get_native_client_buffer || !g_rt.create_image ||
        !g_rt.destroy_image || !g_rt.image_target_tex2d) {
        blog(LOG_WARNING, "[android-ahb-sink] EGLImage/OES extensions unavailable");
        return false;
    }
    GLuint vs = compile_shader(GL_VERTEX_SHADER, kOesVS);
    if (!vs) return false;
    g_rt.prog_opaque = link_program(vs, kOesOpaqueFS);
    g_rt.prog_alpha = link_program(vs, kOesAlphaFS);
    g_rt.prog_alpha_pack = link_program(vs, kOesAlphaPackFS);
    g_rt.prog_dual_bg = link_program(vs, kOesVerticalDualBgFS);
    g_rt.prog_chroma_key = link_program(vs, kOesChromaKeyFS);
    glDeleteShader(vs);
    if (!g_rt.prog_opaque || !g_rt.prog_alpha || !g_rt.prog_alpha_pack ||
        !g_rt.prog_dual_bg || !g_rt.prog_chroma_key) {
        android_oes_shutdown();
        g_rt.initialized = true;
        return false;
    }
    glGenVertexArrays(1, &g_rt.vao);
    g_rt.supported = true;
    blog(LOG_INFO, "[android-ahb-sink] Shared zero-copy AHardwareBuffer -> EGLImage -> OES runtime ready");
    return true;
}

void android_oes_shutdown() {
    if (g_rt.prog_opaque) { glDeleteProgram(g_rt.prog_opaque); g_rt.prog_opaque = 0; }
    if (g_rt.prog_alpha) { glDeleteProgram(g_rt.prog_alpha); g_rt.prog_alpha = 0; }
    if (g_rt.prog_alpha_pack) { glDeleteProgram(g_rt.prog_alpha_pack); g_rt.prog_alpha_pack = 0; }
    if (g_rt.prog_dual_bg) { glDeleteProgram(g_rt.prog_dual_bg); g_rt.prog_dual_bg = 0; }
    if (g_rt.prog_chroma_key) { glDeleteProgram(g_rt.prog_chroma_key); g_rt.prog_chroma_key = 0; }
    if (g_rt.vao) { glDeleteVertexArrays(1, &g_rt.vao); g_rt.vao = 0; }
    g_rt.initialized = false;
    g_rt.supported = false;
}

uint64_t android_ahb_cache_key(AHardwareBuffer *ahb) {
    if (!ahb) return 0;
    using PFN_AHardwareBuffer_getId = int (*)(const AHardwareBuffer *, uint64_t *);
    static const PFN_AHardwareBuffer_getId get_id_fn = []() {
        return reinterpret_cast<PFN_AHardwareBuffer_getId>(dlsym(RTLD_DEFAULT, "AHardwareBuffer_getId"));
    }();
    if (get_id_fn) {
        uint64_t id = 0;
        if (get_id_fn(ahb, &id) == 0 && id != 0) {
            return id;
        }
    }
    return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(ahb));
}

void AndroidAhbSink::clear_img_cache() {
    if (oes_tex) glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    for (auto &entry : img_lru) {
        if (entry.img != EGL_NO_IMAGE_KHR && cached_dpy != EGL_NO_DISPLAY && g_rt.destroy_image) {
            g_rt.destroy_image(cached_dpy, entry.img);
        }
        if (entry.ahb) AHardwareBuffer_release(entry.ahb);
    }
    img_index.clear();
    img_lru.clear();
    cached_dpy = EGL_NO_DISPLAY;
}

void AndroidAhbSink::release_imports() {
    clear_img_cache();
    if (oes_tex) { glDeleteTextures(1, &oes_tex); oes_tex = 0; }
    oes_params_set = false;
}

void AndroidAhbSink::destroy_gl_resources() {
    release_imports();
    if (fbo) { glDeleteFramebuffers(1, &fbo); fbo = 0; }
    if (obs_tex) { gs_texture_destroy(obs_tex); obs_tex = nullptr; }
    tex_w = 0;
    tex_h = 0;
    fbo_ready = false;
    logged_active = false;
}

bool AndroidAhbSink::blit(AHardwareBuffer *ahb, uint32_t dst_w, uint32_t dst_h,
                          AndroidOesBlitMode mode, bool transient_img) {
    if (!ahb || dst_w == 0 || dst_h == 0) return false;
    if (!android_oes_ensure_ready()) return false;

    EGLDisplay dpy = eglGetCurrentDisplay();
    if (dpy == EGL_NO_DISPLAY) return false;
    const bool size_changed = (!obs_tex || tex_w != dst_w || tex_h != dst_h);
    if (size_changed || (cached_dpy != EGL_NO_DISPLAY && cached_dpy != dpy)) {
        clear_img_cache();
    }
    cached_dpy = dpy;

    EGLImageKHR img = EGL_NO_IMAGE_KHR;
    if (transient_img) {
        EGLClientBuffer cb = g_rt.get_native_client_buffer(ahb);
        if (!cb) return false;
        const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
        img = g_rt.create_image(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, attrs);
        if (img == EGL_NO_IMAGE_KHR) return false;
    } else {
        const uint64_t key = android_ahb_cache_key(ahb);
        auto it = img_index.find(key);
        if (it != img_index.end()) {
            img_lru.splice(img_lru.begin(), img_lru, it->second);
            img = it->second->img;
        } else {
            if (img_lru.size() >= kMaxCachedImages) {
                auto victim = img_lru.back();
                img_index.erase(victim.key);
                img_lru.pop_back();
                if (victim.img != EGL_NO_IMAGE_KHR && cached_dpy != EGL_NO_DISPLAY && g_rt.destroy_image) {
                    g_rt.destroy_image(cached_dpy, victim.img);
                }
                if (victim.ahb) AHardwareBuffer_release(victim.ahb);
            }
            EGLClientBuffer cb = g_rt.get_native_client_buffer(ahb);
            if (!cb) return false;
            const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
            img = g_rt.create_image(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, attrs);
            if (img == EGL_NO_IMAGE_KHR) return false;
            AHardwareBuffer_acquire(ahb);
            img_lru.push_front(CachedImage{key, ahb, img});
            img_index[key] = img_lru.begin();
        }
    }

    auto cleanup_transient = [&]() {
        if (transient_img && img != EGL_NO_IMAGE_KHR && g_rt.destroy_image) {
            g_rt.destroy_image(dpy, img);
            img = EGL_NO_IMAGE_KHR;
        }
    };

    if (size_changed) {
        if (obs_tex) gs_texture_destroy(obs_tex);
        obs_tex = gs_texture_create(dst_w, dst_h, GS_RGBA, 1, nullptr, GS_RENDER_TARGET);
        tex_w = obs_tex ? dst_w : 0;
        tex_h = obs_tex ? dst_h : 0;
        fbo_ready = false;
    }
    if (!obs_tex) { cleanup_transient(); return false; }

    const auto *dst_tex_ptr = static_cast<const GLuint *>(gs_texture_get_obj(obs_tex));
    if (!dst_tex_ptr || !*dst_tex_ptr) { cleanup_transient(); return false; }

    if (!fbo) glGenFramebuffers(1, &fbo);
    if (!oes_tex) {
        glGenTextures(1, &oes_tex);
        oes_params_set = false;
    }

    GLint prev_draw_fbo = 0, prev_prog = 0, prev_vao = 0, prev_active = GL_TEXTURE0;
    GLint prev_vp[4] = {};
    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &prev_draw_fbo);
    glGetIntegerv(GL_CURRENT_PROGRAM, &prev_prog);
    glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &prev_vao);
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prev_active);
    glGetIntegerv(GL_VIEWPORT, prev_vp);
    const GLboolean prev_blend = glIsEnabled(GL_BLEND);
    const GLboolean prev_scissor = glIsEnabled(GL_SCISSOR_TEST);
    const GLboolean prev_depth = glIsEnabled(GL_DEPTH_TEST);
    const GLboolean prev_cull = glIsEnabled(GL_CULL_FACE);
    const GLboolean prev_srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, oes_tex);
    if (!oes_params_set || last_filter_mode != mode) {
        const bool nearest = (mode == AndroidOesBlitMode::SideBySideAlphaPack ||
                              mode == AndroidOesBlitMode::VerticalDualBgAlpha ||
                              mode == AndroidOesBlitMode::ChromaKeyAlpha);
        const GLint filter = nearest ? GL_NEAREST : GL_LINEAR;
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, filter);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, filter);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        oes_params_set = true;
        last_filter_mode = mode;
    }
    g_rt.image_target_tex2d(GL_TEXTURE_EXTERNAL_OES, img);

    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
    if (!fbo_ready) {
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, *dst_tex_ptr, 0);
        fbo_ready = (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    }
    bool ok = false;
    if (fbo_ready) {
        const GLenum color_att = GL_COLOR_ATTACHMENT0;
        glInvalidateFramebuffer(GL_DRAW_FRAMEBUFFER, 1, &color_att);
        if (prev_blend) glDisable(GL_BLEND);
        if (prev_scissor) glDisable(GL_SCISSOR_TEST);
        if (prev_depth) glDisable(GL_DEPTH_TEST);
        if (prev_cull) glDisable(GL_CULL_FACE);
        if (prev_srgb) glDisable(GL_FRAMEBUFFER_SRGB);
        glViewport(0, 0, GLsizei(dst_w), GLsizei(dst_h));
        glUseProgram(program_for_mode(mode));
        glBindVertexArray(g_rt.vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        ok = true;
    }

    glBindVertexArray(GLuint(prev_vao));
    glUseProgram(GLuint(prev_prog));
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
    glActiveTexture(GLenum(prev_active));
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, GLuint(prev_draw_fbo));
    glViewport(prev_vp[0], prev_vp[1], prev_vp[2], prev_vp[3]);
    if (prev_blend) glEnable(GL_BLEND);
    if (prev_scissor) glEnable(GL_SCISSOR_TEST);
    if (prev_depth) glEnable(GL_DEPTH_TEST);
    if (prev_cull) glEnable(GL_CULL_FACE);
    if (prev_srgb) glEnable(GL_FRAMEBUFFER_SRGB);
    cleanup_transient();
    return ok;
}
