// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-encoders.h"
#include "android-ffmpeg-output.h"
#include "android-bitrate-policy.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs.h>
#include <obs-avc.h>
#include <obs-hevc.h>
#include <obs-av1.h>
#include <graphics/graphics.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <android/native_window.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <nlohmann/json.hpp>
#include <util/platform.h>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

extern "C" bool obs_android_select_video_codec(const char *, char *, size_t);
extern "C" int obs_android_get_thermal_tier();
namespace {
std::mutex codec_budget_mutex;
std::unordered_map<std::string, int> active_codec_counts;
std::atomic<int> active_surface_codecs{0};
std::atomic<int> active_buffer_codecs{0};
std::atomic<uint64_t> surface_frames{0}, rgba_surface_frames{0}, sticky_egl_hits{0}, cpu_frames{0}, encode_ns{0}, encode_calls{0}, encode_max_ns{0};
std::atomic<uint64_t> surface_gen_seq{1};
struct EncodeTiming {
    uint64_t start{os_gettime_ns()};
    ~EncodeTiming() {
        uint64_t elapsed = os_gettime_ns() - start;
        encode_ns.fetch_add(elapsed, std::memory_order_relaxed);
        encode_calls.fetch_add(1, std::memory_order_relaxed);
        auto old = encode_max_ns.load();
        while (elapsed > old && !encode_max_ns.compare_exchange_weak(old, elapsed)) {}
    }
};

#ifndef EGL_RECORDABLE_ANDROID
#define EGL_RECORDABLE_ANDROID 0x3142
#endif
#ifndef EGL_GL_COLORSPACE_KHR
#define EGL_GL_COLORSPACE_KHR 0x309D
#endif
#ifndef EGL_GL_COLORSPACE_BT2020_PQ_EXT
#define EGL_GL_COLORSPACE_BT2020_PQ_EXT 0x3340
#endif
#ifndef EGL_GL_COLORSPACE_BT2020_HLG_EXT
#define EGL_GL_COLORSPACE_BT2020_HLG_EXT 0x3540
#endif
constexpr int32_t kColorFormatSurface = 0x7F000789; // COLOR_FormatSurface
constexpr int32_t kColorFormatYUVP010 = 0x36;       // COLOR_FormatYUVP010 (API 33+)

bool egl_has_extension(EGLDisplay dpy, const char *ext) {
    if (dpy == EGL_NO_DISPLAY || !ext) return false;
    const char *list = eglQueryString(dpy, EGL_EXTENSIONS);
    if (!list) return false;
    const size_t len = std::strlen(ext);
    const char *p = list;
    while ((p = std::strstr(p, ext)) != nullptr) {
        const bool start_ok = (p == list || p[-1] == ' ');
        const bool end_ok = (p[len] == '\0' || p[len] == ' ');
        if (start_ok && end_ok) return true;
        p += len;
    }
    return false;
}

using PFN_eglPresentationTimeANDROID = EGLBoolean(EGLAPIENTRYP)(EGLDisplay dpy, EGLSurface surface, EGLnsecsANDROID time);

constexpr const char *kNv12ToRgbVS = R"(#version 300 es
out vec2 v_uv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0,
                    (gl_VertexID == 2) ? 3.0 : -1.0);
    gl_Position = vec4(pos, 0.0, 1.0);
    v_uv = vec2(pos.x * 0.5 + 0.5, 0.5 - pos.y * 0.5);
}
)";

constexpr const char *kNv12ToRgbFS = R"(#version 300 es
precision highp float;
in vec2 v_uv;
uniform sampler2D u_tex_y;
uniform sampler2D u_tex_uv;
uniform vec4 u_bias_scale;
uniform mat3 u_yuv_to_rgb;
out vec4 fragColor;
void main() {
    float y = (texture(u_tex_y, v_uv).r - u_bias_scale.x) * u_bias_scale.y;
    vec2 uv = (texture(u_tex_uv, v_uv).rg - u_bias_scale.z) * u_bias_scale.w;
    vec3 rgb = clamp(u_yuv_to_rgb * vec3(y, uv.x, uv.y), 0.0, 1.0);
    fragColor = vec4(rgb, 1.0);
}
)";

constexpr const char *kRgbaBlitFS = R"(#version 300 es
precision highp float;
in vec2 v_uv;
uniform sampler2D u_tex_rgba;
out vec4 fragColor;
vec3 linearToSrgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}
void main() {
    /* Fallback for linear RGBA16F or drivers without GL_EXT_texture_sRGB_decode. */
    vec3 lin = texture(u_tex_rgba, v_uv).rgb;
    fragColor = vec4(linearToSrgb(lin), 1.0);
}
)";

constexpr const char *kRgbaPassthroughFS = R"(#version 300 es
precision mediump float;
in vec2 v_uv;
uniform sampler2D u_tex_rgba;
out vec4 fragColor;
void main() {
    /* Zero-pow bit-exact sRGB passthrough when sampling GL_SRGB8_ALPHA8 with GL_SKIP_DECODE_EXT. */
    fragColor = vec4(texture(u_tex_rgba, v_uv).rgb, 1.0);
}
)";

constexpr const char *kP010ToRgbFS = R"(#version 300 es
precision highp float;
in vec2 v_uv;
uniform highp sampler2D u_tex_y;
uniform highp sampler2D u_tex_uv;
uniform vec4 u_bias_scale;
uniform mat3 u_yuv_to_rgb;
out vec4 fragColor;
void main() {
    /* OBS P010 split textures use normalized R16 / RG16 (top 10 bits). */
    float y = (texture(u_tex_y, v_uv).r - u_bias_scale.x) * u_bias_scale.y;
    vec2 uv = (texture(u_tex_uv, v_uv).rg - u_bias_scale.z) * u_bias_scale.w;
    vec3 rgb = clamp(u_yuv_to_rgb * vec3(y, uv.x, uv.y), 0.0, 1.0);
    fragColor = vec4(rgb, 1.0);
}
)";

constexpr const char *kRgbaHdrFS = R"(#version 300 es
precision highp float;
in vec2 v_uv;
uniform highp sampler2D u_tex_rgba;
uniform int u_hdr_mode;      /* 1 = BT.2020 ST.2084 PQ, 2 = BT.2020 HLG */
uniform float u_sdr_white;   /* SDR white level in nits (default 300.0) */
out vec4 fragColor;

vec3 rec709ToRec2020(vec3 c) {
    /* Column-major Rec.709 -> Rec.2020 linear primaries matrix */
    const mat3 m = mat3(
        0.6274040, 0.0690970, 0.0163916,
        0.3292820, 0.9195400, 0.0880132,
        0.0433136, 0.0113612, 0.8955950
    );
    return max(m * c, vec3(0.0));
}

vec3 linearToPq(vec3 c) {
    /* SMPTE ST.2084 OETF normalized to 10000 nits */
    vec3 y = clamp(c * (u_sdr_white / 10000.0), 0.0, 1.0);
    const float m1 = 2610.0 / 16384.0;
    const float m2 = (2523.0 / 4096.0) * 128.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = (2413.0 / 4096.0) * 32.0;
    const float c3 = (2392.0 / 4096.0) * 32.0;
    vec3 ym1 = pow(y, vec3(m1));
    return pow((c1 + c2 * ym1) / (1.0 + c3 * ym1), vec3(m2));
}

vec3 linearToHlg(vec3 c) {
    /* ARIB STD-B67 HLG OETF (1.0 = 1000 nits reference) */
    vec3 e = clamp(c * (u_sdr_white / 1000.0), 0.0, 1.0);
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float k = 0.55991073;
    vec3 lo = sqrt(3.0 * e);
    vec3 hi = a * log(max(12.0 * e - b, vec3(1e-6))) + k;
    return clamp(mix(lo, hi, step(vec3(1.0 / 12.0), e)), 0.0, 1.0);
}

void main() {
    vec3 lin2020 = rec709ToRec2020(max(texture(u_tex_rgba, v_uv).rgb, vec3(0.0)));
    vec3 encoded = (u_hdr_mode == 2) ? linearToHlg(lin2020) : linearToPq(lin2020);
    fragColor = vec4(encoded, 1.0);
}
)";

