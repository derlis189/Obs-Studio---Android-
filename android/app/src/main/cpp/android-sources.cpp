#include "android-audio-simd.h"
#include "android-ahb-sink.h"
#include "android-gpu-sync.h"
#include "android-jni-guard.h"
#include "android-session-gate.h"
// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-sources.h"
#include "android-native-i18n.h"
#include "android-uvc.h"
#include "android-vtuber.h"
#include "mobile-media-contract.h"
#include <jni.h>
#include <android/log.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <graphics/graphics.h>
#include <util/platform.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <memory>
#include <nlohmann/json.hpp>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
struct SurfaceTextureJni {
    jmethodID attach{nullptr};
    jmethodID detach{nullptr};
    jmethodID update{nullptr};
    jmethodID get_matrix{nullptr};
    bool init(JNIEnv *env, jobject st) {
        if (attach && detach && update && get_matrix) return true;
        if (!env || !st) return false;
        jclass cls = env->GetObjectClass(st);
        if (!cls) return false;
        attach = env->GetMethodID(cls, "attachToGLContext", "(I)V");
        detach = env->GetMethodID(cls, "detachFromGLContext", "()V");
        update = env->GetMethodID(cls, "updateTexImage", "()V");
        get_matrix = env->GetMethodID(cls, "getTransformMatrix", "([F)V");
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            attach = detach = update = get_matrix = nullptr;
            return false;
        }
        return attach && detach && update && get_matrix;
    }
};

SurfaceTextureJni g_st_jni;

struct GpuCaptureState : AndroidAhbSink {
    std::mutex mutex;
    AHardwareBuffer *pending_ahb{};
    int pending_w{0}, pending_h{0};
    std::vector<uint8_t> pending_rgba;
    std::vector<uint8_t> recycled_rgba;
    int cpu_w{0}, cpu_h{0};
    bool has_cpu_pending{false};
    std::atomic<uint32_t> reported_w{0};
    std::atomic<uint32_t> reported_h{0};
    std::atomic<int> camera_rotation{0};
    std::atomic<bool> camera_mirror{false};
    std::atomic<int> camera_color_fix{0}; // 0=normal, 1=swap R<->B, 2=swap U<->V

    // Android SurfaceTexture zero-copy Camera2 GL state (owned exclusively under obs_enter_graphics())
    jobject attached_st{nullptr};
    jfloatArray st_mtx_arr{nullptr};
    EGLContext attached_ctx{EGL_NO_CONTEXT};
    GLuint st_oes_tex{0};
    bool logged_st_active{false};

    void detach_surface_texture_gl(JNIEnv *env, jobject match_st = nullptr) {
        if (attached_st && env && (!match_st || env->IsSameObject(attached_st, match_st))) {
            if (attached_ctx != EGL_NO_CONTEXT && attached_ctx == eglGetCurrentContext() && g_st_jni.detach) {
                glFinish();
                env->CallVoidMethod(attached_st, g_st_jni.detach);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                } else {
                    // Android's SurfaceTexture.detachFromGLContext() deletes the attached GLES texture object.
                    st_oes_tex = 0;
                }
            }
            env->DeleteGlobalRef(attached_st);
            attached_st = nullptr;
            attached_ctx = EGL_NO_CONTEXT;
            logged_st_active = false;
        }
        if (!match_st) {
            if (st_oes_tex) {
                glDeleteTextures(1, &st_oes_tex);
                st_oes_tex = 0;
            }
            if (st_mtx_arr && env) {
                env->DeleteGlobalRef(st_mtx_arr);
                st_mtx_arr = nullptr;
            }
        }
    }

    void clear_pending() {
        AHardwareBuffer *old = nullptr;
        {
            std::lock_guard<std::mutex> lock(mutex);
            old = pending_ahb;
            pending_ahb = nullptr;
            pending_w = pending_h = 0;
            std::vector<uint8_t>().swap(pending_rgba);
            std::vector<uint8_t>().swap(recycled_rgba);
            cpu_w = cpu_h = 0;
            has_cpu_pending = false;
        }
        if (old) AHardwareBuffer_release(old);
        reported_w.store(0, std::memory_order_relaxed);
        reported_h.store(0, std::memory_order_relaxed);
        camera_rotation.store(0, std::memory_order_relaxed);
    }
};

std::vector<uint8_t> acquire_cpu_rgba(GpuCaptureState &gpu, size_t bytes)
{
    std::vector<uint8_t> rgba;
    {
        std::lock_guard<std::mutex> lock(gpu.mutex);
        rgba.swap(gpu.recycled_rgba);
    }
    rgba.resize(bytes);
    return rgba;
}

void queue_cpu_rgba(GpuCaptureState &gpu, std::vector<uint8_t> &rgba, int width, int height)
{
    std::lock_guard<std::mutex> lock(gpu.mutex);
    gpu.pending_rgba.swap(rgba);
    gpu.cpu_w = width;
    gpu.cpu_h = height;
    gpu.has_cpu_pending = true;
    if (gpu.recycled_rgba.empty()) gpu.recycled_rgba.swap(rgba);
}

void recycle_cpu_rgba(GpuCaptureState &gpu, std::vector<uint8_t> &rgba)
{
    if (rgba.empty()) return;
    std::lock_guard<std::mutex> lock(gpu.mutex);
    if (gpu.recycled_rgba.empty()) gpu.recycled_rgba.swap(rgba);
}

std::mutex source_mutex;
JavaVM *g_jvm = nullptr;
std::atomic<JavaVM *> g_jvm_atomic{nullptr};
jclass g_host_class = nullptr;
jmethodID g_host_on_capture_cfg = nullptr;
jmethodID g_host_enum_devices = nullptr;
jmethodID g_host_screen_permission = nullptr;

constexpr int kNumCaptureKinds = 5;
const char *ids[kNumCaptureKinds] = {
    "android_camera",
    "android_microphone",
    "android_screen",
    "android_playback_audio",
    "android_usb_camera"
};

const char *names_es[kNumCaptureKinds] = {
    "Cámara (Android)",
    "Micrófono (Android)",
    "Pantalla (Android)",
    "Audio interno (Android)",
    "Cámara / Capturadora USB (UVC)"
};
const char *names_pt[kNumCaptureKinds] = {
    "Câmera (Android)",
    "Microfone (Android)",
    "Tela (Android)",
    "Áudio interno (Android)",
    "Câmera / Placa de Captura USB (UVC)"
};
const char *names_en[kNumCaptureKinds] = {
    "Camera (Android)",
    "Microphone (Android)",
    "Screen (Android)",
    "Internal Audio (Android)",
    "USB Camera / Capture Card (UVC)"
};
std::vector<obs_scene_t *> scenes;

struct SourceInstance {
    obs_source_t *source{};
    int kind{};
    bool enabled{true};
    std::atomic<bool> enabled_atomic{true};
    bool visible{false};
    bool deactivate_when_hidden{false};
    uint64_t last_shown_ns{0};
    bool capture_audio{true};
    bool keep_projection{true};
    int screen_max_res{1920};
    int screen_capture_mode{0};
    int playback_usage{0};     // 0=all (media+game+unknown), 1=media only, 2=game+unknown
    int playback_channels{0};  // 0=stereo, 1=mono
    bool playback_exclude_self{true};
    std::atomic<bool> show_touch_cursor{false};
    bool auto_fit{true};
    int fit_mode{0}; // 0=inner (no crop), 1=outer (fill)
    int last_fit_w{0};
    int last_fit_h{0};
    std::atomic<bool> follow_camera_orientation{false};
    std::atomic<int> camera_mirror_mode{0}; // 0=auto (front only), 1=force mirror, 2=never mirror
    std::atomic<int> camera_color_fix{0}; // 0=normal, 1=swap R<->B, 2=swap U<->V
    std::atomic<bool> uvc_flip_v{false};
    std::shared_ptr<GpuCaptureState> camera_feed;
    std::string device_id{"default"};
    std::string uvc_selector{"default"};
    float zoom{1.0f};
    int exposure{0};
};

struct Capture {
    obs_source_t *source{};
    std::vector<obs_source_t *> active_sources;
    std::vector<SourceInstance *> active_instances;
    std::vector<obs_sceneitem_t *> items;
    std::vector<uint8_t> pixels;
    uint64_t frames{}, timestamp{};
    float peak{};
    int width{}, height{}, rotation{};
    bool mirror{};
    GpuCaptureState gpu;
};
std::array<Capture, kNumCaptureKinds> captures;
std::atomic<bool> camera_routing_active{false};
using CameraFeeds = std::unordered_map<std::string, std::shared_ptr<GpuCaptureState>>;
CameraFeeds camera_feeds;
std::unordered_map<std::string, std::string> camera_routes;

std::atomic<float> g_touch_cursor_x{0.5f};
std::atomic<float> g_touch_cursor_y{0.5f};
std::atomic<bool> g_touch_cursor_pressed{false};
std::atomic<uint64_t> g_touch_cursor_ns{0};
jmethodID g_host_screen_permission_mode{nullptr};
jmethodID g_host_screen_stop{nullptr};
jmethodID g_host_screen_status{nullptr};
jmethodID g_host_mic_status{nullptr};
jmethodID g_host_playback_status{nullptr};
jmethodID g_host_playback_permission{nullptr};

std::string camera_selector(const std::string &spec)
{
    return spec.substr(0, spec.find('@'));
}

void destroy_gpu_capture_gl(GpuCaptureState &gpu)
{
    if (!obs_initialized()) return;
    JavaVM *jvm = g_jvm_atomic.load(std::memory_order_acquire);
    JNIEnv *env = nullptr;
    bool detach = false;
    if (jvm) {
        const int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
        if (st == JNI_EDETACHED) {
            if (jvm->AttachCurrentThread(&env, nullptr) == JNI_OK) detach = true;
            else env = nullptr;
        } else if (st != JNI_OK) {
            env = nullptr;
        }
    }
    obs_enter_graphics();
    gpu.detach_surface_texture_gl(env);
    gpu.destroy_gl_resources();
    obs_leave_graphics();
    if (detach && jvm) jvm->DetachCurrentThread();
}

std::shared_ptr<GpuCaptureState> create_camera_feed()
{
    return std::shared_ptr<GpuCaptureState>(new GpuCaptureState, [](GpuCaptureState *feed) {
        feed->clear_pending();
        destroy_gpu_capture_gl(*feed);
        delete feed;
    });
}

std::shared_ptr<GpuCaptureState> bind_camera_feed_locked(SourceInstance &inst)
{
    const auto route = camera_routes.find(camera_selector(inst.device_id));
    const auto feed = route != camera_routes.end() ? camera_feeds.find(route->second) : camera_feeds.end();
    auto ptr = feed != camera_feeds.end() ? feed->second : nullptr;
    if (ptr) {
        ptr->camera_color_fix.store(inst.camera_color_fix.load(std::memory_order_relaxed), std::memory_order_relaxed);
    }
    return std::atomic_exchange(&inst.camera_feed, std::move(ptr));
}

GpuCaptureState *source_gpu(SourceInstance &inst, std::shared_ptr<GpuCaptureState> &hold)
{
    if (inst.kind == 0 && camera_routing_active.load(std::memory_order_acquire)) {
        hold = std::atomic_load(&inst.camera_feed);
        return hold.get();
    }
    return &captures[inst.kind].gpu;
}

std::string camera_jni_string(JNIEnv *env, jstring value)
{
    if (!value) return {};
    const char *text = env->GetStringUTFChars(value, nullptr);
    if (!text) return {};
    std::string result(text);
    env->ReleaseStringUTFChars(value, text);
    return result;
}

void set_camera_routes(const nlohmann::json &routes)
{
    CameraFeeds retired;
    std::vector<std::shared_ptr<GpuCaptureState>> retired_inst_feeds;
    {
        std::lock_guard<std::mutex> lock(source_mutex);
        if (routes.empty()) {
            retired.swap(camera_feeds);
            camera_routes.clear();
        } else {
            // Merge active camera routes and retain previously rendered camera_feeds
            // so switching between different camera scenes (e.g. front <-> back) keeps
            // each camera's last GPU texture visible with zero black flash during handoff.
            for (const auto &[selector, value] : routes.items()) {
                if (!value.is_string()) continue;
                const auto id = value.get<std::string>();
                if (id.empty()) continue;
                camera_routes[selector] = id;
                if (!camera_feeds.count(id)) {
                    camera_feeds.emplace(id, create_camera_feed());
                }
            }
            for (auto it = camera_feeds.begin(); it != camera_feeds.end(); ) {
                bool referenced = false;
                for (const auto &[sel, mapped_id] : camera_routes) {
                    if (mapped_id == it->first) { referenced = true; break; }
                }
                if (!referenced) {
                    retired.emplace(it->first, std::move(it->second));
                    it = camera_feeds.erase(it);
                } else {
                    ++it;
                }
            }
        }
        for (auto *inst : captures[0].active_instances) {
            auto prev = bind_camera_feed_locked(*inst);
            if (prev) retired_inst_feeds.push_back(std::move(prev));
        }
        camera_routing_active.store(true, std::memory_order_release);
    }
}

std::string camera_requests_for_dest_locked(const std::vector<obs_source_t *> *dest_sources)
{
    auto requests = nlohmann::json::array();
    std::vector<std::string> selectors;
    auto add_visible = [&](bool filter_dest) {
        for (auto *inst : captures[0].active_instances) {
            if (!inst || !inst->visible || !inst->enabled) continue;
            if (filter_dest && dest_sources) {
                if (std::find(dest_sources->begin(), dest_sources->end(), inst->source) == dest_sources->end()) {
                    continue;
                }
            }
            auto selector = camera_selector(inst->device_id);
            if (std::find(selectors.begin(), selectors.end(), selector) != selectors.end()) continue;
            selectors.push_back(std::move(selector));
            requests.push_back({{"spec", inst->device_id}, {"zoom", inst->zoom}, {"exposure", inst->exposure}, {"standby", false}});
        }
    };
    if (dest_sources && !dest_sources->empty()) {
        add_visible(true);
    }
    if (requests.empty()) {
        add_visible(false);
    }
    if (requests.empty()) {
        // Keep the most recently used (or first) enabled camera warm in low-power standby
        // so scene transitions into a camera-only scene render from frame 0 with no black flash.
        SourceInstance *warm = nullptr;
        for (auto *inst : captures[0].active_instances) {
            if (!inst || !inst->enabled || inst->deactivate_when_hidden) continue;
            if (!warm || inst->last_shown_ns > warm->last_shown_ns) {
                warm = inst;
            }
        }
        if (warm) {
            requests.push_back({{"spec", warm->device_id}, {"zoom", warm->zoom}, {"exposure", warm->exposure}, {"standby", true}});
        }
    }
    return requests.dump();
}

std::string camera_requests_locked()
{
    return camera_requests_for_dest_locked(nullptr);
}

std::string query_camera_requests_with_transition()
{
    std::vector<obs_source_t *> dest_cams;
    if (obs_initialized()) {
        obs_source_t *out = obs_get_output_source(0);
        if (out) {
            if (obs_source_get_type(out) == OBS_SOURCE_TYPE_TRANSITION) {
                obs_source_t *dest = obs_transition_get_source(out, OBS_TRANSITION_SOURCE_B);
                if (dest) {
                    const char *dest_id = obs_source_get_id(dest);
                    if (dest_id && std::strcmp(dest_id, ids[0]) == 0) {
                        dest_cams.push_back(dest);
                    }
                    obs_source_enum_active_tree(dest, [](obs_source_t *, obs_source_t *child, void *param) {
                        if (!child || !param) return;
                        const char *cid = obs_source_get_id(child);
                        if (cid && std::strcmp(cid, ids[0]) == 0) {
                            auto *vec = static_cast<std::vector<obs_source_t *> *>(param);
                            vec->push_back(child);
                        }
                    }, &dest_cams);
                    obs_source_release(dest);
                }
            }
            obs_source_release(out);
        }
    }
    std::lock_guard<std::mutex> guard(source_mutex);
    return camera_requests_for_dest_locked(dest_cams.empty() ? nullptr : &dest_cams);
}
std::atomic<uint64_t> mixed_frames{};
std::atomic<float> mixed_peak{};
std::atomic<float> g_mic_rms_level{0.0f};
bool audio_callback_registered{};
bool sources_registered{};

struct AutoFitCtx {
    obs_source_t *target;
    uint32_t base_w;
    uint32_t base_h;
    int fit_mode;
};

bool auto_fit_enum_items(obs_scene_t *, obs_sceneitem_t *item, void *param)
{
    auto *ctx = static_cast<AutoFitCtx *>(param);
    if (!ctx || !item || obs_sceneitem_get_source(item) != ctx->target) return true;

    // Preserve any custom position, scale, or bounds the user manually set (e.g. PiP camera),
    // but repair stale full-frame 720p->1080p/4K overflow (pos=(0,0), no bounds, uniform scale >=1
    // causing the source to extend past the canvas after a resolution upgrade).
    vec2 curPos{}, curScale{}, curBounds{};
    obs_sceneitem_get_pos(item, &curPos);
    obs_sceneitem_get_scale(item, &curScale);
    obs_sceneitem_get_bounds(item, &curBounds);
    obs_bounds_type curBt = obs_sceneitem_get_bounds_type(item);
    const uint32_t srcW = obs_source_get_width(ctx->target);
    const uint32_t srcH = obs_source_get_height(ctx->target);
    bool userMoved = (std::fabs(curPos.x) > 2.0f || std::fabs(curPos.y) > 2.0f);
    bool staleResolutionOverflow =
        curBt == OBS_BOUNDS_NONE &&
        !userMoved &&
        srcW > 0 && srcH > 0 &&
        std::fabs(curScale.x - curScale.y) < 0.02f &&
        curScale.x >= 0.99f &&
        (float(srcW) * curScale.x > float(ctx->base_w) + 16.0f ||
         float(srcH) * curScale.y > float(ctx->base_h) + 16.0f);
    bool userScaled = !staleResolutionOverflow &&
        (std::fabs(curScale.x - 1.0f) > 0.02f || std::fabs(curScale.y - 1.0f) > 0.02f);
    bool userBounded = (curBt != OBS_BOUNDS_NONE &&
        (std::fabs(curBounds.x - float(ctx->base_w)) > 4.0f || std::fabs(curBounds.y - float(ctx->base_h)) > 4.0f));
    if (userMoved || userScaled || userBounded) {
        // Respect user's custom position, scale, bounds, and rotation
        return true;
    }

    vec2 pos{0.0f, 0.0f};
    vec2 one{1.0f, 1.0f};
    vec2 bounds{float(ctx->base_w), float(ctx->base_h)};
    obs_sceneitem_set_alignment(item, OBS_ALIGN_TOP | OBS_ALIGN_LEFT);
    obs_sceneitem_set_pos(item, &pos);
    obs_sceneitem_set_scale(item, &one);
    obs_sceneitem_set_rot(item, 0.0f);
    obs_sceneitem_set_bounds_type(item, ctx->fit_mode == 1 ? OBS_BOUNDS_SCALE_OUTER : OBS_BOUNDS_SCALE_INNER);
    obs_sceneitem_set_bounds_alignment(item, OBS_ALIGN_CENTER);
    obs_sceneitem_set_bounds(item, &bounds);
    if (obs_sceneitem_get_scale_filter(item) == OBS_SCALE_DISABLE) {
        obs_sceneitem_set_scale_filter(item, OBS_SCALE_BICUBIC);
    }
    return true;
}

