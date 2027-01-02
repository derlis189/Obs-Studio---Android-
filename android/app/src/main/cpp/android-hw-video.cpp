// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-ahb-sink.h"
#include "android-native-i18n.h"
#include "android-gpu-sync.h"
#include "android-hw-video.h"
#include <obs.h>
#include <graphics/graphics.h>
#include <util/platform.h>
#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#ifndef GL_FRAMEBUFFER_SRGB
#define GL_FRAMEBUFFER_SRGB 0x8DB9
#endif
#include <fcntl.h>
#include <pthread.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <list>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {
using PFN_eglGetNativeClientBufferANDROID = EGLClientBuffer(EGLAPIENTRYP)(const struct AHardwareBuffer *);
using PFN_eglCreateImageKHR = EGLImageKHR(EGLAPIENTRYP)(EGLDisplay, EGLContext, EGLenum, EGLClientBuffer, const EGLint *);
using PFN_eglDestroyImageKHR = EGLBoolean(EGLAPIENTRYP)(EGLDisplay, EGLImageKHR);
using PFN_glEGLImageTargetTexture2DOES = void (*)(GLenum, void *);

struct HwOesBlit {
    bool initialized{false};
    bool supported{false};
    PFN_eglGetNativeClientBufferANDROID get_cbuf{};
    PFN_eglCreateImageKHR create_img{};
    PFN_eglDestroyImageKHR destroy_img{};
    PFN_glEGLImageTargetTexture2DOES target_tex{};
    GLuint prog{0};
    GLuint vao{0};
    GLint loc_tex{-1};
    GLint loc_rot{-1};
};

HwOesBlit g_hw_oes;

constexpr const char *kHwOesVS = R"(#version 300 es
out vec2 v_uv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0,
                    (gl_VertexID == 2) ? 3.0 : -1.0);
    gl_Position = vec4(pos, 0.0, 1.0);
    v_uv = vec2(pos.x * 0.5 + 0.5, pos.y * 0.5 + 0.5);
}
)";

constexpr const char *kHwOesFS = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 v_uv;
uniform samplerExternalOES u_tex;
uniform int u_rot;
out vec4 fragColor;
void main() {
    vec2 uv = v_uv;
    if (u_rot == 1) {
        uv = vec2(v_uv.y, 1.0 - v_uv.x);
    } else if (u_rot == 2) {
        uv = vec2(1.0 - v_uv.x, 1.0 - v_uv.y);
    } else if (u_rot == 3) {
        uv = vec2(1.0 - v_uv.y, v_uv.x);
    }
    fragColor = texture(u_tex, uv);
}
)";

GLuint compile_hw_shader(GLenum type, const char *src)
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
        blog(LOG_ERROR, "[android-hw-video] GLES shader error: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

bool ensure_hw_oes_ready()
{
    if (g_hw_oes.initialized) return g_hw_oes.supported;
    g_hw_oes.initialized = true;
    g_hw_oes.get_cbuf = reinterpret_cast<PFN_eglGetNativeClientBufferANDROID>(
        eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    g_hw_oes.create_img = reinterpret_cast<PFN_eglCreateImageKHR>(eglGetProcAddress("eglCreateImageKHR"));
    g_hw_oes.destroy_img = reinterpret_cast<PFN_eglDestroyImageKHR>(eglGetProcAddress("eglDestroyImageKHR"));
    g_hw_oes.target_tex = reinterpret_cast<PFN_glEGLImageTargetTexture2DOES>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if (!g_hw_oes.get_cbuf || !g_hw_oes.create_img || !g_hw_oes.destroy_img || !g_hw_oes.target_tex)
        return false;
    GLuint vs = compile_hw_shader(GL_VERTEX_SHADER, kHwOesVS);
    GLuint fs = compile_hw_shader(GL_FRAGMENT_SHADER, kHwOesFS);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return false;
    }
    g_hw_oes.prog = glCreateProgram();
    glAttachShader(g_hw_oes.prog, vs);
    glAttachShader(g_hw_oes.prog, fs);
    glLinkProgram(g_hw_oes.prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(g_hw_oes.prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        glDeleteProgram(g_hw_oes.prog);
        g_hw_oes.prog = 0;
        return false;
    }
    glGenVertexArrays(1, &g_hw_oes.vao);
    g_hw_oes.loc_tex = glGetUniformLocation(g_hw_oes.prog, "u_tex");
    g_hw_oes.loc_rot = glGetUniformLocation(g_hw_oes.prog, "u_rot");
    g_hw_oes.supported = true;
    return true;
}

speaker_layout speakers_for_channels(int ch)
{
    switch (ch) {
    case 1: return SPEAKERS_MONO;
    case 2: return SPEAKERS_STEREO;
    case 3: return SPEAKERS_2POINT1;
    case 4: return SPEAKERS_4POINT0;
    case 5: return SPEAKERS_4POINT1;
    case 6: return SPEAKERS_5POINT1;
    case 8: return SPEAKERS_7POINT1;
    default: return SPEAKERS_UNKNOWN;
    }
}

std::string basename_only(const std::string &path)
{
    if (path.empty()) return "";
    const auto slash = path.find_last_of("/\\");
    return (slash == std::string::npos) ? path : path.substr(slash + 1);
}

std::string json_escape(const std::string &s)
{
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
        case '"':  out += "\\\""; break;
        case '\\': out += "\\\\"; break;
        case '\n': out += "\\n"; break;
        case '\r': out += "\\r"; break;
        case '\t': out += "\\t"; break;
        default:
            if (c < 0x20) {
                char buf[8];
                std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                out += buf;
            } else {
                out.push_back(char(c));
            }
            break;
        }
    }
    return out;
}

const char *media_state_name(int state)
{
    switch (state) {
    case OBS_MEDIA_STATE_PLAYING:   return "playing";
    case OBS_MEDIA_STATE_OPENING:   return "opening";
    case OBS_MEDIA_STATE_BUFFERING: return "buffering";
    case OBS_MEDIA_STATE_PAUSED:    return "paused";
    case OBS_MEDIA_STATE_STOPPED:   return "stopped";
    case OBS_MEDIA_STATE_ENDED:     return "ended";
    case OBS_MEDIA_STATE_ERROR:     return "error";
    default:                        return "none";
    }
}

struct ImageWaiter {
    std::mutex mutex;
    std::condition_variable cv;
    uint64_t seq{0};
};

void on_hw_image_available(void *context, AImageReader *)
{
    auto *w = static_cast<ImageWaiter *>(context);
    if (!w) return;
    {
        std::lock_guard<std::mutex> lock(w->mutex);
        ++w->seq;
    }
    w->cv.notify_one();
}

struct HwVideoSource {
    obs_source_t *source{};
    std::mutex cfg_mutex;
    std::condition_variable cv;
    std::string file_path;
    bool looping{true};
    bool close_when_inactive{true};
    bool restart_on_activate{true};
    int speed_percent{100};
    bool visible{true};
    bool reload_requested{false};
    bool restart_requested{false};
    bool paused{false};
    bool stopped{false};
    bool seek_requested{false};
    int64_t seek_target_us{0};
    std::atomic<bool> stop_flag{false};
    std::thread worker;

