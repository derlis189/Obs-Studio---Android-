#include "android-session-gate.h"
// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <android/native_window_jni.h>
#include <obs.h>
#include <obs-module.h>
#include <util/platform.h>
#include "android-vst2-filter.h"
#include "android-voice-modulator-filter.h"
#include "android-sources.h"
#include "android-encoders.h"
#include "android-hw-video.h"
#include "android-browser.h"
#include "android-ndi.h"
#include "android-multistream.h"
#include "android-iso-replay.h"
#include "android-vtuber.h"
#include "android-graphics.h"
#include "android-srt.h"
#include "android-rist.h"
#include "android-ptp.h"
#include "android-move-transition.h"
#include "android-frame-style-filter.h"
#include "android-bg-removal-filter.h"
#include "android-vmix-color-filter.h"
#include "android-freeze-filter.h"
#include "android-shader-filter.h"
#include "android-audio-monitor.h"
#include "android-vocal-filter.h"
#include "android-scene-warmup.h"
#include <GLES3/gl3.h>
#include <util/platform-android.h>
#include <util/android-live.h>
#include <util/source-profiler.h>
#include <nlohmann/json.hpp>
#include <malloc.h>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <dlfcn.h>
#include <vector>

static std::atomic<bool (*)(void)> g_android_back_handler{nullptr};
static std::mutex g_text_host_mutex;
static JavaVM *g_activity_jvm = nullptr;
static jclass g_activity_class = nullptr;
static jmethodID g_open_text_method = nullptr;
static jmethodID g_resolve_uri_method = nullptr;
static jmethodID g_default_rec_path_method = nullptr;
static jmethodID g_pick_dir_method = nullptr;
static jmethodID g_rec_finished_method = nullptr;
static jmethodID g_record_fd_method = nullptr;
static int open_recording_fd(const char *path);
static jmethodID g_install_plugin_method = nullptr;
static jmethodID g_open_web_remote_method = nullptr;
static jmethodID g_open_graphics_panel_method = nullptr;
static jmethodID g_toggle_floating_method = nullptr;
static jmethodID g_open_floating_chat_method = nullptr;
static jmethodID g_list_srt_urls_method = nullptr;
static jmethodID g_broadcast_keepalive_method = nullptr;
static jmethodID g_device_health_method = nullptr;
static jmethodID g_hw_profile_method = nullptr;
static jmethodID g_zip_dir_method = nullptr;
static jmethodID g_unzip_dir_method = nullptr;
static jmethodID g_list_ext_displays_method = nullptr;
static jmethodID g_start_ext_display_method = nullptr;
static jmethodID g_stop_ext_display_method = nullptr;
static jmethodID g_open_wifi_display_method = nullptr;
static jmethodID g_ptz_get_state_method = nullptr;
static jmethodID g_ptz_execute_method = nullptr;
static jmethodID g_show_qr_method = nullptr;
static jmethodID g_share_text_method = nullptr;
static jmethodID g_pc_remote_connected_method = nullptr;
static jmethodID g_pc_remote_call_method = nullptr;
static jmethodID g_pc_remote_shot_bytes_method = nullptr;

static std::mutex g_ext_display_mutex;
static obs_display_t *g_ext_display = nullptr;
static ANativeWindow *g_ext_window = nullptr;
static obs_display_t *g_flutter_display = nullptr;
static ANativeWindow *g_flutter_window = nullptr;
static obs_display_t *g_pip_display = nullptr;
static ANativeWindow *g_pip_window = nullptr;
static jmethodID g_open_pip_method = nullptr;
static std::atomic<int> g_pip_mode{0};
static obs_weak_source_t *g_pip_cam_weak = nullptr;
static uint64_t g_pip_cam_probe_ns = 0;
static void detach_pip_preview_locked();
static std::atomic<bool> g_shutdown_prepared{false};
static std::atomic<int> g_thermal_tier{0};