GLuint compile_shader(GLenum type, const char *src)
{
    GLuint sh = glCreateShader(type);
    if (!sh) return 0;
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512] = {};
        glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
        blog(LOG_ERROR, "Android MediaCodec GLES shader error: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

GLuint create_shader_program(const char *fs_src)
{
    GLuint vs = compile_shader(GL_VERTEX_SHADER, kNv12ToRgbVS);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512] = {};
        glGetProgramInfoLog(prog, sizeof(log), nullptr, log);
        blog(LOG_ERROR, "Android MediaCodec GLES link error: %s", log);
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

struct RetiredEglSurface {
    EGLDisplay dpy{EGL_NO_DISPLAY};
    EGLSurface surface{EGL_NO_SURFACE};
    ANativeWindow *window{nullptr};
    AMediaCodec *codec{nullptr};
    bool codec_started{false};
    std::thread::id owner_tid{};
};
std::mutex g_retired_egl_mtx;
std::vector<RetiredEglSurface> g_retired_egl;
std::unordered_map<EGLSurface, std::thread::id> g_bound_surfaces;
std::atomic<bool> g_has_retired_egl{false};

struct StickyEncoderEgl {
    EGLDisplay dpy{EGL_NO_DISPLAY};
    EGLContext share_ctx{EGL_NO_CONTEXT};
    EGLContext ctx{EGL_NO_CONTEXT};
    EGLSurface bound_surface{EGL_NO_SURFACE};
    uint64_t bound_surface_gen{0};
    uint32_t bound_w{0}, bound_h{0};
    bool surfaceless_supported{false};
    GLuint nv12_prog{0};
    GLuint rgba_prog{0};
    GLuint rgba_pass_prog{0};
    GLuint p010_prog{0};
    GLuint rgba_hdr_prog{0};
    GLuint active_prog{0};
    GLuint vao{0};
    GLuint sampler{0};
    GLuint sampler_srgb_skip{0};
    bool srgb_skip_supported{false};
    GLuint bound_sampler0{0};
    GLint loc_tex_y{-1}, loc_tex_uv{-1}, loc_bias_scale{-1}, loc_yuv_mat{-1};
    GLint loc_p010_y{-1}, loc_p010_uv{-1}, loc_p010_bias_scale{-1}, loc_p010_yuv_mat{-1};
    GLint loc_tex_rgba{-1};
    GLint loc_tex_rgba_pass{-1};
    GLint loc_hdr_rgba{-1}, loc_hdr_mode{-1}, loc_hdr_sdr_white{-1};
    video_colorspace last_cs{VIDEO_CS_DEFAULT};
    video_range_type last_range{VIDEO_RANGE_DEFAULT};
    video_colorspace last_p010_cs{VIDEO_CS_DEFAULT};
    video_range_type last_p010_range{VIDEO_RANGE_DEFAULT};
    int last_hdr_mode{0};
    float last_sdr_white{0.0f};

    void drain_retired() {
        if (!g_has_retired_egl.load(std::memory_order_acquire)) return;
        const auto self_tid = std::this_thread::get_id();
        std::vector<RetiredEglSurface> batch;
        {
            std::lock_guard<std::mutex> lock(g_retired_egl_mtx);
            auto it = g_retired_egl.begin();
            while (it != g_retired_egl.end()) {
                if (it->owner_tid == self_tid || it->owner_tid == std::thread::id{}) {
                    batch.push_back(*it);
                    it = g_retired_egl.erase(it);
                } else {
                    ++it;
                }
            }
            g_has_retired_egl.store(!g_retired_egl.empty(), std::memory_order_release);
        }
        for (auto &r : batch) {
            if (r.surface != EGL_NO_SURFACE && bound_surface == r.surface) {
                unbind_surface();
            }
            if (r.dpy != EGL_NO_DISPLAY && r.surface != EGL_NO_SURFACE) {
                eglDestroySurface(r.dpy, r.surface);
            }
            if (r.window) {
                ANativeWindow_release(r.window);
            }
            if (r.codec) {
                if (r.codec_started) AMediaCodec_stop(r.codec);
                AMediaCodec_delete(r.codec);
            }
        }
    }

    static void register_bound_surface(EGLSurface prev, EGLSurface next) {
        if (prev == next) return;
        const auto self_tid = std::this_thread::get_id();
        std::lock_guard<std::mutex> lock(g_retired_egl_mtx);
        if (prev != EGL_NO_SURFACE) {
            auto it = g_bound_surfaces.find(prev);
            if (it != g_bound_surfaces.end() && it->second == self_tid) {
                g_bound_surfaces.erase(it);
            }
        }
        if (next != EGL_NO_SURFACE) {
            g_bound_surfaces[next] = self_tid;
        }
    }

    ~StickyEncoderEgl() { destroy(); }

    void destroy() {
        drain_retired();
        if (dpy != EGL_NO_DISPLAY) {
            if (ctx != EGL_NO_CONTEXT) {
                if (eglGetCurrentContext() == ctx) {
                    if (nv12_prog) { glDeleteProgram(nv12_prog); nv12_prog = 0; }
                    if (rgba_prog) { glDeleteProgram(rgba_prog); rgba_prog = 0; }
                    if (rgba_pass_prog) { glDeleteProgram(rgba_pass_prog); rgba_pass_prog = 0; }
                    if (p010_prog) { glDeleteProgram(p010_prog); p010_prog = 0; }
                    if (rgba_hdr_prog) { glDeleteProgram(rgba_hdr_prog); rgba_hdr_prog = 0; }
                    if (vao) { glDeleteVertexArrays(1, &vao); vao = 0; }
                    if (sampler) { glDeleteSamplers(1, &sampler); sampler = 0; }
                    if (sampler_srgb_skip) { glDeleteSamplers(1, &sampler_srgb_skip); sampler_srgb_skip = 0; }
                    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                }
                eglDestroyContext(dpy, ctx);
                ctx = EGL_NO_CONTEXT;
            }
        }
        dpy = EGL_NO_DISPLAY;
        share_ctx = EGL_NO_CONTEXT;
        if (bound_surface != EGL_NO_SURFACE) {
            register_bound_surface(bound_surface, EGL_NO_SURFACE);
        }
        bound_surface = EGL_NO_SURFACE;
        bound_surface_gen = 0;
        bound_w = bound_h = 0;
        surfaceless_supported = false;
        srgb_skip_supported = false;
        bound_sampler0 = 0;
        nv12_prog = rgba_prog = rgba_pass_prog = p010_prog = rgba_hdr_prog = active_prog = vao = sampler = sampler_srgb_skip = 0;
        last_cs = VIDEO_CS_DEFAULT;
        last_range = VIDEO_RANGE_DEFAULT;
        last_p010_cs = VIDEO_CS_DEFAULT;
        last_p010_range = VIDEO_RANGE_DEFAULT;
        last_hdr_mode = 0;
        last_sdr_white = 0.0f;
    }

    bool bind(EGLDisplay target_dpy, EGLConfig cfg, EGLContext target_share,
              EGLSurface surface, uint64_t gen, uint32_t w, uint32_t h) {
        drain_retired();
        if (ctx != EGL_NO_CONTEXT && (dpy != target_dpy || share_ctx != target_share)) {
            destroy();
        }
        if (ctx == EGL_NO_CONTEXT) {
            const EGLint ctx_attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
            ctx = eglCreateContext(target_dpy, cfg, target_share, ctx_attrs);
            if (ctx == EGL_NO_CONTEXT) return false;
            dpy = target_dpy;
            share_ctx = target_share;
            surfaceless_supported = egl_has_extension(dpy, "EGL_KHR_surfaceless_context");
            if (!eglMakeCurrent(dpy, surface, surface, ctx)) {
                destroy();
                return false;
            }
            nv12_prog = create_shader_program(kNv12ToRgbFS);
            rgba_prog = create_shader_program(kRgbaBlitFS);
            if (!nv12_prog || !rgba_prog) {
                destroy();
                return false;
            }
            const char *gl_exts = reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
            srgb_skip_supported = (gl_exts && std::strstr(gl_exts, "GL_EXT_texture_sRGB_decode") != nullptr);
            if (srgb_skip_supported) {
                rgba_pass_prog = create_shader_program(kRgbaPassthroughFS);
                if (!rgba_pass_prog) srgb_skip_supported = false;
            }
            glGenVertexArrays(1, &vao);
            glGenSamplers(1, &sampler);
            glSamplerParameteri(sampler, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glSamplerParameteri(sampler, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glSamplerParameteri(sampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(sampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            if (srgb_skip_supported) {
                glGenSamplers(1, &sampler_srgb_skip);
                glSamplerParameteri(sampler_srgb_skip, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glSamplerParameteri(sampler_srgb_skip, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glSamplerParameteri(sampler_srgb_skip, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glSamplerParameteri(sampler_srgb_skip, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glSamplerParameteri(sampler_srgb_skip, 0x8A48 /* GL_TEXTURE_SRGB_DECODE_EXT */,
                                    0x8A4A /* GL_SKIP_DECODE_EXT */);
                loc_tex_rgba_pass = glGetUniformLocation(rgba_pass_prog, "u_tex_rgba");
                glUseProgram(rgba_pass_prog);
                glUniform1i(loc_tex_rgba_pass, 0);
            }
            loc_tex_y = glGetUniformLocation(nv12_prog, "u_tex_y");
            loc_tex_uv = glGetUniformLocation(nv12_prog, "u_tex_uv");
            loc_bias_scale = glGetUniformLocation(nv12_prog, "u_bias_scale");
            loc_yuv_mat = glGetUniformLocation(nv12_prog, "u_yuv_to_rgb");
            loc_tex_rgba = glGetUniformLocation(rgba_prog, "u_tex_rgba");

            glUseProgram(nv12_prog);
            glUniform1i(loc_tex_y, 0);
            glUniform1i(loc_tex_uv, 1);
            glUseProgram(rgba_prog);
            glUniform1i(loc_tex_rgba, 0);
            active_prog = rgba_prog;

            glDisable(GL_BLEND);
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_CULL_FACE);
            glBindSampler(0, sampler);
            bound_sampler0 = sampler;
            glBindSampler(1, sampler);
            glBindVertexArray(vao);
            eglSwapInterval(dpy, 0);
            glViewport(0, 0, GLsizei(w), GLsizei(h));
            EGLSurface prev = bound_surface;
            bound_surface = surface;
            bound_surface_gen = gen;
            bound_w = w;
            bound_h = h;
            register_bound_surface(prev, surface);
            return true;
        }
        if (bound_surface == surface && bound_surface_gen == gen &&
            eglGetCurrentContext() == ctx && eglGetCurrentSurface(EGL_DRAW) == surface) {
            sticky_egl_hits.fetch_add(1, std::memory_order_relaxed);
            if (bound_w != w || bound_h != h) {
                glViewport(0, 0, GLsizei(w), GLsizei(h));
                bound_w = w;
                bound_h = h;
            }
            return true;
        }
        if (!eglMakeCurrent(dpy, surface, surface, ctx)) {
            return false;
        }
        eglSwapInterval(dpy, 0);
        glViewport(0, 0, GLsizei(w), GLsizei(h));
        EGLSurface prev = bound_surface;
        bound_surface = surface;
        bound_surface_gen = gen;
        bound_w = w;
        bound_h = h;
        register_bound_surface(prev, surface);
        return true;
    }

    void unbind_surface() {
        if (dpy == EGL_NO_DISPLAY || ctx == EGL_NO_CONTEXT || bound_surface == EGL_NO_SURFACE) return;
        if (eglGetCurrentContext() == ctx) {
            if (surfaceless_supported) {
                if (!eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, ctx)) {
                    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                }
            } else {
                eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
        }
        register_bound_surface(bound_surface, EGL_NO_SURFACE);
        bound_surface = EGL_NO_SURFACE;
        bound_surface_gen = 0;
    }

    void ensure_sampler0(GLuint target) {
        if (bound_sampler0 != target) {
            glBindSampler(0, target);
            bound_sampler0 = target;
        }
    }

    void use_rgba(bool skip_srgb_decode = false) {
        if (skip_srgb_decode && srgb_skip_supported && rgba_pass_prog && sampler_srgb_skip) {
            ensure_sampler0(sampler_srgb_skip);
            if (active_prog != rgba_pass_prog) {
                glUseProgram(rgba_pass_prog);
                active_prog = rgba_pass_prog;
            }
            return;
        }
        ensure_sampler0(sampler);
        if (active_prog != rgba_prog) {
            glUseProgram(rgba_prog);
            active_prog = rgba_prog;
        }
    }

    void use_rgba_hdr(video_colorspace cs, float sdr_white_nits) {
        if (!rgba_hdr_prog) {
            rgba_hdr_prog = create_shader_program(kRgbaHdrFS);
            if (rgba_hdr_prog) {
                loc_hdr_rgba = glGetUniformLocation(rgba_hdr_prog, "u_tex_rgba");
                loc_hdr_mode = glGetUniformLocation(rgba_hdr_prog, "u_hdr_mode");
                loc_hdr_sdr_white = glGetUniformLocation(rgba_hdr_prog, "u_sdr_white");
                glUseProgram(rgba_hdr_prog);
                glUniform1i(loc_hdr_rgba, 0);
                active_prog = rgba_hdr_prog;
            }
        }
        if (!rgba_hdr_prog) { use_rgba(); return; }
        if (active_prog != rgba_hdr_prog) {
            glUseProgram(rgba_hdr_prog);
            active_prog = rgba_hdr_prog;
        }
        const int mode = (cs == VIDEO_CS_2100_HLG) ? 2 : 1;
        const float white = (sdr_white_nits >= 80.0f && sdr_white_nits <= 1000.0f) ? sdr_white_nits : 300.0f;
        if (last_hdr_mode != mode) {
            glUniform1i(loc_hdr_mode, mode);
            last_hdr_mode = mode;
        }
        if (std::abs(last_sdr_white - white) > 0.5f) {
            glUniform1f(loc_hdr_sdr_white, white);
            last_sdr_white = white;
        }
    }

    void use_p010(video_colorspace cs, video_range_type rng) {
        if (!p010_prog) {
            p010_prog = create_shader_program(kP010ToRgbFS);
            if (p010_prog) {
                loc_p010_y = glGetUniformLocation(p010_prog, "u_tex_y");
                loc_p010_uv = glGetUniformLocation(p010_prog, "u_tex_uv");
                loc_p010_bias_scale = glGetUniformLocation(p010_prog, "u_bias_scale");
                loc_p010_yuv_mat = glGetUniformLocation(p010_prog, "u_yuv_to_rgb");
                glUseProgram(p010_prog);
                glUniform1i(loc_p010_y, 0);
                glUniform1i(loc_p010_uv, 1);
                active_prog = p010_prog;
            }
        }
        if (!p010_prog) { use_nv12(cs, rng); return; }
        if (active_prog != p010_prog) {
            glUseProgram(p010_prog);
            active_prog = p010_prog;
        }
        if (last_p010_cs != cs || last_p010_range != rng) {
            const bool full = (rng == VIDEO_RANGE_FULL);
            // 10-bit P010 stored in top 10 bits of normalized 16-bit texture
            const float bias_scale[4] = {
                full ? 0.0f : (64.0f / 1023.0f),
                full ? 1.0f : (1023.0f / 876.0f),
                512.0f / 1023.0f,
                full ? 1.0f : (1023.0f / 896.0f)
            };
            glUniform4fv(loc_p010_bias_scale, 1, bias_scale);
            // Column-major ITU-R BT.2020 NCL YCbCr -> RGB matrix (Kr=0.2627, Kb=0.0593)
            static constexpr float kMat2020[9] = {
                1.0f, 1.0f, 1.0f,
                0.0f, -0.164553f, 1.8814f,
                1.4746f, -0.571353f, 0.0f
            };
            static constexpr float kMat709[9] = {
                1.0f, 1.0f, 1.0f,
                0.0f, -0.187324f, 1.8556f,
                1.5748f, -0.468124f, 0.0f
            };
            const bool is2020 = (cs == VIDEO_CS_2100_PQ || cs == VIDEO_CS_2100_HLG);
            glUniformMatrix3fv(loc_p010_yuv_mat, 1, GL_FALSE, is2020 ? kMat2020 : kMat709);
            last_p010_cs = cs;
            last_p010_range = rng;
        }
    }

    void use_nv12(video_colorspace cs, video_range_type rng) {
        if (active_prog != nv12_prog) {
            glUseProgram(nv12_prog);
            active_prog = nv12_prog;
        }
        if (last_cs != cs || last_range != rng) {
            const bool full = (rng == VIDEO_RANGE_FULL);
            const float bias_scale[4] = {
                full ? 0.0f : (16.0f / 255.0f),
                full ? 1.0f : (255.0f / 219.0f),
                128.0f / 255.0f,
                full ? 1.0f : (255.0f / 224.0f)
            };
            glUniform4fv(loc_bias_scale, 1, bias_scale);
            static constexpr float kMat709[9] = {
                1.0f, 1.0f, 1.0f,
                0.0f, -0.187324f, 1.8556f,
                1.5748f, -0.468124f, 0.0f
            };
            static constexpr float kMat601[9] = {
                1.0f, 1.0f, 1.0f,
                0.0f, -0.344136f, 1.772f,
                1.402f, -0.714136f, 0.0f
            };
            glUniformMatrix3fv(loc_yuv_mat, 1, GL_FALSE,
                               cs == VIDEO_CS_601 ? kMat601 : kMat709);
            last_cs = cs;
            last_range = rng;
        }
    }
};

thread_local StickyEncoderEgl tls_encoder_egl;

struct QueuedPacket {
    std::vector<uint8_t> data;
    int64_t pts_us{};
    bool keyframe{};
};

struct Encoder {
    obs_encoder_t *obs{};
    AMediaCodec *codec{};
    bool audio{}, hevc{}, av1{}, hdr_10bit{}, user_hdr_10bit{}, started{}, planar{}, p010_input{}, surface_mode{};
    uint32_t width{}, height{}, stride{}, slice_height{}, rate{}, fps_num{30}, fps_den{1};
    int32_t bitrate_kbps{2500}, user_bitrate_kbps{2500}, keyint_sec{2}, bitrate_mode{2}, color_format{21};
    int32_t profile{0}, hdr10_profile{0}, max_bframes{0}, aac_profile{2};
    video_format video_fmt{VIDEO_FORMAT_NV12};
    bool low_latency{false};
    std::atomic<int32_t> pending_bitrate_kbps{0};
    std::atomic<int32_t> pending_network_bitrate_kbps{-1};
    int32_t network_bitrate_kbps{0};
    std::atomic<bool> allow_thermal_bitrate{false};
    int32_t max_codec_bitrate_kbps{0};
    uint32_t thermal_check_frames{0};
    std::string codec_name;
    bool hardware{true};
    bool is_cpu_sw{false};
    bool budget_reserved{false};
    bool counted_surface{false};
    bool counted_buffer{false};
    std::vector<uint8_t> extra, packet;
    std::deque<QueuedPacket> output_queue;
    std::vector<std::vector<uint8_t>> packet_pool;
    std::atomic<bool> extra_ready{};

    // Zero-copy GPU Surface encoding state (per-thread sticky EGL context -> AMediaCodec ANativeWindow)
    ANativeWindow *input_window{};
    EGLDisplay egl_display{EGL_NO_DISPLAY};
    EGLConfig egl_config{nullptr};
    EGLContext egl_share_ctx{EGL_NO_CONTEXT};
    EGLSurface egl_surface{EGL_NO_SURFACE};
    uint64_t surface_gen{0};
    PFN_eglPresentationTimeANDROID set_pts_fn{};
    video_colorspace colorspace{VIDEO_CS_709};
    video_range_type range{VIDEO_RANGE_PARTIAL};
    struct CachedTex {
        GLuint id{0};
        enum gs_color_format fmt{GS_UNKNOWN};
    };
    std::unordered_map<const gs_texture_t *, CachedTex> tex_cache;
    bool logged_rgba_shader{false};
    bool has_last_video_dts{false};
    int64_t last_video_dts{0};

    CachedTex resolve_gl_tex(gs_texture_t *tex) {
        if (!tex) return {};
        auto it = tex_cache.find(tex);
        if (it != tex_cache.end()) return it->second;
        if (tex_cache.size() >= 16) tex_cache.clear();
        CachedTex res{};
        obs_enter_graphics();
        const auto *ptr = static_cast<const GLuint *>(gs_texture_get_obj(tex));
        if (ptr) res.id = *ptr;
        res.fmt = gs_texture_get_color_format(tex);
        obs_leave_graphics();
        if (res.id) tex_cache[tex] = res;
        return res;
    }

    ~Encoder() { reset_codec(); }

    void cleanup_egl() {
        if (egl_display != EGL_NO_DISPLAY) {
            if (egl_surface != EGL_NO_SURFACE) {
                if (eglGetCurrentSurface(EGL_DRAW) == egl_surface) {
                    eglMakeCurrent(egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                    tls_encoder_egl.bound_surface = EGL_NO_SURFACE;
                    tls_encoder_egl.bound_surface_gen = 0;
                }
                eglDestroySurface(egl_display, egl_surface);
                egl_surface = EGL_NO_SURFACE;
            }
            egl_display = EGL_NO_DISPLAY;
        }
        egl_config = nullptr;
        egl_share_ctx = EGL_NO_CONTEXT;
        surface_gen = 0;
        if (input_window) {
            ANativeWindow_release(input_window);
            input_window = nullptr;
        }
        tex_cache.clear();
        logged_rgba_shader = false;
        surface_mode = false;
    }

    void reset_codec() {
        bool deferred_to_gpu = false;
        if (egl_display != EGL_NO_DISPLAY && egl_surface != EGL_NO_SURFACE) {
            if (eglGetCurrentSurface(EGL_DRAW) == egl_surface) {
                tls_encoder_egl.unbind_surface();
            } else {
                // Check if ANY active gpu_encode_thread (Main, Vertical, ISO, Replay) currently has this surface bound.
                std::lock_guard<std::mutex> lock(g_retired_egl_mtx);
                auto it = g_bound_surfaces.find(egl_surface);
                if (it != g_bound_surfaces.end()) {
                    RetiredEglSurface r{};
                    r.dpy = egl_display;
                    r.surface = egl_surface;
                    r.window = input_window;
                    r.codec = codec;
                    r.codec_started = started;
                    r.owner_tid = it->second;
                    g_retired_egl.push_back(r);
                    g_has_retired_egl.store(true, std::memory_order_release);
                    egl_display = EGL_NO_DISPLAY;
                    egl_surface = EGL_NO_SURFACE;
                    egl_config = nullptr;
                    egl_share_ctx = EGL_NO_CONTEXT;
                    surface_gen = 0;
                    input_window = nullptr;
                    codec = nullptr;
                    tex_cache.clear();
                    surface_mode = false;
                    deferred_to_gpu = true;
                }
            }
        }
        if (!deferred_to_gpu) {
            cleanup_egl();
            if (codec) {
                if (started) AMediaCodec_stop(codec);
                AMediaCodec_delete(codec);
                codec = nullptr;
            }
        }
        if (budget_reserved) {
            std::lock_guard<std::mutex> lock(codec_budget_mutex);
            auto it = active_codec_counts.find(codec_name);
            if (it != active_codec_counts.end() && --it->second <= 0) active_codec_counts.erase(it);
            budget_reserved = false;
        }
        if (counted_surface) { --active_surface_codecs; counted_surface = false; }
        if (counted_buffer) { --active_buffer_codecs; counted_buffer = false; }
        started = false;
        logged_rgba_shader = false;
        has_last_video_dts = false;
        last_video_dts = 0;
        output_queue.clear();
        packet_pool.clear();
        extra.clear();
        extra_ready.store(false, std::memory_order_release);
    }

    bool fail(const char *text) {
        obs_encoder_set_last_error(obs, text);
        blog(LOG_ERROR, "Android MediaCodec: %s", text);
        return false;
    }

    void read_format() {
        if (extra_ready.load(std::memory_order_acquire)) return;
        AMediaFormat *format = AMediaCodec_getOutputFormat(codec);
        if (!format) return;
        void *data = nullptr; size_t size = 0;
        if (AMediaFormat_getBuffer(format, "csd-0", &data, &size) && data && size) {
            extra.assign(static_cast<uint8_t *>(data), static_cast<uint8_t *>(data) + size);
            if (!audio && AMediaFormat_getBuffer(format, "csd-1", &data, &size) && data && size)
                extra.insert(extra.end(), static_cast<uint8_t *>(data), static_cast<uint8_t *>(data) + size);
            extra_ready.store(true, std::memory_order_release);
        }
        AMediaFormat_delete(format);
    }

    void read_input_layout() {
        stride = width;
        slice_height = height;
        AMediaFormat *in_fmt = AMediaCodec_getInputFormat(codec);
        if (!in_fmt) return;
        int32_t s = 0, sh = 0;
        if (AMediaFormat_getInt32(in_fmt, "stride", &s) && s >= int32_t(width)) stride = uint32_t(s);
        if (AMediaFormat_getInt32(in_fmt, "slice-height", &sh) && sh >= int32_t(height)) slice_height = uint32_t(sh);
        blog(LOG_INFO, "MediaCodec input layout: %ux%u stride=%u slice_height=%u", width, height, stride, slice_height);
        AMediaFormat_delete(in_fmt);
    }

    bool resolve_video_params() {
        obs_video_info video{};
        obs_get_video_info(&video);
        uint32_t ew = obs_encoder_get_width(obs), eh = obs_encoder_get_height(obs);
        width = ew > 0 ? ew : (video.output_width > 0 ? video.output_width : 1280);
        height = eh > 0 ? eh : (video.output_height > 0 ? video.output_height : 720);
        fps_num = video.fps_num > 0 ? video.fps_num : 30;
        fps_den = video.fps_den > 0 ? video.fps_den : 1;
        colorspace = video.colorspace;
        range = video.range;
        video_fmt = video.output_format;
        const bool obs_hdr = (video.output_format == VIDEO_FORMAT_P010 ||
                              video.colorspace == VIDEO_CS_2100_PQ ||
                              video.colorspace == VIDEO_CS_2100_HLG);
        hdr_10bit = (hevc || av1) && (obs_hdr || user_hdr_10bit);
        p010_input = (video.output_format == VIDEO_FORMAT_P010);
        return width > 0 && height > 0;
    }

    const char *mime_type() const {
        return audio ? "audio/mp4a-latm" : (av1 ? "video/av01" : hevc ? "video/hevc" : "video/avc");
    }

    void apply_pending_bitrate() {
        if (!started || !codec || audio) return;
        int32_t next_br = pending_bitrate_kbps.exchange(0, std::memory_order_acq_rel);
        int32_t network = pending_network_bitrate_kbps.exchange(-1, std::memory_order_acq_rel);
        bool force_check = network >= 0;
        if (network >= 0) network_bitrate_kbps = network;
        if (next_br > 0) {
            user_bitrate_kbps = next_br;
            force_check = true;
        }
        // Refresh thermal policy periodically and apply explicit bitrate changes immediately.
        if (!force_check && (++thermal_check_frames % 60u) != 0u) return;
        const int tier = obs_android_get_thermal_tier();
        const bool allow_thermal = allow_thermal_bitrate.load(std::memory_order_acquire);
        const int32_t base_br = configured_bitrate();
#ifdef OBS_RUST_CORE
        const int32_t target_br = obs_rust_video_bitrate_target(base_br, network_bitrate_kbps, tier, allow_thermal);
#else
        const int32_t target_br = android_video_bitrate_target(base_br, network_bitrate_kbps, tier, allow_thermal);
#endif
        if (target_br == bitrate_kbps) return;
        AMediaFormat *params = AMediaFormat_new();
        if (!params) return;
        AMediaFormat_setInt32(params, "video-bitrate", target_br * 1000);
        media_status_t st = AMediaCodec_setParameters(codec, params);
        AMediaFormat_delete(params);
        if (st == AMEDIA_OK) bitrate_kbps = target_br;
        blog(st == AMEDIA_OK ? LOG_INFO : LOG_WARNING,
             "MediaCodec live bitrate (%s): requested=%d applied=%d kbps (base=%d, thermalTier=%d, thermalAllowed=%d, status=%d)",
             mime_type(), target_br, bitrate_kbps, base_br, tier, allow_thermal, st);
    }

    int32_t configured_bitrate() const {
        const int32_t base = user_bitrate_kbps > 0 ? user_bitrate_kbps : bitrate_kbps;
        return max_codec_bitrate_kbps > 0 ? std::min(base, max_codec_bitrate_kbps) : base;
    }

    bool start_codec_surface() {
        if (started && surface_mode) return true;
        if (started) reset_codec();
        if (!resolve_video_params()) return fail("Invalid encoder video dimensions");

        max_codec_bitrate_kbps = 0;
        const char *mime = mime_type();
        nlohmann::json req{{"mime", mime}, {"width", width}, {"height", height},
            {"fps", double(fps_num) / std::max(1u, fps_den)}, {"bitrate", configured_bitrate() * 1000},
            {"mode", bitrate_mode}, {"codec", codec_name}, {"hardware", hardware}, {"hdr10", hdr_10bit}};
        char selected[1024] = {};
        if (!obs_android_select_video_codec(req.dump().c_str(), selected, sizeof(selected)))
            return fail("No se pudieron verificar las capacidades MediaCodec de Android");
        auto choice = nlohmann::json::parse(selected, nullptr, false);
        if ((choice.is_discarded() || !choice.contains("codec")) && hdr_10bit) {
            blog(LOG_WARNING, "[android-encoder] HDR 10-bit codec unavailable for %s; falling back to 8-bit SDR", mime);
            hdr_10bit = false;
            req["hdr10"] = false;
            std::memset(selected, 0, sizeof(selected));
            if (obs_android_select_video_codec(req.dump().c_str(), selected, sizeof(selected))) {
                choice = nlohmann::json::parse(selected, nullptr, false);
            }
        }
        if (choice.is_discarded() || !choice.contains("codec"))
            return fail(hardware ? "No hay códec hardware Surface compatible con los ajustes seleccionados"
                                 : "No hay códec software CPU compatible con los ajustes seleccionados");
        codec_name = choice.value("codec", "");
        hdr10_profile = choice.value("hdr10_profile", 0);
        if (choice.contains("bitrate_mode")) {
            bitrate_mode = choice.value("bitrate_mode", bitrate_mode);
        }
        const int max_br_bps = choice.value("max_bitrate", 0);
        if (max_br_bps >= 500000) max_codec_bitrate_kbps = max_br_bps / 1000;
        const int limit = choice.value("max_instances", 1);
        {
            std::lock_guard<std::mutex> lock(codec_budget_mutex);
            int &count = active_codec_counts[codec_name];
            if (count >= limit) return fail("Límite de codificadores simultáneos alcanzado; comparte la salida o reduce destinos independientes");
            ++count;
            budget_reserved = true;
        }
        blog(LOG_INFO, "[android-encoder] Verified %s codec %s; Surface %ux%u mode=%d; concurrency hint=%d",
             hardware ? "hardware" : "software-CPU", codec_name.c_str(), width, height, bitrate_mode, limit);
        if (!codec_name.empty()) codec = AMediaCodec_createCodecByName(codec_name.c_str());
        if (!codec) {
            reset_codec(); // Release the concurrency reservation before a later retry.
            return fail("No se pudo crear el codificador hardware verificado (recursos no disponibles)");
        }

        const int init_tier = obs_android_get_thermal_tier();
#ifdef OBS_RUST_CORE
        bitrate_kbps = obs_rust_video_bitrate_target(configured_bitrate(), network_bitrate_kbps, init_tier,
                                                     allow_thermal_bitrate.load(std::memory_order_acquire));
#else
        bitrate_kbps = android_video_bitrate_target(configured_bitrate(), network_bitrate_kbps, init_tier,
                                                    allow_thermal_bitrate.load(std::memory_order_acquire));
#endif

        AMediaFormat *format = AMediaFormat_new();
        AMediaFormat_setString(format, "mime", mime);
        AMediaFormat_setInt32(format, "width", int32_t(width));
        AMediaFormat_setInt32(format, "height", int32_t(height));
        AMediaFormat_setInt32(format, "bitrate", bitrate_kbps * 1000);
        AMediaFormat_setInt32(format, "frame-rate", int32_t(std::max(1u, fps_num / std::max(1u, fps_den))));
        AMediaFormat_setInt32(format, "color-format", kColorFormatSurface);
        if (hdr_10bit) {
            AMediaFormat_setInt32(format, "color-standard", 6); // COLOR_STANDARD_BT2020
            AMediaFormat_setInt32(format, "color-range", range == VIDEO_RANGE_FULL ? 1 : 2);
            AMediaFormat_setInt32(format, "color-transfer", colorspace == VIDEO_CS_2100_HLG ? 7 : 6); // HLG=7, ST2084 PQ=6
        } else {
            AMediaFormat_setInt32(format, "color-standard", colorspace == VIDEO_CS_601 ? 4 : 1);
            AMediaFormat_setInt32(format, "color-range", range == VIDEO_RANGE_FULL ? 1 : 2);
            AMediaFormat_setInt32(format, "color-transfer", 3);
        }
        AMediaFormat_setInt32(format, "i-frame-interval", keyint_sec);
        AMediaFormat_setInt32(format, "bitrate-mode", bitrate_mode);
        if (!hevc && !av1) {
            const int32_t avc_prof = (profile == 2 || profile == 8 || profile == 1) ? profile : 1;
            AMediaFormat_setInt32(format, "profile", avc_prof);
        } else if (hdr_10bit && hdr10_profile > 0) {
            AMediaFormat_setInt32(format, "profile", hdr10_profile);
        } else if (hevc && profile == 1) {
            AMediaFormat_setInt32(format, "profile", 1);
        }
        // AMediaCodec does not expose separate DTS; force max-bframes=0 so PTS==DTS stays monotonic.
        AMediaFormat_setInt32(format, "max-bframes", 0);
        if (low_latency) {
            AMediaFormat_setInt32(format, "latency", 1);
            AMediaFormat_setInt32(format, "priority", 0);
        } else {
            // Allow hardware VPU power-efficient DVFS clocks for broadcast RTMP / MP4 / Replay.
            AMediaFormat_setInt32(format, "priority", 1);
        }

        media_status_t status = AMediaCodec_configure(codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        AMediaFormat_delete(format);
        if (status != AMEDIA_OK) {
            // Retry once without optional tuning keys (some vendor HEVC codecs reject latency/bitrate-mode)
            if (hdr_10bit) {
                blog(LOG_WARNING, "[android-encoder] HDR 10-bit MediaCodec configure failed; downgrading to 8-bit SDR");
                hdr_10bit = false;
                hdr10_profile = 0;
            }
            AMediaFormat *fallback = AMediaFormat_new();
            AMediaFormat_setString(fallback, "mime", mime);
            AMediaFormat_setInt32(fallback, "width", int32_t(width));
            AMediaFormat_setInt32(fallback, "height", int32_t(height));
            AMediaFormat_setInt32(fallback, "bitrate", bitrate_kbps * 1000);
            AMediaFormat_setInt32(fallback, "frame-rate", int32_t(std::max(1u, fps_num / std::max(1u, fps_den))));
            AMediaFormat_setInt32(fallback, "color-format", kColorFormatSurface);
            AMediaFormat_setInt32(fallback, "i-frame-interval", keyint_sec);
            AMediaFormat_setInt32(fallback, "max-bframes", 0);
            status = AMediaCodec_configure(codec, fallback, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
            AMediaFormat_delete(fallback);
        }
        if (status != AMEDIA_OK) {
            reset_codec();
            return fail("MediaCodec Surface configure failed");
        }
        if (AMediaCodec_createInputSurface(codec, &input_window) != AMEDIA_OK || !input_window) {
            reset_codec();
            return fail("AMediaCodec_createInputSurface failed");
        }
        if (AMediaCodec_start(codec) != AMEDIA_OK) {
            reset_codec();
            return fail("MediaCodec Surface start failed");
        }
        started = true;

        EGLDisplay dpy = EGL_NO_DISPLAY;
        EGLContext share_ctx = EGL_NO_CONTEXT;
        obs_enter_graphics();
        dpy = eglGetCurrentDisplay();
        share_ctx = static_cast<EGLContext>(gs_get_device_obj());
        obs_leave_graphics();
        if (dpy == EGL_NO_DISPLAY || share_ctx == EGL_NO_CONTEXT) {
            reset_codec();
            return fail("Failed to obtain OBS EGL display/context for zero-copy encode");
        }
        egl_display = dpy;

        EGLConfig cfg = nullptr;
        EGLint count = 0;
        if (hdr_10bit) {
            const EGLint hdr10_attrs[] = {
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL_RED_SIZE, 10, EGL_GREEN_SIZE, 10, EGL_BLUE_SIZE, 10, EGL_ALPHA_SIZE, 2,
                EGL_RECORDABLE_ANDROID, 1,
                EGL_NONE
            };
            eglChooseConfig(dpy, hdr10_attrs, &cfg, 1, &count);
        }
        if (count < 1) {
            if (hdr_10bit) {
                blog(LOG_WARNING, "[android-encoder] 10-bit EGL config unavailable; disabling HDR10 shader pass");
                hdr_10bit = false;
            }
            const EGLint rec_attrs[] = {
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                EGL_RECORDABLE_ANDROID, 1,
                EGL_NONE
            };
            if (!eglChooseConfig(dpy, rec_attrs, &cfg, 1, &count) || count < 1) {
                const EGLint fallback_attrs[] = {
                    EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
                    EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                    EGL_NONE
                };
                if (!eglChooseConfig(dpy, fallback_attrs, &cfg, 1, &count) || count < 1) {
                    reset_codec();
                    return fail("eglChooseConfig failed for MediaCodec Surface");
                }
            }
        }

        EGLint win_attrs[3] = {EGL_NONE, EGL_NONE, EGL_NONE};
        if (hdr_10bit) {
            const bool want_hlg = (colorspace == VIDEO_CS_2100_HLG);
            if (want_hlg && egl_has_extension(dpy, "EGL_EXT_gl_colorspace_bt2020_hlg")) {
                win_attrs[0] = EGL_GL_COLORSPACE_KHR;
                win_attrs[1] = EGL_GL_COLORSPACE_BT2020_HLG_EXT;
                win_attrs[2] = EGL_NONE;
            } else if (!want_hlg && egl_has_extension(dpy, "EGL_EXT_gl_colorspace_bt2020_pq")) {
                win_attrs[0] = EGL_GL_COLORSPACE_KHR;
                win_attrs[1] = EGL_GL_COLORSPACE_BT2020_PQ_EXT;
                win_attrs[2] = EGL_NONE;
            }
        }
        egl_surface = eglCreateWindowSurface(dpy, cfg, input_window, win_attrs[0] != EGL_NONE ? win_attrs : nullptr);
        if (egl_surface == EGL_NO_SURFACE && win_attrs[0] != EGL_NONE) {
            egl_surface = eglCreateWindowSurface(dpy, cfg, input_window, nullptr);
        }
        if (egl_surface == EGL_NO_SURFACE) {
            reset_codec();
            return fail("eglCreateWindowSurface failed for MediaCodec Surface");
        }
        egl_config = cfg;
        egl_share_ctx = share_ctx;
        surface_gen = surface_gen_seq.fetch_add(1, std::memory_order_relaxed);
        set_pts_fn = reinterpret_cast<PFN_eglPresentationTimeANDROID>(eglGetProcAddress("eglPresentationTimeANDROID"));

        if (!tls_encoder_egl.bind(dpy, cfg, share_ctx, egl_surface, surface_gen, width, height)) {
            reset_codec();
            return fail("Failed to initialize sticky EGL context/shaders for MediaCodec Surface");
        }
        surface_mode = true;
        counted_surface = true;
        ++active_surface_codecs;
        blog(LOG_INFO, "MediaCodec ZERO-COPY GPU Surface active: %s %ux%u@%ufps bitrate=%dkbps mode=%d hdr10=%d (%s)",
             mime_type(), width, height, fps_num / std::max(1u, fps_den), bitrate_kbps, bitrate_mode, hdr_10bit ? 1 : 0,
             codec_name.empty() ? (av1 ? "default-av1" : hevc ? "default-hevc" : "default-avc") : codec_name.c_str());
        return true;
    }

    bool start_codec() {
        if (started && !surface_mode) return true;
        if (started) reset_codec();
        if (!audio && !hardware) return fail("Video codec must be hardware accelerated");
        const char *mime = mime_type();
        if (!audio) {
            if (!resolve_video_params()) return fail("Invalid encoder video dimensions");
            max_codec_bitrate_kbps = 0;
            nlohmann::json req{{"mime", mime}, {"width", width}, {"height", height},
                {"fps", double(fps_num) / std::max(1u, fps_den)}, {"bitrate", configured_bitrate() * 1000},
                {"mode", bitrate_mode}, {"codec", codec_name}, {"hardware", true},
                {"surface", false}, {"hdr10", hdr_10bit}};
            char selected[1024] = {};
            if (!obs_android_select_video_codec(req.dump().c_str(), selected, sizeof(selected)))
                return fail("No se pudieron verificar las capacidades MediaCodec de Android");
            auto choice = nlohmann::json::parse(selected, nullptr, false);
            if ((choice.is_discarded() || !choice.contains("codec")) && hdr_10bit) {
                hdr_10bit = false;
                req["hdr10"] = false;
                std::memset(selected, 0, sizeof(selected));
                if (obs_android_select_video_codec(req.dump().c_str(), selected, sizeof(selected))) {
                    choice = nlohmann::json::parse(selected, nullptr, false);
                }
            }
            if (choice.is_discarded() || !choice.contains("codec"))
                return fail("No hay codificador hardware compatible con buffers YUV");
            codec_name = choice.value("codec", "");
            hdr10_profile = choice.value("hdr10_profile", 0);
            if (choice.contains("bitrate_mode")) bitrate_mode = choice.value("bitrate_mode", bitrate_mode);
            if (choice.contains("color_format")) color_format = choice.value("color_format", color_format);
            const int max_br_bps = choice.value("max_bitrate", 0);
            if (max_br_bps >= 500000) max_codec_bitrate_kbps = max_br_bps / 1000;
            const int limit = choice.value("max_instances", 1);
            {
                std::lock_guard<std::mutex> lock(codec_budget_mutex);
                int &count = active_codec_counts[codec_name];
                if (count >= limit) return fail("Límite de codificadores hardware simultáneos alcanzado");
                ++count;
                budget_reserved = true;
            }
            codec = AMediaCodec_createCodecByName(codec_name.c_str());
        } else {
            if (!codec_name.empty()) {
                codec = AMediaCodec_createCodecByName(codec_name.c_str());
            }
            if (!codec) {
                codec = AMediaCodec_createEncoderByType(mime);
            }
        }
        if (!codec) {
            reset_codec();
            return fail("AMediaCodec creation failed");
        }
        AMediaFormat *format = AMediaFormat_new();
        AMediaFormat_setString(format, "mime", mime);
        AMediaFormat_setInt32(format, "bitrate", bitrate_kbps * 1000);
        if (audio) {
            uint32_t sr = obs_encoder_get_sample_rate(obs);
            rate = sr > 0 ? sr : 48000;
            AMediaFormat_setInt32(format, "sample-rate", rate);
            AMediaFormat_setInt32(format, "channel-count", 2);
            AMediaFormat_setInt32(format, "aac-profile", (aac_profile == 5) ? 5 : 2);
            AMediaFormat_setInt32(format, "max-input-size", 4096);
        } else {
            resolve_video_params();
            if (hdr_10bit && p010_input) {
                color_format = kColorFormatYUVP010;
            }
            if (color_format != 19 && color_format != 21 && color_format != kColorFormatYUVP010) {
                AMediaFormat_delete(format);
                reset_codec();
                return fail("Initial encoder requires planar I420, semiplanar NV12, or P010 byte buffers");
            }
            planar = color_format == 19;
            p010_input = color_format == kColorFormatYUVP010;
            AMediaFormat_setInt32(format, "width", width);
            AMediaFormat_setInt32(format, "height", height);
            AMediaFormat_setInt32(format, "frame-rate", fps_num / std::max(1u, fps_den));
            AMediaFormat_setInt32(format, "color-format", color_format);
            AMediaFormat_setInt32(format, "color-standard", hdr_10bit ? 6 : 1);
            AMediaFormat_setInt32(format, "color-range", range == VIDEO_RANGE_FULL ? 1 : 2);
            AMediaFormat_setInt32(format, "color-transfer", hdr_10bit ? (colorspace == VIDEO_CS_2100_HLG ? 7 : 6) : 3);
            AMediaFormat_setInt32(format, "i-frame-interval", keyint_sec);
            AMediaFormat_setInt32(format, "bitrate-mode", bitrate_mode);
            if (!hevc && !av1) {
                const int32_t avc_prof = (profile == 2 || profile == 8 || profile == 1) ? profile : 1;
                AMediaFormat_setInt32(format, "profile", avc_prof);
            } else if (hdr_10bit) {
                AMediaFormat_setInt32(format, "profile", hdr10_profile > 0 ? hdr10_profile : 2);
            }
            // AMediaCodec does not expose separate DTS; force max-bframes=0 so PTS==DTS stays monotonic.
        AMediaFormat_setInt32(format, "max-bframes", 0);
            if (low_latency) {
                AMediaFormat_setInt32(format, "latency", 1);
                AMediaFormat_setInt32(format, "priority", 0);
            }
        }
        media_status_t status = AMediaCodec_configure(codec, format, nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
        blog(LOG_INFO, "MediaCodec selected: %s hardware=%d format=%s status=%d",
             codec_name.empty() ? (audio ? "default-aac" : (hevc ? "default-hevc" : "default-avc")) : codec_name.c_str(),
             hardware, AMediaFormat_toString(format), status);
        AMediaFormat_delete(format);
        if (status != AMEDIA_OK) {
            reset_codec();
            return fail("MediaCodec configure failed; check supported profile/size/bitrate");
        }
        if (AMediaCodec_start(codec) != AMEDIA_OK) {
            reset_codec();
            return fail("MediaCodec start failed");
        }
        if (!audio) read_input_layout();
        started = true;
        surface_mode = false;
        if (!audio) { counted_buffer = true; ++active_buffer_codecs; }
        return true;
    }

    bool drain_outputs(int64_t initial_timeout_us) {
        int64_t timeout = initial_timeout_us;
        for (int attempt = 0; attempt < 16; ++attempt) {
            AMediaCodecBufferInfo info{};
            ssize_t output = AMediaCodec_dequeueOutputBuffer(codec, &info, timeout);
            timeout = 0;
            if (output == AMEDIACODEC_INFO_TRY_AGAIN_LATER) return true;
            if (output == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) { read_format(); continue; }
            if (output == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (output < 0) return fail("MediaCodec dequeueOutputBuffer failed");
            size_t length = 0; uint8_t *encoded = AMediaCodec_getOutputBuffer(codec, output, &length);
            if (!encoded || info.offset < 0 || info.size < 0 || size_t(info.offset) + size_t(info.size) > length) {
                AMediaCodec_releaseOutputBuffer(codec, output, false);
                return fail("Invalid MediaCodec output bounds");
            }
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) {
                if (!extra_ready.load(std::memory_order_acquire) && info.size) {
                    extra.assign(encoded + info.offset, encoded + info.offset + info.size);
                    extra_ready.store(true, std::memory_order_release);
                }
                AMediaCodec_releaseOutputBuffer(codec, output, false);
                continue;
            }
            if (info.size > 0) {
                QueuedPacket qp{};
                if (!packet_pool.empty()) {
                    qp.data = std::move(packet_pool.back());
                    packet_pool.pop_back();
                }
                qp.data.assign(encoded + info.offset, encoded + info.offset + info.size);
                qp.pts_us = info.presentationTimeUs;
                qp.keyframe = !audio && (info.flags & AMEDIACODEC_BUFFER_FLAG_KEY_FRAME);
                output_queue.push_back(std::move(qp));
            }
            AMediaCodec_releaseOutputBuffer(codec, output, false);
        }
        return true;
    }

    bool pop_output_packet(encoder_packet *pkt, bool *received) {
        if (output_queue.empty()) return true;
        if (packet.capacity() > 0 && packet.capacity() <= 2u * 1024u * 1024u && packet_pool.size() < 8) {
            packet.clear();
            packet_pool.push_back(std::move(packet));
        }
        QueuedPacket qp = std::move(output_queue.front());
        output_queue.pop_front();
        packet = std::move(qp.data);
        read_format();
        if (av1 && !extra_ready.load(std::memory_order_acquire)) {
            uint8_t *data = nullptr, *headers = nullptr; size_t size = 0, headerSize = 0;
            obs_extract_av1_headers(packet.data(), packet.size(), &data, &size, &headers, &headerSize);
            if (headerSize) { extra.assign(headers, headers + headerSize); extra_ready.store(true, std::memory_order_release); }
            bfree(data); bfree(headers);
        }
        if (!extra_ready.load(std::memory_order_acquire))
            return fail("Missing actual codec initialization data");
        if (!audio && !av1) {
#ifdef OBS_RUST_CORE
            const bool valid_annexb = obs_rust_is_annexb_start(packet.data(), packet.size());
#else
            const bool valid_annexb = (packet.size() >= 4 && !packet[0] && !packet[1] &&
                (packet[2] == 1 || (packet[2] == 0 && packet[3] == 1)));
#endif
            if (!valid_annexb)
                return fail(hevc ? "Expected Annex B HEVC from MediaCodec" : "Expected Annex B H.264 from MediaCodec");
        }
        pkt->data = packet.data();
        pkt->size = packet.size();
        pkt->type = audio ? OBS_ENCODER_AUDIO : OBS_ENCODER_VIDEO;
        pkt->pts = audio
            ? std::llround(double(qp.pts_us) * rate / 1000000.0)
            : std::llround(double(qp.pts_us - (surface_mode ? 1000000LL : 0LL)) * double(fps_num) / (1000000.0 * std::max<uint32_t>(1, fps_den)));
        if (!audio) {
            int64_t dts = pkt->pts;
            if (has_last_video_dts && dts <= last_video_dts) {
                dts = last_video_dts + 1;
            }
            pkt->dts = dts;
            if (pkt->pts < pkt->dts) {
                pkt->pts = pkt->dts;
            }
            last_video_dts = pkt->dts;
            has_last_video_dts = true;
        } else {
            pkt->dts = pkt->pts;
        }
        pkt->keyframe = qp.keyframe || (!audio && (av1 ? obs_av1_keyframe(packet.data(), packet.size()) : hevc ? obs_hevc_keyframe(packet.data(), packet.size())
                                                        : obs_avc_keyframe(packet.data(), packet.size())));
        if (!audio) {
            pkt->priority = pkt->drop_priority =
                av1 ? 3 : hevc ? obs_parse_hevc_packet_priority(pkt) : obs_parse_avc_packet_priority(pkt);
        }
        *received = true;
        return true;
    }

    void apply_settings(obs_data_t *settings) {
        const char *cn = obs_data_get_string(settings, "codec_name");
        if (cn && *cn) codec_name = cn;
        int64_t br = obs_data_get_int(settings, "bitrate");
        if (br > 0) {
            user_bitrate_kbps = int32_t(br);
            if (started && !audio && int32_t(br) != bitrate_kbps) {
                pending_bitrate_kbps.store(int32_t(br), std::memory_order_release);
            }
            bitrate_kbps = int32_t(br);
        }
        int64_t ki = obs_data_get_int(settings, "keyint_sec");
        if (ki > 0) keyint_sec = int32_t(ki);
        int64_t bm = obs_data_get_int(settings, "bitrate_mode");
        if (bm >= 0) bitrate_mode = int32_t(bm);
        int64_t cf = obs_data_get_int(settings, "color_format");
        if (cf > 0) color_format = int32_t(cf);
        int64_t prof = obs_data_get_int(settings, "profile");
        if (prof >= 0) profile = int32_t(prof);
        int64_t bf = obs_data_get_int(settings, "max_bframes");
        (void)bf;
        max_bframes = 0;
        low_latency = obs_data_get_bool(settings, "low_latency");
        user_hdr_10bit = obs_data_get_bool(settings, "hdr_10bit");
        allow_thermal_bitrate.store(obs_data_get_bool(settings, "android_thermal_bitrate"), std::memory_order_release);
        int64_t aprof = obs_data_get_int(settings, "aac_profile");
        if (aprof == 2 || aprof == 5) aac_profile = int32_t(aprof);
        hardware = audio ? obs_data_get_bool(settings, "hardware") : !is_cpu_sw;
        planar = color_format == 19;
    }
};

const char *name(void *td) {
    const auto kind = reinterpret_cast<uintptr_t>(td);
    if (kind == 1) return "Android MediaCodec AAC";
    if (kind == 2) return "Android MediaCodec HEVC / H.265 (GPU)";
    if (kind == 3) return "Android CPU H.264 (Software)";
    if (kind == 4) return "Android MediaCodec AV1 (GPU, requiere hardware compatible)";
    return "Android MediaCodec H.264 (GPU)";
}

void *create(obs_data_t *settings, obs_encoder_t *obs) {
    auto encoder = std::make_unique<Encoder>();
    encoder->obs = obs;
    encoder->audio = obs_encoder_get_type(obs) == OBS_ENCODER_AUDIO;
    const char *id = obs_encoder_get_id(obs);
    encoder->av1 = (!encoder->audio && id && std::strcmp(id, "android_mediacodec_av1") == 0);
    encoder->hevc = (!encoder->audio && id && std::strcmp(id, "android_mediacodec_hevc") == 0);
    encoder->is_cpu_sw = (!encoder->audio && id && std::strcmp(id, "android_cpu_h264") == 0);
    encoder->bitrate_kbps = encoder->audio ? 160 : 2500;
    encoder->apply_settings(settings);
    if (encoder->audio) {
        // Pre-populate deterministic ISO 14496-3 2-byte AudioSpecificConfig so muxers opening
        // on video keyframe #0 never race with lazy MediaCodec AAC startup.
        const uint32_t sr = obs_encoder_get_sample_rate(obs);
        const uint32_t eff_sr = sr > 0 ? sr : 48000;
        uint8_t sr_idx = 3; // 48000 Hz
        switch (eff_sr) {
        case 96000: sr_idx = 0; break;
        case 88200: sr_idx = 1; break;
        case 64000: sr_idx = 2; break;
        case 48000: sr_idx = 3; break;
        case 44100: sr_idx = 4; break;
        case 32000: sr_idx = 5; break;
        case 24000: sr_idx = 6; break;
        case 22050: sr_idx = 7; break;
        case 16000: sr_idx = 8; break;
        default: sr_idx = 3; break;
        }
        const uint8_t aot = 2; // AAC-LC base profile (HE-AAC SBR uses implicit signaling in MP4/ADTS)
        const uint8_t ch = 2;
        const uint16_t asc = uint16_t((aot << 11) | (sr_idx << 7) | (ch << 3));
        encoder->extra = {uint8_t((asc >> 8) & 0xFF), uint8_t(asc & 0xFF)};
        encoder->extra_ready.store(true, std::memory_order_release);
    }
    if (encoder->is_cpu_sw) encoder->hardware = false;
    const char *explicit_codec = obs_data_get_string(settings, "codec_name");
    bool has_explicit_codec = explicit_codec && *explicit_codec && strcmp(explicit_codec, "auto") != 0;
    if (has_explicit_codec && encoder->audio) {
        if (!encoder->start_codec()) return nullptr;
    }
    return encoder.release();
}

bool update(void *data, obs_data_t *settings) {
    auto &encoder = *static_cast<Encoder *>(data);
    // OBS serializes encoder initialization, but live bitrate updates can arrive
    // from an output's networking thread while MediaCodec is encoding.
    if (obs_encoder_active(encoder.obs)) {
        if (!encoder.audio)
            encoder.allow_thermal_bitrate.store(obs_data_get_bool(settings, "android_thermal_bitrate"), std::memory_order_release);
        const int64_t bitrate = obs_data_get_int(settings, "bitrate");
        if (!encoder.audio && bitrate > 0 && bitrate <= 1000000)
            encoder.pending_bitrate_kbps.store(int32_t(bitrate), std::memory_order_release);
        if (!encoder.audio && obs_data_has_user_value(settings, "android_network_bitrate"))
            encoder.pending_network_bitrate_kbps.store(int32_t(std::clamp<int64_t>(obs_data_get_int(settings, "android_network_bitrate"), 0, 1000000)), std::memory_order_release);
    } else encoder.apply_settings(settings);
    return true;
}

void destroy(void *data) { delete static_cast<Encoder *>(data); }

void video_info(void *data, video_scale_info *info) {
    auto &encoder = *static_cast<Encoder *>(data);
    if ((encoder.hevc || encoder.av1) &&
        (info->format == VIDEO_FORMAT_P010 || info->colorspace == VIDEO_CS_2100_PQ ||
         info->colorspace == VIDEO_CS_2100_HLG || encoder.user_hdr_10bit)) {
        info->format = VIDEO_FORMAT_P010;
        if (info->colorspace != VIDEO_CS_2100_PQ && info->colorspace != VIDEO_CS_2100_HLG)
            info->colorspace = VIDEO_CS_2100_PQ;
        return;
    }
    info->format = encoder.planar ? VIDEO_FORMAT_I420 : VIDEO_FORMAT_NV12;
    info->colorspace = VIDEO_CS_709; info->range = VIDEO_RANGE_PARTIAL;
}

void audio_info(void *, audio_convert_info *info) {
    info->format = AUDIO_FORMAT_16BIT; info->speakers = SPEAKERS_STEREO; info->samples_per_sec = 48000;
}
size_t audio_size(void *) { return 1024; }

bool extra_data(void *data, uint8_t **extra, size_t *size) {
    auto &encoder = *static_cast<Encoder *>(data);
    if (!encoder.extra_ready.load(std::memory_order_acquire)) return false;
    *extra = encoder.extra.data(); *size = encoder.extra.size(); return true;
}

bool encode_texture2(void *data, struct encoder_texture *texture, int64_t pts, uint64_t, uint64_t *,
                     struct encoder_packet *packet, bool *received)
{
    EncodeTiming timing;
    auto &encoder = *static_cast<Encoder *>(data);
    *received = false;
    if (!texture || !texture->tex[0]) {
        tls_encoder_egl.unbind_surface();
        return true;
    }
    const bool is_rgba_fast_path = (texture->tex[1] == nullptr);

    if (encoder.started) {
        uint32_t ew = obs_encoder_get_width(encoder.obs), eh = obs_encoder_get_height(encoder.obs);
        if (!encoder.surface_mode || (ew > 0 && ew != encoder.width) || (eh > 0 && eh != encoder.height)) {
            encoder.reset_codec();
        }
    }
    if (!encoder.started && !encoder.start_codec_surface()) return false;
    encoder.apply_pending_bitrate();

    if (!encoder.drain_outputs(0)) return false;

    const Encoder::CachedTex t0 = encoder.resolve_gl_tex(texture->tex[0]);
    const Encoder::CachedTex t1 = is_rgba_fast_path ? Encoder::CachedTex{} : encoder.resolve_gl_tex(texture->tex[1]);
    const GLuint tex0 = t0.id;
    const GLuint tex1 = t1.id;
    if (!tex0 || (!is_rgba_fast_path && !tex1))
        return encoder.fail(is_rgba_fast_path ? "Invalid RGBA GL texture handle" : "Invalid NV12 GL texture handles");

    if (!tls_encoder_egl.bind(encoder.egl_display, encoder.egl_config, encoder.egl_share_ctx,
                              encoder.egl_surface, encoder.surface_gen, encoder.width, encoder.height)) {
        return encoder.fail("Sticky EGL bind failed in encode_texture2");
    }

    if (texture->android_sync) {
        glWaitSync(static_cast<GLsync>(texture->android_sync), 0, GL_TIMEOUT_IGNORED);
        glDeleteSync(static_cast<GLsync>(texture->android_sync));
        texture->android_sync = nullptr;
    }

    /* Discard stale swapchain pixels so tiled Vulkan GPUs (ANGLE/Adreno) use
     * VK_ATTACHMENT_LOAD_OP_DONT_CARE instead of reading back 1080p from DDR. */
    const GLenum color_att = GL_COLOR;
    glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &color_att);

    if (is_rgba_fast_path) {
        if (encoder.hdr_10bit) {
            tls_encoder_egl.ensure_sampler0(tls_encoder_egl.sampler);
            tls_encoder_egl.use_rgba_hdr(encoder.colorspace, obs_get_video_sdr_white_level());
        } else {
            const bool is_8bit_srgb = (t0.fmt == GS_RGBA || t0.fmt == GS_BGRA || t0.fmt == GS_BGRX ||
                                       t0.fmt == GS_RGBA_UNORM || t0.fmt == GS_BGRA_UNORM || t0.fmt == GS_BGRX_UNORM);
            tls_encoder_egl.use_rgba(is_8bit_srgb);
            if (!encoder.logged_rgba_shader) {
                encoder.logged_rgba_shader = true;
                blog(LOG_INFO, "[android-encoder] RGBA SDR shader active: fmt=%d skip_srgb=%d passthrough=%d",
                     int(t0.fmt), is_8bit_srgb ? 1 : 0,
                     (is_8bit_srgb && tls_encoder_egl.srgb_skip_supported && tls_encoder_egl.rgba_pass_prog) ? 1 : 0);
            }
        }
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, tex0);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindTexture(GL_TEXTURE_2D, 0);
        rgba_surface_frames.fetch_add(1, std::memory_order_relaxed);
    } else {
        tls_encoder_egl.ensure_sampler0(tls_encoder_egl.sampler);
        if (encoder.p010_input || encoder.video_fmt == VIDEO_FORMAT_P010) {
            tls_encoder_egl.use_p010(encoder.colorspace, encoder.range);
        } else {
            tls_encoder_egl.use_nv12(encoder.colorspace, encoder.range);
        }
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, tex0);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, tex1);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, 0);
    }

    const int64_t pts_us = 1000000LL + pts * 1000000LL * int64_t(std::max<uint32_t>(1, encoder.fps_den)) / std::max<int64_t>(1, encoder.fps_num);
    if (encoder.set_pts_fn) {
        encoder.set_pts_fn(encoder.egl_display, encoder.egl_surface, EGLnsecsANDROID(pts_us * 1000LL));
    }
    // Return a fence for all texture reads, including when several outputs share this frame.
    texture->android_sync = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    if (!texture->android_sync) glFinish();
    // eglSwapBuffers implicitly flushes the GL command stream; keep the surface bound on
    // tls_encoder_egl so subsequent frames hit the sticky fast path without eglMakeCurrent.
    const EGLBoolean swapped = eglSwapBuffers(encoder.egl_display, encoder.egl_surface);
    if (!swapped) {
        tls_encoder_egl.unbind_surface();
        return encoder.fail("eglSwapBuffers failed on MediaCodec Surface");
    }
    ++surface_frames;

    if (!encoder.drain_outputs(0)) return false;
    return encoder.pop_output_packet(packet, received);
}

bool encode(void *data, encoder_frame *frame, encoder_packet *packet, bool *received) {
    EncodeTiming timing;
    auto &encoder = *static_cast<Encoder *>(data); *received = false;
    if (!frame) return true;
    if (encoder.started && !encoder.audio) {
        uint32_t ew = obs_encoder_get_width(encoder.obs), eh = obs_encoder_get_height(encoder.obs);
        if (encoder.surface_mode || (ew > 0 && ew != encoder.width) || (eh > 0 && eh != encoder.height)) {
            encoder.reset_codec();
        }
    }
    if (!encoder.started && !encoder.start_codec()) return false;
    encoder.apply_pending_bitrate();

    if (!encoder.drain_outputs(0)) return false;

    ssize_t input = -1;
    for (int retry = 0; retry < 12; ++retry) {
        input = AMediaCodec_dequeueInputBuffer(encoder.codec, 25000);
        if (input >= 0) break;
        if (!encoder.drain_outputs(5000)) return false;
    }
    if (input < 0) return encoder.fail("MediaCodec input unavailable after 300ms; stopping rather than dropping timestamps");

    size_t capacity = 0; uint8_t *buffer = AMediaCodec_getInputBuffer(encoder.codec, input, &capacity);
    size_t bytes = 0;
    if (encoder.audio) {
        bytes = size_t(frame->frames) * 4;
        if (!buffer || capacity < bytes) return encoder.fail("MediaCodec input buffer smaller than OBS audio frame");
        std::memcpy(buffer, frame->data[0], bytes);
    } else {
        const uint32_t bpp = encoder.p010_input ? 2u : 1u;
        uint32_t dst_stride = encoder.stride >= encoder.width * bpp ? encoder.stride : encoder.width * bpp;
        uint32_t dst_slice = encoder.slice_height >= encoder.height ? encoder.slice_height : encoder.height;
        bytes = size_t(dst_stride) * dst_slice + size_t(dst_stride) * (encoder.height / 2);
        if (!buffer || capacity < bytes) {
            dst_stride = encoder.width * bpp;
            dst_slice = encoder.height;
            bytes = size_t(encoder.width) * bpp * encoder.height * 3 / 2;
        }
        if (!buffer || capacity < bytes) return encoder.fail("MediaCodec input buffer smaller than OBS frame");
        if (!frame->data[0] || frame->linesize[0] < encoder.width * bpp) return encoder.fail("Invalid OBS Y plane");
        for (uint32_t row = 0; row < encoder.height; ++row) {
            std::memcpy(buffer + size_t(row) * dst_stride, frame->data[0] + size_t(row) * frame->linesize[0], size_t(encoder.width) * bpp);
        }
        size_t uv_offset = size_t(dst_stride) * dst_slice;
        if (encoder.planar) {
            uint32_t cw = encoder.width / 2, ch = encoder.height / 2, cs = dst_stride / 2;
            uint32_t csh = dst_slice / 2;
            for (int plane = 1; plane <= 2; ++plane) {
                if (!frame->data[plane] || frame->linesize[plane] < cw) return encoder.fail("Invalid OBS chroma plane");
                size_t base = uv_offset + (plane == 2 ? size_t(cs) * csh : 0);
                for (uint32_t row = 0; row < ch; ++row) {
                    std::memcpy(buffer + base + size_t(row) * cs, frame->data[plane] + size_t(row) * frame->linesize[plane], cw);
                }
            }
        } else {
            if (!frame->data[1] || frame->linesize[1] < encoder.width * bpp) return encoder.fail("Invalid OBS UV plane");
            for (uint32_t row = 0; row < encoder.height / 2; ++row) {
                std::memcpy(buffer + uv_offset + size_t(row) * dst_stride, frame->data[1] + size_t(row) * frame->linesize[1], size_t(encoder.width) * bpp);
            }
        }
    }
    int64_t pts_us = encoder.audio
        ? frame->pts * 1000000 / encoder.rate
        : frame->pts * 1000000 * int64_t(std::max<uint32_t>(1, encoder.fps_den)) / std::max<int64_t>(1, encoder.fps_num);
    if (AMediaCodec_queueInputBuffer(encoder.codec, input, 0, bytes, pts_us, 0) != AMEDIA_OK) return encoder.fail("MediaCodec queueInputBuffer failed");
    if (!encoder.audio) ++cpu_frames;

    if (!encoder.drain_outputs(0)) return false;
    return encoder.pop_output_packet(packet, received);
}

void video_defaults(obs_data_t *settings) {
    obs_data_set_default_int(settings, "bitrate", 2500);
    obs_data_set_default_int(settings, "keyint_sec", 2);
    obs_data_set_default_int(settings, "bitrate_mode", 2);
    obs_data_set_default_int(settings, "profile", 8);
    obs_data_set_default_int(settings, "max_bframes", 0);
    obs_data_set_default_bool(settings, "low_latency", false);
    obs_data_set_default_bool(settings, "hdr_10bit", false);
    obs_data_set_default_bool(settings, "android_thermal_bitrate", false);
    obs_data_set_default_int(settings, "color_format", 21);
    obs_data_set_default_bool(settings, "hardware", true);
    obs_data_set_default_string(settings, "codec_name", "");
}

void audio_defaults(obs_data_t *settings) {
    obs_data_set_default_int(settings, "bitrate", 160);
    obs_data_set_default_int(settings, "aac_profile", 2);
    obs_data_set_default_bool(settings, "hardware", false);
    obs_data_set_default_string(settings, "codec_name", "");
}

obs_properties_t *video_properties(void *) {
    obs_properties_t *props = obs_properties_create();
    obs_property_t *rc = obs_properties_add_list(props, "bitrate_mode", "Control de tasa",
                                                 OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(rc, "CBR (Constante · Streaming estable)", 2);
    obs_property_list_add_int(rc, "VBR (Variable · Mayor calidad)", 1);
    obs_property_list_add_int(rc, "CQ (Calidad constante)", 0);
    obs_property_t *p = obs_properties_add_int(props, "bitrate", "Tasa de bits (Bitrate)", 500, 50000, 50);
    obs_property_int_set_suffix(p, " Kbps");
    p = obs_properties_add_int(props, "keyint_sec", "Intervalo de fotogramas clave (0=auto)", 1, 10, 1);
    obs_property_int_set_suffix(p, " s");
    obs_property_t *prof = obs_properties_add_list(props, "profile", "Perfil de codificación",
                                                   OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(prof, "High (Recomendado · mejor calidad)", 8);
    obs_property_list_add_int(prof, "Main (Estándar streaming)", 2);
    obs_property_list_add_int(prof, "Baseline (Máxima compatibilidad / baja latencia)", 1);
    obs_property_t *bf = obs_properties_add_int(props, "max_bframes", "Máximo de B-frames (0 = requerido por MediaCodec DTS)", 0, 0, 1);
    obs_property_set_enabled(bf, false);
    obs_properties_add_bool(props, "low_latency", "Modo baja latencia en tiempo real (MediaCodec)");
    obs_properties_add_bool(props, "hdr_10bit", "HDR 10-bit Main10 (BT.2020 PQ / P010 · HEVC/AV1)");
    obs_properties_add_bool(props, "android_thermal_bitrate", "Permitir reducir el bitrate por temperatura");
    return props;
}

obs_properties_t *audio_properties(void *) {
    obs_properties_t *props = obs_properties_create();
    obs_property_t *p = obs_properties_add_int(props, "bitrate", "Bitrate de audio", 64, 320, 32);
    obs_property_int_set_suffix(p, " Kbps");
    obs_property_t *ap = obs_properties_add_list(props, "aac_profile", "Perfil AAC",
                                                 OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(ap, "AAC-LC (Estándar compatible)", 2);
    obs_property_list_add_int(ap, "HE-AAC (Bajo bitrate)", 5);
    return props;
}
} // namespace

void android_encoders_register() {
    android_ffmpeg_outputs_register();
    obs_encoder_info video{};
    video.id = "android_mediacodec_h264";
    video.type = OBS_ENCODER_VIDEO;
    video.codec = "h264";
    video.caps = OBS_ENCODER_CAP_PASS_TEXTURE | OBS_ENCODER_CAP_DYN_BITRATE;
    video.get_name = name;
    video.create = create;
    video.destroy = destroy;
    video.encode = encode;
    video.encode_texture2 = encode_texture2;
    video.update = update;
    video.get_extra_data = extra_data;
    video.get_video_info = video_info;
    video.get_defaults = video_defaults;
    video.get_properties = video_properties;
    obs_register_encoder(&video);

    obs_encoder_info hevc_video = video;
    hevc_video.id = "android_mediacodec_hevc";
    hevc_video.codec = "hevc";
    hevc_video.type_data = reinterpret_cast<void *>(2);
    obs_register_encoder(&hevc_video);

    obs_encoder_info av1_video = video;
    av1_video.id = "android_mediacodec_av1"; av1_video.codec = "av1";
    av1_video.type_data = reinterpret_cast<void *>(4);
    obs_register_encoder(&av1_video);

    obs_encoder_info cpu_video = video;
    cpu_video.id = "android_cpu_h264";
    cpu_video.codec = "h264";
    cpu_video.type_data = reinterpret_cast<void *>(3);
    obs_register_encoder(&cpu_video);

    obs_encoder_info audio{};
    audio.id = "android_mediacodec_aac";
    audio.type = OBS_ENCODER_AUDIO;
    audio.codec = "aac";
    audio.type_data = reinterpret_cast<void *>(1);
    audio.get_name = name;
    audio.create = create;
    audio.destroy = destroy;
    audio.encode = encode;
    audio.update = update;
    audio.get_extra_data = extra_data;
    audio.get_audio_info = audio_info;
    audio.get_frame_size = audio_size;
    audio.get_defaults = audio_defaults;
    audio.get_properties = audio_properties;
    obs_register_encoder(&audio);
}

void android_encoders_drain_retired()
{
    std::vector<RetiredEglSurface> batch;
    {
        std::lock_guard<std::mutex> lock(g_retired_egl_mtx);
        batch.swap(g_retired_egl);
        g_has_retired_egl.store(false, std::memory_order_release);
    }
    for (auto &r : batch) {
        if (r.dpy != EGL_NO_DISPLAY && r.surface != EGL_NO_SURFACE) {
            eglDestroySurface(r.dpy, r.surface);
        }
        if (r.window) ANativeWindow_release(r.window);
        if (r.codec) {
            if (r.codec_started) AMediaCodec_stop(r.codec);
            AMediaCodec_delete(r.codec);
        }
    }
}

extern "C" __attribute__((visibility("default"))) bool obs_android_encoder_stats(char *out, size_t capacity)
{
    if (!out || !capacity) return false;
    const uint64_t calls = encode_calls.load();
    auto json = nlohmann::json{{"active_surface_codecs", active_surface_codecs.load()},
        {"active_cpu_video_codecs", active_buffer_codecs.load()}, {"surface_frames", surface_frames.load()},
        {"rgba_surface_frames", rgba_surface_frames.load()}, {"sticky_egl_hits", sticky_egl_hits.load()},
        {"cpu_video_frames", cpu_frames.load()}, {"encode_avg_ms", calls ? double(encode_ns.load()) / calls / 1e6 : 0.0},
        {"encode_max_ms", double(encode_max_ns.load()) / 1e6},
        {"thermal_tier", obs_android_get_thermal_tier()}}.dump();
    if (json.size() >= capacity) return false;
    std::memcpy(out, json.c_str(), json.size() + 1);
    return true;
}