    // Live diagnostics / transport state
    std::atomic<int> media_state{OBS_MEDIA_STATE_NONE};
    std::atomic<int64_t> duration_ms{0};
    std::atomic<int64_t> position_ms{0};
    std::atomic<uint64_t> decoded_frames{0};
    std::mutex status_mutex;
    std::string status_text;
    std::string active_v_mime;
    std::string active_a_mime;
    int active_a_rate{0};
    int active_a_ch{0};
    int active_rot_deg{0};

    // Frame handoff to OBS graphics thread
    std::mutex frame_mutex;
    AHardwareBuffer *pending_ahb{};
    AImage *pending_image{};
    int pending_w{0};
    int pending_h{0};
    int pending_rot{0}; // 0, 1 (90), 2 (180), 3 (270)
    uint64_t pending_gen{0};
    std::atomic<uint64_t> reader_gen{1};
    std::atomic<bool> cache_purge_needed{false};
    std::atomic<uint32_t> reported_w{0};
    std::atomic<uint32_t> reported_h{0};

    // Graphics-thread-only GL state
    gs_texture_t *obs_tex{};
    uint32_t tex_w{0}, tex_h{0};
    GLuint fbo{0};
    GLuint oes_tex{0};
    bool fbo_ready{false};
    EGLDisplay cached_dpy{EGL_NO_DISPLAY};
    uint64_t cached_gen{0};
    struct HwCachedImage {
        uint64_t key{0};
        AHardwareBuffer *ahb{nullptr};
        EGLImageKHR img{EGL_NO_IMAGE_KHR};
    };
    static constexpr size_t kHwMaxCachedImages = 4;
    std::list<HwCachedImage> img_lru;
    std::unordered_map<uint64_t, std::list<HwCachedImage>::iterator> img_index;

    void set_status(const std::string &msg) {
        std::lock_guard<std::mutex> lock(status_mutex);
        status_text = msg;
    }

    std::string get_status() {
        std::lock_guard<std::mutex> lock(status_mutex);
        return status_text;
    }

    void set_pending_ahb(AHardwareBuffer *hb, AImage *image, int w, int h, int rot_q, uint64_t gen) {
        AHardwareBuffer *old = nullptr;
        AImage *old_image = nullptr;
        {
            std::lock_guard<std::mutex> lock(frame_mutex);
            old = pending_ahb;
            old_image = pending_image;
            pending_ahb = hb;
            pending_image = image;
            pending_w = w;
            pending_h = h;
            pending_rot = rot_q;
            pending_gen = gen;
        }
        if (old) AHardwareBuffer_release(old);
        if (old_image) AImage_delete(old_image);
        reported_w.store(uint32_t(w), std::memory_order_relaxed);
        reported_h.store(uint32_t(h), std::memory_order_relaxed);
    }

    void clear_pending_ahb() {
        AHardwareBuffer *old = nullptr;
        AImage *old_image = nullptr;
        {
            std::lock_guard<std::mutex> lock(frame_mutex);
            old = pending_ahb;
            old_image = pending_image;
            pending_ahb = nullptr;
            pending_image = nullptr;
        }
        if (old) AHardwareBuffer_release(old);
        if (old_image) AImage_delete(old_image);
    }

    void clear_img_cache() {
        if (img_lru.empty()) {
            cached_dpy = EGL_NO_DISPLAY;
            return;
        }
        if (oes_tex) {
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
        }
        for (auto &entry : img_lru) {
            if (entry.img != EGL_NO_IMAGE_KHR && cached_dpy != EGL_NO_DISPLAY && g_hw_oes.destroy_img) {
                g_hw_oes.destroy_img(cached_dpy, entry.img);
            }
            if (entry.ahb) AHardwareBuffer_release(entry.ahb);
        }
        img_index.clear();
        img_lru.clear();
        cached_dpy = EGL_NO_DISPLAY;
    }

    void destroy_gl() {
        clear_img_cache();
        if (obs_tex) { gs_texture_destroy(obs_tex); obs_tex = nullptr; }
        if (fbo) { glDeleteFramebuffers(1, &fbo); fbo = 0; }
        if (oes_tex) { glDeleteTextures(1, &oes_tex); oes_tex = 0; }
        tex_w = tex_h = 0;
        fbo_ready = false;
    }
};

std::mutex g_hw_reg_mutex;
std::vector<HwVideoSource *> g_hw_instances;

void drain_audio_codec(HwVideoSource *self, AMediaCodec *adec,
                       int &a_rate, int &a_ch, int &a_pcm_enc,
                       int speed, uint64_t &audio_ts_ns,
                       std::vector<int16_t> &downmix_i16,
                       std::vector<float> &downmix_f32,
                       int max_iters)
{
    if (!adec) return;
    for (int k = 0; k < max_iters; ++k) {
        AMediaCodecBufferInfo abi{};
        ssize_t ao = AMediaCodec_dequeueOutputBuffer(adec, &abi, 0);
        if (ao == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *of = AMediaCodec_getOutputFormat(adec);
            if (of) {
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_SAMPLE_RATE, &a_rate);
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &a_ch);
                int32_t enc = 0;
                if (AMediaFormat_getInt32(of, "pcm-encoding", &enc) && enc > 0) {
                    a_pcm_enc = enc;
                }
                {
                    std::lock_guard<std::mutex> sl(self->status_mutex);
                    self->active_a_rate = a_rate;
                    self->active_a_ch = a_ch;
                }
                AMediaFormat_delete(of);
            }
            continue;
        }
        if (ao < 0) break;

        size_t alen = 0;
        uint8_t *pcm = AMediaCodec_getOutputBuffer(adec, size_t(ao), &alen);
        const bool is_float = (a_pcm_enc == 4); // AudioFormat.ENCODING_PCM_FLOAT
        const size_t sample_bytes = is_float ? 4u : 2u;
        const int raw_ch = std::max(1, a_ch);
        const size_t frame_bytes = size_t(raw_ch) * sample_bytes;
        if (pcm && abi.offset >= 0 && abi.size > 0 &&
            size_t(abi.offset) + size_t(abi.size) <= alen &&
            frame_bytes > 0 && self->source) {
            const uint32_t frames = uint32_t(size_t(abi.size) / frame_bytes);
            if (frames > 0) {
                const uint32_t base_rate = uint32_t(std::clamp(a_rate > 0 ? a_rate : 48000, 8000, 192000));
                const uint32_t eff_rate = uint32_t(std::clamp<int64_t>(
                    int64_t(base_rate) * std::clamp(speed, 25, 200) / 100LL, 8000LL, 192000LL));
                const uint64_t now_ns = os_gettime_ns();
                const uint64_t dur_ns = uint64_t(frames) * 1000000000ULL / eff_rate;
                if (audio_ts_ns == 0 ||
                    (now_ns > audio_ts_ns && now_ns - audio_ts_ns > 250000000ULL) ||
                    (audio_ts_ns > now_ns && audio_ts_ns - now_ns > 250000000ULL)) {
                    audio_ts_ns = now_ns;
                }

                obs_source_audio pkt{};
                pkt.frames = frames;
                pkt.samples_per_sec = eff_rate;
                pkt.format = is_float ? AUDIO_FORMAT_FLOAT : AUDIO_FORMAT_16BIT;
                pkt.timestamp = audio_ts_ns;

                speaker_layout layout = speakers_for_channels(raw_ch);
                const uint8_t *src_ptr = pcm + abi.offset;
                if (layout != SPEAKERS_UNKNOWN) {
                    pkt.speakers = layout;
                    pkt.data[0] = src_ptr;
                } else if (is_float) {
                    downmix_f32.resize(size_t(frames) * 2u);
                    const auto *in = reinterpret_cast<const float *>(src_ptr);
                    for (uint32_t f = 0; f < frames; ++f) {
                        downmix_f32[f * 2u]     = in[size_t(f) * size_t(raw_ch)];
                        downmix_f32[f * 2u + 1] = in[size_t(f) * size_t(raw_ch) + 1u];
                    }
                    pkt.speakers = SPEAKERS_STEREO;
                    pkt.data[0] = reinterpret_cast<const uint8_t *>(downmix_f32.data());
                } else {
                    downmix_i16.resize(size_t(frames) * 2u);
                    const auto *in = reinterpret_cast<const int16_t *>(src_ptr);
                    for (uint32_t f = 0; f < frames; ++f) {
                        downmix_i16[f * 2u]     = in[size_t(f) * size_t(raw_ch)];
                        downmix_i16[f * 2u + 1] = in[size_t(f) * size_t(raw_ch) + 1u];
                    }
                    pkt.speakers = SPEAKERS_STEREO;
                    pkt.data[0] = reinterpret_cast<const uint8_t *>(downmix_i16.data());
                }
                obs_source_output_audio(self->source, &pkt);
                audio_ts_ns += dur_ns;
            }
        }
        AMediaCodec_releaseOutputBuffer(adec, size_t(ao), false);
    }
}