bool auto_fit_enum_scenes(void *param, obs_source_t *scene_src)
{
    obs_scene_t *scene = obs_scene_from_source(scene_src);
    if (scene) obs_scene_enum_items(scene, auto_fit_enum_items, param);
    return true;
}

void apply_auto_fit_to_source(obs_source_t *target, int fit_mode)
{
    if (!target || !obs_initialized()) return;
    obs_video_info ovi{};
    if (!obs_get_video_info(&ovi) || ovi.base_width == 0 || ovi.base_height == 0) return;
    AutoFitCtx ctx{target, ovi.base_width, ovi.base_height, fit_mode};
    obs_enum_scenes(auto_fit_enum_scenes, &ctx);
}

void notify_java_capture(int kind, bool enabled, const std::string &device_id, float zoom, int exposure)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        jvm = g_jvm;
        cls = g_host_class;
        mid = g_host_on_capture_cfg;
    }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return;
        detach = true;
    } else if (status != JNI_OK) {
        return;
    }
    jstring jDev = env->NewStringUTF(device_id.empty() ? "default" : device_id.c_str());
    env->CallStaticVoidMethod(cls, mid, jint(kind), jboolean(enabled), jDev, jfloat(zoom), jint(exposure));
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jDev);
    if (detach) jvm->DetachCurrentThread();
}

std::string query_java_devices(int kind)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        jvm = g_jvm;
        cls = g_host_class;
        mid = g_host_enum_devices;
    }
    if (!jvm || !cls || !mid) return {};
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return {};
        detach = true;
    } else if (status != JNI_OK) {
        return {};
    }
    std::string result;
    auto jStr = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jint(kind)));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jStr) {
        const char *utf = env->GetStringUTFChars(jStr, nullptr);
        if (utf) {
            result = utf;
            env->ReleaseStringUTFChars(jStr, utf);
        }
        env->DeleteLocalRef(jStr);
    }
    if (detach) jvm->DetachCurrentThread();
    return result;
}

void notify_screen_configuration();
void notify_playback_configuration();
std::string collect_playback_spec_locked(bool &any_enabled);

std::string query_java_mic_status(const std::string &spec)
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        jvm = g_jvm;
        cls = g_host_class;
        mid = g_host_mic_status;
    }
    if (!jvm || !cls || !mid) return {};
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return {};
        detach = true;
    } else if (status != JNI_OK) {
        return {};
    }
    std::string result;
    jstring jSpec = env->NewStringUTF(spec.empty() ? "default" : spec.c_str());
    auto jStr = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jSpec));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jStr) {
        const char *utf = env->GetStringUTFChars(jStr, nullptr);
        if (utf) {
            result = utf;
            env->ReleaseStringUTFChars(jStr, utf);
        }
        env->DeleteLocalRef(jStr);
    }
    if (jSpec) env->DeleteLocalRef(jSpec);
    if (detach) jvm->DetachCurrentThread();
    return result;
}

std::string collect_active_mic_specs_locked();

std::string query_java_screen_status()
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        jvm = g_jvm;
        cls = g_host_class;
        mid = g_host_screen_status;
    }
    if (!jvm || !cls || !mid) return {};
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return {};
        detach = true;
    } else if (status != JNI_OK) {
        return {};
    }
    std::string result;
    auto jStr = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jStr) {
        const char *utf = env->GetStringUTFChars(jStr, nullptr);
        if (utf) {
            result = utf;
            env->ReleaseStringUTFChars(jStr, utf);
        }
        env->DeleteLocalRef(jStr);
    }
    if (detach) jvm->DetachCurrentThread();
    return result;
}

bool stop_screen_capture_from_source(obs_properties_t *, obs_property_t *, void *data)
{
    auto *source = static_cast<SourceInstance *>(data);
    if (!source || source->kind != 2) return false;
    JavaVM *jvm = nullptr;
    jclass host = nullptr;
    jmethodID method = nullptr;
    {
        std::lock_guard<std::mutex> lock(source_mutex);
        jvm = g_jvm;
        host = g_host_class;
        method = g_host_screen_stop;
    }
    if (!jvm || !host || !method) return false;
    JNIEnv *env = nullptr;
    const auto status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    const bool detach = status == JNI_EDETACHED;
    if (detach) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
    } else if (status != JNI_OK) {
        return false;
    }
    env->CallStaticVoidMethod(host, method);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
    return true;
}

bool request_screen_permission(obs_properties_t *, obs_property_t *, void *data)
{
    auto *source = static_cast<SourceInstance *>(data);
    if (!source || source->kind != 2) return false;
    JavaVM *jvm;
    jclass host;
    jmethodID method;
    jmethodID method_mode;
    {
        const std::lock_guard<std::mutex> lock(source_mutex);
        source->enabled = true;
        source->enabled_atomic.store(true, std::memory_order_relaxed);
        jvm = g_jvm;
        host = g_host_class;
        method = g_host_screen_permission;
        method_mode = g_host_screen_permission_mode;
    }
    if (!jvm || !host || (!method && !method_mode)) return false;

    obs_data_t *settings = obs_source_get_settings(source->source);
    obs_data_set_bool(settings, "enabled", true);
    const bool audio = obs_data_get_bool(settings, "capture_audio");
    const int max_dimension = int(obs_data_get_int(settings, "screen_max_res"));
    const int capture_mode = int(obs_data_get_int(settings, "screen_capture_mode"));
    obs_data_release(settings);
    notify_screen_configuration();

    JNIEnv *env = nullptr;
    const auto status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    const bool detach = status == JNI_EDETACHED;
    if (detach) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
    } else if (status != JNI_OK) {
        return false;
    }
    if (method_mode) {
        env->CallStaticVoidMethod(host, method_mode, jboolean(audio), jint(max_dimension), jint(capture_mode));
    } else {
        env->CallStaticVoidMethod(host, method, jboolean(audio), jint(max_dimension));
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        blog(LOG_WARNING, "Could not request Android screen capture from source properties");
    }
    if (detach) jvm->DetachCurrentThread();
    return true;
}

std::string query_java_playback_status()
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        jvm = g_jvm;
        cls = g_host_class;
        mid = g_host_playback_status;
    }
    if (!jvm || !cls || !mid) return {};
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return {};
        detach = true;
    } else if (status != JNI_OK) {
        return {};
    }
    std::string result;
    auto jStr = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jStr) {
        const char *utf = env->GetStringUTFChars(jStr, nullptr);
        if (utf) {
            result = utf;
            env->ReleaseStringUTFChars(jStr, utf);
        }
        env->DeleteLocalRef(jStr);
    }
    if (detach) jvm->DetachCurrentThread();
    return result;
}

bool request_playback_permission(obs_properties_t *, obs_property_t *, void *data)
{
    auto *source = static_cast<SourceInstance *>(data);
    if (!source || source->kind != 3) return false;
    JavaVM *jvm = nullptr;
    jclass host = nullptr;
    jmethodID method = nullptr;
    std::string spec = "7:0:1";
    obs_source_t *srcRef = nullptr;
    {
        const std::lock_guard<std::mutex> lock(source_mutex);
        source->enabled = true;
        source->enabled_atomic.store(true, std::memory_order_relaxed);
        srcRef = source->source ? obs_source_get_ref(source->source) : nullptr;
        bool anyEn = false;
        spec = collect_playback_spec_locked(anyEn);
        jvm = g_jvm;
        host = g_host_class;
        method = g_host_playback_permission;
    }
    if (srcRef) {
        obs_data_t *settings = obs_source_get_settings(srcRef);
        if (settings) {
            obs_data_set_bool(settings, "enabled", true);
            obs_data_release(settings);
        }
        obs_source_release(srcRef);
    }
    notify_playback_configuration();
    if (!jvm || !host || !method) return false;

    JNIEnv *env = nullptr;
    const auto status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    const bool detach = status == JNI_EDETACHED;
    if (detach) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
    } else if (status != JNI_OK) {
        return false;
    }
    jstring jSpec = env->NewStringUTF(spec.c_str());
    env->CallStaticVoidMethod(host, method, jSpec);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        blog(LOG_WARNING, "Could not request Android playback audio capture from source properties");
    }
    if (jSpec) env->DeleteLocalRef(jSpec);
    if (detach) jvm->DetachCurrentThread();
    return true;
}

bool stop_playback_capture_from_source(obs_properties_t *, obs_property_t *, void *data)
{
    auto *source = static_cast<SourceInstance *>(data);
    if (!source || source->kind != 3) return false;
    obs_source_t *srcRef = nullptr;
    {
        std::lock_guard<std::mutex> lock(source_mutex);
        source->enabled = false;
        source->enabled_atomic.store(false, std::memory_order_relaxed);
        srcRef = source->source ? obs_source_get_ref(source->source) : nullptr;
    }
    if (srcRef) {
        obs_data_t *settings = obs_source_get_settings(srcRef);
        if (settings) {
            obs_data_set_bool(settings, "enabled", false);
            obs_data_release(settings);
        }
        obs_source_release(srcRef);
    }
    notify_playback_configuration();
    return true;
}

const char *source_name(void *kind)
{
    const auto idx = reinterpret_cast<uintptr_t>(kind);
    if (idx >= kNumCaptureKinds) return "";
    return NTR(names_es[idx], names_pt[idx], names_en[idx]);
}

void source_defaults(void *type_data, obs_data_t *settings)
{
    int kind = static_cast<int>(reinterpret_cast<uintptr_t>(type_data));
    obs_data_set_default_string(settings, "device_id", "default");
    obs_data_set_default_bool(settings, "enabled", true);
    obs_data_set_default_bool(settings, "front_camera", false);
    if (kind == 0 || kind == 4) {
        obs_data_set_default_bool(settings, "deactivate_when_hidden", false);
    }
    if (kind == 1) {
        obs_data_set_default_int(settings, "mic_mode", 0);
        obs_data_set_default_int(settings, "mic_channels", 0);
    }
    if (kind == 3) {
        obs_data_set_default_int(settings, "playback_usage", 0);
        obs_data_set_default_int(settings, "playback_channels", 0);
        obs_data_set_default_bool(settings, "playback_exclude_self", true);
    }
    if (kind == 0) {
        obs_data_set_default_bool(settings, "cam_follow_orientation", true);
        obs_data_set_default_int(settings, "cam_mirror", 0);
        obs_data_set_default_int(settings, "cam_capture_mode", 0);
        obs_data_set_default_int(settings, "cam_color_fix", 0);
    }
    obs_data_set_default_double(settings, "zoom", 1.0);
    obs_data_set_default_int(settings, "exposure", 0);
    obs_data_set_default_int(settings, "cam_quality", kind == 0 ? 1080 : 720);
    obs_data_set_default_int(settings, "cam_fps", 30);
    if (kind == 4) {
        obs_data_set_default_int(settings, "uvc_format", 0);
        obs_data_set_default_bool(settings, "uvc_flip_v", false);
        obs_data_set_default_int(settings, "uvc_power_line", -1);
        obs_data_set_default_bool(settings, "uvc_hw_controls", false);
        obs_data_set_default_bool(settings, "uvc_wb_auto", true);
        obs_data_set_default_int(settings, "uvc_wb_temp", 4600);
        obs_data_set_default_bool(settings, "uvc_exp_auto", true);
        obs_data_set_default_int(settings, "uvc_exp_abs", 50);
        obs_data_set_default_int(settings, "uvc_brightness", 0);
        obs_data_set_default_int(settings, "uvc_contrast", 0);
        obs_data_set_default_int(settings, "uvc_saturation", 0);
        obs_data_set_default_int(settings, "uvc_sharpness", 0);
        obs_data_set_default_int(settings, "uvc_gain", -1);
        obs_data_set_default_bool(settings, "uvc_focus_auto", true);
        obs_data_set_default_int(settings, "uvc_focus_abs", 50);
        obs_data_set_default_int(settings, "uvc_zoom_abs", 0);
    }
    obs_data_set_default_double(settings, "cam_focus_diopters", -1.0);
    obs_data_set_default_bool(settings, "cam_manual_exposure", false);
    obs_data_set_default_int(settings, "cam_exposure_us", 8000);
    obs_data_set_default_int(settings, "cam_iso", 200);
    obs_data_set_default_int(settings, "cam_awb", 1);
    obs_data_set_default_bool(settings, "cam_stab", false);
    obs_data_set_default_bool(settings, "cam_ae_lock", false);
    obs_data_set_default_bool(settings, "cam_torch", false);
    obs_data_set_default_int(settings, "screen_max_res", 1920);
    obs_data_set_default_int(settings, "screen_capture_mode", 0);
    obs_data_set_default_bool(settings, "show_touch_cursor", false);
    obs_data_set_default_bool(settings, "capture_audio", true);
    if (kind == 2) obs_data_set_default_bool(settings, "keep_projection", true);
    obs_data_set_default_bool(settings, "auto_fit", kind == 0 || kind == 2);
    obs_data_set_default_int(settings, "fit_mode", 0);
}