namespace {
struct MobileTimings {
    nlohmann::json rows = nlohmann::json::array();
    void add(obs_source_t *source, const char *parent) {
        profiler_result_t p{};
        if (!source_profiler_fill_result(source, &p)) return;
        const char *name = obs_source_get_name(source);
        rows.push_back({{"name", name ? name : ""}, {"parent", parent ? parent : ""},
            {"tickMs", p.tick_avg / 1e6}, {"renderMs", p.render_sum / 1e6},
            {"maxMs", p.render_max / 1e6}, {"inputFps", p.async_input},
            {"visible", obs_source_showing(source)}});
    }
};
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_sourceTimings(JNIEnv *env, jclass, jboolean enabled)
{
    AndroidCallbackScope callback;
    if (!callback || !obs_initialized()) return env->NewStringUTF("[]");
    // CPU-side elapsed time only. Avoid synchronous GPU queries on GLES.
    source_profiler_enable(enabled);
    if (!enabled) return env->NewStringUTF("[]");
    MobileTimings sample;
    // Drop libobs's global sources mutex before acquiring any filter locks.
    std::vector<obs_source_t *> inputs;
    obs_enum_sources([](void *ctx, obs_source_t *source) {
        if (auto *ref = obs_source_get_ref(source))
            static_cast<std::vector<obs_source_t *> *>(ctx)->push_back(ref);
        return true;
    }, &inputs);
    for (auto *source : inputs) {
        sample.add(source, nullptr);
        obs_source_enum_filters(source, [](obs_source_t *parent, obs_source_t *filter, void *data) {
            static_cast<MobileTimings *>(data)->add(filter, obs_source_get_name(parent));
        }, &sample);
        obs_source_release(source);
    }
    auto json = sample.rows.dump(-1, ' ', true, nlohmann::json::error_handler_t::replace);
    return env->NewStringUTF(json.c_str());
}

static void detach_external_display_locked();
static void detach_flutter_preview_locked();
extern "C" void obs_android_vtuber_set_framing(const char *framing);
namespace { void detach_program_snapshot_now(); }

extern "C" __attribute__((visibility("default"))) int obs_android_get_thermal_tier()
{
    return g_thermal_tier.load(std::memory_order_acquire);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setThermalTier(JNIEnv *, jclass, jint tier)
{
    g_thermal_tier.store(tier < 0 ? 0 : (tier > 3 ? 3 : int(tier)), std::memory_order_release);
    obs_android_set_performance_thermal_tier(g_thermal_tier.load());
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_trimMemory(JNIEnv *, jclass, jint level)
{
    if (level >= 15) { // TRIM_MEMORY_RUNNING_CRITICAL or higher
        obs_android_replay_set_budget_mb(32);
    } else if (level >= 10) { // TRIM_MEMORY_RUNNING_LOW
        obs_android_replay_set_budget_mb(64);
    }
#if defined(M_PURGE_ALL)
    if (level >= 15) { // TRIM_MEMORY_RUNNING_CRITICAL or higher
        mallopt(M_PURGE_ALL, 0);
        return;
    }
#endif
#if defined(M_PURGE)
    (void)level;
    mallopt(M_PURGE, 0);
#else
    (void)level;
#endif
}

namespace {
std::string session_j2s(JNIEnv *env, jstring s)
{
    if (!s) return "";
    const char *utf = env->GetStringUTFChars(s, nullptr);
    std::string out = utf ? utf : "";
    if (utf) env->ReleaseStringUTFChars(s, utf);
    return out;
}
} // namespace

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setReplayMemoryBudgetMb(JNIEnv *, jclass, jint mb)
{
    obs_android_replay_set_budget_mb(int(mb));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_replayStart(JNIEnv *env, jclass,
                                                  jstring source, jint maxSec, jint w, jint h, jint bitrateKbps)
{
    std::string s = session_j2s(env, source);
    return obs_android_replay_start(s.c_str(), int(maxSec), int(w), int(h), int(bitrateKbps)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_replayStop(JNIEnv *, jclass)
{
    obs_android_replay_stop();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_replaySaveClip(JNIEnv *env, jclass, jint seconds, jstring outPath)
{
    std::string p = session_j2s(env, outPath);
    return obs_android_replay_save_clip(int(seconds), p.c_str()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_replayGetStats(JNIEnv *env, jclass)
{
    char buf[4096]{};
    obs_android_replay_get_stats(buf, sizeof(buf));
    return env->NewStringUTF(buf[0] ? buf : "{\"active\":false}");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_isoStart(JNIEnv *env, jclass, jstring configJson)
{
    std::string c = session_j2s(env, configJson);
    return obs_android_iso_start(c.c_str()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_isoStop(JNIEnv *, jclass)
{
    obs_android_iso_stop();
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_isoGetStats(JNIEnv *env, jclass)
{
    char buf[8192]{};
    obs_android_iso_get_stats(buf, sizeof(buf));
    return env->NewStringUTF(buf[0] ? buf : "{\"active\":false}");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_srtOutputStart(JNIEnv *env, jclass,
                                                     jstring mode, jstring host, jint port, jint latencyMs,
                                                     jstring streamId, jstring passphrase, jint bitrateKbps)
{
    std::string m = session_j2s(env, mode);
    std::string h = session_j2s(env, host);
    std::string sid = session_j2s(env, streamId);
    std::string pass = session_j2s(env, passphrase);
    return obs_android_srt_output_start(m.c_str(), h.c_str(), int(port), int(latencyMs),
                                        sid.c_str(), pass.c_str(), int(bitrateKbps)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_srtOutputStop(JNIEnv *, jclass)
{
    obs_android_srt_output_stop();
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_srtOutputStatus(JNIEnv *env, jclass)
{
    char buf[4096]{};
    obs_android_srt_output_status(buf, sizeof(buf));
    return env->NewStringUTF(buf[0] ? buf : "{\"active\":false}");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_ndiOutputStart(JNIEnv *env, jclass, jstring name)
{
    std::string n = session_j2s(env, name);
    return obs_android_ndi_output_start(n.c_str()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_ndiOutputStop(JNIEnv *, jclass)
{
    obs_android_ndi_output_stop();
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_ndiOutputStatus(JNIEnv *env, jclass)
{
    char buf[4096]{};
    obs_android_ndi_output_status(buf, sizeof(buf));
    return env->NewStringUTF(buf[0] ? buf : "{\"active\":false}");
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setPerformanceHintsEnabled(JNIEnv *, jclass, jboolean enabled)
{
    obs_android_set_performance_hints_enabled(enabled != JNI_FALSE);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_getPerformanceHintsStats(JNIEnv *env, jclass)
{
    char json[1024] = {};
    return env->NewStringUTF(obs_android_get_performance_hints_stats(json, sizeof(json)) ? json : "{}");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_hasActiveVideoOutputs(JNIEnv *, jclass)
{
    return obs_initialized() && (obs_video_active() || obs_android_program_display_active()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setAppForeground(JNIEnv *, jclass, jboolean foreground)
{
    obs_android_set_app_foreground(foreground != JNI_FALSE);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_reopenSession(JNIEnv *, jclass)
{
    android_session_reopen();
    android_iso_replay_resume();
    g_shutdown_prepared.store(false, std::memory_order_release);
}

extern "C" __attribute__((visibility("default"))) void obs_android_prepare_shutdown()
{
    if (g_shutdown_prepared.exchange(true, std::memory_order_acq_rel)) return;
    android_scene_warmup_stop();
    android_session_close();
    detach_program_snapshot_now();
    {
        std::lock_guard<std::mutex> lock(g_ext_display_mutex);
        detach_external_display_locked();
        detach_flutter_preview_locked();
        detach_pip_preview_locked();
    }
    blog(LOG_INFO, "[android-session] Producer callbacks drained before OBS shutdown");
    using ProbeStopFn = void (*)();
    if (auto stop = reinterpret_cast<ProbeStopFn>(dlsym(RTLD_DEFAULT, "obs_android_performance_probe_shutdown"))) stop();
    android_multistream_shutdown();
    android_iso_replay_shutdown();
    android_srt_shutdown();
    android_rist_shutdown();
    android_ptp_shutdown();
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm;
        cls = g_activity_class;
    }
    if (!jvm || !cls) return;
    JNIEnv *env = nullptr;
    bool detach = false;
    if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        detach = true;
    }
    if (env) {
        jmethodID mid = env->GetStaticMethodID(cls, "onNativeShutdown", "()V");
        if (mid) env->CallStaticVoidMethod(cls, mid);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (detach) jvm->DetachCurrentThread();
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_quiesceCallbacks(JNIEnv *, jclass)
{
    android_session_close();
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setPreviewFpsLimit(JNIEnv *, jclass, jint fps)
{
    obs_android_set_preview_fps(fps);
}
static void (*g_text_result_cb)(int64_t, bool, const char *) = nullptr;
static void (*g_dir_result_cb)(int64_t, const char *) = nullptr;
static bool (*g_remote_state_cb)(char *, size_t) = nullptr;
static bool (*g_remote_action_cb)(const char *, char *, size_t) = nullptr;
static void (*g_save_state_cb)(void) = nullptr;
static bool (*g_ui_switch_cb)(void) = nullptr;

// Lazy Program snapshot capture (480x270 RGBA via libobs raw video callback)
namespace {
std::mutex g_prog_mutex;
std::mutex g_prog_detach_mutex;
std::vector<uint8_t> g_prog_rgba;
int g_prog_w = 0;
int g_prog_h = 0;
bool g_prog_attached = false;
int64_t g_prog_last_req_ms = 0;
constexpr int kProgSnapW = 480;
constexpr int kProgSnapH = 270;

int64_t now_ms_steady()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::atomic<bool> g_prog_detach_pending{false};
void on_program_raw_video(void *, struct video_data *frame);

void detach_program_snapshot_now()
{
    std::lock_guard<std::mutex> detach_lock(g_prog_detach_mutex);
    bool wasAttached = false;
    {
        std::lock_guard<std::mutex> lock(g_prog_mutex);
        wasAttached = g_prog_attached;
        g_prog_attached = false;
        g_prog_rgba.clear();
        g_prog_rgba.shrink_to_fit();
        g_prog_w = 0;
        g_prog_h = 0;
    }
    if (wasAttached && obs_initialized()) {
        obs_remove_raw_video_callback(on_program_raw_video, nullptr);
    }
    g_prog_detach_pending.store(false, std::memory_order_release);
}

void on_program_raw_video(void *, struct video_data *frame)
{
    AndroidCallbackScope callback;
    if (!callback) return;
    if (!frame || !frame->data[0]) return;
    bool idle = false;
    {
        std::lock_guard<std::mutex> lock(g_prog_mutex);
        const int64_t now_ms = now_ms_steady();
        if (now_ms - g_prog_last_req_ms > 2500) {
            idle = true;
        } else {
            const int row_bytes = kProgSnapW * 4;
            const uint32_t stride = frame->linesize[0];
            if (stride < uint32_t(row_bytes)) return;
            if (int(g_prog_rgba.size()) != row_bytes * kProgSnapH) {
                g_prog_rgba.resize(size_t(row_bytes) * kProgSnapH);
            }
            for (int y = 0; y < kProgSnapH; ++y) {
                std::memcpy(g_prog_rgba.data() + size_t(y) * row_bytes,
                            frame->data[0] + size_t(y) * stride,
                            size_t(row_bytes));
            }
            g_prog_w = kProgSnapW;
            g_prog_h = kProgSnapH;
        }
    }
    if (idle) {
        bool expected = false;
        if (g_prog_detach_pending.compare_exchange_strong(expected, true)) {
            std::thread([]() {
                AndroidCallbackScope callback;
                if (callback) detach_program_snapshot_now();
                else g_prog_detach_pending.store(false, std::memory_order_release);
            }).detach();
        }
    }
}

void ensure_program_snapshot_attached()
{
    if (!obs_initialized()) return;
    std::lock_guard<std::mutex> detach_lock(g_prog_detach_mutex);
    std::lock_guard<std::mutex> lock(g_prog_mutex);
    g_prog_last_req_ms = now_ms_steady();
    if (!g_prog_attached) {
        video_scale_info vsi{};
        vsi.format = VIDEO_FORMAT_RGBA;
        vsi.width = kProgSnapW;
        vsi.height = kProgSnapH;
        vsi.range = VIDEO_RANGE_FULL;
        vsi.colorspace = VIDEO_CS_709;
        // Skip before libobs scales to RGBA. Avoid a second time gate in the callback.
        const uint64_t interval = obs_get_frame_interval_ns();
        const uint32_t divisor = interval ? uint32_t(std::max<uint64_t>(1, (160000000ULL + interval / 2) / interval)) : 1;
        obs_add_raw_video_callback2(&vsi, divisor, on_program_raw_video, nullptr);
        g_prog_attached = true;
    }
}
} // namespace

static bool call_activity_string_method(jmethodID mid, const char *arg, char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm;
        cls = g_activity_class;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false;
        detach = true;
    } else if (status != JNI_OK) {
        return false;
    }
    jstring jArg = arg ? env->NewStringUTF(arg) : nullptr;
    jstring jRes = nullptr;
    if (arg) {
        jRes = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jArg));
    } else {
        jRes = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    }
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jRes) {
        const char *utf = env->GetStringUTFChars(jRes, nullptr);
        if (utf && *utf) {
            std::snprintf(out_buf, out_cap, "%s", utf);
            ok = true;
        }
        if (utf) env->ReleaseStringUTFChars(jRes, utf);
        env->DeleteLocalRef(jRes);
    }
    if (jArg) env->DeleteLocalRef(jArg);
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_resolve_content_uri(
    const char *uri, char *out_buf, size_t out_cap)
{
    if (!uri) return false;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        mid = g_resolve_uri_method;
    }
    return call_activity_string_method(mid, uri, out_buf, out_cap);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_get_default_recording_path(
    char *out_buf, size_t out_cap)
{
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        mid = g_default_rec_path_method;
    }
    return call_activity_string_method(mid, nullptr, out_buf, out_cap);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_install_plugin(
    const char *file_path, char *out_buf, size_t out_cap)
{
    if (!file_path) return false;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        mid = g_install_plugin_method;
    }
    return call_activity_string_method(mid, file_path, out_buf, out_cap);
}

extern "C" __attribute__((visibility("default"))) void obs_android_on_recording_finished(const char *file_path)
{
    if (!file_path || !*file_path) return;
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm;
        cls = g_activity_class;
        mid = g_rec_finished_method;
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
    jstring jPath = env->NewStringUTF(file_path);
    env->CallStaticVoidMethod(cls, mid, jPath);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jPath);
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) bool obs_android_pick_directory(
    int64_t req_id, const char *title, const char *initial, void (*cb)(int64_t, const char *))
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        g_dir_result_cb = cb;
        jvm = g_activity_jvm;
        cls = g_activity_class;
        mid = g_pick_dir_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false;
        detach = true;
    } else if (status != JNI_OK) {
        return false;
    }
    jstring jTitle = env->NewStringUTF(title ? title : "Seleccionar carpeta");
    jstring jInit = env->NewStringUTF(initial ? initial : "");
    env->CallStaticVoidMethod(cls, mid, jlong(req_id), jTitle, jInit);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jTitle);
    env->DeleteLocalRef(jInit);
    if (detach) jvm->DetachCurrentThread();
    return true;
}

extern "C" __attribute__((visibility("default"))) void obs_android_register_back_handler(bool (*handler)(void))
{
    g_android_back_handler.store(handler);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_request_text_input(
    int64_t req_id, const char *title, const char *initial, bool is_password,
    void (*cb)(int64_t, bool, const char *))
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        g_text_result_cb = cb;
        jvm = g_activity_jvm;
        cls = g_activity_class;
        mid = g_open_text_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr;
    bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false;
        detach = true;
    } else if (status != JNI_OK) {
        return false;
    }
    jstring jTitle = env->NewStringUTF(title ? title : "Editar texto");
    jstring jInit = env->NewStringUTF(initial ? initial : "");
    env->CallStaticVoidMethod(cls, mid, jlong(req_id), jTitle, jInit, jboolean(is_password));
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jTitle);
    env->DeleteLocalRef(jInit);
    if (detach) jvm->DetachCurrentThread();
    return true;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_registerActivityHost(JNIEnv *env, jclass, jclass hostClass)
{
    std::lock_guard<std::mutex> lock(g_text_host_mutex);
    env->GetJavaVM(&g_activity_jvm);
    if (!g_activity_class) {
        g_activity_class = static_cast<jclass>(env->NewGlobalRef(hostClass));
    }
    g_open_text_method = env->GetStaticMethodID(
        g_activity_class, "openNativeTextInput", "(JLjava/lang/String;Ljava/lang/String;Z)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_open_text_method = nullptr;
    }
    g_resolve_uri_method = env->GetStaticMethodID(
        g_activity_class, "resolveContentUri", "(Ljava/lang/String;)Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_resolve_uri_method = nullptr;
    }
    g_default_rec_path_method = env->GetStaticMethodID(
        g_activity_class, "getDefaultRecordingPath", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_default_rec_path_method = nullptr;
    }
    g_pick_dir_method = env->GetStaticMethodID(
        g_activity_class, "pickDirectory", "(JLjava/lang/String;Ljava/lang/String;)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_pick_dir_method = nullptr;
    }
    g_record_fd_method = env->GetStaticMethodID(g_activity_class, "openRecordingFd", "(Ljava/lang/String;)I");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_record_fd_method = nullptr; }
    obs_android_set_recording_fd_handler(open_recording_fd);
    g_rec_finished_method = env->GetStaticMethodID(
        g_activity_class, "onRecordingFinished", "(Ljava/lang/String;)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_rec_finished_method = nullptr;
    }
    g_install_plugin_method = env->GetStaticMethodID(
        g_activity_class, "installPlugin", "(Ljava/lang/String;)Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_install_plugin_method = nullptr;
    }
    g_open_web_remote_method = env->GetStaticMethodID(g_activity_class, "openWebRemoteQr", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_open_web_remote_method = nullptr;
    }
    g_open_graphics_panel_method = env->GetStaticMethodID(g_activity_class, "openGraphicsPanel", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_open_graphics_panel_method = nullptr;
    }
    g_toggle_floating_method = env->GetStaticMethodID(g_activity_class, "toggleFloatingOverlay", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_toggle_floating_method = nullptr;
    }
    g_open_floating_chat_method = env->GetStaticMethodID(g_activity_class, "openFloatingChat", "()V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_open_floating_chat_method = nullptr;
    }
    g_open_pip_method = env->GetStaticMethodID(g_activity_class, "openPictureInPicture", "(I)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_open_pip_method = nullptr;
    }
    g_list_srt_urls_method = env->GetStaticMethodID(g_activity_class, "listLocalNetworkAddresses", "(II)Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_list_srt_urls_method = nullptr;
    }
    g_broadcast_keepalive_method = env->GetStaticMethodID(g_activity_class, "setBroadcastKeepalive", "(Z)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_broadcast_keepalive_method = nullptr;
    }
    g_device_health_method = env->GetStaticMethodID(g_activity_class, "getDeviceHealthJson", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_device_health_method = nullptr;
    }
    g_hw_profile_method = env->GetStaticMethodID(g_activity_class, "getDeviceHardwareProfileJson", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        g_hw_profile_method = nullptr;
    }
    g_zip_dir_method = env->GetStaticMethodID(g_activity_class, "zipDirectory", "(Ljava/lang/String;Ljava/lang/String;)Z");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_zip_dir_method = nullptr; }
    g_unzip_dir_method = env->GetStaticMethodID(g_activity_class, "unzipToDirectory", "(Ljava/lang/String;Ljava/lang/String;)Z");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_unzip_dir_method = nullptr; }
    g_list_ext_displays_method = env->GetStaticMethodID(g_activity_class, "listExternalDisplaysJson", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_list_ext_displays_method = nullptr; }
    g_start_ext_display_method = env->GetStaticMethodID(g_activity_class, "startExternalDisplay", "(I)Z");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_start_ext_display_method = nullptr; }
    g_stop_ext_display_method = env->GetStaticMethodID(g_activity_class, "stopExternalDisplay", "()V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_stop_ext_display_method = nullptr; }
    g_open_wifi_display_method = env->GetStaticMethodID(g_activity_class, "openWirelessDisplaySettings", "()V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_open_wifi_display_method = nullptr; }
    g_ptz_get_state_method = env->GetStaticMethodID(g_activity_class, "ptzGetStateJson", "()Ljava/lang/String;");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_ptz_get_state_method = nullptr; }
    g_ptz_execute_method = env->GetStaticMethodID(g_activity_class, "ptzExecuteJson", "(Ljava/lang/String;)Ljava/lang/String;");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_ptz_execute_method = nullptr; }
    g_show_qr_method = env->GetStaticMethodID(g_activity_class, "showQrDialog", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_show_qr_method = nullptr; }
    g_share_text_method = env->GetStaticMethodID(g_activity_class, "shareText", "(Ljava/lang/String;Ljava/lang/String;)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_share_text_method = nullptr; }
    g_pc_remote_connected_method = env->GetStaticMethodID(g_activity_class, "pcRemoteIsConnected", "()Z");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_pc_remote_connected_method = nullptr; }
    g_pc_remote_call_method = env->GetStaticMethodID(
        g_activity_class, "pcRemoteCall",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_pc_remote_call_method = nullptr; }
    g_pc_remote_shot_bytes_method = env->GetStaticMethodID(
        g_activity_class, "pcRemoteGetScreenshotBytes",
        "(Ljava/lang/String;III)[B");
    if (env->ExceptionCheck()) { env->ExceptionClear(); g_pc_remote_shot_bytes_method = nullptr; }
}

extern "C" __attribute__((visibility("default"))) bool obs_android_pc_remote_is_connected()
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_pc_remote_connected_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jboolean res = env->CallStaticBooleanMethod(cls, mid);
    if (env->ExceptionCheck()) { env->ExceptionClear(); res = JNI_FALSE; }
    if (detach) jvm->DetachCurrentThread();
    return res != JNI_FALSE;
}

extern "C" __attribute__((visibility("default"))) char *obs_android_pc_remote_call(
    const char *op, const char *a1, const char *a2, const char *a3)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_pc_remote_call_method;
    }
    if (!jvm || !cls || !mid) return strdup("{\"ok\":false,\"error\":\"Puente PC remoto no listo\"}");
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0)
            return strdup("{\"ok\":false,\"error\":\"JNI detach error\"}");
        detach = true;
    } else if (st != JNI_OK) {
        return strdup("{\"ok\":false,\"error\":\"JNI env error\"}");
    }
    jstring jOp = env->NewStringUTF(op ? op : "");
    jstring jA1 = env->NewStringUTF(a1 ? a1 : "");
    jstring jA2 = env->NewStringUTF(a2 ? a2 : "");
    jstring jA3 = env->NewStringUTF(a3 ? a3 : "");
    jstring jRes = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jOp, jA1, jA2, jA3));
    char *out = nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jRes) {
        const char *utf = env->GetStringUTFChars(jRes, nullptr);
        if (utf) {
            out = strdup(utf);
            env->ReleaseStringUTFChars(jRes, utf);
        }
        env->DeleteLocalRef(jRes);
    }
    if (jOp) env->DeleteLocalRef(jOp);
    if (jA1) env->DeleteLocalRef(jA1);
    if (jA2) env->DeleteLocalRef(jA2);
    if (jA3) env->DeleteLocalRef(jA3);
    if (detach) jvm->DetachCurrentThread();
    return out ? out : strdup("{}");
}

extern "C" __attribute__((visibility("default"))) void obs_android_pc_remote_free(char *ptr)
{
    if (ptr) free(ptr);
}

extern "C" __attribute__((visibility("default"))) uint8_t *obs_android_pc_remote_get_screenshot_bytes(
    const char *source, int width, int height, int quality, int *out_len)
{
    if (out_len) *out_len = 0;
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_pc_remote_shot_bytes_method;
    }
    if (!jvm || !cls || !mid || !source || !*source) return nullptr;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != 0) return nullptr;
        detach = true;
    } else if (st != JNI_OK) {
        return nullptr;
    }
    jstring jSrc = env->NewStringUTF(source);
    auto jArr = static_cast<jbyteArray>(
        env->CallStaticObjectMethod(cls, mid, jSrc, jint(width), jint(height), jint(quality)));
    uint8_t *buf = nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jArr) {
        jsize len = env->GetArrayLength(jArr);
        if (len > 0) {
            buf = static_cast<uint8_t *>(malloc(static_cast<size_t>(len)));
            if (buf) {
                env->GetByteArrayRegion(jArr, 0, len, reinterpret_cast<jbyte *>(buf));
                if (out_len) *out_len = int(len);
            }
        }
        env->DeleteLocalRef(jArr);
    }
    if (jSrc) env->DeleteLocalRef(jSrc);
    if (detach) jvm->DetachCurrentThread();
    return buf;
}

extern "C" __attribute__((visibility("default"))) void obs_android_set_broadcast_keepalive(bool active)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_broadcast_keepalive_method;
    }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    env->CallStaticVoidMethod(cls, mid, jboolean(active));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) bool obs_android_get_device_health(char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_device_health_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jstring jres = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jres) {
        const char *utf = env->GetStringUTFChars(jres, nullptr);
        if (utf) {
            const bool fits = std::strlen(utf) < out_cap;
            if (fits) std::snprintf(out_buf, out_cap, "%s", utf);
            env->ReleaseStringUTFChars(jres, utf);
            ok = fits;
        }
        env->DeleteLocalRef(jres);
    }
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

static bool call_activity_two_string_bool(jmethodID mid, const char *a, const char *b)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class;
    }
    if (!jvm || !cls || !mid || !a || !b) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jstring ja = env->NewStringUTF(a);
    jstring jb = env->NewStringUTF(b);
    jboolean res = env->CallStaticBooleanMethod(cls, mid, ja, jb);
    if (env->ExceptionCheck()) { env->ExceptionClear(); res = JNI_FALSE; }
    env->DeleteLocalRef(ja);
    env->DeleteLocalRef(jb);
    if (detach) jvm->DetachCurrentThread();
    return res == JNI_TRUE;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_zip_directory(const char *src_dir, const char *zip_path)
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_zip_dir_method; }
    return call_activity_two_string_bool(mid, src_dir, zip_path);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_unzip_to_directory(const char *zip_path, const char *dst_dir)
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_unzip_dir_method; }
    return call_activity_two_string_bool(mid, zip_path, dst_dir);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_list_external_displays(char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_list_ext_displays_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jstring jres = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jres) {
        const char *utf = env->GetStringUTFChars(jres, nullptr);
        if (utf) {
            std::snprintf(out_buf, out_cap, "%s", utf);
            env->ReleaseStringUTFChars(jres, utf);
            ok = true;
        }
        env->DeleteLocalRef(jres);
    }
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_start_external_display(int display_id)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_start_ext_display_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jboolean res = env->CallStaticBooleanMethod(cls, mid, jint(display_id));
    if (env->ExceptionCheck()) { env->ExceptionClear(); res = JNI_FALSE; }
    if (detach) jvm->DetachCurrentThread();
    return res == JNI_TRUE;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_ptz_get_state(char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_ptz_get_state_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jstring jres = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid));
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jres) {
        const char *utf = env->GetStringUTFChars(jres, nullptr);
        if (utf) {
            std::snprintf(out_buf, out_cap, "%s", utf);
            env->ReleaseStringUTFChars(jres, utf);
            ok = true;
        }
        env->DeleteLocalRef(jres);
    }
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_ptz_execute(const char *action_json, char *out_buf, size_t out_cap)
{
    if (out_buf && out_cap > 0) out_buf[0] = '\0';
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_ptz_execute_method;
    }
    if (!jvm || !cls || !mid || !action_json) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    jstring jreq = env->NewStringUTF(action_json);
    jstring jres = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jreq));
    env->DeleteLocalRef(jreq);
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jres) {
        const char *utf = env->GetStringUTFChars(jres, nullptr);
        if (utf && out_buf && out_cap > 0) {
            std::snprintf(out_buf, out_cap, "%s", utf);
        }
        if (utf) env->ReleaseStringUTFChars(jres, utf);
        env->DeleteLocalRef(jres);
        ok = true;
    }
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