void decode_loop(HwVideoSource *self)
{
    pthread_setname_np(pthread_self(), "OBS-HwVideo");
    std::vector<int16_t> downmix_i16;
    std::vector<float> downmix_f32;

    while (!self->stop_flag.load(std::memory_order_acquire)) {
        std::string path;
        bool looping = true;
        bool close_inactive = true;
        int speed = 100;
        {
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            if (self->file_path.empty()) {
                self->media_state.store(OBS_MEDIA_STATE_NONE, std::memory_order_relaxed);
                self->set_status(NTR("Selecciona un archivo de video local (MP4 / MOV / MKV / WebM).",
                                     "Selecione um arquivo de vídeo local (MP4 / MOV / MKV / WebM).",
                                     "Select a local video file (MP4 / MOV / MKV / WebM)."));
            } else if (self->stopped) {
                self->media_state.store(OBS_MEDIA_STATE_STOPPED, std::memory_order_relaxed);
            } else if (self->close_when_inactive && !self->visible) {
                self->media_state.store(OBS_MEDIA_STATE_PAUSED, std::memory_order_relaxed);
            }
            self->cv.wait(lock, [&]() {
                if (self->stop_flag.load(std::memory_order_acquire)) return true;
                if (self->file_path.empty()) return false;
                if (self->stopped) return false;
                if (self->close_when_inactive && !self->visible) return false;
                return true;
            });
            if (self->stop_flag.load(std::memory_order_acquire)) break;
            path = self->file_path;
            looping = self->looping;
            close_inactive = self->close_when_inactive;
            speed = std::clamp(self->speed_percent, 25, 200);
            self->reload_requested = false;
            self->restart_requested = false;
        }

        self->media_state.store(OBS_MEDIA_STATE_OPENING, std::memory_order_relaxed);
        int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) {
            blog(LOG_WARNING, "[android-hw-video] Cannot open '%s'", path.c_str());
            self->media_state.store(OBS_MEDIA_STATE_ERROR, std::memory_order_relaxed);
            self->set_status(NTR("Error: no se pudo abrir el archivo de video.",
                                 "Erro: não foi possível abrir o arquivo de vídeo.",
                                 "Error: could not open video file."));
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(600), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
            continue;
        }
        struct stat st{};
        if (fstat(fd, &st) != 0 || st.st_size <= 0) {
            close(fd);
            self->media_state.store(OBS_MEDIA_STATE_ERROR, std::memory_order_relaxed);
            self->set_status(NTR("Error: archivo de video vacío o inválido.",
                                 "Erro: arquivo de vídeo vazio ou inválido.",
                                 "Error: empty or invalid video file."));
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(600), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
            continue;
        }

        AMediaExtractor *ex = AMediaExtractor_new();
        if (!ex || AMediaExtractor_setDataSourceFd(ex, fd, 0, st.st_size) != AMEDIA_OK) {
            if (ex) AMediaExtractor_delete(ex);
            close(fd);
            self->media_state.store(OBS_MEDIA_STATE_ERROR, std::memory_order_relaxed);
            self->set_status(NTR("Error: contenedor multimedia no soportado por MediaExtractor.",
                                 "Erro: contêiner de mídia não suportado pelo MediaExtractor.",
                                 "Error: media container not supported by MediaExtractor."));
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(600), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
            continue;
        }

        int v_track = -1, a_track = -1;
        AMediaFormat *v_fmt = nullptr;
        AMediaFormat *a_fmt = nullptr;
        std::string v_mime, a_mime;
        int raw_w = 0, raw_h = 0, rot_deg = 0;
        int a_rate = 48000, a_ch = 2, a_pcm_enc = 2;
        int64_t dur_us = 0;

        const size_t track_count = AMediaExtractor_getTrackCount(ex);
        for (size_t i = 0; i < track_count; ++i) {
            AMediaFormat *fmt = AMediaExtractor_getTrackFormat(ex, i);
            const char *mime = nullptr;
            if (fmt && AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &mime) && mime) {
                int64_t trk_dur = 0;
                if (AMediaFormat_getInt64(fmt, AMEDIAFORMAT_KEY_DURATION, &trk_dur) && trk_dur > dur_us) {
                    dur_us = trk_dur;
                }
                if (v_track < 0 && std::strncmp(mime, "video/", 6) == 0) {
                    v_track = int(i);
                    v_fmt = fmt;
                    v_mime = mime;
                    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &raw_w);
                    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &raw_h);
                    AMediaFormat_getInt32(fmt, "rotation-degrees", &rot_deg);
                    continue;
                }
                if (a_track < 0 && std::strncmp(mime, "audio/", 6) == 0) {
                    a_track = int(i);
                    a_fmt = fmt;
                    a_mime = mime;
                    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &a_rate);
                    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &a_ch);
                    int32_t enc = 0;
                    if (AMediaFormat_getInt32(fmt, "pcm-encoding", &enc) && enc > 0) a_pcm_enc = enc;
                    continue;
                }
            }
            if (fmt) AMediaFormat_delete(fmt);
        }

        self->duration_ms.store(dur_us > 0 ? (dur_us / 1000LL) : 0LL, std::memory_order_relaxed);
        self->position_ms.store(0, std::memory_order_relaxed);

        if (v_track < 0 || !v_fmt || raw_w <= 0 || raw_h <= 0) {
            if (v_fmt) AMediaFormat_delete(v_fmt);
            if (a_fmt) AMediaFormat_delete(a_fmt);
            AMediaExtractor_delete(ex);
            close(fd);
            self->media_state.store(OBS_MEDIA_STATE_ERROR, std::memory_order_relaxed);
            self->set_status(NTR("Error: no se encontró una pista de video válida.",
                                 "Erro: nenhuma faixa de vídeo válida encontrada.",
                                 "Error: no valid video track found."));
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(600), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
            continue;
        }

        const int rot_q = (((rot_deg % 360) + 360) % 360) / 90; // 0, 1, 2, 3
        int out_w = (rot_q == 1 || rot_q == 3) ? raw_h : raw_w;
        int out_h = (rot_q == 1 || rot_q == 3) ? raw_w : raw_h;

        AImageReader *reader = nullptr;
        ANativeWindow *win = nullptr;
        AMediaCodec *vdec = nullptr;
        AMediaCodec *adec = nullptr;
        ImageWaiter img_waiter;
        AImageReader_ImageListener img_listener{&img_waiter, on_hw_image_available};

        if (AImageReader_newWithUsage(raw_w, raw_h, AIMAGE_FORMAT_PRIVATE,
                                      AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, 4, &reader) == AMEDIA_OK &&
            reader && AImageReader_getWindow(reader, &win) == AMEDIA_OK && win) {
            AImageReader_setImageListener(reader, &img_listener);
            vdec = AMediaCodec_createDecoderByType(v_mime.c_str());
            if (vdec) {
                if (AMediaCodec_configure(vdec, v_fmt, win, nullptr, 0) != AMEDIA_OK ||
                    AMediaCodec_start(vdec) != AMEDIA_OK) {
                    AMediaCodec_delete(vdec);
                    vdec = nullptr;
                }
            }
        }
        if (vdec && a_track >= 0 && a_fmt) {
            adec = AMediaCodec_createDecoderByType(a_mime.c_str());
            if (adec) {
                if (AMediaCodec_configure(adec, a_fmt, nullptr, nullptr, 0) != AMEDIA_OK ||
                    AMediaCodec_start(adec) != AMEDIA_OK) {
                    AMediaCodec_delete(adec);
                    adec = nullptr;
                }
            }
        }

        if (v_fmt) AMediaFormat_delete(v_fmt);
        if (a_fmt) AMediaFormat_delete(a_fmt);

        if (!vdec) {
            blog(LOG_ERROR, "[android-hw-video] Failed to start MediaCodec decoder (%s %dx%d)",
                 v_mime.c_str(), raw_w, raw_h);
            if (adec) { AMediaCodec_stop(adec); AMediaCodec_delete(adec); }
            if (reader) { AImageReader_ImageListener no_cb{}; AImageReader_setImageListener(reader, &no_cb); AImageReader_delete(reader); }
            AMediaExtractor_delete(ex);
            close(fd);
            self->media_state.store(OBS_MEDIA_STATE_ERROR, std::memory_order_relaxed);
            self->set_status(std::string(NTR("Error: decodificador GPU no disponible (",
                                             "Erro: decodificador GPU indisponível (",
                                             "Error: GPU decoder unavailable (")) + v_mime + ").");
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(600), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
            continue;
        }

        {
            std::lock_guard<std::mutex> sl(self->status_mutex);
            self->active_v_mime = v_mime;
            self->active_a_mime = adec ? a_mime : "";
            self->active_a_rate = adec ? a_rate : 0;
            self->active_a_ch = adec ? a_ch : 0;
            self->active_rot_deg = rot_q * 90;
        }
        auto update_active_status = [&](int w, int h) {
            char buf[192];
            std::snprintf(buf, sizeof(buf), "%s · %s %dx%d%s",
                          NTR("GPU Zero-Copy activa", "GPU Zero-Copy ativa", "GPU Zero-Copy active"),
                          v_mime.c_str(), w, h,
                          adec ? NTR(" + audio", " + áudio", " + audio") : "");
            self->set_status(buf);
        };
        update_active_status(out_w, out_h);

        const uint64_t session_gen = self->reader_gen.fetch_add(1, std::memory_order_acq_rel) + 1;
        AMediaExtractor_selectTrack(ex, size_t(v_track));
        if (adec && a_track >= 0) AMediaExtractor_selectTrack(ex, size_t(a_track));
        blog(LOG_INFO, "[android-hw-video] Hardware GPU decode active: '%s' (%s %dx%d rot=%d audio=%d)",
             basename_only(path).c_str(), v_mime.c_str(), out_w, out_h, rot_q * 90, adec != nullptr);

        bool input_eos = false;
        bool video_eos = false;
        bool clock_init = false;
        bool codec_error = false;
        int last_speed = speed;
        int64_t base_pts_us = 0;
        uint64_t audio_ts_ns = 0;
        auto wall_base = std::chrono::steady_clock::now();

        while (!self->stop_flag.load(std::memory_order_acquire) && !codec_error) {
            bool do_reload = false;
            bool do_restart = false;
            bool do_seek = false;
            int64_t seek_us = 0;
            bool should_pause_close = false;
            bool is_paused = false;
            bool is_stopped = false;
            {
                std::unique_lock<std::mutex> lock(self->cfg_mutex);
                if (self->paused && !self->stopped && !self->reload_requested && !self->restart_requested &&
                    !self->seek_requested && !(self->close_when_inactive && !self->visible)) {
                    self->media_state.store(OBS_MEDIA_STATE_PAUSED, std::memory_order_relaxed);
                    self->cv.wait(lock, [&]() {
                        return self->stop_flag.load(std::memory_order_acquire) || !self->paused ||
                               self->stopped || self->reload_requested || self->restart_requested ||
                               self->seek_requested || (self->close_when_inactive && !self->visible);
                    });
                    // Re-anchor playback clock after pause so video resumes smoothly
                    clock_init = false;
                    audio_ts_ns = 0;
                }
                do_reload = self->reload_requested;
                do_restart = self->restart_requested;
                self->restart_requested = false;
                do_seek = self->seek_requested;
                seek_us = self->seek_target_us;
                self->seek_requested = false;
                looping = self->looping;
                close_inactive = self->close_when_inactive;
                speed = std::clamp(self->speed_percent, 25, 200);
                should_pause_close = close_inactive && !self->visible;
                is_paused = self->paused;
                is_stopped = self->stopped;
            }
            if (self->stop_flag.load(std::memory_order_acquire) || do_reload || should_pause_close || is_stopped) {
                break;
            }
            if (do_restart || do_seek) {
                const int64_t target_us = do_restart ? 0LL : std::max<int64_t>(0, seek_us);
                AMediaExtractor_seekTo(ex, target_us, AMEDIAEXTRACTOR_SEEK_CLOSEST_SYNC);
                AMediaCodec_flush(vdec);
                if (adec) AMediaCodec_flush(adec);
                input_eos = false;
                video_eos = false;
                clock_init = false;
                audio_ts_ns = 0;
                self->position_ms.store(target_us / 1000LL, std::memory_order_relaxed);
            }
            if (!is_paused && !video_eos) {
                self->media_state.store(OBS_MEDIA_STATE_PLAYING, std::memory_order_relaxed);
            }

            // 1) Feed up to 4 extractor packets per cycle so audio bursts never starve video
            if (!input_eos) {
                for (int feed = 0; feed < 4 && !input_eos; ++feed) {
                    int track = AMediaExtractor_getSampleTrackIndex(ex);
                    if (track < 0) {
                        ssize_t vi = AMediaCodec_dequeueInputBuffer(vdec, feed == 0 ? 2000 : 0);
                        if (vi >= 0) {
                            AMediaCodec_queueInputBuffer(vdec, size_t(vi), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                            if (adec) {
                                ssize_t ai = AMediaCodec_dequeueInputBuffer(adec, 1000);
                                if (ai >= 0) {
                                    AMediaCodec_queueInputBuffer(adec, size_t(ai), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                                }
                            }
                            input_eos = true;
                        } else if (vi < -100) {
                            codec_error = true;
                        }
                        break;
                    } else if (track == v_track) {
                        ssize_t vi = AMediaCodec_dequeueInputBuffer(vdec, feed == 0 ? 2000 : 0);
                        if (vi >= 0) {
                            size_t cap = 0;
                            uint8_t *buf = AMediaCodec_getInputBuffer(vdec, size_t(vi), &cap);
                            ssize_t sz = buf ? AMediaExtractor_readSampleData(ex, buf, cap) : -1;
                            int64_t pts = AMediaExtractor_getSampleTime(ex);
                            if (sz > 0) {
                                AMediaCodec_queueInputBuffer(vdec, size_t(vi), 0, size_t(sz),
                                                             uint64_t(std::max<int64_t>(0, pts)), 0);
                                AMediaExtractor_advance(ex);
                            } else {
                                AMediaCodec_queueInputBuffer(vdec, size_t(vi), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                                input_eos = true;
                            }
                        } else {
                            if (vi < -100) codec_error = true;
                            break;
                        }
                    } else if (adec && track == a_track) {
                        ssize_t ai = AMediaCodec_dequeueInputBuffer(adec, 0);
                        if (ai < 0) {
                            // Drain decoded audio immediately so audio packets don't stall the extractor
                            drain_audio_codec(self, adec, a_rate, a_ch, a_pcm_enc, speed,
                                              audio_ts_ns, downmix_i16, downmix_f32, 4);
                            ai = AMediaCodec_dequeueInputBuffer(adec, 1000);
                        }
                        if (ai >= 0) {
                            size_t cap = 0;
                            uint8_t *buf = AMediaCodec_getInputBuffer(adec, size_t(ai), &cap);
                            ssize_t sz = buf ? AMediaExtractor_readSampleData(ex, buf, cap) : -1;
                            int64_t pts = AMediaExtractor_getSampleTime(ex);
                            if (sz > 0) {
                                AMediaCodec_queueInputBuffer(adec, size_t(ai), 0, size_t(sz),
                                                             uint64_t(std::max<int64_t>(0, pts)), 0);
                                AMediaExtractor_advance(ex);
                            } else {
                                AMediaCodec_queueInputBuffer(adec, size_t(ai), 0, 0, 0, 0);
                                AMediaExtractor_advance(ex);
                            }
                        } else {
                            break;
                        }
                    } else {
                        AMediaExtractor_advance(ex);
                    }
                }
            }
            if (codec_error) break;

            // 2) Drain decoded audio PCM into OBS audio pipeline
            if (adec) {
                drain_audio_codec(self, adec, a_rate, a_ch, a_pcm_enc, speed,
                                  audio_ts_ns, downmix_i16, downmix_f32, 6);
            }

            // 3) Drain decoded video frame -> pace to real time -> zero-copy AHardwareBuffer handoff
            AMediaCodecBufferInfo vbi{};
            ssize_t vo = AMediaCodec_dequeueOutputBuffer(vdec, &vbi, 4000);
            if (vo == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat *of = AMediaCodec_getOutputFormat(vdec);
                if (of) {
                    int32_t fw = raw_w, fh = raw_h;
                    int32_t cl = 0, cr = 0, ct = 0, cb = 0;
                    if (AMediaFormat_getInt32(of, "crop-left", &cl) &&
                        AMediaFormat_getInt32(of, "crop-right", &cr) &&
                        AMediaFormat_getInt32(of, "crop-top", &ct) &&
                        AMediaFormat_getInt32(of, "crop-bottom", &cb) &&
                        cr >= cl && cb >= ct) {
                        fw = cr - cl + 1;
                        fh = cb - ct + 1;
                    } else {
                        AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_WIDTH, &fw);
                        AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_HEIGHT, &fh);
                    }
                    if (fw > 0 && fh > 0) {
                        out_w = (rot_q == 1 || rot_q == 3) ? fh : fw;
                        out_h = (rot_q == 1 || rot_q == 3) ? fw : fh;
                        update_active_status(out_w, out_h);
                    }
                    AMediaFormat_delete(of);
                }
            } else if (vo < 0 && vo != AMEDIACODEC_INFO_TRY_AGAIN_LATER &&
                       vo != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                blog(LOG_WARNING, "[android-hw-video] Video decoder error (%zd), reopening", vo);
                codec_error = true;
                break;
            } else if (vo >= 0) {
                if (vbi.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                    video_eos = true;
                }
                const bool render = (vbi.size > 0);
                if (render) {
                    self->position_ms.store(std::max<int64_t>(0, vbi.presentationTimeUs / 1000LL),
                                            std::memory_order_relaxed);
                    const auto now = std::chrono::steady_clock::now();
                    if (!clock_init || speed != last_speed) {
                        if (speed != last_speed) audio_ts_ns = 0;
                        clock_init = true;
                        last_speed = speed;
                        base_pts_us = vbi.presentationTimeUs;
                        wall_base = now;
                    } else {
                        const int64_t rel_us = (vbi.presentationTimeUs - base_pts_us) * 100LL / std::max(25, speed);
                        const auto target_time = wall_base + std::chrono::microseconds(std::max<int64_t>(0, rel_us));
                        if (target_time > now) {
                            auto wait_ms = std::chrono::duration_cast<std::chrono::milliseconds>(target_time - now);
                            if (wait_ms.count() > 200) wait_ms = std::chrono::milliseconds(200);
                            std::unique_lock<std::mutex> lock(self->cfg_mutex);
                            self->cv.wait_for(lock, wait_ms, [&]() {
                                return self->stop_flag.load() || self->reload_requested || self->restart_requested ||
                                       self->seek_requested || self->paused || self->stopped ||
                                       (self->close_when_inactive && !self->visible);
                            });
                        }
                    }
                }
                uint64_t before_seq = 0;
                if (render) {
                    std::lock_guard<std::mutex> wl(img_waiter.mutex);
                    before_seq = img_waiter.seq;
                }
                AMediaCodec_releaseOutputBuffer(vdec, size_t(vo), render);
                if (render) {
                    AImage *img = nullptr;
                    media_status_t st_img = AImageReader_acquireLatestImage(reader, &img);
                    if (st_img != AMEDIA_OK || !img) {
                        std::unique_lock<std::mutex> wl(img_waiter.mutex);
                        img_waiter.cv.wait_for(wl, std::chrono::milliseconds(12), [&]() {
                            return img_waiter.seq != before_seq || self->stop_flag.load(std::memory_order_acquire);
                        });
                        wl.unlock();
                        st_img = AImageReader_acquireLatestImage(reader, &img);
                    }
                    if (st_img == AMEDIA_OK && img) {
                        AHardwareBuffer *hb = nullptr;
                        if (AImage_getHardwareBuffer(img, &hb) == AMEDIA_OK && hb) {
                            AHardwareBuffer_acquire(hb);
                            self->set_pending_ahb(hb, img, out_w, out_h, rot_q, session_gen);
                            self->decoded_frames.fetch_add(1, std::memory_order_relaxed);
                            img = nullptr;
                        }
                        if (img) AImage_delete(img);
                    }
                }
            }

            if (video_eos) {
                if (looping) {
                    AMediaExtractor_seekTo(ex, 0, AMEDIAEXTRACTOR_SEEK_CLOSEST_SYNC);
                    AMediaCodec_flush(vdec);
                    if (adec) AMediaCodec_flush(adec);
                    input_eos = false;
                    video_eos = false;
                    clock_init = false;
                    audio_ts_ns = 0;
                    self->position_ms.store(0, std::memory_order_relaxed);
                } else {
                    self->media_state.store(OBS_MEDIA_STATE_ENDED, std::memory_order_relaxed);
                    std::unique_lock<std::mutex> lock(self->cfg_mutex);
                    self->cv.wait(lock, [&]() {
                        return self->stop_flag.load() || self->reload_requested || self->restart_requested ||
                               self->seek_requested || self->looping || self->stopped ||
                               (self->close_when_inactive && !self->visible);
                    });
                    if (self->looping && !self->reload_requested && !self->stopped) {
                        self->restart_requested = true;
                    }
                }
            }
        }

        self->clear_pending_ahb();
        if (vdec) { AMediaCodec_stop(vdec); AMediaCodec_delete(vdec); }
        if (adec) { AMediaCodec_stop(adec); AMediaCodec_delete(adec); }
        if (reader) { AImageReader_ImageListener no_cb{}; AImageReader_setImageListener(reader, &no_cb); AImageReader_delete(reader); }
        AMediaExtractor_delete(ex);
        close(fd);
        self->reader_gen.fetch_add(1, std::memory_order_release);
        self->cache_purge_needed.store(true, std::memory_order_release);
        if (codec_error && !self->stop_flag.load(std::memory_order_acquire)) {
            std::unique_lock<std::mutex> lock(self->cfg_mutex);
            self->cv.wait_for(lock, std::chrono::milliseconds(400), [&]() {
                return self->stop_flag.load() || self->reload_requested || self->restart_requested;
            });
        }
    }
}