obs_properties_t *source_properties2(void *data, void *type_data)
{
    obs_properties_t *props = obs_properties_create();
    int kind = data ? static_cast<SourceInstance *>(data)->kind
                    : static_cast<int>(reinterpret_cast<uintptr_t>(type_data));
    if (kind == 1) {
        std::string curSpec = data ? static_cast<SourceInstance *>(data)->device_id : "default";
        std::string micStatus = query_java_mic_status(curSpec);
        if (micStatus.empty()) {
            micStatus = NTR(
                "Micrófono listo · Activa 'Captura activa' para iniciar.",
                "Microfone pronto · Ative 'Captura ativa' para iniciar.",
                "Microphone ready · Enable 'Capture active' to start.");
        }
        auto *infoProp = obs_properties_add_text(props, "mic_status_info", micStatus.c_str(), OBS_TEXT_INFO);
        obs_property_text_set_info_type(infoProp, micStatus.rfind("Activo", 0) == 0 || micStatus.rfind("Ativo", 0) == 0 || micStatus.rfind("Active", 0) == 0
            ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_properties_add_button(props, "mic_reconnect_btn",
            NTR("Reconectar micrófono", "Reconectar microfone", "Reconnect microphone"),
            [](obs_properties_t *, obs_property_t *, void *btnData) {
                auto *inst = static_cast<SourceInstance *>(btnData);
                if (!inst || inst->kind != 1) return false;
                obs_source_t *srcRef = nullptr;
                std::string specs;
                {
                    std::lock_guard<std::mutex> guard(source_mutex);
                    inst->enabled = true;
                    inst->enabled_atomic.store(true, std::memory_order_relaxed);
                    srcRef = inst->source ? obs_source_get_ref(inst->source) : nullptr;
                    specs = collect_active_mic_specs_locked();
                }
                if (srcRef) {
                    obs_data_t *s = obs_source_get_settings(srcRef);
                    if (s) {
                        obs_data_set_bool(s, "enabled", true);
                        obs_data_release(s);
                    }
                    obs_source_release(srcRef);
                }
                if (!specs.empty()) notify_java_capture(1, true, specs, 1.0f, 1);
                return true;
            });
    }
    if (kind == 2) {
        std::string screenStatus = query_java_screen_status();
        if (screenStatus.empty()) {
            screenStatus = NTR(
                "Pulsa 'Autorizar / Cambiar captura de pantalla' para iniciar la captura.",
                "Toque em 'Autorizar / Alterar captura de tela' para iniciar a captura.",
                "Tap 'Authorize / Change screen capture' to start capturing.");
        }
        auto *infoProp = obs_properties_add_text(props, "screen_status_info", screenStatus.c_str(), OBS_TEXT_INFO);
        obs_property_text_set_info_type(infoProp, screenStatus.rfind("Activa", 0) == 0 || screenStatus.rfind("Ativa", 0) == 0 || screenStatus.rfind("Active", 0) == 0
            ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_properties_add_button(props, "request_screen_permission",
            NTR("Autorizar / Cambiar captura de pantalla", "Autorizar / Alterar captura de tela", "Authorize / Change screen capture"),
            request_screen_permission);
        obs_properties_add_button(props, "stop_screen_capture",
            NTR("Detener captura de pantalla", "Parar captura de tela", "Stop screen capture"),
            stop_screen_capture_from_source);
    }
    if (kind == 3) {
        std::string pbStatus = query_java_playback_status();
        if (pbStatus.empty()) {
            pbStatus = NTR(
                "Pulsa 'Autorizar / Reconectar audio interno' para capturar el audio de juegos y apps.",
                "Toque em 'Autorizar / Reconectar áudio interno' para capturar o áudio de jogos e apps.",
                "Tap 'Authorize / Reconnect internal audio' to capture game and app audio.");
        }
        auto *infoProp = obs_properties_add_text(props, "playback_status_info", pbStatus.c_str(), OBS_TEXT_INFO);
        obs_property_text_set_info_type(infoProp,
            pbStatus.rfind("Activo", 0) == 0 || pbStatus.rfind("Ativo", 0) == 0 || pbStatus.rfind("Active", 0) == 0
                ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_properties_add_button(props, "request_playback_permission",
            NTR("Autorizar / Reconectar audio interno", "Autorizar / Reconectar áudio interno", "Authorize / Reconnect internal audio"),
            request_playback_permission);
        obs_properties_add_button(props, "stop_playback_capture",
            NTR("Detener audio interno", "Parar áudio interno", "Stop internal audio"),
            stop_playback_capture_from_source);
    }
    if (kind == 4) {
        std::string curSel = data ? static_cast<SourceInstance *>(data)->uvc_selector : "default";
        std::string status = android_uvc_get_status(curSel);
        if (status.empty()) {
            std::string listedNow = query_java_devices(4);
            status = listedNow.empty()
                ? NTR("Sin cámara USB detectada · Al conectar una cámara UVC se activará automáticamente.",
                      "Nenhuma câmera USB detectada · Ao conectar uma câmera UVC ela será ativada automaticamente.",
                      "No USB camera detected · Connecting a UVC camera will activate it automatically.")
                : NTR("Cámara USB detectada · Esperando permiso USB o inicio de captura.",
                      "Câmera USB detectada · Aguardando permissão USB ou início da captura.",
                      "USB camera detected · Waiting for USB permission or capture start.");
        }
        auto *infoProp = obs_properties_add_text(props, "uvc_status_info", status.c_str(), OBS_TEXT_INFO);
        obs_property_text_set_info_type(infoProp, status.rfind("Activa", 0) == 0 || status.rfind("Conectada", 0) == 0
            ? OBS_TEXT_INFO_NORMAL : OBS_TEXT_INFO_WARNING);
        obs_properties_add_button(props, "uvc_reconnect_btn",
            NTR("Reconectar / Pedir permiso USB", "Reconectar / Pedir permissão USB", "Reconnect / Request USB permission"),
            [](obs_properties_t *, obs_property_t *, void *btnData) {
                auto *inst = static_cast<SourceInstance *>(btnData);
                if (!inst || inst->kind != 4) return false;
                std::string reqs;
                {
                    std::lock_guard<std::mutex> guard(source_mutex);
                    inst->enabled = true;
                    inst->enabled_atomic.store(true, std::memory_order_relaxed);
                    auto arr = nlohmann::json::array();
                    arr.push_back({{"spec", inst->device_id}, {"selector", inst->uvc_selector}});
                    reqs = arr.dump();
                }
                // exposure=1 signals CaptureService to force re-probe & USB permission prompt
                notify_java_capture(4, true, reqs, 1.0f, 1);
                return true;
            });
    }
    if (kind == 0 || kind == 1 || kind == 4) {
        obs_property_t *dev = obs_properties_add_list(props, "device_id",
            NTR("Dispositivo", "Dispositivo", "Device"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
        if (kind == 1) {
            obs_property_list_add_string(dev,
                NTR("Predeterminado (Interfaz USB o Micrófono del celular)",
                    "Padrão (Interface USB ou Microfone do celular)",
                    "Default (USB interface or phone microphone)"), "default");
            obs_property_list_add_string(dev,
                NTR("Micrófono del celular (integrado)",
                    "Microfone do celular (integrado)",
                    "Phone microphone (built-in)"), "builtin");
        } else {
            obs_property_list_add_string(dev,
                NTR("Predeterminado (automático)", "Padrão (automático)", "Default (automatic)"), "default");
        }
        if (kind == 0) {
            obs_property_list_add_string(dev, NTR("Cámara frontal", "Câmera frontal", "Front camera"), "front");
            obs_property_list_add_string(dev, NTR("Cámara trasera", "Câmera traseira", "Rear camera"), "back");
        }
        std::string listed = query_java_devices(kind);
        std::istringstream ss(listed);
        std::string line;
        while (std::getline(ss, line)) {
            if (line.empty()) continue;
            auto tab = line.find('\t');
            if (tab == std::string::npos) continue;
            std::string id = line.substr(0, tab);
            std::string label = line.substr(tab + 1);
            if (!id.empty() && !label.empty()) {
                obs_property_list_add_string(dev, label.c_str(), id.c_str());
            }
        }
    }
    obs_properties_add_bool(props, "enabled", NTR("Captura activa", "Captura ativa", "Capture active"));
    if (kind == 1) {
        obs_property_t *mm = obs_properties_add_list(props, "mic_mode",
            NTR("Modo de entrada / procesamiento", "Modo de entrada / processamento", "Input / processing mode"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(mm, NTR("Automático (recomendado)", "Automático (recomendado)", "Automatic (recommended)"), 0);
        obs_property_list_add_int(mm, NTR("Estándar / Voz (MIC)", "Padrão / Voz (MIC)", "Standard / Voice (MIC)"), 1);
        obs_property_list_add_int(mm, NTR("Sin procesar / Música (UNPROCESSED)", "Sem processamento / Música (UNPROCESSED)", "Raw / Music (UNPROCESSED)"), 2);
        obs_property_list_add_int(mm, NTR("Voz con cancelación de ruido/eco (AEC)", "Voz com cancelamento de ruído/eco (AEC)", "Voice with noise/echo cancellation (AEC)"), 3);
        obs_property_list_add_int(mm, NTR("Ambiente / Cámara (CAMCORDER)", "Ambiente / Câmera (CAMCORDER)", "Ambient / Camera (CAMCORDER)"), 4);

        obs_property_t *mc = obs_properties_add_list(props, "mic_channels",
            NTR("Canales de audio", "Canais de áudio", "Audio channels"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(mc, NTR("Automático", "Automático", "Automatic"), 0);
        obs_property_list_add_int(mc, NTR("Mono (voz / interfaz XLR de 1 canal)", "Mono (voz / interface XLR de 1 canal)", "Mono (voice / 1-channel XLR interface)"), 1);
        obs_property_list_add_int(mc, NTR("Estéreo (música / interfaz de 2 canales)", "Estéreo (música / interface de 2 canais)", "Stereo (music / 2-channel interface)"), 2);
    }
    if (kind == 3) {
        obs_property_t *pu = obs_properties_add_list(props, "playback_usage",
            NTR("Tipo de audio a capturar", "Tipo de áudio a capturar", "Audio type to capture"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(pu, NTR("Todo (Multimedia, juegos y apps)", "Tudo (Mídia, jogos e apps)", "All (Media, games & apps)"), 0);
        obs_property_list_add_int(pu, NTR("Solo multimedia (YouTube, música, video)", "Somente mídia (YouTube, música, vídeo)", "Media only (YouTube, music, video)"), 1);
        obs_property_list_add_int(pu, NTR("Solo juegos", "Somente jogos", "Games only"), 2);

        obs_property_t *pc = obs_properties_add_list(props, "playback_channels",
            NTR("Canales de audio", "Canais de áudio", "Audio channels"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(pc, NTR("Estéreo (recomendado)", "Estéreo (recomendado)", "Stereo (recommended)"), 0);
        obs_property_list_add_int(pc, NTR("Mono", "Mono", "Mono"), 1);

        obs_property_t *ex = obs_properties_add_bool(props, "playback_exclude_self",
            NTR("Excluir el propio audio de OBS (evita eco al monitorear)",
                "Excluir o próprio áudio do OBS (evita eco ao monitorar)",
                "Exclude OBS's own audio (prevents monitoring echo)"));
        obs_property_set_long_description(ex,
            NTR("Activado: evita realimentación cuando usas Monitorización de audio. Desactívalo solo si quieres capturar el audio interno del navegador integrado.",
                "Ativado: evita microfonia ao usar Monitoramento de áudio. Desative apenas se quiser capturar o áudio interno do navegador integrado.",
                "On: prevents feedback loops when using Audio Monitoring. Turn off only if you want to capture audio from OBS's built-in browser."));
    }
    if (kind == 0 || kind == 4) {
        obs_property_t *deact = obs_properties_add_bool(props, "deactivate_when_hidden",
            NTR("Desactivar cámara al cambiar de escena (ahorra batería)",
                "Desativar câmera ao trocar de cena (economiza bateria)",
                "Deactivate camera when switching scenes (saves battery)"));
        obs_property_set_long_description(deact,
            kind == 4
                ? NTR("Desactivado: mantiene el flujo USB listo para cambiar de escena sin pantallazo negro. Activado: cierra el dispositivo USB al ocultarse.",
                      "Desativado: mantém o fluxo USB pronto para trocar de cena sem tela preta. Ativado: fecha o dispositivo USB ao ocultar.",
                      "Off: keeps USB stream ready for instant scene switching without black flash. On: closes the USB device when hidden.")
                : NTR("Desactivado: mantiene la cámara lista en bajo consumo para entrar sin pantalla negra en transiciones. Activado: cierra el sensor al ocultarse.",
                      "Desativado: mantém a câmera pronta em baixo consumo para transições sem tela preta. Ativado: fecha o sensor ao ocultar.",
                      "Off: keeps camera in low-power standby for seamless transitions. On: closes the camera sensor when hidden."));
    }
    if (kind == 2) {
        obs_property_t *keep = obs_properties_add_bool(props, "keep_projection",
            NTR("Mantener autorización de captura durante la sesión",
                "Manter autorização de captura durante a sessão",
                "Keep capture permission during session"));
        obs_property_set_long_description(keep,
            NTR("Al ocultar la fuente se pausa el vídeo. Android mantiene el indicador hasta que detengas la captura.",
                "Ao ocultar a fonte o vídeo é pausado. O Android mantém o indicador até você parar a captura.",
                "Hiding the source pauses video. Android keeps the indicator until you stop capture."));
        obs_properties_add_bool(props, "capture_audio",
            NTR("Capturar audio de la pantalla (control independiente en Mezclador)",
                "Capturar áudio da tela (controle independente no Mixer)",
                "Capture screen audio (independent Mixer control)"));
        obs_property_t *sr = obs_properties_add_list(props, "screen_max_res",
            NTR("Resolucion maxima de pantalla", "Resolução máxima da tela", "Maximum screen resolution"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(sr, NTR("1440p (QHD · Máxima nitidez)", "1440p (QHD · Máxima nitidez)", "1440p (QHD · Maximum sharpness)"), 2560);
        obs_property_list_add_int(sr, NTR("1080p (Full HD nitido · GPU zero-copy)", "1080p (Full HD nítido · GPU zero-copy)", "1080p (Sharp Full HD · GPU zero-copy)"), 1920);
        obs_property_list_add_int(sr, NTR("720p (HD · Menor consumo)", "720p (HD · Menor consumo)", "720p (HD · Lower power)"), 1280);
        obs_property_t *sm = obs_properties_add_list(props, "screen_capture_mode",
            NTR("Modo de captura (Android 14+)", "Modo de captura (Android 14+)", "Capture mode (Android 14+)"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(sm, NTR("Elegir pantalla o app única (Android 14+)", "Escolher tela ou app único (Android 14+)", "Choose full screen or single app (Android 14+)"), 0);
        obs_property_list_add_int(sm, NTR("Pantalla completa directa", "Tela cheia direta", "Direct full screen"), 1);
        obs_properties_add_bool(props, "show_touch_cursor",
            NTR("Mostrar cursor táctil en captura de pantalla", "Mostrar cursor de toque na captura de tela", "Show touch cursor in screen capture"));
    }
    if (kind == 0 || kind == 2 || kind == 4) {
        obs_properties_add_bool(props, "auto_fit",
            NTR("Ajustar al lienzo horizontal (solo si no la moviste)",
                "Ajustar à tela horizontal (somente se não movida)",
                "Auto-fit to horizontal canvas (unless manually moved)"));
        obs_property_t *fm = obs_properties_add_list(props, "fit_mode",
            NTR("Modo de ajuste horizontal", "Modo de ajuste horizontal", "Horizontal fit mode"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(fm, NTR("Ajustar completo (sin recortar)", "Ajustar completo (sem cortar)", "Fit inside (no cropping)"), 0);
        obs_property_list_add_int(fm, NTR("Rellenar pantalla horizontal", "Preencher tela horizontal", "Fill horizontal screen"), 1);
    }
    if (kind == 0 || kind == 4) {
        obs_property_t *q = obs_properties_add_list(props, "cam_quality",
            NTR("Calidad / Resolucion de camara", "Qualidade / Resolução da câmera", "Camera quality / resolution"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(q, NTR("480p (SD - Menor CPU / USB)", "480p (SD - Menor CPU / USB)", "480p (SD - Lower CPU / USB)"), 480);
        obs_property_list_add_int(q, NTR("720p (HD · Menor consumo)", "720p (HD · Menor consumo)", "720p (HD · Lower power)"), 720);
        obs_property_list_add_int(q, NTR("1080p (Full HD · Recomendada)", "1080p (Full HD · Recomendada)", "1080p (Full HD · Recommended)"), 1080);
        if (kind == 0) {
            obs_property_list_add_int(q, NTR("1440p / 4K (Maxima disponible)", "1440p / 4K (Máxima disponível)", "1440p / 4K (Max available)"), 2160);
        } else {
            obs_property_list_add_int(q, "1440p (QHD · USB 3.0 / MJPEG)", 1440);
            obs_property_list_add_int(q, NTR("2160p (4K UHD · si la cámara soporta)", "2160p (4K UHD · se a câmera suportar)", "2160p (4K UHD · if supported)"), 2160);
        }
    }
    if (kind == 4) {
        obs_property_t *fps = obs_properties_add_list(props, "cam_fps",
            NTR("FPS de cámara USB", "FPS da câmera USB", "USB camera FPS"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(fps, NTR("30 fps (Estándar · menor CPU/USB)", "30 fps (Padrão · menor CPU/USB)", "30 fps (Standard · lower CPU/USB)"), 30);
        obs_property_list_add_int(fps, NTR("60 fps (Fluido · si la cámara/capturadora soporta)", "60 fps (Fluido · se a câmera/placa suportar)", "60 fps (Smooth · if supported)"), 60);

        obs_property_t *fmt = obs_properties_add_list(props, "uvc_format",
            NTR("Formato de vídeo USB", "Formato de vídeo USB", "USB video format"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(fmt, NTR("Automático (recomendado)", "Automático (recomendado)", "Automatic (recommended)"), 0);
        obs_property_list_add_int(fmt, NTR("MJPEG (menor ancho de banda USB)", "MJPEG (menor largura de banda USB)", "MJPEG (lower USB bandwidth)"), 1);
        obs_property_list_add_int(fmt, NTR("YUY2 / Sin compresión (menor CPU)", "YUY2 / Sem compressão (menor CPU)", "YUY2 / Uncompressed (lower CPU)"), 2);
        obs_property_list_add_int(fmt, NTR("NV12 (capturadoras USB 3.0)", "NV12 (placas de captura USB 3.0)", "NV12 (USB 3.0 capture cards)"), 3);
        obs_property_list_add_int(fmt, NTR("H.264 / HEVC (decodificación HW)", "H.264 / HEVC (decodificação HW)", "H.264 / HEVC (HW decode)"), 4);

        obs_properties_add_bool(props, "uvc_flip_v",
            NTR("Voltear imagen verticalmente", "Inverter imagem verticalmente", "Flip image vertically"));

        obs_property_t *pl = obs_properties_add_list(props, "uvc_power_line",
            NTR("Anti-parpadeo de luz (50/60 Hz)", "Anticintilação de luz (50/60 Hz)", "Power-line anti-flicker (50/60 Hz)"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(pl, NTR("Sin cambio (predeterminado cámara)", "Sem alteração (padrão da câmera)", "Unchanged (camera default)"), -1);
        obs_property_list_add_int(pl, NTR("Desactivado", "Desativado", "Disabled"), 0);
        obs_property_list_add_int(pl, NTR("50 Hz (Sudamérica / Europa)", "50 Hz (América do Sul / Europa)", "50 Hz (South America / Europe)"), 1);
        obs_property_list_add_int(pl, NTR("60 Hz (Norteamérica / LED)", "60 Hz (América do Norte / Brasil / LED)", "60 Hz (North America / Brazil / LED)"), 2);

        auto *hwToggle = obs_properties_add_bool(props, "uvc_hw_controls",
            NTR("Ajustes manuales de cámara UVC (balance de blancos, exposición, imagen)",
                "Ajustes manuais da câmera UVC (balanço de branco, exposição, imagem)",
                "Manual UVC camera controls (white balance, exposure, image)"));
        obs_property_set_modified_callback(hwToggle, [](obs_properties_t *p, obs_property_t *, obs_data_t *vals) {
            const bool on = obs_data_get_bool(vals, "uvc_hw_controls");
            const bool wbAuto = obs_data_get_bool(vals, "uvc_wb_auto");
            const bool expAuto = obs_data_get_bool(vals, "uvc_exp_auto");
            const bool focAuto = obs_data_get_bool(vals, "uvc_focus_auto");
            obs_property_set_visible(obs_properties_get(p, "uvc_wb_auto"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_wb_temp"), on && !wbAuto);
            obs_property_set_visible(obs_properties_get(p, "uvc_exp_auto"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_exp_abs"), on && !expAuto);
            obs_property_set_visible(obs_properties_get(p, "uvc_brightness"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_contrast"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_saturation"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_sharpness"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_gain"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_focus_auto"), on);
            obs_property_set_visible(obs_properties_get(p, "uvc_focus_abs"), on && !focAuto);
            obs_property_set_visible(obs_properties_get(p, "uvc_zoom_abs"), on);
            return true;
        });

        auto *wbA = obs_properties_add_bool(props, "uvc_wb_auto",
            NTR("Balance de blancos automático", "Balanço de branco automático", "Auto white balance"));
        obs_property_set_modified_callback(wbA, [](obs_properties_t *p, obs_property_t *, obs_data_t *vals) {
            obs_property_set_visible(obs_properties_get(p, "uvc_wb_temp"),
                obs_data_get_bool(vals, "uvc_hw_controls") && !obs_data_get_bool(vals, "uvc_wb_auto"));
            return true;
        });
        obs_property_set_visible(wbA, false);
        auto *wbT = obs_properties_add_int_slider(props, "uvc_wb_temp",
            NTR("Temperatura WB (Kelvin)", "Temperatura WB (Kelvin)", "WB Temperature (Kelvin)"), 2800, 6500, 100);
        obs_property_int_set_suffix(wbT, " K");
        obs_property_set_visible(wbT, false);

        auto *expA = obs_properties_add_bool(props, "uvc_exp_auto",
            NTR("Exposición automática", "Exposição automática", "Auto exposure"));
        obs_property_set_modified_callback(expA, [](obs_properties_t *p, obs_property_t *, obs_data_t *vals) {
            obs_property_set_visible(obs_properties_get(p, "uvc_exp_abs"),
                obs_data_get_bool(vals, "uvc_hw_controls") && !obs_data_get_bool(vals, "uvc_exp_auto"));
            return true;
        });
        obs_property_set_visible(expA, false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_exp_abs", NTR("Exposición manual", "Exposição manual", "Manual exposure"), 1, 100, 1), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_brightness", NTR("Brillo", "Brilho", "Brightness"), -100, 100, 5), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_contrast", NTR("Contraste", "Contraste", "Contrast"), -100, 100, 5), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_saturation", NTR("Saturación", "Saturação", "Saturation"), -100, 100, 5), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_sharpness", NTR("Nitidez", "Nitidez", "Sharpness"), -100, 100, 5), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_gain", NTR("Ganancia (-1 auto)", "Ganho (-1 auto)", "Gain (-1 auto)"), -1, 100, 5), false);

        auto *focA = obs_properties_add_bool(props, "uvc_focus_auto",
            NTR("Enfoque automático", "Foco automático", "Autofocus"));
        obs_property_set_modified_callback(focA, [](obs_properties_t *p, obs_property_t *, obs_data_t *vals) {
            obs_property_set_visible(obs_properties_get(p, "uvc_focus_abs"),
                obs_data_get_bool(vals, "uvc_hw_controls") && !obs_data_get_bool(vals, "uvc_focus_auto"));
            return true;
        });
        obs_property_set_visible(focA, false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_focus_abs", NTR("Enfoque manual", "Foco manual", "Manual focus"), 0, 100, 2), false);
        obs_property_set_visible(obs_properties_add_int_slider(props, "uvc_zoom_abs", NTR("Zoom óptico / digital UVC", "Zoom óptico / digital UVC", "UVC optical / digital zoom"), 0, 100, 2), false);
    }
    if (kind == 0) {
        obs_property_t *fps = obs_properties_add_list(props, "cam_fps",
            NTR("FPS de camara", "FPS da câmera", "Camera FPS"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(fps, NTR("30 fps (Estandar · mejor en poca luz)", "30 fps (Padrão · melhor em pouca luz)", "30 fps (Standard · better in low light)"), 30);
        obs_property_list_add_int(fps, NTR("60 fps (Fluido · si el sensor soporta)", "60 fps (Fluido · se o sensor suportar)", "60 fps (Smooth · if sensor supports)"), 60);
        auto *orientation = obs_properties_add_bool(props, "cam_follow_orientation",
            NTR("Seguir orientación del teléfono", "Seguir orientação do celular", "Follow phone orientation"));
        obs_property_set_long_description(orientation,
            NTR("Gira la imagen de la cámara al girar el teléfono. Desactívalo para mantenerla horizontal.",
                "Gira a imagem da câmera ao girar o celular. Desative para manter na horizontal.",
                "Rotates the camera image as you rotate the phone. Disable to lock landscape."));
        auto *mirrorProp = obs_properties_add_list(props, "cam_mirror",
            NTR("Espejo horizontal", "Espelhar horizontalmente", "Horizontal mirror"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(mirrorProp, NTR("Automático (espejar solo cámara frontal)", "Automático (espelhar só câmera frontal)", "Automatic (mirror front camera only)"), 0);
        obs_property_list_add_int(mirrorProp, NTR("Activado (espejado horizontal)", "Ativado (espelhado horizontal)", "On (horizontal mirror)"), 1);
        obs_property_list_add_int(mirrorProp, NTR("Desactivado (sin espejo · ideal para leer texto)", "Desativado (sem espelho · ideal para ler texto)", "Off (no mirror · ideal for reading text)"), 2);
        obs_properties_add_bool(props, "cam_stab",
            NTR("Estabilización digital (EIS · puede recortar imagen)", "Estabilização digital (EIS · pode cortar a imagem)", "Digital stabilization (EIS · may crop image)"));
        obs_properties_add_bool(props, "cam_ae_lock",
            NTR("Bloquear exposicion automatica (AE Lock)", "Bloquear exposição automática (AE Lock)", "Lock auto exposure (AE Lock)"));
        obs_properties_add_bool(props, "cam_torch",
            NTR("Linterna / Flash continuo (camara trasera)", "Lanterna / Flash contínuo (câmera traseira)", "Flashlight / Continuous torch (rear camera)"));
        obs_properties_add_float_slider(props, "zoom", "Zoom", 0.6, 10.0, 0.1);
        obs_properties_add_int_slider(props, "exposure",
            NTR("Compensación automática (EV)", "Compensação automática (EV)", "Auto exposure compensation (EV)"), -6, 6, 1);
        auto *focus = obs_properties_add_float(props, "cam_focus_diopters",
            NTR("Enfoque (−1 automático, 0 infinito)", "Foco (−1 automático, 0 infinito)", "Focus (−1 auto, 0 infinity)"), -1.0, 20.0, 0.1);
        obs_property_float_set_suffix(focus, " dpt");
        auto *manual = obs_properties_add_bool(props, "cam_manual_exposure",
            NTR("Exposición manual (si la cámara lo admite)", "Exposição manual (se a câmera suportar)", "Manual exposure (if supported)"));
        obs_property_set_modified_callback(manual, [](obs_properties_t *p, obs_property_t *, obs_data_t *values) {
            const bool enabled = obs_data_get_bool(values, "cam_manual_exposure");
            obs_property_set_visible(obs_properties_get(p, "cam_exposure_us"), enabled);
            obs_property_set_visible(obs_properties_get(p, "cam_iso"), enabled);
            return true;
        });
        auto *shutter = obs_properties_add_int(props, "cam_exposure_us",
            NTR("Tiempo de exposición", "Tempo de exposição", "Exposure time"), 100, 33000, 100);
        obs_property_int_set_suffix(shutter, " µs");
        obs_property_set_visible(shutter, false);
        obs_property_set_visible(obs_properties_add_int(props, "cam_iso", NTR("Sensibilidad ISO", "Sensibilidade ISO", "ISO sensitivity"), 50, 12800, 50), false);
        auto *wb = obs_properties_add_list(props, "cam_awb",
            NTR("Balance de blancos", "Balanço de branco", "White balance"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(wb, NTR("Automático", "Automático", "Automatic"), 1);
        obs_property_list_add_int(wb, NTR("Incandescente", "Incandescente", "Incandescent"), 2);
        obs_property_list_add_int(wb, NTR("Fluorescente", "Fluorescente", "Fluorescent"), 3);
        obs_property_list_add_int(wb, NTR("Luz de día", "Luz do dia", "Daylight"), 5);
        obs_property_list_add_int(wb, NTR("Nublado", "Nublado", "Cloudy"), 6);
        obs_property_list_add_int(wb, NTR("Sombra", "Sombra", "Shade"), 8);
        auto *capMode = obs_properties_add_list(props, "cam_capture_mode",
            NTR("Modo de captura (compatibilidad)", "Modo de captura (compatibilidade)", "Capture mode (compatibility)"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(capMode,
            NTR("Automático (SurfaceTexture GPU · recomendado)",
                "Automático (SurfaceTexture GPU · recomendado)",
                "Automatic (SurfaceTexture GPU · recommended)"), 0);
        obs_property_list_add_int(capMode,
            NTR("Compatibilidad de color (YUV CPU · corrige colores en cualquier celular)",
                "Compatibilidade de cor (YUV CPU · corrige cores em qualquer celular)",
                "Color compatibility (YUV CPU · fixes colors on any phone)"), 1);
        obs_property_list_add_int(capMode,
            NTR("HardwareBuffer GPU (Directo AHB)",
                "HardwareBuffer GPU (Direto AHB)",
                "HardwareBuffer GPU (Direct AHB)"), 2);
        auto *colorFix = obs_properties_add_list(props, "cam_color_fix",
            NTR("Corrección de color de cámara", "Correção de cor da câmera", "Camera color correction"),
            OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
        obs_property_list_add_int(colorFix,
            NTR("Normal (Automático)", "Normal (Automático)", "Normal (Automatic)"), 0);
        obs_property_list_add_int(colorFix,
            NTR("Intercambiar Rojo/Azul (Swap R↔B)", "Trocar Vermelho/Azul (Swap R↔B)", "Swap Red/Blue (R↔B)"), 1);
        obs_property_list_add_int(colorFix,
            NTR("Intercambiar Croma U/V (NV12↔NV21 · corrige piel azul)",
                "Trocar Croma U/V (NV12↔NV21 · corrige pele azul)",
                "Swap Chroma U/V (NV12↔NV21 · fixes blue skin)"), 2);
    }
    return props;
}

std::string resolve_camera_device_id(obs_data_t *settings)
{
    const char *dev = obs_data_get_string(settings, "device_id");
    std::string base = "default";
    if (dev && *dev && std::strcmp(dev, "default") != 0) base = dev;
    else if (obs_data_get_bool(settings, "front_camera")) base = "front";
    int q = int(obs_data_get_int(settings, "cam_quality"));
    if (q <= 0) q = 1080;
    int fps = int(obs_data_get_int(settings, "cam_fps"));
    if (fps != 60) fps = 30;
    const int capture_mode = std::clamp(int(obs_data_get_int(settings, "cam_capture_mode")), 0, 2);
    std::string spec = base + "@" + std::to_string(q) + ":" + std::to_string(fps);
    if (capture_mode != 0) {
        spec += ":" + std::to_string(capture_mode);
    }
    const double focus = obs_data_get_double(settings, "cam_focus_diopters");
    const int focusMd = std::isfinite(focus) && focus >= 0.0 ? int(std::lround(std::min(focus, 20.0) * 1000.0)) : -1;
    const bool manual = obs_data_get_bool(settings, "cam_manual_exposure");
    const auto shutterUs = manual ? std::clamp<int64_t>(obs_data_get_int(settings, "cam_exposure_us"), 100, 33000) : 0;
    const auto iso = manual ? std::clamp<int64_t>(obs_data_get_int(settings, "cam_iso"), 50, 12800) : 0;
    const auto awb = std::clamp<int64_t>(obs_data_get_int(settings, "cam_awb"), 1, 8);
    if (focusMd < 0 && !manual && awb == 1) return spec;
    return spec + "#" + std::to_string(focusMd) + ":" + std::to_string(shutterUs) + ":" +
        std::to_string(iso) + ":" + std::to_string(awb);
}

int pack_camera_controls(obs_data_t *settings)
{
    const int ev = std::clamp(int(obs_data_get_int(settings, "exposure")), -12, 12);
    const bool stab = obs_data_has_user_value(settings, "cam_stab") ? obs_data_get_bool(settings, "cam_stab") : false;
    const bool ae_lock = obs_data_get_bool(settings, "cam_ae_lock");
    const bool torch = obs_data_get_bool(settings, "cam_torch");
    return 0x1000 | ((ev + 64) & 0xFF) | (stab ? 0x100 : 0) | (ae_lock ? 0x200 : 0) | (torch ? 0x400 : 0);
}

std::string resolve_mic_device_id(obs_data_t *settings)
{
    const char *dev = obs_data_get_string(settings, "device_id");
    std::string base = (dev && *dev) ? std::string(dev) : std::string("default");
    const int mode = std::clamp(int(obs_data_get_int(settings, "mic_mode")), 0, 4);
    const int ch = std::clamp(int(obs_data_get_int(settings, "mic_channels")), 0, 2);
    if (mode == 0 && ch == 0) return base;
    return base + "#" + std::to_string(mode) + ":" + std::to_string(ch);
}

std::string resolve_uvc_selector(obs_data_t *settings)
{
    const char *dev = obs_data_get_string(settings, "device_id");
    return (dev && *dev) ? std::string(dev) : std::string("default");
}

std::string resolve_uvc_device_id(obs_data_t *settings)
{
    std::string base = resolve_uvc_selector(settings);
    int q = int(obs_data_get_int(settings, "cam_quality"));
    if (q <= 0) q = 720;
    int fps = int(obs_data_get_int(settings, "cam_fps"));
    if (fps != 60) fps = 30;
    int fmt = std::clamp(int(obs_data_get_int(settings, "uvc_format")), 0, 4);
    return base + "@" + std::to_string(q) + ":" + std::to_string(fps) + ":" + std::to_string(fmt);
}

AndroidUvcControls extract_uvc_controls(obs_data_t *settings)
{
    AndroidUvcControls c{};
    c.enabled = obs_data_get_bool(settings, "uvc_hw_controls");
    c.wb_auto = obs_data_get_bool(settings, "uvc_wb_auto");
    c.wb_temp = int(obs_data_get_int(settings, "uvc_wb_temp"));
    c.exp_auto = obs_data_get_bool(settings, "uvc_exp_auto");
    c.exp_abs = int(obs_data_get_int(settings, "uvc_exp_abs"));
    c.brightness = int(obs_data_get_int(settings, "uvc_brightness"));
    c.contrast = int(obs_data_get_int(settings, "uvc_contrast"));
    c.saturation = int(obs_data_get_int(settings, "uvc_saturation"));
    c.sharpness = int(obs_data_get_int(settings, "uvc_sharpness"));
    c.gain = int(obs_data_get_int(settings, "uvc_gain"));
    c.power_line = int(obs_data_get_int(settings, "uvc_power_line"));
    c.focus_auto = obs_data_get_bool(settings, "uvc_focus_auto");
    c.focus_abs = int(obs_data_get_int(settings, "uvc_focus_abs"));
    c.zoom_abs = int(obs_data_get_int(settings, "uvc_zoom_abs"));
    return c;
}

std::string uvc_requests_locked()
{
    auto reqs = nlohmann::json::array();
    std::vector<std::string> seen_selectors;
    std::vector<bool> seen_visible;
    // Keep deterministic source order across scene transitions so switching between two warm
    // USB capture cards emits the exact same JSON payload and never triggers redundant USB
    // reconciliation or card swapping. If two sources share the same selector, a visible
    // instance overrides a hidden standby instance's spec in place.
    for (SourceInstance *inst : captures[4].active_instances) {
        if (!inst || !inst->enabled) continue;
        if (!inst->visible && inst->deactivate_when_hidden) continue;
        const std::string sel = inst->uvc_selector.empty() ? "default" : inst->uvc_selector;
        auto it = std::find(seen_selectors.begin(), seen_selectors.end(), sel);
        if (it == seen_selectors.end()) {
            seen_selectors.push_back(sel);
            seen_visible.push_back(inst->visible);
            reqs.push_back({{"spec", inst->device_id}, {"selector", sel}});
        } else {
            const size_t idx = size_t(it - seen_selectors.begin());
            if (inst->visible && !seen_visible[idx]) {
                seen_visible[idx] = true;
                reqs[idx] = {{"spec", inst->device_id}, {"selector", sel}};
            }
        }
    }
    return reqs.dump();
}

std::string collect_active_mic_specs_locked()
{
    std::vector<std::string> unique_specs;
    for (SourceInstance *si : captures[1].active_instances) {
        if (!si || !si->enabled) continue;
        std::string spec = si->device_id.empty() ? "default" : si->device_id;
        if (std::find(unique_specs.begin(), unique_specs.end(), spec) == unique_specs.end()) {
            unique_specs.push_back(std::move(spec));
        }
    }
    std::string joined;
    for (size_t i = 0; i < unique_specs.size(); ++i) {
        if (i > 0) joined.push_back('\n');
        joined += unique_specs[i];
    }
    return joined;
}

bool collect_visible_video_capture_locked(int kind, std::string &device_id, float &zoom, int &exposure)
{
    if (kind != 0 && kind != 4) return false;
    for (SourceInstance *inst : captures[kind].active_instances) {
        if (!inst || !inst->visible || !inst->enabled) continue;
        device_id = inst->device_id.empty() ? "default" : inst->device_id;
        zoom = inst->zoom;
        exposure = inst->exposure;
        return true;
    }
    return false;
}

// All screen sources share a single Android projection. The last integer in
// the capture callback carries screen flags instead of camera exposure.
void notify_screen_configuration()
{
    constexpr int audio = 1, visible = 2, keep = 4, present = 8, mode_fullscreen = 16;
    int flags = 0, max_dim = 0;
    bool enabled = false;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        for (auto *inst : captures[2].active_instances)
            if (inst && inst->enabled) enabled = true;
        for (auto *inst : captures[2].active_instances) {
            if (!inst || (enabled && !inst->enabled)) continue;
            flags |= present;
            if (inst->keep_projection) flags |= keep;
            if (!inst->visible) continue;
            flags |= visible;
            if (inst->capture_audio) flags |= audio;
            if (inst->screen_capture_mode == 1) flags |= mode_fullscreen;
            max_dim = std::max(max_dim, inst->screen_max_res);
        }
    }
    notify_java_capture(2, enabled, std::to_string(max_dim), 1.f, flags);
}

std::string collect_playback_spec_locked(bool &any_enabled)
{
    any_enabled = false;
    int usage_mask = 0; // bit 0 = MEDIA, bit 1 = GAME, bit 2 = UNKNOWN
    bool any_stereo = false;
    bool all_exclude_self = true;
    for (SourceInstance *inst : captures[3].active_instances) {
        if (!inst || !inst->enabled) continue;
        any_enabled = true;
        if (inst->playback_usage == 1) usage_mask |= 1;
        else if (inst->playback_usage == 2) usage_mask |= (2 | 4);
        else usage_mask |= (1 | 2 | 4);
        if (inst->playback_channels == 0) any_stereo = true;
        if (!inst->playback_exclude_self) all_exclude_self = false;
    }
    if (!any_enabled) return "7:0:1";
    if (usage_mask == 0) usage_mask = 7;
    const int ch_mode = any_stereo ? 0 : 1;
    return std::to_string(usage_mask) + ":" + std::to_string(ch_mode) + ":" + (all_exclude_self ? "1" : "0");
}

void notify_playback_configuration()
{
    bool enabled = false;
    std::string spec = "7:0:1";
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        spec = collect_playback_spec_locked(enabled);
    }
    notify_java_capture(3, enabled, spec, 1.0f, 0);
}

void refresh_visible_video_capture(int kind)
{
    if (kind == 2) { notify_screen_configuration(); return; }
    std::string device_id = "default";
    float zoom = 1.0f;
    int exposure = 0;
    bool enabled = false;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        if (kind == 0) {
            device_id = camera_requests_locked();
            enabled = device_id != "[]";
        } else if (kind == 4) {
            device_id = uvc_requests_locked();
            enabled = device_id != "[]";
        } else {
            enabled = collect_visible_video_capture_locked(kind, device_id, zoom, exposure);
        }
    }
    notify_java_capture(kind, enabled, device_id, zoom, exposure);
}

void source_show(void *data)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst || (inst->kind != 0 && inst->kind != 2 && inst->kind != 4)) return;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        if (inst->kind == 0) inst->last_shown_ns = os_gettime_ns();
        if (inst->visible) return;
        inst->visible = true;
    }
    refresh_visible_video_capture(inst->kind);
}

void source_hide(void *data)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst || (inst->kind != 0 && inst->kind != 2 && inst->kind != 4)) return;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        if (!inst->visible) return;
        inst->visible = false;
    }
    refresh_visible_video_capture(inst->kind);
}

void source_update(void *data, obs_data_t *settings)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst) return;
    int kind = 0;
    bool enabled = true;
    std::string device_id;
    float zoom = 1.0f;
    int exposure = 0;
    std::shared_ptr<GpuCaptureState> retired_feed;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        inst->enabled = obs_data_get_bool(settings, "enabled");
        inst->enabled_atomic.store(inst->enabled, std::memory_order_relaxed);
        inst->capture_audio = obs_data_get_bool(settings, "capture_audio");
        inst->keep_projection = obs_data_get_bool(settings, "keep_projection");
        inst->auto_fit = obs_data_get_bool(settings, "auto_fit");
        inst->fit_mode = int(obs_data_get_int(settings, "fit_mode"));
        inst->last_fit_w = 0;
        inst->last_fit_h = 0;
        if (inst->kind == 0) {
            inst->deactivate_when_hidden = obs_data_get_bool(settings, "deactivate_when_hidden");
            inst->follow_camera_orientation.store(obs_data_get_bool(settings, "cam_follow_orientation"), std::memory_order_relaxed);
            inst->camera_mirror_mode.store(std::clamp(int(obs_data_get_int(settings, "cam_mirror")), 0, 2), std::memory_order_relaxed);
            const int color_fix = std::clamp(int(obs_data_get_int(settings, "cam_color_fix")), 0, 2);
            inst->camera_color_fix.store(color_fix, std::memory_order_relaxed);
            captures[0].gpu.camera_color_fix.store(color_fix, std::memory_order_relaxed);
            inst->device_id = resolve_camera_device_id(settings);
            retired_feed = bind_camera_feed_locked(*inst);
            double z = obs_data_get_double(settings, "zoom");
            inst->zoom = float(z > 0.1 ? z : 1.0);
            inst->exposure = pack_camera_controls(settings);
        } else if (inst->kind == 2) {
            int max_res = int(obs_data_get_int(settings, "screen_max_res"));
            if (max_res != 1280 && max_res != 1920 && max_res != 2560) max_res = 1920;
            inst->screen_max_res = max_res;
            inst->screen_capture_mode = int(obs_data_get_int(settings, "screen_capture_mode"));
            inst->device_id = std::to_string(max_res);
            inst->exposure = inst->capture_audio ? 1 : 0;
            inst->show_touch_cursor.store(obs_data_get_bool(settings, "show_touch_cursor"), std::memory_order_relaxed);
        } else if (inst->kind == 1) {
            inst->device_id = resolve_mic_device_id(settings);
        } else if (inst->kind == 3) {
            inst->playback_usage = std::clamp(int(obs_data_get_int(settings, "playback_usage")), 0, 2);
            inst->playback_channels = std::clamp(int(obs_data_get_int(settings, "playback_channels")), 0, 1);
            inst->playback_exclude_self = obs_data_has_user_value(settings, "playback_exclude_self")
                ? obs_data_get_bool(settings, "playback_exclude_self") : true;
        } else if (inst->kind == 4) {
            inst->deactivate_when_hidden = obs_data_get_bool(settings, "deactivate_when_hidden");
            inst->uvc_flip_v.store(obs_data_get_bool(settings, "uvc_flip_v"), std::memory_order_relaxed);
            inst->uvc_selector = resolve_uvc_selector(settings);
            inst->device_id = resolve_uvc_device_id(settings);
        } else {
            const char *dev = obs_data_get_string(settings, "device_id");
            inst->device_id = (dev && *dev) ? dev : "default";
        }
        kind = inst->kind;
        if (kind == 1) {
            device_id = collect_active_mic_specs_locked();
            enabled = !device_id.empty();
        } else if (kind == 0) {
            device_id = camera_requests_locked();
            enabled = device_id != "[]";
        } else if (kind == 4) {
            device_id = uvc_requests_locked();
            enabled = device_id != "[]";
        } else {
            enabled = inst->enabled;
            device_id = inst->device_id;
        }
        zoom = inst->zoom;
        exposure = inst->exposure;
    }
    if (kind == 4) {
        android_uvc_apply_controls(inst->uvc_selector, extract_uvc_controls(settings));
    }
    if (kind == 2) notify_screen_configuration();
    else if (kind == 3) notify_playback_configuration();
    else notify_java_capture(kind, enabled, device_id, zoom, exposure);
}

void *source_create(obs_data_t *settings, obs_source_t *source)
{
    int kind = 0;
    const char *id = obs_source_get_id(source);
    for (int i = 0; i < kNumCaptureKinds; ++i) {
        if (id && std::strcmp(id, ids[i]) == 0) { kind = i; break; }
    }
    auto *inst = new SourceInstance{};
    inst->source = source;
    inst->kind = kind;
    inst->enabled = obs_data_get_bool(settings, "enabled");
    inst->enabled_atomic.store(inst->enabled, std::memory_order_relaxed);
    inst->capture_audio = obs_data_get_bool(settings, "capture_audio");
    inst->keep_projection = obs_data_get_bool(settings, "keep_projection");
    inst->auto_fit = obs_data_get_bool(settings, "auto_fit");
    inst->fit_mode = int(obs_data_get_int(settings, "fit_mode"));
    if (kind == 0) {
        inst->deactivate_when_hidden = obs_data_get_bool(settings, "deactivate_when_hidden");
        inst->follow_camera_orientation.store(obs_data_get_bool(settings, "cam_follow_orientation"), std::memory_order_relaxed);
        inst->camera_mirror_mode.store(std::clamp(int(obs_data_get_int(settings, "cam_mirror")), 0, 2), std::memory_order_relaxed);
        const int color_fix = std::clamp(int(obs_data_get_int(settings, "cam_color_fix")), 0, 2);
        inst->camera_color_fix.store(color_fix, std::memory_order_relaxed);
        captures[0].gpu.camera_color_fix.store(color_fix, std::memory_order_relaxed);
        inst->device_id = resolve_camera_device_id(settings);
        double z = obs_data_get_double(settings, "zoom");
        inst->zoom = float(z > 0.1 ? z : 1.0);
        inst->exposure = pack_camera_controls(settings);
    } else if (kind == 2) {
        int max_res = int(obs_data_get_int(settings, "screen_max_res"));
        if (max_res != 1280 && max_res != 1920 && max_res != 2560) max_res = 1920;
        inst->screen_max_res = max_res;
        inst->screen_capture_mode = int(obs_data_get_int(settings, "screen_capture_mode"));
        inst->device_id = std::to_string(max_res);
        inst->exposure = inst->capture_audio ? 1 : 0;
        inst->show_touch_cursor.store(obs_data_get_bool(settings, "show_touch_cursor"), std::memory_order_relaxed);
    } else if (kind == 1) {
        inst->device_id = resolve_mic_device_id(settings);
    } else if (kind == 3) {
        inst->playback_usage = std::clamp(int(obs_data_get_int(settings, "playback_usage")), 0, 2);
        inst->playback_channels = std::clamp(int(obs_data_get_int(settings, "playback_channels")), 0, 1);
        inst->playback_exclude_self = obs_data_has_user_value(settings, "playback_exclude_self")
            ? obs_data_get_bool(settings, "playback_exclude_self") : true;
    } else if (kind == 4) {
        inst->deactivate_when_hidden = obs_data_get_bool(settings, "deactivate_when_hidden");
        inst->uvc_flip_v.store(obs_data_get_bool(settings, "uvc_flip_v"), std::memory_order_relaxed);
        inst->uvc_selector = resolve_uvc_selector(settings);
        inst->device_id = resolve_uvc_device_id(settings);
        android_uvc_apply_controls(inst->uvc_selector, extract_uvc_controls(settings));
    } else {
        const char *dev = obs_data_get_string(settings, "device_id");
        inst->device_id = (dev && *dev) ? dev : "default";
    }
    if (kind == 4) obs_source_set_async_unbuffered(source, true);
    std::string notify_dev = inst->device_id;
    bool notify_en = inst->enabled;
    bool notify_on_create = kind != 0 && kind != 4;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        captures[kind].active_sources.push_back(source);
        captures[kind].active_instances.push_back(inst);
        if (kind == 0) bind_camera_feed_locked(*inst);
        if (kind == 1) {
            notify_dev = collect_active_mic_specs_locked();
            notify_en = !notify_dev.empty();
        }
    }
    if (kind == 2) notify_screen_configuration();
    else if (kind == 3) notify_playback_configuration();
    else if (kind == 0 || kind == 4) {
        if (inst->enabled && !inst->deactivate_when_hidden) refresh_visible_video_capture(kind);
    } else if (notify_on_create && notify_en) {
        notify_java_capture(kind, notify_en, notify_dev, inst->zoom, inst->exposure);
    }
    return inst;
}

void source_destroy(void *data)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst) return;
    int kind = inst->kind;
    bool any_left = false;
    std::string remaining_mic_specs;
    CameraFeeds retired_feeds;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &vec = captures[kind].active_sources;
        vec.erase(std::remove(vec.begin(), vec.end(), inst->source), vec.end());
        auto &ivec = captures[kind].active_instances;
        ivec.erase(std::remove(ivec.begin(), ivec.end(), inst), ivec.end());
        any_left = !vec.empty();
        if (kind == 0 && !any_left) {
            retired_feeds.swap(camera_feeds);
            camera_routes.clear();
        }
        if (kind == 1) {
            remaining_mic_specs = collect_active_mic_specs_locked();
        }
    }
    if (kind == 1) {
        notify_java_capture(1, !remaining_mic_specs.empty(), remaining_mic_specs, 1.0f, 0);
    } else if (kind == 3) {
        notify_playback_configuration();
    } else if (kind == 0 || kind == 2 || kind == 4) {
        refresh_visible_video_capture(kind);
        if (!any_left && (kind == 0 || kind == 2)) {
            captures[kind].gpu.clear_pending();
            destroy_gpu_capture_gl(captures[kind].gpu);
        }
    } else if (!any_left) {
        notify_java_capture(kind, false, "default", 1.0f, 0);
    }
    delete inst;
}

int source_image_rotation(const SourceInstance &inst, const GpuCaptureState &gpu)
{
    if (inst.kind != 0 || !inst.follow_camera_orientation.load(std::memory_order_relaxed)) return 0;
    return gpu.camera_rotation.load(std::memory_order_relaxed);
}

bool swaps_image_dimensions(int rotation)
{
    return rotation == 90 || rotation == 270;
}

uint32_t gpu_source_get_width(void *data)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst || (inst->kind != 0 && inst->kind != 2)) return 0;
    if (!inst->enabled_atomic.load(std::memory_order_relaxed)) return 0;
    std::shared_ptr<GpuCaptureState> hold;
    const auto *gpu = source_gpu(*inst, hold);
    if (!gpu) return 0;
    const bool quarter_turn = swaps_image_dimensions(source_image_rotation(*inst, *gpu));
    return (quarter_turn ? gpu->reported_h : gpu->reported_w).load(std::memory_order_relaxed);
}

uint32_t gpu_source_get_height(void *data)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst || (inst->kind != 0 && inst->kind != 2)) return 0;
    if (!inst->enabled_atomic.load(std::memory_order_relaxed)) return 0;
    std::shared_ptr<GpuCaptureState> hold;
    const auto *gpu = source_gpu(*inst, hold);
    if (!gpu) return 0;
    const bool quarter_turn = swaps_image_dimensions(source_image_rotation(*inst, *gpu));
    return (quarter_turn ? gpu->reported_w : gpu->reported_h).load(std::memory_order_relaxed);
}

bool blit_ahb_to_gpu_texture(GpuCaptureState &gpu, AHardwareBuffer *ahb, int w, int h, int kind)
{
    if (!ahb || w <= 0 || h <= 0) return false;
    // Fresh transient EGLImage per frame for Camera2 (kind==0) & Screen (kind==2) prevents
    // pinning AHardwareBuffer refs across ImageReader close/reconfigure (zero abandonLocked storms & GL mtrack leaks).
    const bool transient_img = (kind == 0 || kind == 2);
    const auto fix = kind == 0
        ? static_cast<AndroidOesColorFix>(std::clamp(gpu.camera_color_fix.load(std::memory_order_relaxed), 0, 2))
        : AndroidOesColorFix::None;
    const bool copied = gpu.blit(ahb, uint32_t(w), uint32_t(h), AndroidOesBlitMode::OpaqueLinear, transient_img, fix);
    if (copied && !gpu.logged_active) {
        gpu.logged_active = true;
        blog(LOG_INFO, "[android-gpu-capture] Zero-copy %s GPU frame rendered (%dx%d)",
             kind == 0 ? "camera" : "screen", w, h);
    }
    return copied;
}

void gpu_source_video_render(void *data, gs_effect_t *effect)
{
    auto *inst = static_cast<SourceInstance *>(data);
    if (!inst || (inst->kind != 0 && inst->kind != 2)) return;
    if (!inst->enabled_atomic.load(std::memory_order_relaxed)) return;
    std::shared_ptr<GpuCaptureState> hold;
    auto *feed = source_gpu(*inst, hold);
    if (!feed) return;
    auto &gpu = *feed;
    if (inst->kind == 0) {
        gpu.camera_color_fix.store(inst->camera_color_fix.load(std::memory_order_relaxed), std::memory_order_relaxed);
    }

    AHardwareBuffer *ahb = nullptr;
    int ahb_w = 0, ahb_h = 0;
    std::vector<uint8_t> cpu_rgba;
    int cpu_w = 0, cpu_h = 0;
    bool has_cpu = false;
    {
        std::lock_guard<std::mutex> lock(gpu.mutex);
        if (gpu.pending_ahb) {
            ahb = gpu.pending_ahb;
            ahb_w = gpu.pending_w;
            ahb_h = gpu.pending_h;
            gpu.pending_ahb = nullptr;
        } else if (gpu.has_cpu_pending && gpu.cpu_w > 0 && gpu.cpu_h > 0 && !gpu.pending_rgba.empty()) {
            cpu_rgba.swap(gpu.pending_rgba);
            cpu_w = gpu.cpu_w;
            cpu_h = gpu.cpu_h;
            gpu.has_cpu_pending = false;
            has_cpu = true;
        }
    }

    if (ahb) {
        blit_ahb_to_gpu_texture(gpu, ahb, ahb_w, ahb_h, inst->kind);
        AHardwareBuffer_release(ahb);
    } else if (has_cpu) {
        if (!gpu.obs_tex || gpu.tex_w != uint32_t(cpu_w) || gpu.tex_h != uint32_t(cpu_h)) {
            if (gpu.obs_tex) gs_texture_destroy(gpu.obs_tex);
            gpu.obs_tex = gs_texture_create(uint32_t(cpu_w), uint32_t(cpu_h), GS_RGBA, 1, nullptr, GS_DYNAMIC | GS_RENDER_TARGET);
            gpu.tex_w = gpu.obs_tex ? uint32_t(cpu_w) : 0;
            gpu.tex_h = gpu.obs_tex ? uint32_t(cpu_h) : 0;
        }
        if (gpu.obs_tex) {
            gs_texture_set_image(gpu.obs_tex, cpu_rgba.data(), uint32_t(cpu_w) * 4, false);
        }
        recycle_cpu_rgba(gpu, cpu_rgba);
    }

    if (!gpu.obs_tex || gpu.tex_w == 0 || gpu.tex_h == 0) return;
    if (gpu.reported_w.load(std::memory_order_relaxed) == 0 || gpu.reported_h.load(std::memory_order_relaxed) == 0) return;
    gs_effect_t *eff = effect ? effect : obs_get_base_effect(OBS_EFFECT_DEFAULT);
    const bool linear_srgb = gs_get_linear_srgb();
    const bool previous_srgb = gs_framebuffer_srgb_enabled();
    gs_enable_framebuffer_srgb(linear_srgb);
    gs_eparam_t *param = gs_effect_get_param_by_name(eff, "image");
    if (linear_srgb)
        gs_effect_set_texture_srgb(param, gpu.obs_tex);
    else
        gs_effect_set_texture(param, gpu.obs_tex);
    const int rotation = source_image_rotation(*inst, gpu);
    const int mirrorMode = inst->camera_mirror_mode.load(std::memory_order_relaxed);
    const bool mirror = inst->kind == 0 && (mirrorMode == 1 ? true : mirrorMode == 2 ? false : gpu.camera_mirror.load(std::memory_order_relaxed));
    gs_matrix_push();
    if (mirror) {
        gs_matrix_translate3f(float(swaps_image_dimensions(rotation) ? gpu.tex_h : gpu.tex_w), 0.0f, 0.0f);
        gs_matrix_scale3f(-1.0f, 1.0f, 1.0f);
    }
    if (rotation != 0) {
        // Translate the rotated texture so its top-left corner stays at the source origin.
        const float x = rotation == 90 ? float(gpu.tex_h) : rotation == 180 ? float(gpu.tex_w) : 0.0f;
        const float y = rotation == 270 ? float(gpu.tex_w) : rotation == 180 ? float(gpu.tex_h) : 0.0f;
        gs_matrix_translate3f(x, y, 0.0f);
        gs_matrix_rotaa4f(0.0f, 0.0f, 1.0f, float(rotation) * 0.017453292519943295f);
    }
    while (gs_effect_loop(eff, "Draw")) {
        gs_draw_sprite(gpu.obs_tex, 0, gpu.tex_w, gpu.tex_h);
    }
    if (inst->kind == 2 && inst->show_touch_cursor.load(std::memory_order_relaxed)) {
        const uint64_t last_ns = g_touch_cursor_ns.load(std::memory_order_relaxed);
        const uint64_t now_t = os_gettime_ns();
        const bool raw_pressed = g_touch_cursor_pressed.load(std::memory_order_relaxed);
        // Hard 5s staleness cap prevents a missed ACTION_UP on app switch from freezing the dot on stream.
        const bool pressed = raw_pressed && last_ns > 0 && now_t >= last_ns && (now_t - last_ns) < 5000000000ULL;
        if (last_ns > 0 && now_t >= last_ns && (pressed || (now_t - last_ns) < 1800000000ULL)) {
            const float fade = pressed ? 1.0f : std::max(0.0f, 1.0f - float(now_t - last_ns) / 1800000000.0f);
            const float cx = std::clamp(g_touch_cursor_x.load(std::memory_order_relaxed), 0.0f, 1.0f) * float(gpu.tex_w);
            const float cy = std::clamp(g_touch_cursor_y.load(std::memory_order_relaxed), 0.0f, 1.0f) * float(gpu.tex_h);
            const float base_r = std::max(14.0f, float(std::min(gpu.tex_w, gpu.tex_h)) * 0.022f);
            const float outer_r = pressed ? base_r * 1.25f : base_r * (1.0f + (1.0f - fade) * 0.55f);
            const float inner_r = base_r * 0.42f;
            gs_effect_t *solid = obs_get_base_effect(OBS_EFFECT_SOLID);
            if (solid) {
                gs_enable_framebuffer_srgb(false);
                gs_blend_state_push();
                gs_enable_blending(true);
                gs_blend_function_separate(GS_BLEND_SRCALPHA, GS_BLEND_INVSRCALPHA, GS_BLEND_ONE, GS_BLEND_INVSRCALPHA);
                gs_eparam_t *cparam = gs_effect_get_param_by_name(solid, "color");
                struct vec4 outer_col{};
                vec4_set(&outer_col, 0.15f, 0.78f, 1.0f, 0.35f * fade);
                gs_effect_set_vec4(cparam, &outer_col);
                while (gs_effect_loop(solid, "Solid")) {
                    gs_render_start(false);
                    for (int k = 0; k < 24; ++k) {
                        const float a0 = float(k) * (6.2831853f / 24.0f);
                        const float a1 = float(k + 1) * (6.2831853f / 24.0f);
                        gs_vertex2f(cx, cy);
                        gs_vertex2f(cx + std::cos(a0) * outer_r, cy + std::sin(a0) * outer_r);
                        gs_vertex2f(cx + std::cos(a1) * outer_r, cy + std::sin(a1) * outer_r);
                    }
                    gs_render_stop(GS_TRIS);
                }
                struct vec4 core_col{};
                vec4_set(&core_col, pressed ? 1.0f : 0.22f, pressed ? 0.75f : 0.88f, pressed ? 0.15f : 1.0f, 0.92f * fade);
                gs_effect_set_vec4(cparam, &core_col);
                while (gs_effect_loop(solid, "Solid")) {
                    gs_render_start(false);
                    for (int k = 0; k < 20; ++k) {
                        const float a0 = float(k) * (6.2831853f / 20.0f);
                        const float a1 = float(k + 1) * (6.2831853f / 20.0f);
                        gs_vertex2f(cx, cy);
                        gs_vertex2f(cx + std::cos(a0) * inner_r, cy + std::sin(a0) * inner_r);
                        gs_vertex2f(cx + std::cos(a1) * inner_r, cy + std::sin(a1) * inner_r);
                    }
                    gs_render_stop(GS_TRIS);
                }
                gs_blend_state_pop();
                gs_enable_framebuffer_srgb(linear_srgb);
            }
        }
    }
    gs_matrix_pop();
    gs_enable_framebuffer_srgb(previous_srgb);
}

void fit(Capture &capture, int kind, int width, int height, int rotation, bool mirror);

int push_ahb_capture_frame(int kind, AHardwareBuffer *ahb, const obs_mobile::VideoFrameMetadata &frame,
                           bool allow_async = false, const std::string &camera_id = {})
{
	const int width = int(frame.width);
	const int height = int(frame.height);
	const int rotation = int(frame.rotation_degrees);
	const bool mirror = frame.mirrored;
	const uint64_t timestamp = frame.presentation_time_ns;
    if (!ahb || width <= 0 || height <= 0 || width > 4096 || height > 4096 || (kind != 0 && kind != 2)) return -2;
    std::vector<std::pair<obs_source_t *, int>> to_autofit;
    std::shared_ptr<GpuCaptureState> hold;
    GpuCaptureState *target_gpu = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[kind];
        if (capture.active_sources.empty() && !capture.source) return -2;
        if (kind == 0 && !camera_id.empty()) {
            const auto feed = camera_feeds.find(camera_id);
            if (feed == camera_feeds.end()) return -2;
            hold = feed->second;
            target_gpu = hold.get();
            capture.width = width;
            capture.height = height;
        } else {
            if (kind == 0 && camera_routing_active.load(std::memory_order_relaxed)) return -2;
            target_gpu = &capture.gpu;
            fit(capture, kind, width, height, rotation, mirror);
        }
        const bool quarter_turn = swaps_image_dimensions(rotation);
        for (SourceInstance *inst : capture.active_instances) {
            if (!inst || !inst->auto_fit || !inst->source || (hold && inst->camera_feed != hold)) continue;
            const bool rotated_dim = (inst->kind == 0) && quarter_turn && inst->follow_camera_orientation.load(std::memory_order_relaxed);
            const int eff_w = rotated_dim ? height : width;
            const int eff_h = rotated_dim ? width : height;
            if (inst->last_fit_w != eff_w || inst->last_fit_h != eff_h) {
                inst->last_fit_w = eff_w;
                inst->last_fit_h = eff_h;
                obs_source_t *ref = obs_source_get_ref(inst->source);
                if (ref) to_autofit.emplace_back(ref, inst->fit_mode);
            }
        }
        capture.frames++;
        capture.timestamp = timestamp;
    }
    int release_fd = -1;
    if (target_gpu) {
        // The Java Image still owns the BufferQueue slot for this call. Copy before returning.
        obs_enter_graphics();
        auto &gpu = *target_gpu;
        if (!blit_ahb_to_gpu_texture(gpu, ahb, width, height, kind)) {
            // The failed blit may have queued GPU work that still references the
            // BufferQueue slot. Finish synchronously before Java can close it.
            android_gpu_release_fence(false);
            obs_leave_graphics();
            for (auto &item : to_autofit) {
                apply_auto_fit_to_source(item.first, item.second);
                obs_source_release(item.first);
            }
            return -2;
        }
        release_fd = android_gpu_release_fence(allow_async);
        if (kind == 0) { gpu.camera_rotation.store(rotation, std::memory_order_relaxed); gpu.camera_mirror.store(mirror, std::memory_order_relaxed); }
        gpu.reported_w.store(uint32_t(width), std::memory_order_relaxed);
        gpu.reported_h.store(uint32_t(height), std::memory_order_relaxed);
        obs_leave_graphics();
    }
    for (auto &item : to_autofit) {
        apply_auto_fit_to_source(item.first, item.second);
        obs_source_release(item.first);
    }
    return release_fd;
}

void on_mixed_audio(void *, size_t, audio_data *audio)
{
    const float *samples = reinterpret_cast<const float *>(audio->data[0]);
    const float peak = samples ? android_mix_peak(samples, audio->frames) : 0.f;
    mixed_peak.store(peak, std::memory_order_relaxed);
    mixed_frames.fetch_add(audio->frames, std::memory_order_relaxed);
}
void remove_capture(Capture &capture)
{
    for (auto &item : capture.items) {
        if (item) { obs_sceneitem_remove(item); obs_sceneitem_release(item); }
        item = nullptr;
    }
    capture.items.clear();
    if (capture.source) obs_source_release(capture.source);
    capture.source = nullptr;
    decltype(capture.pixels)().swap(capture.pixels);
    capture.width = capture.height = 0;
}
void fit(Capture &capture, int kind, int width, int height, int rotation, bool mirror)
{
    if (capture.width == width && capture.height == height && capture.rotation == rotation && capture.mirror == mirror) return;
    capture.width = width; capture.height = height; capture.rotation = rotation; capture.mirror = mirror;
    bool rotated = rotation == 90 || rotation == 270;
    float actual_width = float(rotated ? height : width), actual_height = float(rotated ? width : height);
    float factor = kind == 0 ? std::min(430.0f / actual_width, 300.0f / actual_height) : std::min(1280.0f / actual_width, 720.0f / actual_height);
    vec2 scale{}, position{};
    vec2_set(&scale, factor * (mirror && !rotated ? -1.0f : 1.0f), factor * (mirror && rotated ? -1.0f : 1.0f));
    vec2_set(&position, kind == 0 ? 1040.0f : 640.0f, kind == 0 ? 550.0f : 360.0f);
    for (auto item : capture.items) {
        if (!item) continue;
        obs_sceneitem_set_alignment(item, OBS_ALIGN_CENTER);
        obs_sceneitem_set_rot(item, float(rotation));
        obs_sceneitem_set_scale(item, &scale);
        obs_sceneitem_set_pos(item, &position);
    }
}
}

namespace {
struct PcRemoteVideoInst {
    obs_source_t *source{};
    std::string pc_scene;
};
struct PcRemoteProxyInst {
    obs_source_t *source{};
    std::atomic<uint32_t> width{0};
    std::atomic<uint32_t> height{0};
};

std::mutex g_pc_remote_vid_mutex;
std::vector<PcRemoteVideoInst *> g_pc_remote_videos;

const char *pc_vid_name(void *) { return "Vista Previa OBS PC"; }
void *pc_vid_create(obs_data_t *settings, obs_source_t *source) {
    auto *inst = new PcRemoteVideoInst{};
    inst->source = source;
    const char *sc = settings ? obs_data_get_string(settings, "pc_scene") : nullptr;
    if (sc && *sc) inst->pc_scene = sc;
    std::lock_guard<std::mutex> lk(g_pc_remote_vid_mutex);
    g_pc_remote_videos.push_back(inst);
    return inst;
}
void pc_vid_update(void *data, obs_data_t *settings) {
    auto *inst = static_cast<PcRemoteVideoInst *>(data);
    if (!inst) return;
    std::lock_guard<std::mutex> lk(g_pc_remote_vid_mutex);
    const char *sc = settings ? obs_data_get_string(settings, "pc_scene") : nullptr;
    inst->pc_scene = (sc && *sc) ? sc : "";
}
void pc_vid_destroy(void *data) {
    auto *inst = static_cast<PcRemoteVideoInst *>(data);
    if (!inst) return;
    {
        std::lock_guard<std::mutex> lk(g_pc_remote_vid_mutex);
        g_pc_remote_videos.erase(
            std::remove(g_pc_remote_videos.begin(), g_pc_remote_videos.end(), inst),
            g_pc_remote_videos.end());
    }
    delete inst;
}

const char *pc_item_name(void *) { return "Fuente OBS PC"; }
const char *pc_audio_name(void *) { return "Audio OBS PC"; }
void pc_proxy_update(void *data, obs_data_t *settings) {
    auto *inst = static_cast<PcRemoteProxyInst *>(data);
    if (!inst || !settings) return;
    int64_t w = obs_data_get_int(settings, "pc_src_w");
    int64_t h = obs_data_get_int(settings, "pc_src_h");
    inst->width.store(w > 0 ? uint32_t(std::clamp<int64_t>(w, 1, 7680)) : 0u, std::memory_order_release);
    inst->height.store(h > 0 ? uint32_t(std::clamp<int64_t>(h, 1, 7680)) : 0u, std::memory_order_release);
}
void *pc_proxy_create(obs_data_t *settings, obs_source_t *source) {
    auto *inst = new PcRemoteProxyInst{};
    inst->source = source;
    pc_proxy_update(inst, settings);
    return inst;
}
void pc_proxy_destroy(void *data) { delete static_cast<PcRemoteProxyInst *>(data); }
uint32_t pc_proxy_width(void *data) {
    auto *inst = static_cast<PcRemoteProxyInst *>(data);
    return inst ? inst->width.load(std::memory_order_acquire) : 0u;
}
uint32_t pc_proxy_height(void *data) {
    auto *inst = static_cast<PcRemoteProxyInst *>(data);
    return inst ? inst->height.load(std::memory_order_acquire) : 0u;
}
void pc_proxy_render(void *, gs_effect_t *) {}

void register_pc_remote_proxy_sources() {
    obs_source_info vid{};
    vid.id = "android_pc_remote_video";
    vid.type = OBS_SOURCE_TYPE_INPUT;
    vid.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_CAP_OBSOLETE;
    vid.get_name = pc_vid_name;
    vid.create = pc_vid_create;
    vid.update = pc_vid_update;
    vid.destroy = pc_vid_destroy;
    vid.icon_type = OBS_ICON_TYPE_DESKTOP_CAPTURE;
    obs_register_source(&vid);

    obs_source_info item{};
    item.id = "android_pc_remote_item";
    item.type = OBS_SOURCE_TYPE_INPUT;
    item.output_flags = OBS_SOURCE_VIDEO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_CAP_OBSOLETE;
    item.get_name = pc_item_name;
    item.create = pc_proxy_create;
    item.update = pc_proxy_update;
    item.destroy = pc_proxy_destroy;
    item.get_width = pc_proxy_width;
    item.get_height = pc_proxy_height;
    item.video_render = pc_proxy_render;
    item.icon_type = OBS_ICON_TYPE_CUSTOM;
    obs_register_source(&item);

    obs_source_info aud{};
    aud.id = "android_pc_remote_audio";
    aud.type = OBS_SOURCE_TYPE_INPUT;
    aud.output_flags = OBS_SOURCE_AUDIO | OBS_SOURCE_CAP_OBSOLETE;
    aud.get_name = pc_audio_name;
    aud.create = pc_proxy_create;
    aud.destroy = pc_proxy_destroy;
    aud.icon_type = OBS_ICON_TYPE_AUDIO_INPUT;
    obs_register_source(&aud);
}
} // namespace

extern "C" __attribute__((visibility("default"))) void obs_android_pc_remote_push_scene_rgba(
    const char *scene_name, const uint8_t *rgba, uint32_t w, uint32_t h)
{
    if (!rgba || w == 0 || h == 0 || !obs_initialized()) return;
    std::string target = scene_name ? scene_name : "";
    std::vector<obs_source_t *> refs;
    {
        std::lock_guard<std::mutex> lk(g_pc_remote_vid_mutex);
        for (PcRemoteVideoInst *inst : g_pc_remote_videos) {
            if (!inst || !inst->source) continue;
            if (target.empty() || inst->pc_scene.empty() || inst->pc_scene == target) {
                obs_source_t *ref = obs_source_get_ref(inst->source);
                if (ref) refs.push_back(ref);
            }
        }
    }
    if (refs.empty()) return;
    obs_source_frame frame{};
    frame.format = VIDEO_FORMAT_RGBA;
    frame.width = w;
    frame.height = h;
    frame.data[0] = const_cast<uint8_t *>(rgba);
    frame.linesize[0] = w * 4;
    video_format_get_parameters(VIDEO_CS_709, VIDEO_RANGE_FULL,
                                frame.color_matrix, frame.color_range_min, frame.color_range_max);
    frame.timestamp = os_gettime_ns();
    for (obs_source_t *src : refs) {
        obs_source_output_video(src, &frame);
        obs_source_release(src);
    }
}

void android_captures_register()
{
    std::lock_guard<std::mutex> guard(source_mutex);
    if (sources_registered) return;
    for (int i = 0; i < kNumCaptureKinds; ++i) {
        obs_source_info info{};
        info.id = ids[i]; info.type = OBS_SOURCE_TYPE_INPUT;
        if (i == 0) {
            info.output_flags = OBS_SOURCE_VIDEO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_SRGB;
            info.get_width = gpu_source_get_width;
            info.get_height = gpu_source_get_height;
            info.video_render = gpu_source_video_render;
        } else if (i == 2) {
            info.output_flags = OBS_SOURCE_VIDEO | OBS_SOURCE_CUSTOM_DRAW | OBS_SOURCE_SRGB | OBS_SOURCE_AUDIO;
            info.get_width = gpu_source_get_width;
            info.get_height = gpu_source_get_height;
            info.video_render = gpu_source_video_render;
        } else if (i == 4) {
            info.output_flags = OBS_SOURCE_ASYNC_VIDEO;
        } else {
            info.output_flags = OBS_SOURCE_AUDIO;
        }
        info.get_name = source_name;
        info.create = source_create;
        info.destroy = source_destroy;
        info.update = source_update;
        info.show = source_show;
        info.hide = source_hide;
        info.get_defaults2 = source_defaults;
        info.get_properties2 = source_properties2;
        info.type_data = reinterpret_cast<void *>(uintptr_t(i));
        info.icon_type = (i == 0 || i == 4) ? OBS_ICON_TYPE_CAMERA : i == 2 ? OBS_ICON_TYPE_DESKTOP_CAPTURE :
                         i == 3 ? OBS_ICON_TYPE_AUDIO_OUTPUT : OBS_ICON_TYPE_AUDIO_INPUT;
        obs_register_source(&info);
        captures[i].frames = 0; captures[i].timestamp = 0; captures[i].peak = 0;
    }
    // Lightweight OBS PC Remote mirror proxy sources (hidden from normal Add Source picker via OBS_SOURCE_CAP_OBSOLETE)
    register_pc_remote_proxy_sources();
    sources_registered = true;
}

void android_captures_initialize(obs_scene_t *first, obs_scene_t *second)
{
    android_captures_register();
    std::lock_guard<std::mutex> guard(source_mutex);
    scenes = {first, second};
    mixed_frames = 0; mixed_peak = 0;
    if (!audio_callback_registered) {
        audio_convert_info audio{};
        audio.samples_per_sec = 48000; audio.format = AUDIO_FORMAT_FLOAT; audio.speakers = SPEAKERS_STEREO;
        obs_add_raw_audio_callback(0, &audio, on_mixed_audio, nullptr);
        audio_callback_registered = true;
    }
}
void android_captures_shutdown()
{
    android_uvc_stop_all();
    set_camera_routes(nlohmann::json::object());
    camera_routing_active.store(false, std::memory_order_release);
    if (audio_callback_registered) obs_remove_raw_audio_callback(0, on_mixed_audio, nullptr);
    audio_callback_registered = false;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        for (auto &capture : captures) {
            capture.gpu.clear_pending();
            remove_capture(capture);
        }
        scenes.clear();
        sources_registered = false;
    }
    if (obs_initialized()) {
        obs_enter_graphics();
        captures[0].gpu.destroy_gl_resources();
        captures[2].gpu.destroy_gl_resources();
        android_oes_shutdown();
        obs_leave_graphics();
    }
}
void android_captures_add_scene(obs_scene_t *scene)
{
    std::lock_guard<std::mutex> guard(source_mutex);
    scenes.push_back(scene);
    for (auto &capture : captures) {
        if (!capture.source) continue;
        obs_sceneitem_t *item = obs_scene_find_source(scene, obs_source_get_name(capture.source));
        bool added = !item;
        if (!item) item = obs_scene_add(scene, capture.source);
        if (item) {
            obs_sceneitem_addref(item);
            if (added && !capture.items.empty() && capture.items[0]) {
                obs_transform_info info{}; obs_sceneitem_get_info2(capture.items[0], &info); obs_sceneitem_set_info2(item, &info);
            }
        }
        capture.items.push_back(item);
    }
}
void android_captures_remove_scene(obs_scene_t *scene)
{
    std::lock_guard<std::mutex> guard(source_mutex);
    auto found = std::find(scenes.begin(), scenes.end(), scene);
    if (found == scenes.end()) return;
    size_t index = size_t(found - scenes.begin());
    for (auto &capture : captures) {
        if (index >= capture.items.size()) continue;
        if (auto item = capture.items[index]) { obs_sceneitem_remove(item); obs_sceneitem_release(item); }
        capture.items.erase(capture.items.begin() + index);
    }
    scenes.erase(found);
}
obs_data_t *android_capture_stats()
{
    obs_data_t *stats = obs_data_create();
    obs_source_t *references[kNumCaptureKinds]{};
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        for (int i = 0; i < kNumCaptureKinds; ++i) {
            obs_data_t *entry = obs_data_create();
            obs_source_t *raw = captures[i].source ? captures[i].source :
                                (!captures[i].active_sources.empty() ? captures[i].active_sources.front() : nullptr);
            obs_source_t *active = raw ? obs_source_get_ref(raw) : nullptr;
            obs_data_set_bool(entry, "enabled", active != nullptr);
            obs_data_set_int(entry, "frames", int64_t(captures[i].frames));
            obs_data_set_int(entry, "timestamp_ns", int64_t(captures[i].timestamp));
            obs_data_set_int(entry, "width", captures[i].width); obs_data_set_int(entry, "height", captures[i].height);
            obs_data_set_double(entry, "peak", captures[i].peak);
            obs_data_set_double(entry, "volume", active ? obs_source_get_volume(active) : 1.0);
            obs_data_set_bool(entry, "muted", active && obs_source_muted(active));
            references[i] = active;
            obs_data_set_obj(stats, ids[i], entry); obs_data_release(entry);
        }
    }
    for (auto *source : references) {
        if (source) obs_source_release(source);
    }
    obs_data_set_int(stats, "mixed_frames", int64_t(mixed_frames.load()));
    obs_data_set_double(stats, "mixed_peak", mixed_peak.load());
    return stats;
}

namespace {
struct UvcDeliveryTarget {
    obs_source_t *source{};
    bool flip_v{false};
    bool do_autofit{false};
    int fit_mode{0};
};

void deliver_uvc_frame_common(const char *session_key, obs_source_frame &frame)
{
    const std::string key = (session_key && *session_key) ? std::string(session_key) : std::string("default");
    UvcDeliveryTarget stack_targets[8];
    size_t target_count = 0;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[4];
        if (capture.active_instances.empty()) return;
        const size_t total_insts = capture.active_instances.size();
        bool has_exact_match = false;
        if (key != "default") {
            for (SourceInstance *inst : capture.active_instances) {
                if (inst && inst->source && inst->enabled && inst->uvc_selector == key) {
                    has_exact_match = true;
                    break;
                }
            }
        }
        for (SourceInstance *inst : capture.active_instances) {
            if (!inst || !inst->source || !inst->enabled || target_count >= 8) continue;
            bool matches = false;
            if (key == "default") {
                matches = true;
            } else if (has_exact_match) {
                matches = (inst->uvc_selector == key);
            } else {
                // No exact selector match for this session key: route to "default" sources,
                // or single-instance fallback (e.g. swapped USB webcam or legacy /dev/bus/usb/ path).
                matches = (inst->uvc_selector == "default")
                    || (total_insts == 1);
            }
            if (!matches) continue;
            obs_source_t *ref = obs_source_get_ref(inst->source);
            if (!ref) continue;
            bool need_fit = false;
            if (inst->auto_fit && (inst->last_fit_w != int(frame.width) || inst->last_fit_h != int(frame.height))) {
                inst->last_fit_w = int(frame.width);
                inst->last_fit_h = int(frame.height);
                need_fit = true;
            }
            stack_targets[target_count++] = UvcDeliveryTarget{
                ref,
                inst->uvc_flip_v.load(std::memory_order_relaxed),
                need_fit,
                inst->fit_mode,
            };
        }
        capture.width = int(frame.width);
        capture.height = int(frame.height);
        capture.frames++;
        capture.timestamp = frame.timestamp;
    }
    if (target_count == 0) return;
    for (size_t i = 0; i < target_count; ++i) {
        frame.flip = stack_targets[i].flip_v;
        obs_source_output_video(stack_targets[i].source, &frame);
        if (stack_targets[i].do_autofit) {
            struct DeferredFit {
                obs_source_t *src;
                int mode;
            };
            auto *df = new DeferredFit{obs_source_get_ref(stack_targets[i].source), stack_targets[i].fit_mode};
            if (df->src) {
                obs_queue_task(OBS_TASK_GRAPHICS, [](void *p) {
                    auto *d = static_cast<DeferredFit *>(p);
                    if (d) {
                        if (d->src) {
                            apply_auto_fit_to_source(d->src, d->mode);
                            obs_source_release(d->src);
                        }
                        delete d;
                    }
                }, df, false);
            } else {
                delete df;
            }
        }
        obs_source_release(stack_targets[i].source);
    }
}
} // namespace

void android_uvc_deliver_yuy2(const char *session_key, const uint8_t *data, uint32_t width, uint32_t height, uint64_t timestamp_ns)
{
    if (!data || !width || !height) return;
    obs_source_frame frame{};
    frame.data[0] = const_cast<uint8_t *>(data);
    frame.linesize[0] = width * 2;
    frame.width = width;
    frame.height = height;
    frame.timestamp = timestamp_ns;
    frame.format = VIDEO_FORMAT_YUY2;
    frame.full_range = false;
    video_format_get_parameters(height >= 720 ? VIDEO_CS_709 : VIDEO_CS_601, VIDEO_RANGE_PARTIAL,
                                frame.color_matrix, frame.color_range_min, frame.color_range_max);
    deliver_uvc_frame_common(session_key, frame);
}

void android_uvc_deliver_uyvy(const char *session_key, const uint8_t *data, uint32_t width, uint32_t height, uint64_t timestamp_ns)
{
    if (!data || !width || !height) return;
    obs_source_frame frame{};
    frame.data[0] = const_cast<uint8_t *>(data);
    frame.linesize[0] = width * 2;
    frame.width = width;
    frame.height = height;
    frame.timestamp = timestamp_ns;
    frame.format = VIDEO_FORMAT_UYVY;
    frame.full_range = false;
    video_format_get_parameters(height >= 720 ? VIDEO_CS_709 : VIDEO_CS_601, VIDEO_RANGE_PARTIAL,
                                frame.color_matrix, frame.color_range_min, frame.color_range_max);
    deliver_uvc_frame_common(session_key, frame);
}

void android_uvc_deliver_nv12(const char *session_key, const uint8_t *y, const uint8_t *uv, uint32_t stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709)
{
    if (!y || !uv || !width || !height || stride < width) return;
    obs_source_frame frame{};
    frame.data[0] = const_cast<uint8_t *>(y);
    frame.data[1] = const_cast<uint8_t *>(uv);
    frame.linesize[0] = stride;
    frame.linesize[1] = stride;
    frame.width = width;
    frame.height = height;
    frame.timestamp = timestamp_ns;
    frame.format = VIDEO_FORMAT_NV12;
    frame.full_range = full_range;
    video_format_get_parameters(bt709 ? VIDEO_CS_709 : VIDEO_CS_601,
                                full_range ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL,
                                frame.color_matrix, frame.color_range_min, frame.color_range_max);
    deliver_uvc_frame_common(session_key, frame);
}

static void android_uvc_deliver_planar_yuv(const char *session_key, enum video_format fmt,
                                           const uint8_t *y, const uint8_t *u, const uint8_t *v,
                                           uint32_t y_stride, uint32_t u_stride, uint32_t v_stride,
                                           uint32_t width, uint32_t height, uint64_t timestamp_ns,
                                           bool full_range, bool bt709)
{
    if (!y || !u || !v || !width || !height) return;
    obs_source_frame frame{};
    frame.data[0] = const_cast<uint8_t *>(y);
    frame.data[1] = const_cast<uint8_t *>(u);
    frame.data[2] = const_cast<uint8_t *>(v);
    frame.linesize[0] = y_stride;
    frame.linesize[1] = u_stride;
    frame.linesize[2] = v_stride;
    frame.width = width;
    frame.height = height;
    frame.timestamp = timestamp_ns;
    frame.format = fmt;
    frame.full_range = full_range;
    video_format_get_parameters(bt709 ? VIDEO_CS_709 : VIDEO_CS_601,
                                full_range ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL,
                                frame.color_matrix, frame.color_range_min, frame.color_range_max);
    deliver_uvc_frame_common(session_key, frame);
}

void android_uvc_deliver_i420(const char *session_key, const uint8_t *y, const uint8_t *u, const uint8_t *v,
                              uint32_t y_stride, uint32_t u_stride, uint32_t v_stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709)
{
    android_uvc_deliver_planar_yuv(session_key, VIDEO_FORMAT_I420, y, u, v, y_stride, u_stride, v_stride,
                                   width, height, timestamp_ns, full_range, bt709);
}

void android_uvc_deliver_i422(const char *session_key, const uint8_t *y, const uint8_t *u, const uint8_t *v,
                              uint32_t y_stride, uint32_t u_stride, uint32_t v_stride,
                              uint32_t width, uint32_t height, uint64_t timestamp_ns, bool full_range, bool bt709)
{
    android_uvc_deliver_planar_yuv(session_key, VIDEO_FORMAT_I422, y, u, v, y_stride, u_stride, v_stride,
                                   width, height, timestamp_ns, full_range, bt709);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_registerCaptureHost(JNIEnv *env, jclass, jclass hostClass)
{
    if (!hostClass) return;
    std::lock_guard<std::mutex> guard(source_mutex);
    env->GetJavaVM(&g_jvm);
    g_jvm_atomic.store(g_jvm, std::memory_order_release);
    if (!g_host_class) {
        g_host_class = static_cast<jclass>(env->NewGlobalRef(hostClass));
    }
    if (!g_host_class) return;
    g_host_on_capture_cfg = env->GetStaticMethodID(g_host_class, "onNativeCaptureConfigured", "(IZLjava/lang/String;FI)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_on_capture_cfg = nullptr;
    }
    g_host_enum_devices = env->GetStaticMethodID(g_host_class, "enumerateDevices", "(I)Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_enum_devices = nullptr;
    }
    g_host_screen_permission = env->GetStaticMethodID(g_host_class, "requestScreenCaptureFromSource", "(ZI)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_screen_permission = nullptr;
    }
    g_host_screen_permission_mode = env->GetStaticMethodID(g_host_class, "requestScreenCaptureFromSourceMode", "(ZII)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_screen_permission_mode = nullptr;
    }
    g_host_screen_stop = env->GetStaticMethodID(g_host_class, "stopScreenCaptureFromSource", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_screen_stop = nullptr;
    }
    g_host_screen_status = env->GetStaticMethodID(g_host_class, "getScreenCaptureStatus", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_screen_status = nullptr;
    }
    g_host_mic_status = env->GetStaticMethodID(g_host_class, "getMicrophoneStatus", "(Ljava/lang/String;)Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_mic_status = nullptr;
    }
    g_host_playback_status = env->GetStaticMethodID(g_host_class, "getPlaybackAudioStatus", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_playback_status = nullptr;
    }
    g_host_playback_permission = env->GetStaticMethodID(g_host_class, "requestPlaybackCaptureFromSource", "(Ljava/lang/String;)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_host_playback_permission = nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setScreenTouchCursor(JNIEnv *, jclass, jfloat normX, jfloat normY, jboolean pressed)
{
    if (normX < 0.0f || normY < 0.0f) {
        g_touch_cursor_pressed.store(false, std::memory_order_relaxed);
        g_touch_cursor_ns.store(0, std::memory_order_relaxed);
        return;
    }
    g_touch_cursor_x.store(normX, std::memory_order_relaxed);
    g_touch_cursor_y.store(normY, std::memory_order_relaxed);
    g_touch_cursor_pressed.store(pressed == JNI_TRUE, std::memory_order_relaxed);
    g_touch_cursor_ns.store(os_gettime_ns(), std::memory_order_relaxed);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_enableCapture(JNIEnv *, jclass, jint kind, jboolean enabled)
{
    AndroidCallbackScope callback;
    if (!callback) return false;
    if (kind < 0 || kind >= kNumCaptureKinds) return false;
    std::unique_lock<std::mutex> guard(source_mutex);
    auto &capture = captures[kind];
    if (!enabled) {
        remove_capture(capture);
        if (kind == 2) {
            // Clear frozen last screen frame immediately on projection stop/revocation.
            capture.gpu.clear_pending();
            guard.unlock();
            if (obs_initialized()) {
                obs_queue_task(OBS_TASK_GRAPHICS, [](void *) {
                    if (captures[2].gpu.reported_w.load(std::memory_order_relaxed) == 0) {
                        captures[2].gpu.destroy_gl_resources();
                    }
                }, nullptr, false);
            }
        }
        return true;
    }
    if (capture.source) return true;
    if (!obs_initialized()) return false;
    if (scenes.empty()) {
        if (kind == 2 || kind == 3) {
            return !captures[2].active_sources.empty() || !captures[3].active_sources.empty();
        }
        return !capture.active_sources.empty();
    }
    guard.unlock();
    obs_data_t *settings = nullptr;
    if (kind == 0) {
        // Legacy demo items already rotate through their scene transform.
        settings = obs_data_create();
        obs_data_set_bool(settings, "cam_follow_orientation", false);
    }
    const char *src_name = source_name(reinterpret_cast<void *>(uintptr_t(kind)));
    obs_source_t *created = obs_source_create(ids[kind], src_name, settings, nullptr);
    if (settings) obs_data_release(settings);
    guard.lock();
    if (capture.source) {
        if (created) obs_source_release(created);
        return true;
    }
    capture.source = created;
    if (!capture.source) return false;
    capture.frames = 0; capture.timestamp = 0; capture.peak = 0;
    if (kind == 4) obs_source_set_async_unbuffered(capture.source, true);
    if (kind == 1 || kind == 3) obs_source_set_audio_mixers(capture.source, 1);
    capture.items.resize(scenes.size());
    for (size_t i = 0; i < scenes.size(); ++i) {
        capture.items[i] = obs_scene_find_source(scenes[i], src_name);
        if (!capture.items[i]) capture.items[i] = obs_scene_add(scenes[i], capture.source);
        if (capture.items[i]) {
            obs_sceneitem_addref(capture.items[i]);
            if (kind == 2) obs_sceneitem_set_order_position(capture.items[i], 1);
        }
    }
    return true;
}
float android_sources_get_mic_level()
{
    return g_mic_rms_level.load(std::memory_order_relaxed);
}

extern "C" __attribute__((visibility("default"))) void
obs_android_test_push_ahb(int kind, AHardwareBuffer *ahb, int width, int height)
{
	obs_mobile::VideoFrameMetadata frame{};
	frame.width = uint32_t(std::max(width, 0));
	frame.height = uint32_t(std::max(height, 0));
	frame.pixel_format = obs_mobile::VideoPixelFormat::OpaqueNative;
	push_ahb_capture_frame(kind, ahb, frame);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setCameraRoutes(JNIEnv *env, jclass, jstring routes)
{
    AndroidCallbackScope callback;
    if (!callback) return;
    const auto text = camera_jni_string(env, routes);
    const auto object = routes ? nlohmann::json::parse(text, nullptr, false) : nlohmann::json::object();
    if (!object.is_object()) return;
    set_camera_routes(object);
    if (!routes) camera_routing_active.store(false, std::memory_order_release);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_queryCameraRequests(JNIEnv *env, jclass)
{
    AndroidCallbackScope callback;
    if (!callback) return env->NewStringUTF("[]");
    const std::string json = query_camera_requests_with_transition();
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_cameraHardwareBuffer(JNIEnv *env, jclass, jobject buffer,
    jint width, jint height, jlong timestamp, jint rotation, jboolean mirror, jboolean allowAsync, jstring cameraId)
{
    AndroidCallbackScope callback;
    if (!callback) return -2;
    if (!buffer) return -2;
    AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, buffer);
    if (!ahb) return -2;
	obs_mobile::VideoFrameMetadata frame{};
	frame.width = uint32_t(std::max(jint(0), width));
	frame.height = uint32_t(std::max(jint(0), height));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.pixel_format = obs_mobile::VideoPixelFormat::OpaqueNative;
	frame.rotation_degrees = uint16_t(((rotation % 360) + 360) % 360);
	frame.mirrored = mirror == JNI_TRUE;
	return push_ahb_capture_frame(0, ahb, frame, allowAsync == JNI_TRUE, camera_jni_string(env, cameraId));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_cameraSurfaceTextureFrame(JNIEnv *env, jclass, jobject stObj,
    jint width, jint height, jlong timestamp, jint rotation, jboolean mirror, jboolean render, jstring cameraId)
{
    AndroidCallbackScope callback;
    if (!callback) return JNI_FALSE;
    if (!stObj || width <= 0 || height <= 0 || width > 4096 || height > 4096) return JNI_FALSE;

    const int rot_deg = ((rotation % 360) + 360) % 360;
    const bool mirrored = mirror == JNI_TRUE;
    const bool should_render = render == JNI_TRUE;
    const auto id = camera_jni_string(env, cameraId);

    std::vector<std::pair<obs_source_t *, int>> to_autofit;
    std::shared_ptr<GpuCaptureState> hold;
    GpuCaptureState *target_gpu = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[0];
        if (capture.active_sources.empty() && !capture.source) return JNI_FALSE;
        if (!id.empty()) {
            const auto feed = camera_feeds.find(id);
            if (feed == camera_feeds.end()) return JNI_FALSE;
            hold = feed->second;
            target_gpu = hold.get();
            if (should_render) {
                capture.width = width;
                capture.height = height;
            }
        } else {
            if (camera_routing_active.load(std::memory_order_relaxed)) return JNI_FALSE;
            target_gpu = &capture.gpu;
            if (should_render) {
                fit(capture, 0, width, height, rot_deg, mirrored);
            }
        }
        if (should_render) {
            const bool quarter_turn = swaps_image_dimensions(rot_deg);
            for (SourceInstance *inst : capture.active_instances) {
                if (!inst || !inst->auto_fit || !inst->source || (hold && inst->camera_feed != hold)) continue;
                const bool rotated_dim = (inst->kind == 0) && quarter_turn && inst->follow_camera_orientation.load(std::memory_order_relaxed);
                const int eff_w = rotated_dim ? height : width;
                const int eff_h = rotated_dim ? width : height;
                if (inst->last_fit_w != eff_w || inst->last_fit_h != eff_h) {
                    inst->last_fit_w = eff_w;
                    inst->last_fit_h = eff_h;
                    obs_source_t *ref = obs_source_get_ref(inst->source);
                    if (ref) to_autofit.emplace_back(ref, inst->fit_mode);
                }
            }
            capture.frames++;
            capture.timestamp = uint64_t(timestamp);
        }
    }

    bool ok = false;
    if (target_gpu && obs_initialized()) {
        obs_enter_graphics();
        auto &gpu = *target_gpu;
        EGLContext cur_ctx = eglGetCurrentContext();
        if (cur_ctx != EGL_NO_CONTEXT && g_st_jni.init(env, stObj)) {
            bool attached = gpu.attached_st && env->IsSameObject(gpu.attached_st, stObj) && gpu.attached_ctx == cur_ctx && gpu.st_oes_tex != 0;
            if (!attached) {
                if (gpu.attached_st) {
                    gpu.detach_surface_texture_gl(env, gpu.attached_st);
                }
                if (!gpu.st_oes_tex) {
                    glGenTextures(1, &gpu.st_oes_tex);
                }
                if (gpu.st_oes_tex) {
                    env->CallVoidMethod(stObj, g_st_jni.attach, jint(gpu.st_oes_tex));
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        glDeleteTextures(1, &gpu.st_oes_tex);
                        gpu.st_oes_tex = 0;
                        blog(LOG_WARNING, "[android-gpu-capture] SurfaceTexture.attachToGLContext failed for camera=%s", id.c_str());
                    } else {
                        gpu.attached_st = env->NewGlobalRef(stObj);
                        gpu.attached_ctx = cur_ctx;
                        gpu.logged_st_active = false;
                        attached = gpu.attached_st != nullptr;
                    }
                }
            }
            if (attached) {
                env->CallVoidMethod(stObj, g_st_jni.update);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    blog(LOG_WARNING, "[android-gpu-capture] SurfaceTexture.updateTexImage failed for camera=%s", id.c_str());
                } else if (!should_render) {
                    ok = true;
                } else {
                    float mtx[16] = {
                        1.f, 0.f, 0.f, 0.f,
                        0.f, -1.f, 0.f, 0.f,
                        0.f, 0.f, 1.f, 0.f,
                        0.f, 1.f, 0.f, 1.f
                    };
                    if (!gpu.st_mtx_arr) {
                        jfloatArray localArr = env->NewFloatArray(16);
                        if (localArr) {
                            gpu.st_mtx_arr = static_cast<jfloatArray>(env->NewGlobalRef(localArr));
                            env->DeleteLocalRef(localArr);
                        }
                    }
                    if (gpu.st_mtx_arr) {
                        env->CallVoidMethod(stObj, g_st_jni.get_matrix, gpu.st_mtx_arr);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        } else {
                            env->GetFloatArrayRegion(gpu.st_mtx_arr, 0, 16, mtx);
                        }
                    }
                    const auto fix = static_cast<AndroidOesColorFix>(
                        std::clamp(gpu.camera_color_fix.load(std::memory_order_relaxed), 0, 2));
                    ok = gpu.blit_external_tex(gpu.st_oes_tex, uint32_t(width), uint32_t(height), mtx, fix);
                    if (ok) {
                        glFlush();
                        if (!gpu.logged_st_active) {
                            gpu.logged_st_active = true;
                            blog(LOG_INFO,
                                 "[android-gpu-capture] Zero-copy SurfaceTexture camera frame rendered (%dx%d) mtx=[%.3f,%.3f,%.3f,%.3f | %.3f,%.3f]",
                                 width, height, mtx[0], mtx[5], mtx[12], mtx[13], mtx[1], mtx[4]);
                        }
                        gpu.camera_rotation.store(rot_deg, std::memory_order_relaxed);
                        gpu.camera_mirror.store(mirrored, std::memory_order_relaxed);
                        gpu.reported_w.store(uint32_t(width), std::memory_order_relaxed);
                        gpu.reported_h.store(uint32_t(height), std::memory_order_relaxed);
                    }
                }
            }
        }
        obs_leave_graphics();
    }
    for (auto &item : to_autofit) {
        apply_auto_fit_to_source(item.first, item.second);
        obs_source_release(item.first);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_cameraSurfaceTextureRelease(JNIEnv *env, jclass, jobject stObj, jstring cameraId)
{
    AndroidCallbackScope callback;
    if (!callback || !stObj || !obs_initialized()) return;
    const auto id = camera_jni_string(env, cameraId);
    std::shared_ptr<GpuCaptureState> hold;
    GpuCaptureState *target_gpu = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        if (!id.empty()) {
            const auto feed = camera_feeds.find(id);
            if (feed != camera_feeds.end()) {
                hold = feed->second;
                target_gpu = hold.get();
            }
        } else {
            target_gpu = &captures[0].gpu;
        }
    }
    if (target_gpu) {
        obs_enter_graphics();
        target_gpu->detach_surface_texture_gl(env, stObj);
        obs_leave_graphics();
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_screenHardwareBuffer(JNIEnv *env, jclass, jobject buffer,
    jint width, jint height, jlong timestamp, jboolean allowAsync)
{
    AndroidCallbackScope callback;
    if (!callback) return -2;
    if (!buffer) return -2;
    AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, buffer);
    if (!ahb) return -2;
	obs_mobile::VideoFrameMetadata frame{};
	frame.width = uint32_t(std::max(jint(0), width));
	frame.height = uint32_t(std::max(jint(0), height));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.pixel_format = obs_mobile::VideoPixelFormat::OpaqueNative;
	return push_ahb_capture_frame(2, ahb, frame, allowAsync == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_cameraFrame(JNIEnv *env, jclass, jobject y, jobject u, jobject v,
    jint y_stride, jint u_stride, jint v_stride, jint u_pixel_stride, jint v_pixel_stride,
    jint width, jint height, jlong timestamp, jint rotation, jboolean mirror, jboolean full_range, jboolean rec709, jstring cameraId)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
	obs_mobile::VideoFrameMetadata frame{};
	frame.width = uint32_t(std::max(jint(0), width));
	frame.height = uint32_t(std::max(jint(0), height));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.pixel_format = obs_mobile::VideoPixelFormat::YUV420P;
	frame.range = full_range == JNI_TRUE ? obs_mobile::ColorRange::Full : obs_mobile::ColorRange::Limited;
	frame.matrix = rec709 == JNI_TRUE ? obs_mobile::ColorMatrix::BT709 : obs_mobile::ColorMatrix::BT601;
	frame.rotation_degrees = uint16_t(((rotation % 360) + 360) % 360);
	frame.mirrored = mirror == JNI_TRUE;
    if (width <= 0 || height <= 0 || width > 4096 || height > 4096 || width % 2 || height % 2) return;
    uint8_t *planes[] = {static_cast<uint8_t *>(env->GetDirectBufferAddress(y)), static_cast<uint8_t *>(env->GetDirectBufferAddress(u)), static_cast<uint8_t *>(env->GetDirectBufferAddress(v))};
    jlong capacities[] = {env->GetDirectBufferCapacity(y), env->GetDirectBufferCapacity(u), env->GetDirectBufferCapacity(v)};
    int strides[] = {y_stride, u_stride, v_stride}, pixel_strides[] = {1, u_pixel_stride, v_pixel_stride};
    if (!planes[0] || !planes[1] || !planes[2] || strides[0] < width || strides[1] <= 0 || strides[2] <= 0 ||
        pixel_strides[1] <= 0 || pixel_strides[2] <= 0) return;

    std::vector<std::pair<obs_source_t *, int>> to_autofit;
    const auto id = camera_jni_string(env, cameraId);
    std::shared_ptr<GpuCaptureState> hold;
    GpuCaptureState *target_gpu = nullptr;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[0];
        if (capture.active_sources.empty() && !capture.source) return;
        if (!id.empty()) {
            const auto feed = camera_feeds.find(id);
            if (feed == camera_feeds.end()) return;
            hold = feed->second;
            target_gpu = hold.get();
            capture.width = width;
            capture.height = height;
        } else {
            if (camera_routing_active.load(std::memory_order_relaxed)) return;
            target_gpu = &capture.gpu;
            fit(capture, 0, width, height, frame.rotation_degrees, frame.mirrored);
        }
        const bool quarter_turn = swaps_image_dimensions(rotation);
        for (SourceInstance *inst : capture.active_instances) {
            if (!inst || !inst->auto_fit || !inst->source || (hold && inst->camera_feed != hold)) continue;
            const bool rotated_dim = (inst->kind == 0) && quarter_turn && inst->follow_camera_orientation.load(std::memory_order_relaxed);
            const int eff_w = rotated_dim ? height : width;
            const int eff_h = rotated_dim ? width : height;
            if (inst->last_fit_w != eff_w || inst->last_fit_h != eff_h) {
                inst->last_fit_w = eff_w;
                inst->last_fit_h = eff_h;
                obs_source_t *ref = obs_source_get_ref(inst->source);
                if (ref) to_autofit.emplace_back(ref, inst->fit_mode);
            }
        }
        capture.frames++; capture.timestamp = frame.presentation_time_ns;
    }

    if (target_gpu &&
        int64_t(height - 1) * strides[0] + width <= capacities[0] &&
        int64_t(height / 2 - 1) * strides[1] + int64_t(width / 2 - 1) * pixel_strides[1] < capacities[1] &&
        int64_t(height / 2 - 1) * strides[2] + int64_t(width / 2 - 1) * pixel_strides[2] < capacities[2]) {
        auto rgba = acquire_cpu_rgba(*target_gpu, size_t(width) * size_t(height) * 4);
        const unsigned flags = (full_range ? 1u : 0u) | (rec709 ? 2u : 0u);
        const int color_fix = std::clamp(target_gpu->camera_color_fix.load(std::memory_order_relaxed), 0, 2);
        const int u_idx = (color_fix == 2) ? 2 : 1;
        const int v_idx = (color_fix == 2) ? 1 : 2;
        for (int row = 0; row < height; ++row) {
            const uint8_t *yp = planes[0] + size_t(row) * strides[0];
            const uint8_t *up = planes[u_idx] + size_t(row / 2) * strides[u_idx];
            const uint8_t *vp = planes[v_idx] + size_t(row / 2) * strides[v_idx];
            uint8_t *dst = rgba.data() + size_t(row) * width * 4;
            android_camera_rgba(dst, yp, up, vp, width, pixel_strides[u_idx], pixel_strides[v_idx], flags);
            if (color_fix == 1) {
                for (int col = 0; col < width; ++col) {
                    std::swap(dst[col * 4 + 0], dst[col * 4 + 2]);
                }
            }
        }
        auto &gpu = *target_gpu;
        queue_cpu_rgba(gpu, rgba, width, height);
        gpu.camera_rotation.store(frame.rotation_degrees, std::memory_order_relaxed);
        gpu.camera_mirror.store(frame.mirrored, std::memory_order_relaxed);
        gpu.reported_w.store(uint32_t(width), std::memory_order_relaxed);
        gpu.reported_h.store(uint32_t(height), std::memory_order_relaxed);
    }
    for (auto &item : to_autofit) {
        apply_auto_fit_to_source(item.first, item.second);
        obs_source_release(item.first);
    }
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_screenFrame(JNIEnv *env, jclass, jobject rgba, jint stride, jint width, jint height, jlong timestamp)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
	obs_mobile::VideoFrameMetadata frame{};
	frame.width = uint32_t(std::max(jint(0), width));
	frame.height = uint32_t(std::max(jint(0), height));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.pixel_format = obs_mobile::VideoPixelFormat::RGBA8888;
    if (width <= 0 || height <= 0 || stride < width * 4) return;
    auto *pixels = static_cast<uint8_t *>(env->GetDirectBufferAddress(rgba));
    if (!pixels || int64_t(height - 1) * stride + int64_t(width) * 4 > env->GetDirectBufferCapacity(rgba)) return;

    std::vector<std::pair<obs_source_t *, int>> to_autofit;
    bool has_consumers = false;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[2];
        if (capture.active_sources.empty() && !capture.source) return;
        has_consumers = true;
        fit(capture, 2, width, height, 0, false);
        for (SourceInstance *inst : capture.active_instances) {
            if (inst && inst->auto_fit && inst->source &&
                (inst->last_fit_w != width || inst->last_fit_h != height)) {
                inst->last_fit_w = width;
                inst->last_fit_h = height;
                obs_source_t *ref = obs_source_get_ref(inst->source);
                if (ref) to_autofit.emplace_back(ref, inst->fit_mode);
            }
        }
        capture.frames++; capture.timestamp = frame.presentation_time_ns;
    }
    if (has_consumers) {
        auto packed = acquire_cpu_rgba(captures[2].gpu, size_t(width) * size_t(height) * 4);
        for (int row = 0; row < height; ++row) {
            std::memcpy(packed.data() + size_t(row) * width * 4, pixels + size_t(row) * stride, size_t(width) * 4);
        }
        auto &gpu = captures[2].gpu;
        queue_cpu_rgba(gpu, packed, width, height);
        gpu.reported_w.store(uint32_t(width), std::memory_order_relaxed);
        gpu.reported_h.store(uint32_t(height), std::memory_order_relaxed);
    }
    for (auto &item : to_autofit) {
        apply_auto_fit_to_source(item.first, item.second);
        obs_source_release(item.first);
    }
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_audioFrame(JNIEnv *env, jclass, jint kind, jobject pcm, jint bytes, jint channels, jint sample_rate, jlong timestamp)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
    if (kind != 1 && kind != 3) return;
    if (bytes <= 0 || channels < 1 || channels > 2 || bytes % (2 * channels)) return;
	obs_mobile::AudioFrameMetadata frame{};
	frame.sample_rate = sample_rate > 0 ? uint32_t(sample_rate) : 48000;
	frame.channels = uint32_t(channels);
	frame.frames_per_channel = uint32_t(bytes / (2 * channels));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.sample_format = obs_mobile::AudioSampleFormat::Signed16;
    const auto *samples = static_cast<const int16_t *>(env->GetDirectBufferAddress(pcm));
    if (!samples || bytes > env->GetDirectBufferCapacity(pcm)) return;
    obs_source_audio audio{};
    audio.data[0] = reinterpret_cast<const uint8_t *>(samples);
    audio.frames = frame.frames_per_channel; audio.samples_per_sec = frame.sample_rate;
    audio.format = AUDIO_FORMAT_16BIT; audio.speakers = channels == 1 ? SPEAKERS_MONO : SPEAKERS_STEREO;
    audio.timestamp = frame.presentation_time_ns;

    const int total_samples = bytes / 2;
    const bool need_rms = (kind == 1) && android_vtuber_has_active();
    const auto levels = android_audio_levels(samples, total_samples, need_rms);
    if (need_rms) {
        const float rms = total_samples > 0 ? float(std::sqrt(levels.energy / total_samples)) : 0.0f;
        g_mic_rms_level.store(rms, std::memory_order_relaxed);
    }
    const float peak = float(levels.peak) * (1.0f / 32768.0f);

    std::vector<obs_source_t *> targets;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[kind];
        if (kind == 3) {
            bool delivered_to_visible_screen = false;
            for (SourceInstance *inst : captures[2].active_instances) {
                if (inst && inst->source && inst->capture_audio && inst->enabled && inst->visible) {
                    obs_source_t *ref = obs_source_get_ref(inst->source);
                    if (ref) {
                        targets.push_back(ref);
                        delivered_to_visible_screen = true;
                    }
                }
            }
            if (!delivered_to_visible_screen) {
                for (SourceInstance *inst : capture.active_instances) {
                    if (inst && inst->source && inst->enabled) {
                        obs_source_t *ref = obs_source_get_ref(inst->source);
                        if (ref) targets.push_back(ref);
                    }
                }
                if (targets.empty() && capture.active_instances.empty()) {
                    for (obs_source_t *src : capture.active_sources) {
                        if (src) {
                            obs_source_t *ref = obs_source_get_ref(src);
                            if (ref) targets.push_back(ref);
                        }
                    }
                }
            }
        } else {
            for (obs_source_t *src : capture.active_sources) {
                if (src) {
                    obs_source_t *ref = obs_source_get_ref(src);
                    if (ref) targets.push_back(ref);
                }
            }
        }
        capture.peak = peak; capture.frames += audio.frames; capture.timestamp = audio.timestamp;
    }
    for (obs_source_t *src : targets) {
        obs_source_output_audio(src, &audio);
        obs_source_release(src);
    }
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_audioFrameForDevice(
    JNIEnv *env, jclass, jstring jDeviceSpec, jobject pcm, jint bytes, jint channels, jint sample_rate, jlong timestamp)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
    if (bytes <= 0 || channels < 1 || channels > 2 || bytes % (2 * channels)) return;
	obs_mobile::AudioFrameMetadata frame{};
	frame.sample_rate = sample_rate > 0 ? uint32_t(sample_rate) : 48000;
	frame.channels = uint32_t(channels);
	frame.frames_per_channel = uint32_t(bytes / (2 * channels));
	frame.presentation_time_ns = uint64_t(timestamp);
	frame.sample_format = obs_mobile::AudioSampleFormat::Signed16;
    const auto *samples = static_cast<const int16_t *>(env->GetDirectBufferAddress(pcm));
    if (!samples || bytes > env->GetDirectBufferCapacity(pcm)) return;

    std::string spec = "default";
    if (jDeviceSpec) {
        const char *utf = env->GetStringUTFChars(jDeviceSpec, nullptr);
        if (utf) {
            if (*utf) spec = utf;
            env->ReleaseStringUTFChars(jDeviceSpec, utf);
        }
    }

    obs_source_audio audio{};
    audio.data[0] = reinterpret_cast<const uint8_t *>(samples);
    audio.frames = frame.frames_per_channel;
    audio.samples_per_sec = frame.sample_rate;
    audio.format = AUDIO_FORMAT_16BIT;
    audio.speakers = channels == 1 ? SPEAKERS_MONO : SPEAKERS_STEREO;
    audio.timestamp = frame.presentation_time_ns;

    const int total_samples = bytes / 2;
    const bool need_rms = android_vtuber_has_active();
    const auto levels = android_audio_levels(samples, total_samples, need_rms);
    if (need_rms) {
        const float rms = total_samples > 0 ? float(std::sqrt(levels.energy / total_samples)) : 0.0f;
        g_mic_rms_level.store(rms, std::memory_order_relaxed);
    }
    const float peak = float(levels.peak) * (1.0f / 32768.0f);

    std::vector<obs_source_t *> targets;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        auto &capture = captures[1];
        for (SourceInstance *inst : capture.active_instances) {
            if (!inst || !inst->source || !inst->enabled) continue;
            const std::string instSpec = inst->device_id.empty() ? "default" : inst->device_id;
            if (instSpec == spec) {
                obs_source_t *ref = obs_source_get_ref(inst->source);
                if (ref) targets.push_back(ref);
            }
        }
        if (targets.empty() && capture.active_instances.empty()) {
            // Fallback for headless/test capture without SourceInstance
            for (obs_source_t *src : capture.active_sources) {
                if (src) {
                    obs_source_t *ref = obs_source_get_ref(src);
                    if (ref) targets.push_back(ref);
                }
            }
        }
        capture.peak = peak;
        capture.frames += audio.frames;
        capture.timestamp = audio.timestamp;
    }
    for (obs_source_t *src : targets) {
        obs_source_output_audio(src, &audio);
        obs_source_release(src);
    }
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_captureGain(JNIEnv *, jclass, jint kind, jfloat gain, jboolean mute)
{
    AndroidCallbackScope callback;
    if (!callback) return ;
    if (kind < 0 || kind >= kNumCaptureKinds) return;
    std::vector<obs_source_t *> targets;
    {
        std::lock_guard<std::mutex> guard(source_mutex);
        for (obs_source_t *src : captures[kind].active_sources) {
            if (src) {
                obs_source_t *ref = obs_source_get_ref(src);
                if (ref) targets.push_back(ref);
            }
        }
    }
    for (obs_source_t *src : targets) {
        obs_source_set_volume(src, std::clamp(gain, 0.0f, 2.0f));
        obs_source_set_muted(src, mute);
        obs_source_release(src);
    }
}