extern "C" __attribute__((visibility("default"))) void obs_android_show_qr_dialog(const char *title, const char *subtitle, const char *url)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_show_qr_method;
    }
    if (!jvm || !cls || !mid || !url) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    jstring jt = env->NewStringUTF(title ? title : "");
    jstring js = env->NewStringUTF(subtitle ? subtitle : "");
    jstring ju = env->NewStringUTF(url);
    env->CallStaticVoidMethod(cls, mid, jt, js, ju);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jt);
    env->DeleteLocalRef(js);
    env->DeleteLocalRef(ju);
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) void obs_android_share_text(const char *title, const char *text)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_share_text_method;
    }
    if (!jvm || !cls || !mid || !text) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    jstring jt = env->NewStringUTF(title ? title : "");
    jstring jx = env->NewStringUTF(text);
    env->CallStaticVoidMethod(cls, mid, jt, jx);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jt);
    env->DeleteLocalRef(jx);
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) void obs_android_stop_external_display()
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_stop_ext_display_method;
    }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    env->CallStaticVoidMethod(cls, mid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) void obs_android_open_wireless_display_settings()
{
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_open_wifi_display_method;
    }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    env->CallStaticVoidMethod(cls, mid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
}

static void draw_external_program(void *, uint32_t cx, uint32_t cy)
{
    obs_video_info ovi{};
    if (!obs_get_video_info(&ovi) || !ovi.base_width || !ovi.base_height || !cx || !cy)
        return;
    const float srcAspect = float(ovi.base_width) / float(ovi.base_height);
    const float dstAspect = float(cx) / float(cy);
    int vx = 0, vy = 0, vw = int(cx), vh = int(cy);
    if (srcAspect > dstAspect) {
        vh = int(float(cx) / srcAspect);
        vy = (int(cy) - vh) / 2;
    } else {
        vw = int(float(cy) * srcAspect);
        vx = (int(cx) - vw) / 2;
    }
    gs_viewport_push();
    gs_projection_push();
    gs_set_viewport(vx, vy, std::max(1, vw), std::max(1, vh));
    gs_ortho(0.0f, float(ovi.base_width), 0.0f, float(ovi.base_height), -100.0f, 100.0f);
    obs_render_main_texture();
    gs_projection_pop();
    gs_viewport_pop();
}