void hw_video_render(void *data, gs_effect_t *effect)
{
    auto *self = static_cast<HwVideoSource *>(data);
    if (!self) return;

    if (self->cache_purge_needed.exchange(false, std::memory_order_acq_rel)) {
        self->clear_img_cache();
    }

    // Prevent reader deletion until the acquired image has finished its GPU copy.
    std::unique_lock<std::mutex> frame_lock(self->frame_mutex);
    AImage *image = self->pending_image;
    self->pending_image = nullptr;
    AHardwareBuffer *ahb = nullptr;
    int w = 0, h = 0, rot_q = 0;
    uint64_t gen = 0;
    if (self->pending_ahb) {
        ahb = self->pending_ahb;
        w = self->pending_w;
        h = self->pending_h;
        rot_q = self->pending_rot;
        gen = self->pending_gen;
        self->pending_ahb = nullptr;
    }

    if (ahb && w > 0 && h > 0 && ensure_hw_oes_ready()) {
        EGLDisplay dpy = eglGetCurrentDisplay();
        if (dpy != EGL_NO_DISPLAY) {
            if (self->cached_dpy != dpy || self->cached_gen != gen) {
                self->clear_img_cache();
                self->cached_dpy = dpy;
                self->cached_gen = gen;
            }
            EGLImageKHR img = EGL_NO_IMAGE_KHR;
            const uint64_t key = android_ahb_cache_key(ahb);
            auto it = self->img_index.find(key);
            if (it != self->img_index.end()) {
                self->img_lru.splice(self->img_lru.begin(), self->img_lru, it->second);
                img = it->second->img;
            } else {
                if (self->img_lru.size() >= HwVideoSource::kHwMaxCachedImages) {
                    auto victim = self->img_lru.back();
                    self->img_index.erase(victim.key);
                    self->img_lru.pop_back();
                    if (victim.img != EGL_NO_IMAGE_KHR && self->cached_dpy != EGL_NO_DISPLAY && g_hw_oes.destroy_img) {
                        g_hw_oes.destroy_img(self->cached_dpy, victim.img);
                    }
                    if (victim.ahb) AHardwareBuffer_release(victim.ahb);
                }
                EGLClientBuffer cbuf = g_hw_oes.get_cbuf(ahb);
                const EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
                img = cbuf ? g_hw_oes.create_img(dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cbuf, attrs)
                           : EGL_NO_IMAGE_KHR;
                if (img != EGL_NO_IMAGE_KHR) {
                    AHardwareBuffer_acquire(ahb);
                    self->img_lru.push_front(HwVideoSource::HwCachedImage{key, ahb, img});
                    self->img_index[key] = self->img_lru.begin();
                }
            }
            if (img != EGL_NO_IMAGE_KHR) {
                if (!self->obs_tex || self->tex_w != uint32_t(w) || self->tex_h != uint32_t(h)) {
                    if (self->obs_tex) gs_texture_destroy(self->obs_tex);
                    self->obs_tex = gs_texture_create(uint32_t(w), uint32_t(h), GS_RGBA, 1, nullptr, GS_RENDER_TARGET);
                    self->tex_w = self->obs_tex ? uint32_t(w) : 0;
                    self->tex_h = self->obs_tex ? uint32_t(h) : 0;
                    self->fbo_ready = false;
                }
                const auto *dst_tex_ptr = self->obs_tex ? static_cast<const GLuint *>(gs_texture_get_obj(self->obs_tex)) : nullptr;
                if (dst_tex_ptr && *dst_tex_ptr) {
                    if (!self->fbo) { glGenFramebuffers(1, &self->fbo); self->fbo_ready = false; }
                    const bool init_oes_params = (self->oes_tex == 0);
                    if (!self->oes_tex) glGenTextures(1, &self->oes_tex);

                    GLint prev_draw_fbo = 0, prev_read_fbo = 0, prev_prog = 0, prev_vao = 0, prev_active = GL_TEXTURE0, prev_oes = 0;
                    GLint prev_vp[4] = {};
                    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &prev_draw_fbo);
                    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &prev_read_fbo);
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
                    glGetIntegerv(GL_TEXTURE_BINDING_EXTERNAL_OES, &prev_oes);
                    glBindTexture(GL_TEXTURE_EXTERNAL_OES, self->oes_tex);
                    if (init_oes_params) {
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                    }
                    g_hw_oes.target_tex(GL_TEXTURE_EXTERNAL_OES, img);

                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, self->fbo);
                    if (!self->fbo_ready) {
                        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, *dst_tex_ptr, 0);
                        self->fbo_ready = (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
                    }
                    if (self->fbo_ready) {
                        const GLenum color_att = GL_COLOR_ATTACHMENT0;
                        glInvalidateFramebuffer(GL_DRAW_FRAMEBUFFER, 1, &color_att);
                        if (prev_blend) glDisable(GL_BLEND);
                        if (prev_scissor) glDisable(GL_SCISSOR_TEST);
                        if (prev_depth) glDisable(GL_DEPTH_TEST);
                        if (prev_cull) glDisable(GL_CULL_FACE);
                        if (prev_srgb) glDisable(GL_FRAMEBUFFER_SRGB);
                        glViewport(0, 0, w, h);
                        glUseProgram(g_hw_oes.prog);
                        glUniform1i(g_hw_oes.loc_tex, 0);
                        glUniform1i(g_hw_oes.loc_rot, rot_q);
                        glBindVertexArray(g_hw_oes.vao);
                        glDrawArrays(GL_TRIANGLES, 0, 3);
                    }

                    glBindVertexArray(GLuint(prev_vao));
                    glUseProgram(GLuint(prev_prog));
                    glBindTexture(GL_TEXTURE_EXTERNAL_OES, GLuint(prev_oes));
                    glActiveTexture(GLenum(prev_active));
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, GLuint(prev_draw_fbo));
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, GLuint(prev_read_fbo));
                    glViewport(prev_vp[0], prev_vp[1], prev_vp[2], prev_vp[3]);
                    if (prev_blend) glEnable(GL_BLEND);
                    if (prev_scissor) glEnable(GL_SCISSOR_TEST);
                    if (prev_depth) glEnable(GL_DEPTH_TEST);
                    if (prev_cull) glEnable(GL_CULL_FACE);
                    if (prev_srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                }
            }
        }
    }
    if (image) {
        const int fd = android_gpu_release_fence();
        if (fd >= 0) AImage_deleteAsync(image, fd);
        else AImage_delete(image);
    }
    if (ahb) AHardwareBuffer_release(ahb);
    frame_lock.unlock();

    if (!self->obs_tex || self->tex_w == 0 || self->tex_h == 0) return;
    gs_effect_t *eff = effect ? effect : obs_get_base_effect(OBS_EFFECT_DEFAULT);
    const bool linear_srgb = gs_get_linear_srgb();
    const bool previous_srgb = gs_framebuffer_srgb_enabled();
    gs_enable_framebuffer_srgb(linear_srgb);
    gs_eparam_t *param = gs_effect_get_param_by_name(eff, "image");
    if (linear_srgb)
        gs_effect_set_texture_srgb(param, self->obs_tex);
    else
        gs_effect_set_texture(param, self->obs_tex);
    while (gs_effect_loop(eff, "Draw"))
        gs_draw_sprite(self->obs_tex, 0, self->tex_w, self->tex_h);
    gs_enable_framebuffer_srgb(previous_srgb);
}
} // namespace

void android_hw_video_register()
{
    obs_source_info info{};
    info.id = "android_hw_video";
    info.type = OBS_SOURCE_TYPE_INPUT;
    info.output_flags = OBS_SOURCE_VIDEO | OBS_SOURCE_AUDIO | OBS_SOURCE_CUSTOM_DRAW |
                        OBS_SOURCE_SRGB | OBS_SOURCE_CONTROLLABLE_MEDIA;
    info.icon_type = OBS_ICON_TYPE_MEDIA;
    info.get_name = [](void *) {
        return NTR("Video por Hardware (GPU Android)",
                   "Vídeo por Hardware (GPU Android)",
                   "Hardware Video (Android GPU)");
    };
    info.get_defaults = [](obs_data_t *s) {
        obs_data_set_default_string(s, "local_file", "");
        obs_data_set_default_bool(s, "looping", true);
        obs_data_set_default_bool(s, "close_when_inactive", true);
        obs_data_set_default_bool(s, "restart_on_activate", true);
        obs_data_set_default_int(s, "speed_percent", 100);
    };
    info.get_properties = [](void *data) {
        obs_properties_t *props = obs_properties_create();
        auto *self = static_cast<HwVideoSource *>(data);
        std::string statusMsg = self ? self->get_status() : std::string();
        if (statusMsg.empty()) {
            statusMsg = NTR("Decodificación acelerada por GPU (MediaCodec Zero-Copy).",
                            "Decodificação acelerada por GPU (MediaCodec Zero-Copy).",
                            "GPU-accelerated decoding (MediaCodec Zero-Copy).");
        }
        auto *st = obs_properties_add_text(props, "hw_video_status", statusMsg.c_str(), OBS_TEXT_INFO);
        const bool isError = self && self->media_state.load(std::memory_order_relaxed) == OBS_MEDIA_STATE_ERROR;
        obs_property_text_set_info_type(st, isError ? OBS_TEXT_INFO_WARNING : OBS_TEXT_INFO_NORMAL);

        obs_properties_add_path(
            props, "local_file",
            NTR("Archivo de video (MP4 / MOV / MKV / WebM)",
                "Arquivo de vídeo (MP4 / MOV / MKV / WebM)",
                "Video file (MP4 / MOV / MKV / WebM)"),
            OBS_PATH_FILE,
            NTR("Videos (*.mp4 *.mov *.mkv *.webm *.m4v *.ts);;Todos (*)",
                "Vídeos (*.mp4 *.mov *.mkv *.webm *.m4v *.ts);;Todos (*)",
                "Videos (*.mp4 *.mov *.mkv *.webm *.m4v *.ts);;All (*)"),
            nullptr);
        obs_properties_add_bool(props, "looping",
            NTR("Bucle (repetir continuamente)", "Loop (repetir continuamente)", "Loop (repeat continuously)"));
        obs_properties_add_bool(props, "close_when_inactive",
            NTR("Pausar al ocultar (0% CPU / GPU)",
                "Pausar ao ocultar (0% CPU / GPU)",
                "Pause when hidden (0% CPU / GPU)"));
        obs_properties_add_bool(props, "restart_on_activate",
            NTR("Reiniciar al mostrar la escena",
                "Reiniciar ao mostrar a cena",
                "Restart playback when scene becomes active"));
        obs_properties_add_int_slider(props, "speed_percent",
            NTR("Velocidad (%)", "Velocidade (%)", "Speed (%)"), 25, 200, 5);
        obs_properties_add_button(props, "hw_video_restart",
            NTR("Reiniciar reproducción", "Reiniciar reprodução", "Restart playback"),
            [](obs_properties_t *, obs_property_t *, void *btnData) {
                auto *inst = static_cast<HwVideoSource *>(btnData);
                if (!inst) return false;
                {
                    std::lock_guard<std::mutex> lock(inst->cfg_mutex);
                    inst->stopped = false;
                    inst->paused = false;
                    inst->restart_requested = true;
                }
                inst->cv.notify_all();
                return false;
            });
        return props;
    };
    info.update = [](void *data, obs_data_t *s) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        const char *fp = obs_data_get_string(s, "local_file");
        std::string next_path = fp ? fp : "";
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            if (next_path != self->file_path) {
                self->file_path = next_path;
                self->reload_requested = true;
                self->stopped = false;
                self->paused = false;
            }
            self->looping = obs_data_get_bool(s, "looping");
            self->close_when_inactive = obs_data_get_bool(s, "close_when_inactive");
            self->restart_on_activate = obs_data_get_bool(s, "restart_on_activate");
            self->speed_percent = std::clamp(int(obs_data_get_int(s, "speed_percent")), 25, 200);
        }
        self->cv.notify_all();
    };
    info.create = [](obs_data_t *s, obs_source_t *src) -> void * {
        auto *self = new HwVideoSource();
        self->source = src;
        const char *fp = obs_data_get_string(s, "local_file");
        self->file_path = fp ? fp : "";
        self->looping = obs_data_get_bool(s, "looping");
        self->close_when_inactive = obs_data_get_bool(s, "close_when_inactive");
        self->restart_on_activate = obs_data_get_bool(s, "restart_on_activate");
        self->speed_percent = std::clamp(int(obs_data_get_int(s, "speed_percent")), 25, 200);
        self->visible = obs_source_showing(src);
        {
            std::lock_guard<std::mutex> rl(g_hw_reg_mutex);
            g_hw_instances.push_back(self);
        }
        self->worker = std::thread(decode_loop, self);
        return self;
    };
    info.destroy = [](void *data) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> rl(g_hw_reg_mutex);
            g_hw_instances.erase(std::remove(g_hw_instances.begin(), g_hw_instances.end(), self),
                                 g_hw_instances.end());
        }
        self->stop_flag.store(true, std::memory_order_release);
        self->cv.notify_all();
        if (self->worker.joinable()) self->worker.join();
        self->clear_pending_ahb();
        if (obs_initialized()) {
            obs_enter_graphics();
            self->destroy_gl();
            obs_leave_graphics();
        }
        delete self;
    };
    info.show = [](void *data) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->visible = true;
            if (self->restart_on_activate) {
                self->stopped = false;
                self->paused = false;
                self->restart_requested = true;
            }
        }
        self->cv.notify_all();
    };
    info.hide = [](void *data) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->visible = false;
        }
        self->cv.notify_all();
    };
    info.media_play_pause = [](void *data, bool pause) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->paused = pause;
            if (!pause) {
                const int st = self->media_state.load(std::memory_order_relaxed);
                if (self->stopped || st == OBS_MEDIA_STATE_ENDED) {
                    self->stopped = false;
                    self->restart_requested = true;
                }
            }
        }
        self->cv.notify_all();
    };
    info.media_restart = [](void *data) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->stopped = false;
            self->paused = false;
            self->restart_requested = true;
        }
        self->cv.notify_all();
    };
    info.media_stop = [](void *data) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->stopped = true;
            self->paused = false;
        }
        self->media_state.store(OBS_MEDIA_STATE_STOPPED, std::memory_order_relaxed);
        self->position_ms.store(0, std::memory_order_relaxed);
        self->cv.notify_all();
    };
    info.media_get_duration = [](void *data) -> int64_t {
        auto *self = static_cast<HwVideoSource *>(data);
        return self ? self->duration_ms.load(std::memory_order_relaxed) : 0LL;
    };
    info.media_get_time = [](void *data) -> int64_t {
        auto *self = static_cast<HwVideoSource *>(data);
        return self ? self->position_ms.load(std::memory_order_relaxed) : 0LL;
    };
    info.media_set_time = [](void *data, int64_t milliseconds) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (!self) return;
        {
            std::lock_guard<std::mutex> lock(self->cfg_mutex);
            self->stopped = false;
            self->seek_target_us = std::max<int64_t>(0, milliseconds) * 1000LL;
            self->seek_requested = true;
        }
        self->cv.notify_all();
    };
    info.media_get_state = [](void *data) -> enum obs_media_state {
        auto *self = static_cast<HwVideoSource *>(data);
        return self ? static_cast<enum obs_media_state>(self->media_state.load(std::memory_order_relaxed))
                    : OBS_MEDIA_STATE_NONE;
    };
    info.get_width = [](void *data) -> uint32_t {
        auto *self = static_cast<HwVideoSource *>(data);
        return self ? self->reported_w.load(std::memory_order_relaxed) : 0u;
    };
    info.get_height = [](void *data) -> uint32_t {
        auto *self = static_cast<HwVideoSource *>(data);
        return self ? self->reported_h.load(std::memory_order_relaxed) : 0u;
    };
    info.video_tick = [](void *data, float) {
        auto *self = static_cast<HwVideoSource *>(data);
        if (self && self->cache_purge_needed.exchange(false, std::memory_order_acq_rel)) {
            bool release_tex = false;
            {
                std::lock_guard<std::mutex> lock(self->cfg_mutex);
                release_tex = self->stopped || (self->close_when_inactive && !self->visible);
            }
            obs_enter_graphics();
            self->clear_img_cache();
            if (release_tex && self->obs_tex) {
                gs_texture_destroy(self->obs_tex);
                self->obs_tex = nullptr;
                self->tex_w = 0;
                self->tex_h = 0;
                self->fbo_ready = false;
            }
            obs_leave_graphics();
        }
    };
    info.video_render = hw_video_render;
    obs_register_source(&info);
}