static void detach_external_display_locked()
{
    if (g_ext_display) {
        obs_display_remove_draw_callback(g_ext_display, draw_external_program, nullptr);
        obs_display_destroy(g_ext_display);
        g_ext_display = nullptr;
    }
    if (g_ext_window) {
        ANativeWindow_release(g_ext_window);
        g_ext_window = nullptr;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachExternalDisplay(JNIEnv *env, jclass, jobject surface, jint width, jint height)
{
    std::lock_guard<std::mutex> lock(g_ext_display_mutex);
    if (!obs_initialized() || !surface || width <= 0 || height <= 0)
        return JNI_FALSE;
    detach_external_display_locked();
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win)
        return JNI_FALSE;
    gs_init_data info{};
    info.window.android_window = win;
    info.cx = uint32_t(width);
    info.cy = uint32_t(height);
    info.format = GS_BGRA;
    info.zsformat = GS_ZS_NONE;
    obs_display_t *disp = obs_display_create(&info, 0x000000);
    if (!disp) {
        ANativeWindow_release(win);
        return JNI_FALSE;
    }
    obs_display_add_draw_callback(disp, draw_external_program, nullptr);
    obs_android_mark_program_display(disp);
    g_ext_window = win;
    g_ext_display = disp;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_detachExternalDisplay(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_ext_display_mutex);
    detach_external_display_locked();
}

static void detach_flutter_preview_locked()
{
    if (g_flutter_display) {
        obs_display_remove_draw_callback(g_flutter_display, draw_external_program, nullptr);
        obs_display_destroy(g_flutter_display);
        g_flutter_display = nullptr;
    }
    if (g_flutter_window) {
        ANativeWindow_release(g_flutter_window);
        g_flutter_window = nullptr;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachFlutterPreview(JNIEnv *env, jclass, jobject surface, jint width, jint height)
{
    std::lock_guard<std::mutex> lock(g_ext_display_mutex);
    if (!obs_initialized() || !surface || width <= 0 || height <= 0)
        return JNI_FALSE;
    detach_flutter_preview_locked();
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win)
        return JNI_FALSE;
    gs_init_data info{};
    info.window.android_window = win;
    info.cx = uint32_t(width);
    info.cy = uint32_t(height);
    info.format = GS_BGRA;
    info.zsformat = GS_ZS_NONE;
    obs_display_t *disp = obs_display_create(&info, 0x000000);
    if (!disp) {
        ANativeWindow_release(win);
        return JNI_FALSE;
    }
    obs_display_add_draw_callback(disp, draw_external_program, nullptr);
    g_flutter_window = win;
    g_flutter_display = disp;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_detachFlutterPreview(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_ext_display_mutex);
    detach_flutter_preview_locked();
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setVtuberFraming(JNIEnv *env, jclass, jstring jFraming)
{
    if (!jFraming) return;
    const char *raw = env->GetStringUTFChars(jFraming, nullptr);
    if (raw) {
        obs_android_vtuber_set_framing(raw);
        env->ReleaseStringUTFChars(jFraming, raw);
    }
}

extern "C" __attribute__((visibility("default"))) void obs_android_open_flutter_studio()
{
    JavaVM *jvm = nullptr;
    jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm;
        cls = g_activity_class;
    }
    if (!jvm || !cls) return;
    JNIEnv *env = nullptr;
    bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        detach = true;
    } else if (st != JNI_OK) {
        return;
    }
    if (env) {
        jmethodID mid = env->GetStaticMethodID(cls, "openFlutterStudioFromNative", "()V");
        if (mid) env->CallStaticVoidMethod(cls, mid);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (detach) jvm->DetachCurrentThread();
}

extern "C" bool obs_android_select_video_codec(const char *request, char *result, size_t capacity)
{
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        if (g_activity_class && g_activity_jvm) {
            JNIEnv *env = nullptr;
            bool detach = false;
            if (g_activity_jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
                if (g_activity_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
                detach = true;
            }
            if (env) {
                mid = env->GetStaticMethodID(g_activity_class, "getVideoCodecConfigJson", "(Ljava/lang/String;)Ljava/lang/String;");
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            if (detach) g_activity_jvm->DetachCurrentThread();
        }
    }
    return call_activity_string_method(mid, request, result, capacity);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_get_hardware_profile(char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        mid = g_hw_profile_method;
    }
    std::string raw(8192, '\0');
    bool ok = call_activity_string_method(mid, nullptr, raw.data(), raw.size());
    obs_data_t *obj = (ok && raw[0]) ? obs_data_create_from_json(raw.c_str()) : obs_data_create();
    if (!obj) obj = obs_data_create();

    if (obs_initialized()) {
        std::string gpu_renderer, gpu_vendor, gles_ver;
        obs_enter_graphics();
        const char *ren = reinterpret_cast<const char *>(glGetString(GL_RENDERER));
        const char *ven = reinterpret_cast<const char *>(glGetString(GL_VENDOR));
        const char *ver = reinterpret_cast<const char *>(glGetString(GL_VERSION));
        if (ren && *ren) gpu_renderer = ren;
        if (ven && *ven) gpu_vendor = ven;
        if (ver && *ver) gles_ver = ver;
        obs_leave_graphics();
        if (!gpu_renderer.empty()) obs_data_set_string(obj, "gpu_renderer", gpu_renderer.c_str());
        if (!gpu_vendor.empty()) obs_data_set_string(obj, "gpu_vendor", gpu_vendor.c_str());
        if (!gles_ver.empty()) obs_data_set_string(obj, "gles_version", gles_ver.c_str());
    }
    const char *json = obs_data_get_json(obj);
    if (json && *json) {
        std::snprintf(out_buf, out_cap, "%s", json);
        ok = true;
    }
    obs_data_release(obj);
    return ok;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_list_srt_local_urls(
    int port, int latency_ms, char *out_buf, size_t out_cap)
{
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class; mid = g_list_srt_urls_method;
    }
    if (!jvm || !cls || !mid) return false;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return false; detach = true; }
    else if (st != JNI_OK) return false;
    auto jRes = static_cast<jstring>(env->CallStaticObjectMethod(cls, mid, jint(port), jint(latency_ms)));
    bool ok = false;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (jRes) {
        const char *utf = env->GetStringUTFChars(jRes, nullptr);
        if (utf) {
            std::snprintf(out_buf, out_cap, "%s", utf);
            env->ReleaseStringUTFChars(jRes, utf);
            ok = true;
        }
        env->DeleteLocalRef(jRes);
    }
    if (detach) jvm->DetachCurrentThread();
    return ok;
}

extern "C" __attribute__((visibility("default"))) void obs_android_register_save_handler(void (*save_cb)(void))
{
    std::lock_guard<std::mutex> lock(g_text_host_mutex);
    g_save_state_cb = save_cb;
}

extern "C" __attribute__((visibility("default"))) void obs_android_register_ui_switch_handler(bool (*cb)(void))
{
    std::lock_guard<std::mutex> lock(g_text_host_mutex);
    g_ui_switch_cb = cb;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_beginUiSwitch(JNIEnv *, jclass)
{
    if (!obs_initialized()) return JNI_FALSE;

    // Freeze new Android output/replay operations and drain the callbacks that
    // may start a recording export before checking for active outputs.
    if (!android_session_close()) return JNI_FALSE;
    if (!android_iso_replay_quiesce()) {
        android_session_reopen();
        return JNI_FALSE;
    }
    auto resume_operations = [] {
        android_iso_replay_resume();
        android_session_reopen();
    };

    bool busy = false;
    obs_enum_outputs([](void *param, obs_output_t *output) {
        if (obs_output_active(output)) *static_cast<bool *>(param) = true;
        return true;
    }, &busy);
    if (busy || obs_video_active() || android_iso_replay_busy()) {
        resume_operations();
        return JNI_FALSE;
    }
    bool (*cb)(void) = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); cb = g_ui_switch_cb; }
    // Qt checks/fences its GUI work on its own thread. Flutter is serialized by its engine executor.
    if (!cb || cb()) return JNI_TRUE;
    resume_operations();
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_prepareUiSwitch(JNIEnv *, jclass)
{
    obs_android_prepare_shutdown();
}

extern "C" __attribute__((visibility("default"))) void obs_android_register_remote_handlers(
    bool (*state_cb)(char *, size_t), bool (*action_cb)(const char *, char *, size_t))
{
    std::lock_guard<std::mutex> lock(g_text_host_mutex);
    g_remote_state_cb = state_cb;
    g_remote_action_cb = action_cb;
}

static void call_activity_void_method(jmethodID mid)
{
    JavaVM *jvm = nullptr; jclass cls = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        jvm = g_activity_jvm; cls = g_activity_class;
    }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != 0) return; detach = true; }
    else if (st != JNI_OK) return;
    env->CallStaticVoidMethod(cls, mid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
}