void android_hw_video_shutdown()
{
    if (obs_initialized()) {
        obs_enter_graphics();
        if (g_hw_oes.prog) { glDeleteProgram(g_hw_oes.prog); g_hw_oes.prog = 0; }
        if (g_hw_oes.vao) { glDeleteVertexArrays(1, &g_hw_oes.vao); g_hw_oes.vao = 0; }
        g_hw_oes.initialized = false;
        g_hw_oes.supported = false;
        obs_leave_graphics();
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_getHwVideoDiagnostics(JNIEnv *env, jclass)
{
    std::string json = "{\"count\":";
    std::lock_guard<std::mutex> rl(g_hw_reg_mutex);
    json += std::to_string(g_hw_instances.size());
    json += ",\"instances\":[";
    bool first = true;
    for (HwVideoSource *inst : g_hw_instances) {
        if (!inst) continue;
        if (!first) json += ",";
        first = false;
        std::string fname;
        bool vis = false, loop = false;
        int spd = 100;
        {
            std::lock_guard<std::mutex> cl(inst->cfg_mutex);
            fname = basename_only(inst->file_path);
            vis = inst->visible;
            loop = inst->looping;
            spd = inst->speed_percent;
        }
        std::string vm, am, st_txt;
        int ar = 0, ac = 0, rot = 0;
        {
            std::lock_guard<std::mutex> sl(inst->status_mutex);
            vm = inst->active_v_mime;
            am = inst->active_a_mime;
            ar = inst->active_a_rate;
            ac = inst->active_a_ch;
            rot = inst->active_rot_deg;
            st_txt = inst->status_text;
        }
        json += "{\"file\":\"" + json_escape(fname) + "\"";
        json += ",\"state\":\"" + std::string(media_state_name(inst->media_state.load(std::memory_order_relaxed))) + "\"";
        json += ",\"visible\":" + std::string(vis ? "true" : "false");
        json += ",\"looping\":" + std::string(loop ? "true" : "false");
        json += ",\"speedPct\":" + std::to_string(spd);
        json += ",\"size\":\"" + std::to_string(inst->reported_w.load(std::memory_order_relaxed)) + "x"
              + std::to_string(inst->reported_h.load(std::memory_order_relaxed)) + "\"";
        json += ",\"rotDeg\":" + std::to_string(rot);
        json += ",\"videoCodec\":\"" + json_escape(vm) + "\"";
        json += ",\"audioCodec\":\"" + json_escape(am) + "\"";
        json += ",\"audioRate\":" + std::to_string(ar);
        json += ",\"audioCh\":" + std::to_string(ac);
        json += ",\"frames\":" + std::to_string(inst->decoded_frames.load(std::memory_order_relaxed));
        json += ",\"posMs\":" + std::to_string(inst->position_ms.load(std::memory_order_relaxed));
        json += ",\"durMs\":" + std::to_string(inst->duration_ms.load(std::memory_order_relaxed));
        json += ",\"status\":\"" + json_escape(st_txt) + "\"}";
    }
    json += "]}";
    return env->NewStringUTF(json.c_str());
}