extern "C" __attribute__((visibility("default"))) void obs_android_open_web_remote_qr()
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_open_web_remote_method; }
    call_activity_void_method(mid);
}

extern "C" __attribute__((visibility("default"))) void obs_android_open_graphics_panel()
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_open_graphics_panel_method; }
    call_activity_void_method(mid);
}

extern "C" __attribute__((visibility("default"))) void obs_android_toggle_floating_overlay()
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_toggle_floating_method; }
    call_activity_void_method(mid);
}

extern "C" __attribute__((visibility("default"))) void obs_android_open_floating_chat()
{
    jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); mid = g_open_floating_chat_method; }
    call_activity_void_method(mid);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_saveAllState(JNIEnv *, jclass)
{
    void (*cb)(void) = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        cb = g_save_state_cb;
    }
    if (cb) cb();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_obsandroid_port_NativeBridge_captureProgramRgba(JNIEnv *env, jclass, jintArray outDims)
{
    AndroidCallbackScope callback;
    if (!callback) return nullptr;
    ensure_program_snapshot_attached();
    std::lock_guard<std::mutex> lock(g_prog_mutex);
    if (g_prog_w <= 0 || g_prog_h <= 0 || g_prog_rgba.empty()) return nullptr;
    if (outDims && env->GetArrayLength(outDims) >= 2) {
        jint dims[2] = {g_prog_w, g_prog_h};
        env->SetIntArrayRegion(outDims, 0, 2, dims);
    }
    jbyteArray arr = env->NewByteArray(jsize(g_prog_rgba.size()));
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, jsize(g_prog_rgba.size()),
                            reinterpret_cast<const jbyte *>(g_prog_rgba.data()));
    return arr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_remoteGetState(JNIEnv *env, jclass)
{
    bool (*cb)(char *, size_t) = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        cb = g_remote_state_cb;
    }
    if (!cb) return env->NewStringUTF("{}");
    std::string buf(65536, '\0');
    if (cb(buf.data(), buf.size())) {
        return env->NewStringUTF(buf.c_str());
    }
    return env->NewStringUTF("{}");
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_remoteExecuteActionNative(JNIEnv *env, jclass, jstring jBody)
{
    bool (*cb)(const char *, char *, size_t) = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        cb = g_remote_action_cb;
    }
    if (!cb) return env->NewStringUTF("{\"ok\":false}");
    const char *utf = jBody ? env->GetStringUTFChars(jBody, nullptr) : nullptr;
    std::string out(4096, '\0');
    bool ok = cb(utf ? utf : "{}", out.data(), out.size());
    if (utf) env->ReleaseStringUTFChars(jBody, utf);
    return env->NewStringUTF(ok && out[0] ? out.c_str() : "{\"ok\":false}");
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_onDirectoryPicked(JNIEnv *env, jclass, jlong reqId, jstring path)
{
    void (*cb)(int64_t, const char *) = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        cb = g_dir_result_cb;
    }
    if (!cb) return;
    const char *utf = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    cb(int64_t(reqId), utf ? utf : "");
    if (utf) env->ReleaseStringUTFChars(path, utf);
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_onNativeTextInputResult(JNIEnv *env, jclass, jlong reqId, jboolean accepted, jstring text)
{
    void (*cb)(int64_t, bool, const char *) = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_text_host_mutex);
        cb = g_text_result_cb;
    }
    if (!cb) return;
    const char *utf = text ? env->GetStringUTFChars(text, nullptr) : nullptr;
    cb(int64_t(reqId), accepted != JNI_FALSE, utf ? utf : "");
    if (utf) env->ReleaseStringUTFChars(text, utf);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_handleAndroidBack(JNIEnv *, jclass)
{
    auto fn = g_android_back_handler.load();
    return fn ? jboolean(fn()) : JNI_FALSE;
}

OBS_DECLARE_MODULE()
MODULE_EXPORT const char *obs_module_description(void)
{
    return "Android native camera, audio, screen capture sources and MediaCodec encoders";
}
bool obs_module_load(void)
{
    android_captures_register();
    android_encoders_register();
    android_hw_video_register();
    android_browser_register();
    android_ndi_register();
    android_vtuber_register();
    android_graphics_register();
    android_iso_replay_register();
    android_vertical_register();
    android_srt_register();
    android_rist_register();
    android_ptp_register();
    android_move_transition_register();
    android_frame_style_filter_register();
    android_bg_removal_filter_register();
    android_vmix_color_filter_register();
    android_vst2_register();
    android_voice_modulator_register();
    android_freeze_filter_register();
    android_shader_filter_register();
    android_audio_monitor_register();
    android_vocal_filter_register();
    android_localvocal_register();
    android_scene_warmup_start();
    return true;
}
void obs_module_unload(void)
{
    android_scene_warmup_stop();
    android_bg_removal_filter_shutdown();
    android_multistream_shutdown();
    android_iso_replay_shutdown();
    android_srt_shutdown();
    android_rist_shutdown();
    android_ptp_shutdown();
    android_ndi_shutdown();
    android_vtuber_shutdown();
    android_browser_shutdown();
    android_captures_shutdown();
    android_hw_video_shutdown();
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_configurePaths(JNIEnv *env, jclass, jstring files, jstring data, jstring libraries)
{
    const char *f = env->GetStringUTFChars(files, nullptr);
    const char *d = env->GetStringUTFChars(data, nullptr);
    const char *l = env->GetStringUTFChars(libraries, nullptr);
    if (f && d && l) {
        obs_android_set_paths(f, d, l);
    }
    if (f) env->ReleaseStringUTFChars(files, f);
    if (d) env->ReleaseStringUTFChars(data, d);
    if (l) env->ReleaseStringUTFChars(libraries, l);
}

static int open_recording_fd(const char *path) {
    JavaVM *jvm; jclass cls; jmethodID method;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); jvm = g_activity_jvm; cls = g_activity_class; method = g_record_fd_method; }
    if (!jvm || !cls || !method || !path) return -1;
    JNIEnv *env = nullptr; bool detach = false;
    int status = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return -1; detach = true; }
    else if (status != JNI_OK) return -1;
    jstring argument = env->NewStringUTF(path);
    int fd = env->CallStaticIntMethod(cls, method, argument);
    if (env->ExceptionCheck()) { env->ExceptionClear(); fd = -1; }
    env->DeleteLocalRef(argument);
    if (detach) jvm->DetachCurrentThread();
    return fd;
}

static void draw_pip_preview(void *opaque, uint32_t cx, uint32_t cy) {
    if (g_pip_mode.load(std::memory_order_acquire) == 1 && cx && cy) {
        obs_source_t *cam = g_pip_cam_weak ? obs_weak_source_get_source(g_pip_cam_weak) : nullptr;
        if (cam && (obs_source_removed(cam) || obs_source_get_width(cam) == 0)) {
            obs_source_release(cam);
            cam = nullptr;
        }
        if (!cam) {
            const uint64_t now = os_gettime_ns();
            if (now >= g_pip_cam_probe_ns + 2000000000ULL) {
                g_pip_cam_probe_ns = now;
                if (g_pip_cam_weak) { obs_weak_source_release(g_pip_cam_weak); g_pip_cam_weak = nullptr; }
                struct FindCam { obs_source_t *found{nullptr}; } fc{};
                obs_enum_sources([](void *param, obs_source_t *src) -> bool {
                    auto *f = static_cast<FindCam *>(param);
                    if (!src || f->found) return false;
                    const char *id = obs_source_get_id(src);
                    if (id && (std::strcmp(id, "android_camera") == 0 || std::strcmp(id, "android_usb_camera") == 0 ||
                               std::strcmp(id, "android_ptp_camera") == 0) && obs_source_get_width(src) > 0) {
                        f->found = obs_source_get_ref(src);
                        return false;
                    }
                    return true;
                }, &fc);
                cam = fc.found;
                if (cam) g_pip_cam_weak = obs_source_get_weak_source(cam);
            }
        }
        if (cam) {
            uint32_t sw = obs_source_get_width(cam);
            uint32_t sh = obs_source_get_height(cam);
            if (sw > 0 && sh > 0) {
                const float srcAspect = float(sw) / float(sh);
                const float dstAspect = float(cx) / float(cy);
                int vx = 0, vy = 0, vw = int(cx), vh = int(cy);
                if (srcAspect > dstAspect) {
                    vh = int(float(cx) / srcAspect);
                    vy = (int(cy) - vh) / 2;
                } else {
                    vw = int(float(cy) * srcAspect);
                    vx = (int(cx) - vw) / 2;
                }
                gs_viewport_push();
                gs_projection_push();
                gs_set_viewport(vx, vy, std::max(1, vw), std::max(1, vh));
                gs_ortho(0.0f, float(sw), 0.0f, float(sh), -100.0f, 100.0f);
                obs_source_video_render(cam);
                gs_projection_pop();
                gs_viewport_pop();
                obs_source_release(cam);
                return;
            }
            obs_source_release(cam);
        }
    }
    draw_external_program(opaque, cx, cy);
}

static void detach_pip_preview_locked() {
    if (g_pip_display) {
        obs_display_remove_draw_callback(g_pip_display, draw_pip_preview, nullptr);
        obs_display_destroy(g_pip_display); g_pip_display = nullptr;
    }
    if (g_pip_cam_weak) { obs_weak_source_release(g_pip_cam_weak); g_pip_cam_weak = nullptr; }
    g_pip_cam_probe_ns = 0;
    if (g_pip_window) { ANativeWindow_release(g_pip_window); g_pip_window = nullptr; }
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_setPipPreviewMode(JNIEnv *, jclass, jint mode) {
    g_pip_mode.store(mode == 1 ? 1 : 0, std::memory_order_release);
}
extern "C" __attribute__((visibility("default"))) void obs_android_open_pip(int mode) {
    JavaVM *jvm = nullptr; jclass cls = nullptr; jmethodID mid = nullptr;
    { std::lock_guard<std::mutex> lock(g_text_host_mutex); jvm = g_activity_jvm; cls = g_activity_class; mid = g_open_pip_method; }
    if (!jvm || !cls || !mid) return;
    JNIEnv *env = nullptr; bool detach = false;
    int st = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) { if (jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return; detach = true; }
    else if (st != JNI_OK) return;
    env->CallStaticVoidMethod(cls, mid, jint(mode));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (detach) jvm->DetachCurrentThread();
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachPipPreview(JNIEnv *env, jclass, jobject surface, jint width, jint height) {
    AndroidCallbackScope callback; if (!callback) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(g_ext_display_mutex);
    if (!obs_initialized() || !surface || width <= 0 || height <= 0) return JNI_FALSE;
    detach_pip_preview_locked();
    auto *window = ANativeWindow_fromSurface(env, surface); if (!window) return JNI_FALSE;
    gs_init_data info{}; info.window.android_window = window; info.cx = uint32_t(width); info.cy = uint32_t(height);
    info.format = GS_BGRA; info.zsformat = GS_ZS_NONE;
    g_pip_display = obs_display_create(&info, 0x000000);
    if (!g_pip_display) { ANativeWindow_release(window); return JNI_FALSE; }
    g_pip_window = window; obs_display_add_draw_callback(g_pip_display, draw_pip_preview, nullptr); return JNI_TRUE;
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_detachPipPreview(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_ext_display_mutex); detach_pip_preview_locked();
}
