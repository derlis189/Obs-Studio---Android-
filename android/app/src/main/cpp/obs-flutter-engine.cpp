// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <obs.h>
#include <util/config-file.h>
#include <util/dstr.h>
#include <util/platform.h>
#include <util/platform-android.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <dirent.h>
#include <sys/stat.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <map>
#include <memory>
#include <mutex>
#include <nlohmann/json.hpp>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "android-sources.h"
#include "android-encoders.h"
#include "android-hw-video.h"
#include "android-browser.h"
#include "android-ndi.h"
#include "android-multistream.h"
#include "android-ffmpeg-output.h"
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
#include "android-vst2-filter.h"
#include "android-voice-modulator-filter.h"
#include "android-freeze-filter.h"
#include "android-shader-filter.h"
#include "android-audio-monitor.h"
#include "android-vocal-filter.h"
#include "mobile-reconnect.h"
#include "android-session-gate.h"
#include "obs-flutter-engine.h"
#include "obs-flutter-stream-utils.h"
#include "android-frontend-api-shim.h"
#include "android-plugin-loader.h"
#include "android-scene-warmup.h"
#include "android-scene-templates.h"
#include "android-output-keepalive.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif

extern "C" void obs_android_prepare_shutdown();
extern "C" int obs_android_get_thermal_tier();
#ifdef OBS_ANDROID_EGM_TEST
void obs_android_egm_preview_barrier();
void obs_android_egm_before_video_reset();
#endif
extern "C" void obs_android_set_broadcast_keepalive(bool active);
extern "C" void obs_android_on_recording_finished(const char *path);
extern "C" void obs_android_register_save_handler(void (*save_cb)(void));
extern "C" void obs_android_register_ui_switch_handler(bool (*cb)(void));
extern "C" unsigned obs_android_editor_history_flags();
extern "C" bool obs_android_get_device_health(char *out_buf, size_t out_cap);
extern "C" void obs_android_register_remote_handlers(
    bool (*state_cb)(char *, size_t), bool (*action_cb)(const char *, char *, size_t));

static void reset_non_global_scenes_locked();

namespace {

std::recursive_mutex g_fe_mutex;
// Never acquired by render. Serializes start/stop/reconfigure while g_fe_mutex is released.
std::mutex g_fe_lifecycle_mutex;
bool g_fe_reconfiguring = false;
bool g_fe_active = false;
obs_canvas_t *g_vertical_layout_canvas = nullptr;
bool g_fe_android_registered = false;
bool g_fe_studio_mode = false;
bool g_fe_scenes_dirty = false;

std::string g_files_dir;
std::string g_data_dir;
std::string g_lib_dir;
std::string g_profile_dir_name = "Sin_título";
std::string g_scene_file_name = "Sin_título.json";
std::string g_scene_collection_name = "Sin título";
std::string g_active_scene_name;
std::string g_preview_scene_name;

obs_source_t *g_transition = nullptr;
std::string g_transition_id = "fade_transition";
std::string g_transition_name = "Fundido";
int g_transition_duration = 300;
std::string g_stinger_path;
int g_stinger_point_ms = 300;

// Global Moscas (overlays on channel 63, synced with Qt's android-bugs.json)
struct DirectBugSlot {
    std::string uuid;
    std::string sourceName;
    std::string filePath;
    bool isVideo = false;
    int x = 86;
    int y = 12;
    int width = 20;
    int height = 20;
    bool visible = false;

    bool hasContent() const {
        return !uuid.empty() || !sourceName.empty() || !filePath.empty();
    }
};
constexpr uint32_t kDirectBugChannel = 63;
std::array<DirectBugSlot, 4> g_bug_slots{};
std::array<obs_source_t *, 4> g_bug_priv_src{};
std::array<std::string, 4> g_bug_priv_path{};
obs_scene_t *g_bug_scene = nullptr;

// Streaming & Recording outputs
obs_output_t *g_stream_out = nullptr;
obs_service_t *g_stream_svc = nullptr;
obs_encoder_t *g_stream_venc = nullptr;
obs_encoder_t *g_stream_aenc = nullptr;
// Network callbacks must never acquire g_fe_mutex: stop/release can wait for them.
std::mutex g_stream_error_mutex;
std::string g_stream_error;
std::atomic<uint64_t> g_stream_error_seq{0};
void set_stream_error(const std::string &error) {
    std::lock_guard<std::mutex> lock(g_stream_error_mutex);
    g_stream_error = error;
    if (!error.empty()) {
        g_stream_error_seq.fetch_add(1, std::memory_order_relaxed);
    }
}
std::string get_stream_error() {
    std::lock_guard<std::mutex> lock(g_stream_error_mutex);
    return g_stream_error;
}
void clear_stream_error() { set_stream_error({}); }
std::atomic<bool> g_stream_stopping{false};

obs_output_t *g_rec_out = nullptr;
obs_encoder_t *g_rec_venc = nullptr;
std::array<obs_encoder_t *, 6> g_rec_aenc{};
std::string g_rec_current_file;
std::string g_last_replay_file;
std::string g_rec_error;
// Stop callbacks never take g_fe_mutex; the control thread can wait for muxer completion.
std::atomic<bool> g_rec_stopped{true};
std::atomic<int> g_rec_stop_code{0};

void fe_output_event(void *event, calldata_t *) {
    android_frontend_event(static_cast<obs_frontend_event>(reinterpret_cast<intptr_t>(event)));
}
void connect_frontend_output_events(obs_output_t *output, bool recording) {
    const char *signals[] = {"starting", "start", "stopping", "stop"};
    const obs_frontend_event stream[] = {OBS_FRONTEND_EVENT_STREAMING_STARTING, OBS_FRONTEND_EVENT_STREAMING_STARTED, OBS_FRONTEND_EVENT_STREAMING_STOPPING, OBS_FRONTEND_EVENT_STREAMING_STOPPED};
    const obs_frontend_event record[] = {OBS_FRONTEND_EVENT_RECORDING_STARTING, OBS_FRONTEND_EVENT_RECORDING_STARTED, OBS_FRONTEND_EVENT_RECORDING_STOPPING, OBS_FRONTEND_EVENT_RECORDING_STOPPED};
    for (int i = 0; i < 4; ++i) signal_handler_connect(obs_output_get_signal_handler(output), signals[i], fe_output_event,
        reinterpret_cast<void *>(intptr_t(recording ? record[i] : stream[i])));
}

std::atomic<uint64_t> g_state_rev{1};

void bump_state_rev() {
    g_state_rev.fetch_add(1, std::memory_order_relaxed);
}

std::mutex g_rec_stop_mtx;
std::condition_variable g_rec_stop_cv;

void fe_record_stop_cb(void *, calldata_t *cd)
{
    g_rec_stop_code.store(int(calldata_int(cd, "code")));
    {
        std::lock_guard<std::mutex> lk(g_rec_stop_mtx);
        g_rec_stopped.store(true, std::memory_order_release);
    }
    bump_state_rev();
    g_rec_stop_cv.notify_all();
}

// Live stats tracking (duration + bitrate delta + adaptive AIMD controller)
uint64_t g_stream_start_ms = 0;
uint64_t g_rec_start_ms = 0;
uint64_t g_rec_pause_started_ms = 0;
uint64_t g_rec_paused_total_ms = 0;
uint64_t g_last_stream_bytes = 0;
uint64_t g_last_stream_bytes_ms = 0;
double g_stream_bitrate_kbps = 0.0;
obs_source_t *g_override_transition = nullptr;
#ifdef OBS_RUST_CORE
ObsRustBitrateCtrl g_stream_br_ctrl{};
uint64_t g_last_br_ctrl_ms = 0;
int g_last_applied_net_kbps = 0;
#endif

// Dual-View Studio Mode Preview Display + showing ref
std::mutex g_studio_disp_mutex;
ANativeWindow *g_studio_preview_window = nullptr;
obs_display_t *g_studio_preview_display = nullptr;
obs_source_t *g_preview_showing_src = nullptr;
// The render thread owns a strong reference for its whole callback, independently of the UI lock.
std::shared_ptr<obs_source_t> g_preview_render_source;

// Live GPU Multiview Grid Display (renders up to 9 scenes into one SurfaceTexture)
std::mutex g_multiview_mutex;
ANativeWindow *g_multiview_window = nullptr;
obs_display_t *g_multiview_display = nullptr;
std::vector<obs_source_t *> g_multiview_scenes;
int g_multiview_cols = 2;
int g_multiview_rows = 2;

// Real-time Audio VU Meters (obs_volmeter_t per audio source)
struct FlutterVolMeter {
    obs_volmeter_t *vm = nullptr;
    std::atomic<float> magL{-60.0f};
    std::atomic<float> magR{-60.0f};
    std::atomic<float> peakL{-60.0f};
    std::atomic<float> peakR{-60.0f};
    std::atomic<uint64_t> updated{0};
};
std::mutex g_vm_mutex;
std::unordered_map<std::string, std::unique_ptr<FlutterVolMeter>> g_volmeters;

static float clamp_db(float v)
{
    if (!std::isfinite(v) || v < -60.0f) return -60.0f;
    if (v > 0.0f) return 0.0f;
    return v;
}

static void fe_volmeter_cb(void *param, const float magnitude[MAX_AUDIO_CHANNELS],
                           const float peak[MAX_AUDIO_CHANNELS],
                           const float /*input_peak*/[MAX_AUDIO_CHANNELS])
{
    auto *m = static_cast<FlutterVolMeter *>(param);
    if (!m) return;
    float mL = clamp_db(magnitude[0]);
    float pL = clamp_db(peak[0]);
    int ch = m->vm ? obs_volmeter_get_nr_channels(m->vm) : 1;
    float mR = ch >= 2 ? clamp_db(magnitude[1]) : mL;
    float pR = ch >= 2 ? clamp_db(peak[1]) : pL;
    m->magL.store(mL, std::memory_order_relaxed);
    m->magR.store(mR, std::memory_order_relaxed);
    m->peakL.store(pL, std::memory_order_relaxed);
    m->updated.store(os_gettime_ns(), std::memory_order_relaxed);
    m->peakR.store(pR, std::memory_order_relaxed);
}

static void clear_all_volmeters()
{
    std::lock_guard<std::mutex> lock(g_vm_mutex);
    for (auto &kv : g_volmeters) {
        if (kv.second && kv.second->vm) {
            obs_volmeter_remove_callback(kv.second->vm, fe_volmeter_cb, kv.second.get());
            obs_volmeter_detach_source(kv.second->vm);
            obs_volmeter_destroy(kv.second->vm);
            kv.second->vm = nullptr;
        }
    }
    g_volmeters.clear();
}

static uint64_t monotonic_ms()
{
    return os_gettime_ns() / 1000000ULL;
}

static void sync_studio_preview_showing_locked()
{
    const auto &target = (g_fe_studio_mode && !g_preview_scene_name.empty())
        ? g_preview_scene_name : g_active_scene_name;
    std::shared_ptr<obs_source_t> renderSource(
        target.empty() ? nullptr : obs_get_source_by_name(target.c_str()), obs_source_release);
    std::atomic_store_explicit(&g_preview_render_source, std::move(renderSource), std::memory_order_release);
    obs_source_t *desired = nullptr;
    if (g_fe_studio_mode && !g_preview_scene_name.empty() && g_preview_scene_name != g_active_scene_name) {
        desired = obs_get_source_by_name(g_preview_scene_name.c_str());
    }
    if (desired == g_preview_showing_src) {
        if (desired) obs_source_release(desired);
        return;
    }
    if (g_preview_showing_src) {
        obs_source_dec_showing(g_preview_showing_src);
        obs_source_release(g_preview_showing_src);
        g_preview_showing_src = nullptr;
    }
    if (desired) {
        obs_source_inc_showing(desired);
        g_preview_showing_src = desired;
    }
}

static obs_source_t *g_editor_source = nullptr;

static void draw_flutter_studio_preview(void *data, uint32_t cx, uint32_t cy)
{
#ifdef OBS_ANDROID_EGM_TEST
    obs_android_egm_preview_barrier();
#endif
    obs_video_info ovi{};
    if (!obs_get_video_info(&ovi) || !ovi.base_width || !ovi.base_height || !cx || !cy)
        return;
    auto src = std::atomic_load_explicit(&g_preview_render_source, std::memory_order_acquire);
    auto *editor = static_cast<obs_source_t *>(data);
    if (editor) {
        ovi.base_width = obs_source_get_width(editor);
        ovi.base_height = obs_source_get_height(editor);
        if (!ovi.base_width || !ovi.base_height) return;
    }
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
    if (editor) {
        obs_source_video_render(editor);
        obs_android_vertical_draw_bugs(ovi.base_width, ovi.base_height);
    } else if (src) {
        obs_source_video_render(src.get());
    } else {
        obs_render_main_texture();
    }
    gs_projection_pop();
    gs_viewport_pop();
}

static void detach_flutter_studio_preview_locked()
{
    if (g_studio_preview_display) {
        obs_display_remove_draw_callback(g_studio_preview_display, draw_flutter_studio_preview, g_editor_source);
        obs_display_destroy(g_studio_preview_display);
        g_studio_preview_display = nullptr;
    }
    if (g_editor_source) {
        obs_source_dec_showing(g_editor_source);
        obs_source_release(g_editor_source);
        g_editor_source = nullptr;
    }
    if (g_studio_preview_window) {
        ANativeWindow_release(g_studio_preview_window);
        g_studio_preview_window = nullptr;
    }
}

static void draw_flutter_multiview(void *, uint32_t cx, uint32_t cy)
{
    obs_video_info ovi{};
    if (!obs_get_video_info(&ovi) || !ovi.base_width || !ovi.base_height || !cx || !cy)
        return;

    std::vector<obs_source_t *> refs;
    int cols = 2, rows = 2;
    {
        std::lock_guard<std::mutex> lock(g_multiview_mutex);
        cols = std::max(1, g_multiview_cols);
        rows = std::max(1, g_multiview_rows);
        refs.reserve(g_multiview_scenes.size());
        for (obs_source_t *s : g_multiview_scenes) {
            if (s) refs.push_back(obs_source_get_ref(s));
        }
    }
    if (refs.empty()) return;

    const float cellW = float(cx) / float(cols);
    const float cellH = float(cy) / float(rows);
    const float srcAspect = float(ovi.base_width) / float(ovi.base_height);
    const float pad = 4.0f;

    gs_viewport_push();
    gs_projection_push();
    for (size_t i = 0; i < refs.size(); ++i) {
        obs_source_t *sc = refs[i];
        if (!sc) continue;
        const int col = int(i) % cols;
        const int row = int(i) / cols;
        const float availW = std::max(2.0f, cellW - pad * 2.0f);
        const float availH = std::max(2.0f, cellH - pad * 2.0f);
        const float cellAspect = availW / availH;
        float vw = availW, vh = availH;
        if (srcAspect > cellAspect) {
            vh = availW / srcAspect;
        } else {
            vw = availH * srcAspect;
        }
        const int vx = int(float(col) * cellW + (cellW - vw) * 0.5f);
        const int vy = int(float(row) * cellH + (cellH - vh) * 0.5f);
        gs_set_viewport(vx, vy, std::max(1, int(vw)), std::max(1, int(vh)));
        gs_ortho(0.0f, float(ovi.base_width), 0.0f, float(ovi.base_height), -100.0f, 100.0f);
        obs_source_video_render(sc);
    }
    gs_projection_pop();
    gs_viewport_pop();

    for (obs_source_t *s : refs) {
        if (s) obs_source_release(s);
    }
}

static void detach_flutter_multiview_locked()
{
    obs_display_t *disp = g_multiview_display;
    g_multiview_display = nullptr;
    ANativeWindow *win = g_multiview_window;
    g_multiview_window = nullptr;
    std::vector<obs_source_t *> oldScenes;
    oldScenes.swap(g_multiview_scenes);

    if (disp) {
        obs_display_remove_draw_callback(disp, draw_flutter_multiview, nullptr);
        obs_display_destroy(disp);
    }
    for (obs_source_t *s : oldScenes) {
        if (s) {
            obs_source_dec_showing(s);
            obs_source_release(s);
        }
    }
    if (win) {
        ANativeWindow_release(win);
    }
}

// Compute visual bounding box (top-left x, y, width, height) in canvas coords for a scene item
static void compute_sceneitem_visual_rect(obs_sceneitem_t *item, float &outX, float &outY,
                                          float &outW, float &outH,
                                          obs_transform_info &tf, obs_sceneitem_crop &crop,
                                          uint32_t &srcW, uint32_t &srcH)
{
    obs_sceneitem_get_info2(item, &tf);
    obs_sceneitem_get_crop(item, &crop);
    obs_source_t *s = obs_sceneitem_get_source(item);
    srcW = s ? obs_source_get_width(s) : 0;
    srcH = s ? obs_source_get_height(s) : 0;
    float effW = float(srcW > uint32_t(crop.left + crop.right) ? (srcW - crop.left - crop.right) : srcW);
    float effH = float(srcH > uint32_t(crop.top + crop.bottom) ? (srcH - crop.top - crop.bottom) : srcH);

    if (tf.bounds_type != OBS_BOUNDS_NONE && tf.bounds.x > 0.0f && tf.bounds.y > 0.0f) {
        outW = tf.bounds.x;
        outH = tf.bounds.y;
    } else {
        outW = std::fabs(tf.scale.x) * (effW > 0.0f ? effW : 320.0f);
        outH = std::fabs(tf.scale.y) * (effH > 0.0f ? effH : 180.0f);
    }

    outX = tf.pos.x;
    outY = tf.pos.y;
    if (tf.alignment & OBS_ALIGN_RIGHT) {
        outX -= outW;
    } else if (!(tf.alignment & OBS_ALIGN_LEFT)) {
        outX -= outW * 0.5f;
    }
    if (tf.alignment & OBS_ALIGN_BOTTOM) {
        outY -= outH;
    } else if (!(tf.alignment & OBS_ALIGN_TOP)) {
        outY -= outH * 0.5f;
    }
}

// Profile settings mirror (kept synced with basic.ini + service.json)
struct SavedStreamProfile {
    std::string server;
    std::string key;
};

struct DirectSettings {
    std::string platform = "custom_rtmp";
    std::string server;
    std::string key;
    bool reconnect = true;
    std::map<std::string, SavedStreamProfile> streamProfiles;

    int vBitrate = 6000;
    int aBitrate = 160;
    std::string encoder = "android_mediacodec_h264";
    bool hdr10 = false;
    std::string hdrTransfer = "pq"; // "pq" or "hlg"
    bool multitrackVideo = false;
    int multitrackSubBitrate = 1800;
    std::string recFormat = "hybrid_mp4";
    std::string recPath = "/storage/emulated/0/Movies/OBS Studio";
    uint32_t recTracks = 1;

    uint32_t baseW = 1280;
    uint32_t baseH = 720;
    uint32_t outW = 1280;
    uint32_t outH = 720;
    uint32_t fps = 30;

    uint32_t sampleRate = 48000;
    std::string channels = "Stereo";
    std::string themeId = "com.obsproject.Yami.Default";
    std::string language = "es-ES";
    bool advancedOutput = false;
};
DirectSettings g_cfg;

static std::string normalize_language_code(const char *raw)
{
    if (!raw || !*raw) return "es-ES";
    std::string s(raw);
    for (char &c : s) {
        if (c == '_') c = '-';
        else c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    }
    if (s.rfind("pt", 0) == 0) return "pt-BR";
    if (s.rfind("en", 0) == 0) return "en-US";
    return "es-ES";
}

std::string j2s(JNIEnv *env, jstring s)
{
    if (!s) return {};
    const char *u = env->GetStringUTFChars(s, nullptr);
    if (!u) return {};
    std::string out(u);
    env->ReleaseStringUTFChars(s, u);
    return out;
}

std::mutex g_fe_log_file_mutex;
FILE *g_fe_log_file = nullptr;
size_t g_fe_log_file_bytes = 0;
constexpr size_t kFeMaxLogFileBytes = 2 * 1024 * 1024;
constexpr int kFeMaxKeptSessionLogs = 5;

void prune_old_flutter_logs_locked(const std::string &logsDir)
{
    DIR *d = opendir(logsDir.c_str());
    if (!d) return;
    std::vector<std::string> names;
    while (struct dirent *ent = readdir(d)) {
        if (!ent->d_name[0]) continue;
        std::string n(ent->d_name);
        if (n.rfind("flutter-session-", 0) == 0 && n.size() > 4 &&
            n.compare(n.size() - 4, 4, ".txt") == 0) {
            names.push_back(n);
        }
    }
    closedir(d);
    if (names.size() <= static_cast<size_t>(kFeMaxKeptSessionLogs)) return;
    std::sort(names.begin(), names.end());
    size_t toDelete = names.size() - static_cast<size_t>(kFeMaxKeptSessionLogs);
    for (size_t i = 0; i < toDelete; ++i) {
        std::string full = logsDir + "/" + names[i];
        std::remove(full.c_str());
    }
}

void open_flutter_session_log(const std::string &cfgRoot)
{
    std::lock_guard<std::mutex> lg(g_fe_log_file_mutex);
    if (g_fe_log_file) return;
    std::string logsDir = cfgRoot + "/logs";
    mkdir(cfgRoot.c_str(), 0700);
    mkdir(logsDir.c_str(), 0700);
    time_t now = time(nullptr);
    struct tm tmUtc{};
    gmtime_r(&now, &tmUtc);
    char fname[96];
    snprintf(fname, sizeof(fname), "flutter-session-%04d%02d%02d-%02d%02d%02d.txt",
             tmUtc.tm_year + 1900, tmUtc.tm_mon + 1, tmUtc.tm_mday,
             tmUtc.tm_hour, tmUtc.tm_min, tmUtc.tm_sec);
    std::string fullPath = logsDir + "/" + fname;
    g_fe_log_file = fopen(fullPath.c_str(), "a");
    g_fe_log_file_bytes = 0;
    if (g_fe_log_file) {
        fprintf(g_fe_log_file, "=== OBS Android Direct Engine Session Start (UTC %04d-%02d-%02d %02d:%02d:%02d) ===\n",
                tmUtc.tm_year + 1900, tmUtc.tm_mon + 1, tmUtc.tm_mday,
                tmUtc.tm_hour, tmUtc.tm_min, tmUtc.tm_sec);
        fflush(g_fe_log_file);
        prune_old_flutter_logs_locked(logsDir);
    }
}

void close_flutter_session_log()
{
    std::lock_guard<std::mutex> lg(g_fe_log_file_mutex);
    if (g_fe_log_file) {
        fflush(g_fe_log_file);
        fclose(g_fe_log_file);
        g_fe_log_file = nullptr;
        g_fe_log_file_bytes = 0;
    }
}

void fe_log_handler(int level, const char *format, va_list args, void *)
{
    char buf[4096];
    vsnprintf(buf, sizeof(buf), format, args);
    int prio = level <= LOG_ERROR ? ANDROID_LOG_ERROR
             : level <= LOG_WARNING ? ANDROID_LOG_WARN
             : level <= LOG_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    __android_log_write(prio, "ObsDirectEngine", buf);
    const char *tag = level <= LOG_ERROR ? "ERR"
                    : level <= LOG_WARNING ? "WRN"
                    : level <= LOG_INFO ? "INF" : "DBG";
    std::lock_guard<std::mutex> lg(g_fe_log_file_mutex);
    if (g_fe_log_file && g_fe_log_file_bytes < kFeMaxLogFileBytes) {
        auto now = std::chrono::system_clock::now();
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(now.time_since_epoch()) % 1000;
        time_t sec = std::chrono::system_clock::to_time_t(now);
        struct tm tmUtc{};
        gmtime_r(&sec, &tmUtc);
        int written = fprintf(g_fe_log_file, "%02d:%02d:%02d.%03lld [%s] %s\n",
                              tmUtc.tm_hour, tmUtc.tm_min, tmUtc.tm_sec,
                              static_cast<long long>(ms.count()), tag, buf);
        if (written > 0) g_fe_log_file_bytes += static_cast<size_t>(written);
        if (level <= LOG_WARNING) fflush(g_fe_log_file);
    }
}

std::string obs_config_root()
{
    return g_files_dir + "/obs-studio";
}

std::string profile_dir_path()
{
    return obs_config_root() + "/basic/profiles/" + g_profile_dir_name;
}

std::string stream_profiles_file_path()
{
    return obs_config_root() + "/android-stream-profiles.json";
}

inline std::string trim_whitespace(const std::string &raw)
{
    return obs_flutter_trim_whitespace(raw);
}

std::string scene_file_path()
{
    return obs_config_root() + "/basic/scenes/" + g_scene_file_name;
}

std::string collection_filename(std::string id)
{
    if (id.empty() || id == "." || id == ".." || id.find_first_of("/\\\r\n") != std::string::npos)
        return {};
    if (id.size() <= 5 || id.compare(id.size() - 5, 5, ".json") != 0) id += ".json";
    return id;
}

struct CollectionEntry {
    std::string file;
    std::string name;
};

std::string collection_name(obs_data_t *root, const std::string &file)
{
    const char *name = obs_data_get_string(root, "name");
    return name && *name ? name : file.substr(0, file.size() - 5);
}

std::vector<CollectionEntry> read_collections()
{
    const std::string dir = obs_config_root() + "/basic/scenes/";
    std::vector<CollectionEntry> entries;
    if (DIR *d = opendir(dir.c_str())) {
        while (struct dirent *ent = readdir(d)) {
            const std::string file = ent->d_name;
            if (file.size() <= 5 || collection_filename(file) != file) continue;
            obs_data_t *root = obs_data_create_from_json_file_safe((dir + file).c_str(), "bak");
            if (!root) continue;
            entries.push_back({file, collection_name(root, file)});
            obs_data_release(root);
        }
        closedir(d);
    }
    return entries;
}

bool save_collection_selection(const std::string &file, const std::string &name)
{
    config_t *cfg = nullptr;
    const std::string path = obs_config_root() + "/user.ini";
    if (config_open(&cfg, path.c_str(), CONFIG_OPEN_ALWAYS) != CONFIG_SUCCESS || !cfg) return false;
    config_set_string(cfg, "Basic", "SceneCollection", name.c_str());
    config_set_string(cfg, "Basic", "SceneCollectionFile", file.c_str());
    const bool saved = config_save_safe(cfg, "tmp", nullptr) == CONFIG_SUCCESS;
    config_close(cfg);
    return saved;
}

void ensure_dir_recursive(const std::string &path)
{
    std::string cur;
    for (size_t i = 0; i < path.size(); ++i) {
        cur.push_back(path[i]);
        if (path[i] == '/' && cur.size() > 1) {
            mkdir(cur.c_str(), 0755);
        }
    }
    if (!cur.empty()) mkdir(cur.c_str(), 0755);
}

inline std::string normalize_stream_server(const std::string &raw)
{
    return obs_flutter_normalize_stream_server(raw);
}

inline std::string infer_platform_from_server(const std::string &server, const std::string &savedService)
{
    return obs_flutter_infer_platform_from_server(server, savedService);
}

void load_profile_and_service_config()
{
    // 1. Read user.ini to discover active ProfileDir and SceneCollectionFile
    g_scene_file_name = "Sin_título.json";
    g_scene_collection_name = "Sin título";
    config_t *userCfg = nullptr;
    std::string userIni = obs_config_root() + "/user.ini";
    if (config_open(&userCfg, userIni.c_str(), CONFIG_OPEN_EXISTING) == CONFIG_SUCCESS && userCfg) {
        const char *pdir = config_get_string(userCfg, "Basic", "ProfileDir");
        if (pdir && *pdir) g_profile_dir_name = pdir;
        const char *sfile = config_get_string(userCfg, "Basic", "SceneCollectionFile");
        const std::string file = collection_filename(sfile ? sfile : "");
        if (!file.empty()) g_scene_file_name = file;
        const char *sname = config_get_string(userCfg, "Basic", "SceneCollection");
        if (sname && *sname) g_scene_collection_name = sname;
        const char *thm = config_get_string(userCfg, "Appearance", "Theme");
        if (thm && *thm) g_cfg.themeId = thm;
        const char *lang = config_get_string(userCfg, "General", "Language");
        if (lang && *lang) g_cfg.language = normalize_language_code(lang);
        config_close(userCfg);
    }

    if (obs_data_t *root = obs_data_create_from_json_file_safe(scene_file_path().c_str(), "bak")) {
        const char *name = obs_data_get_string(root, "name");
        if (name && *name) g_scene_collection_name = name;
        obs_data_release(root);
    } else {
        const auto entries = read_collections();
        const auto match = std::find_if(entries.begin(), entries.end(), [](const CollectionEntry &entry) {
            return entry.name == g_scene_collection_name;
        });
        if (match != entries.end()) g_scene_file_name = match->file;
    }

    // 2. Read basic.ini for Video / Output / Audio settings
    config_t *basicCfg = nullptr;
    std::string basicIni = profile_dir_path() + "/basic.ini";
    if (config_open(&basicCfg, basicIni.c_str(), CONFIG_OPEN_EXISTING) == CONFIG_SUCCESS && basicCfg) {
        uint64_t bw = config_get_uint(basicCfg, "Video", "BaseCX");
        uint64_t bh = config_get_uint(basicCfg, "Video", "BaseCY");
        uint64_t ow = config_get_uint(basicCfg, "Video", "OutputCX");
        uint64_t oh = config_get_uint(basicCfg, "Video", "OutputCY");
        const char *fpsStr = config_get_string(basicCfg, "Video", "FPSCommon");
        if (bw >= 320 && bw <= 3840) g_cfg.baseW = uint32_t(bw);
        if (bh >= 240 && bh <= 2160) g_cfg.baseH = uint32_t(bh);
        if (ow >= 320 && ow <= 3840) g_cfg.outW = uint32_t(ow);
        else g_cfg.outW = g_cfg.baseW;
        if (oh >= 240 && oh <= 2160) g_cfg.outH = uint32_t(oh);
        else g_cfg.outH = g_cfg.baseH;
        if (fpsStr && *fpsStr) {
            int f = atoi(fpsStr);
            if (f >= 15 && f <= 60) g_cfg.fps = uint32_t(f);
        }

        // Respect the output mode selected in Qt: Simple and Advanced keep separate keys.
        const char *outputMode = config_get_string(basicCfg, "Output", "Mode");
        g_cfg.advancedOutput = outputMode && strcmp(outputMode, "Advanced") == 0;
        const char *primary = g_cfg.advancedOutput ? "AdvOut" : "SimpleOutput";
        const char *secondary = g_cfg.advancedOutput ? "SimpleOutput" : "AdvOut";

        uint64_t vb = config_get_uint(basicCfg, "SimpleOutput", "VBitrate");
        if (vb >= 500 && vb <= 25000) g_cfg.vBitrate = int(vb);
        uint64_t ab = config_get_uint(basicCfg, "SimpleOutput", "ABitrate");
        if (ab >= 64 && ab <= 320) g_cfg.aBitrate = int(ab);

        if (g_cfg.advancedOutput) {
            obs_data_t *settings = obs_data_create_from_json_file_safe((profile_dir_path() + "/streamEncoder.json").c_str(), "bak");
            const int64_t bitrate = settings ? obs_data_get_int(settings, "bitrate") : 0;
            if (bitrate >= 500 && bitrate <= 25000) g_cfg.vBitrate = int(bitrate);
            obs_data_release(settings);
            const uint64_t audio = config_get_uint(basicCfg, "AdvOut", "Track1Bitrate");
            if (audio >= 64 && audio <= 320) g_cfg.aBitrate = int(audio);
        }

        const char *enc = config_get_string(basicCfg, primary, g_cfg.advancedOutput ? "Encoder" : "StreamEncoder");
        if (!enc || !*enc)
            enc = config_get_string(basicCfg, secondary, g_cfg.advancedOutput ? "StreamEncoder" : "Encoder");
        if (enc && *enc) g_cfg.encoder = enc;

        const char *rpath = config_get_string(basicCfg, primary, g_cfg.advancedOutput ? "RecFilePath" : "FilePath");
        if (!rpath || !*rpath)
            rpath = config_get_string(basicCfg, secondary, g_cfg.advancedOutput ? "FilePath" : "RecFilePath");
        if (rpath && *rpath) g_cfg.recPath = rpath;

        const char *rfmt = config_get_string(basicCfg, primary, "RecFormat2");
        if (rfmt && *rfmt) {
            if (strcmp(rfmt, "hybrid_mp4") == 0) g_cfg.recFormat = "hybrid_mp4";
            else if (strcmp(rfmt, "hybrid_mov") == 0) g_cfg.recFormat = "hybrid_mov";
            else if (strstr(rfmt, "flv")) g_cfg.recFormat = "flv";
            else if (strstr(rfmt, "mov")) g_cfg.recFormat = "mov";
            else if (strcmp(rfmt, "mkv") == 0) g_cfg.recFormat = "mkv";
            else if (strcmp(rfmt, "mpegts") == 0 || strcmp(rfmt, "ts") == 0) g_cfg.recFormat = "ts";
            else if (strcmp(rfmt, "hls") == 0) g_cfg.recFormat = "hls";
            else g_cfg.recFormat = "mp4";
        }
        if (config_has_user_value(basicCfg, "Output", "AndroidHdr10"))
            g_cfg.hdr10 = config_get_bool(basicCfg, "Output", "AndroidHdr10");
        if (const char *tr = config_get_string(basicCfg, "Output", "AndroidHdrTransfer"); tr && *tr)
            g_cfg.hdrTransfer = tr;
        if (config_has_user_value(basicCfg, "Output", "AndroidMultitrackVideo"))
            g_cfg.multitrackVideo = config_get_bool(basicCfg, "Output", "AndroidMultitrackVideo");
        if (config_has_user_value(basicCfg, "Output", "AndroidMultitrackSubBitrate"))
            g_cfg.multitrackSubBitrate = int(std::clamp<int64_t>(config_get_int(basicCfg, "Output", "AndroidMultitrackSubBitrate"), 500, 8000));
        if (config_has_user_value(basicCfg, primary, "RecTracks")) {
            const uint64_t tracks = config_get_uint(basicCfg, primary, "RecTracks");
            if (tracks > 0 && tracks <= 0x3F) g_cfg.recTracks = uint32_t(tracks);
        }

        if (config_has_user_value(basicCfg, "Output", "Reconnect")) {
            g_cfg.reconnect = config_get_bool(basicCfg, "Output", "Reconnect");
        }

        uint64_t sr = config_get_uint(basicCfg, "Audio", "SampleRate");
        if (sr == 44100 || sr == 48000) g_cfg.sampleRate = uint32_t(sr);
        const char *ch = config_get_string(basicCfg, "Audio", "ChannelSetup");
        if (ch && *ch) g_cfg.channels = ch;

        config_close(basicCfg);
    }

    // 3. Load saved per-platform stream servers & keys (empty on first use)
    g_cfg.streamProfiles.clear();
    if (obs_data_t *profJson = obs_data_create_from_json_file_safe(stream_profiles_file_path().c_str(), "bak")) {
        const char *raw = obs_data_get_json(profJson);
        if (raw && *raw) {
            auto parsed = nlohmann::json::parse(raw, nullptr, false);
            if (parsed.is_object()) {
                for (auto it = parsed.begin(); it != parsed.end(); ++it) {
                    if (!it.value().is_object()) continue;
                    std::string srv = normalize_stream_server(it.value().value("server", std::string{}));
                    std::string ky = trim_whitespace(it.value().value("key", std::string{}));
                    if (!srv.empty() || !ky.empty()) {
                        g_cfg.streamProfiles[it.key()] = {srv, ky};
                    }
                }
            }
        }
        obs_data_release(profJson);
    }

    // 4. Read service.json for active streaming platform/server/key
    std::string svcPath = profile_dir_path() + "/service.json";
    obs_data_t *svcJson = obs_data_create_from_json_file_safe(svcPath.c_str(), "bak");
    if (svcJson) {
        obs_data_t *s = obs_data_get_obj(svcJson, "settings");
        if (s) {
            const char *srv = obs_data_get_string(s, "server");
            const char *key = obs_data_get_string(s, "key");
            if (!key || !*key) key = obs_data_get_string(s, "bearer_token");
            const char *svcName = obs_data_get_string(s, "service");
            const char *savedPlat = obs_data_get_string(s, "platform");
            const char *svcType = obs_data_get_string(svcJson, "type");
            g_cfg.server = srv ? normalize_stream_server(srv) : std::string{};
            g_cfg.key = key ? trim_whitespace(key) : std::string{};
            if (savedPlat && *savedPlat) {
                g_cfg.platform = savedPlat;
            } else {
                g_cfg.platform = infer_platform_from_server(
                    g_cfg.server, (svcName && *svcName) ? svcName : (svcType ? svcType : ""));
            }
            if ((!g_cfg.server.empty() || !g_cfg.key.empty()) &&
                g_cfg.streamProfiles.find(g_cfg.platform) == g_cfg.streamProfiles.end()) {
                g_cfg.streamProfiles[g_cfg.platform] = {g_cfg.server, g_cfg.key};
            }
            obs_data_release(s);
        }
        obs_data_release(svcJson);
    }
}

void save_stream_profiles_config()
{
    ensure_dir_recursive(obs_config_root());
    nlohmann::json root = nlohmann::json::object();
    for (const auto &kv : g_cfg.streamProfiles) {
        const std::string srv = normalize_stream_server(kv.second.server);
        const std::string ky = trim_whitespace(kv.second.key);
        if (kv.first.empty() || (srv.empty() && ky.empty())) continue;
        root[kv.first] = {{"server", srv}, {"key", ky}};
    }
    const std::string dump = root.dump();
    obs_data_t *data = obs_data_create_from_json(dump.c_str());
    if (data) {
        obs_data_save_json_safe(data, stream_profiles_file_path().c_str(), "tmp", "bak");
        obs_data_release(data);
    }
}

void save_theme_config()
{
    // Save Theme into user.ini so Qt Escritorio & Flutter share the exact OBS Studio theme
    if (g_cfg.themeId.empty()) return;
    config_t *userCfg = nullptr;
    std::string userIni = obs_config_root() + "/user.ini";
    if (config_open(&userCfg, userIni.c_str(), CONFIG_OPEN_ALWAYS) == CONFIG_SUCCESS && userCfg) {
        config_set_string(userCfg, "Appearance", "Theme", g_cfg.themeId.c_str());
        config_save_safe(userCfg, "tmp", nullptr);
        config_close(userCfg);
    }
}

bool save_language_config()
{
    // Save Language into user.ini [General] Language so Qt Escritorio & Flutter share the exact OBS Studio language
    const std::string norm = normalize_language_code(g_cfg.language.c_str());
    g_cfg.language = norm;
    ensure_dir_recursive(obs_config_root());
    config_t *userCfg = nullptr;
    std::string userIni = obs_config_root() + "/user.ini";
    if (config_open(&userCfg, userIni.c_str(), CONFIG_OPEN_ALWAYS) == CONFIG_SUCCESS && userCfg) {
        config_set_string(userCfg, "General", "Language", norm.c_str());
        const bool ok = config_save_safe(userCfg, "tmp", nullptr) == CONFIG_SUCCESS;
        config_close(userCfg);
        return ok;
    }
    return false;
}

// Writes only the basic.ini keys the user changed in Flutter, into the output mode Qt uses.
// Unchanged Simple/Advanced settings configured in Qt are never overwritten.
void save_basic_config(const DirectSettings &prev)
{
    config_t *basicCfg = nullptr;
    std::string basicIni = profile_dir_path() + "/basic.ini";
    if (config_open(&basicCfg, basicIni.c_str(), CONFIG_OPEN_ALWAYS) != CONFIG_SUCCESS || !basicCfg) return;
    bool dirty = false;
    if (g_cfg.baseW != prev.baseW || g_cfg.baseH != prev.baseH || g_cfg.outW != prev.outW ||
        g_cfg.outH != prev.outH || g_cfg.fps != prev.fps) {
        config_set_uint(basicCfg, "Video", "BaseCX", g_cfg.baseW);
        config_set_uint(basicCfg, "Video", "BaseCY", g_cfg.baseH);
        config_set_uint(basicCfg, "Video", "OutputCX", g_cfg.outW);
        config_set_uint(basicCfg, "Video", "OutputCY", g_cfg.outH);
        config_set_string(basicCfg, "Video", "FPSCommon", std::to_string(g_cfg.fps).c_str());
        dirty = true;
    }
    if (g_cfg.vBitrate != prev.vBitrate) {
        if (!g_cfg.advancedOutput) config_set_uint(basicCfg, "SimpleOutput", "VBitrate", g_cfg.vBitrate);
        if (g_cfg.advancedOutput) {
            const std::string path = profile_dir_path() + "/streamEncoder.json";
            obs_data_t *settings = obs_data_create_from_json_file_safe(path.c_str(), "bak");
            if (!settings) settings = obs_data_create();
            obs_data_set_int(settings, "bitrate", g_cfg.vBitrate);
            obs_data_save_json_safe(settings, path.c_str(), "tmp", "bak");
            obs_data_release(settings);
        }
        dirty = true;
    }
    if (g_cfg.aBitrate != prev.aBitrate) {
        config_set_uint(basicCfg, g_cfg.advancedOutput ? "AdvOut" : "SimpleOutput", g_cfg.advancedOutput ? "Track1Bitrate" : "ABitrate", g_cfg.aBitrate);
        dirty = true;
    }
    const char *sec = g_cfg.advancedOutput ? "AdvOut" : "SimpleOutput";
    if (g_cfg.encoder != prev.encoder) {
        if (g_cfg.advancedOutput) {
            config_set_string(basicCfg, "AdvOut", "Encoder", g_cfg.encoder.c_str());
        } else {
            config_set_string(basicCfg, "SimpleOutput", "StreamEncoder", g_cfg.encoder.c_str());
            config_set_string(basicCfg, "SimpleOutput", "RecEncoder", g_cfg.encoder.c_str());
        }
        dirty = true;
    }
    if (g_cfg.recPath != prev.recPath) {
        config_set_string(basicCfg, sec, g_cfg.advancedOutput ? "RecFilePath" : "FilePath", g_cfg.recPath.c_str());
        dirty = true;
    }
    if (g_cfg.recFormat != prev.recFormat) {
        const char *mapped = g_cfg.recFormat == "ts" ? "mpegts" : g_cfg.recFormat.c_str();
        config_set_string(basicCfg, sec, "RecFormat2", mapped);
        dirty = true;
    }
    if (g_cfg.hdr10 != prev.hdr10) {
        config_set_bool(basicCfg, "Output", "AndroidHdr10", g_cfg.hdr10);
        dirty = true;
    }
    if (g_cfg.hdrTransfer != prev.hdrTransfer) {
        config_set_string(basicCfg, "Output", "AndroidHdrTransfer", g_cfg.hdrTransfer.c_str());
        dirty = true;
    }
    if (g_cfg.multitrackVideo != prev.multitrackVideo) {
        config_set_bool(basicCfg, "Output", "AndroidMultitrackVideo", g_cfg.multitrackVideo);
        dirty = true;
    }
    if (g_cfg.multitrackSubBitrate != prev.multitrackSubBitrate) {
        config_set_int(basicCfg, "Output", "AndroidMultitrackSubBitrate", g_cfg.multitrackSubBitrate);
        dirty = true;
    }
    if (g_cfg.recTracks != prev.recTracks) {
        config_set_uint(basicCfg, sec, "RecTracks", g_cfg.recTracks & 0x3F);
        dirty = true;
    }
    if (g_cfg.reconnect != prev.reconnect) {
        config_set_bool(basicCfg, "Output", "Reconnect", g_cfg.reconnect);
        dirty = true;
    }
    if (g_cfg.sampleRate != prev.sampleRate || g_cfg.channels != prev.channels) {
        config_set_uint(basicCfg, "Audio", "SampleRate", g_cfg.sampleRate);
        config_set_string(basicCfg, "Audio", "ChannelSetup", g_cfg.channels.c_str());
        dirty = true;
    }
    if (dirty) config_save_safe(basicCfg, "tmp", nullptr);
    config_close(basicCfg);
}

void save_profile_and_service_config()
{
    ensure_dir_recursive(profile_dir_path());

    // Preserve the service type, authentication and settings not editable by Flutter.
    // A theme change or an unchanged shutdown must not rewrite service.json at all.
    std::string svcPath = profile_dir_path() + "/service.json";
    obs_data_t *svcJson = obs_data_create_from_json_file_safe(svcPath.c_str(), "bak");
    const bool newService = !svcJson;
    if (!svcJson) {
        svcJson = obs_data_create();
        obs_data_set_string(svcJson, "type", "rtmp_custom");
    }
    obs_data_t *s = obs_data_get_obj(svcJson, "settings");
    if (!s) s = obs_data_create();
    const bool isHlsServer = (g_cfg.server.rfind("hls://", 0) == 0 ||
                              g_cfg.platform == "hls_lan" ||
                              g_cfg.platform == "hls" ||
                              g_cfg.server.find("http_upload_hls") != std::string::npos ||
                              (g_cfg.server.size() > 5 && g_cfg.server.rfind(".m3u8") == g_cfg.server.size() - 5));
    const bool isWhipServer = !isHlsServer && (g_cfg.server.rfind("whip://", 0) == 0 ||
                               g_cfg.server.rfind("https://", 0) == 0 ||
                               g_cfg.server.rfind("http://", 0) == 0 ||
                               g_cfg.platform == "whip");
    const std::string desiredType = isWhipServer ? "whip_custom" : "rtmp_custom";
    const char *existingType = obs_data_get_string(svcJson, "type");
    const char *existingKey = isWhipServer ? obs_data_get_string(s, "bearer_token") : obs_data_get_string(s, "key");
    const char *existingPlat = obs_data_get_string(s, "platform");
    const bool changed = newService || g_cfg.server != obs_data_get_string(s, "server")
        || g_cfg.key != (existingKey ? existingKey : "")
        || g_cfg.platform != (existingPlat ? existingPlat : "")
        || (!existingType || desiredType != existingType);
    if (!changed) {
        obs_data_release(s);
        obs_data_release(svcJson);
        return;
    }
    obs_data_set_string(svcJson, "type", desiredType.c_str());
    obs_data_set_string(s, "server", g_cfg.server.c_str());
    obs_data_set_string(s, "platform", g_cfg.platform.c_str());
    if (isWhipServer) {
        obs_data_set_string(s, "bearer_token", g_cfg.key.c_str());
    } else {
        obs_data_set_string(s, "key", g_cfg.key.c_str());
    }
    if (newService) {
        obs_data_set_bool(s, "use_auth", false);
        obs_data_set_bool(s, "bwtest", false);
    }
    obs_data_set_obj(svcJson, "settings", s);
    obs_data_save_json_safe(svcJson, svcPath.c_str(), "tmp", "bak");
    obs_data_release(s);
    obs_data_release(svcJson);
}

// Retain unavailable plugin filters once, including filters on global audio devices.
void preserve_unloaded_filters(obs_data_t *current, obs_data_t *previous)
{
    obs_data_array_t *oldFilters = previous ? obs_data_get_array(previous, "filters") : nullptr;
    if (!oldFilters) return;
    obs_data_array_t *filters = obs_data_get_array(current, "filters");
    if (!filters) filters = obs_data_array_create();
    for (size_t i = 0; i < obs_data_array_count(oldFilters); ++i) {
        obs_data_t *old = obs_data_array_item(oldFilters, i);
        const char *id = obs_data_get_string(old, "id");
        bool present = false;
        for (size_t k = 0; k < obs_data_array_count(filters); ++k) {
            obs_data_t *item = obs_data_array_item(filters, k);
            present = strcmp(obs_data_get_string(item, "name"), obs_data_get_string(old, "name")) == 0;
            obs_data_release(item);
            if (present) break;
        }
        if (id && *id && !obs_get_source_output_flags(id) && !present) obs_data_array_push_back(filters, old);
        obs_data_release(old);
    }
    obs_data_set_array(current, "filters", filters);
    obs_data_array_release(filters);
    obs_data_array_release(oldFilters);
}

void preserve_collection_filters(obs_data_array_t *current, obs_data_array_t *previous)
{
    for (size_t i = 0; i < obs_data_array_count(current); ++i) {
        obs_data_t *source = obs_data_array_item(current, i);
        const char *uuid = obs_data_get_string(source, "uuid");
        const char *name = obs_data_get_string(source, "name");
        for (size_t j = 0; j < obs_data_array_count(previous); ++j) {
            obs_data_t *old = obs_data_array_item(previous, j);
            const char *oldUuid = obs_data_get_string(old, "uuid");
            const char *oldName = obs_data_get_string(old, "name");
            const bool match = (uuid && *uuid && oldUuid && strcmp(uuid, oldUuid) == 0)
                || (name && *name && oldName && strcmp(name, oldName) == 0);
            if (match) preserve_unloaded_filters(source, old);
            obs_data_release(old);
            if (match) break;
        }
        obs_data_release(source);
    }
}

bool save_scene_collection_merged_locked()
{
    if (!obs_initialized() || !g_fe_active) return false;
    ensure_dir_recursive(obs_config_root() + "/basic/scenes");
    std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");
    obs_data_array_t *prevSources = obs_data_array_create();
    if (root) {
        for (const char *key : {"sources", "groups"}) {
            obs_data_array_t *old = obs_data_get_array(root, key);
            if (old) obs_data_array_push_back_array(prevSources, old);
            obs_data_array_release(old);
        }
    } else {
        root = obs_data_create();
    }
    obs_data_set_string(root, "name", g_scene_collection_name.c_str());

    // Collect global output-channel audio sources (channels 1..6) so they are saved ONLY
    // under DesktopAudioDevice1..AuxAudioDevice4 and never duplicated inside sources[].
    std::unordered_set<obs_source_t *> globalAudioPtrs;
    const char *chNames[6] = {
        "DesktopAudioDevice1", "DesktopAudioDevice2",
        "AuxAudioDevice1", "AuxAudioDevice2", "AuxAudioDevice3", "AuxAudioDevice4"
    };
    for (int i = 0; i < 6; ++i) {
        obs_source_t *src = obs_get_output_source(uint32_t(i + 1));
        if (src) {
            globalAudioPtrs.insert(src);
            obs_data_t *d = obs_save_source(src);
            if (d) {
                obs_data_t *previous = obs_data_get_obj(root, chNames[i]);
                preserve_unloaded_filters(d, previous);
                obs_data_release(previous);
                obs_data_set_obj(root, chNames[i], d);
                obs_data_release(d);
            }
            obs_source_release(src);
        } else {
            obs_data_erase(root, chNames[i]);
        }
    }

    obs_data_array_t *newSources = obs_save_sources_filtered(
        [](void *param, obs_source_t *src) -> bool {
            auto *skip = static_cast<std::unordered_set<obs_source_t *> *>(param);
            return !obs_source_is_group(src) && skip->count(src) == 0;
        },
        &globalAudioPtrs);
    obs_data_array_t *newGroups = obs_save_sources_filtered(
        [](void *, obs_source_t *src) -> bool { return obs_source_is_group(src); }, nullptr);
    preserve_collection_filters(newSources, prevSources);
    preserve_collection_filters(newGroups, prevSources);
    // Match Qt's collection contract, replacing stale groups rather than retaining them.
    obs_data_set_array(root, "sources", newSources);
    obs_data_set_array(root, "groups", newGroups);
    obs_data_array_release(newSources);
    obs_data_array_release(newGroups);
    obs_data_array_release(prevSources);

    // Restore the canvas UUID before loading secondary scenes in either frontend.
    if (g_vertical_layout_canvas) {
        auto *canvases = obs_data_get_array(root, "canvases");
        if (!canvases) canvases = obs_data_array_create();
        obs_data_t *layout = nullptr;
        for (size_t i = 0; i < obs_data_array_count(canvases); ++i) {
            auto *entry = obs_data_array_item(canvases, i);
            auto *info = obs_data_get_obj(entry, "info");
            bool match = info && strcmp(obs_data_get_string(info, "name"), "OBS Android 9:16") == 0;
            obs_data_release(info);
            if (match) {
                layout = entry;
                break;
            }
            obs_data_release(entry);
        }
        if (!layout) {
            layout = obs_data_create();
            obs_data_array_push_back(canvases, layout);
        }
        auto *info = obs_save_canvas(g_vertical_layout_canvas);
        obs_data_set_obj(layout, "info", info);
        obs_data_release(info);
        obs_data_release(layout);
        obs_data_set_array(root, "canvases", canvases);
        obs_data_array_release(canvases);
    }
    if (!g_active_scene_name.empty()) {
        obs_data_set_string(root, "current_program_scene", g_active_scene_name.c_str());
        obs_data_set_string(root, "current_scene",
            (g_fe_studio_mode && !g_preview_scene_name.empty())
                ? g_preview_scene_name.c_str()
                : g_active_scene_name.c_str());
    }
    if (g_transition) {
        obs_data_set_string(root, "current_transition", g_transition_name.c_str());
        obs_data_set_string(root, "android_current_transition_id", g_transition_id.c_str());
        obs_data_set_int(root, "transition_duration", g_transition_duration);
        obs_data_array_t *previous = obs_data_get_array(root, "transitions");
        obs_data_array_t *updated = obs_data_array_create();
        obs_data_t *settings = obs_source_get_settings(g_transition);
        bool matched = false;
        for (size_t i = 0; i < obs_data_array_count(previous); ++i) {
            obs_data_t *entry = obs_data_array_item(previous, i);
            if (g_transition_name == obs_data_get_string(entry, "name") &&
                g_transition_id == obs_data_get_string(entry, "id")) {
                obs_data_set_obj(entry, "settings", settings);
                matched = true;
            }
            obs_data_array_push_back(updated, entry);
            obs_data_release(entry);
        }
        if (!matched && obs_source_configurable(g_transition)) {
            obs_data_t *entry = obs_data_create();
            obs_data_set_string(entry, "name", g_transition_name.c_str());
            obs_data_set_string(entry, "id", g_transition_id.c_str());
            obs_data_set_obj(entry, "settings", settings);
            obs_data_array_push_back(updated, entry);
            obs_data_release(entry);
        }
        obs_data_set_array(root, "transitions", updated);
        obs_data_array_release(updated);
        obs_data_array_release(previous);
        obs_data_release(settings);
    }
    android_frontend_save(root, true);
    const bool saved = obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
    obs_data_release(root);
    if (saved) g_fe_scenes_dirty = false;
    return saved;
}

bool fe_is_replay_active()
{
    char buf[512]{};
    if (obs_android_replay_get_stats(buf, sizeof(buf)) && std::strstr(buf, "\"active\":true") != nullptr) {
        return true;
    }
    return obs_android_vertical_is_backtrack_active();
}

void save_bug_slots_to_disk_locked();

void fe_save_state_cb()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (!g_fe_active) return;
    if (g_fe_scenes_dirty) {
        save_scene_collection_merged_locked();
    }
    save_bug_slots_to_disk_locked();
}

bool save_collection_for_ui_switch()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (!g_fe_active) return false;
    if (g_fe_scenes_dirty && !save_scene_collection_merged_locked()) return false;

    const std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");
    if (!root) {
        if (!save_scene_collection_merged_locked()) return false;
    } else {
        const char *name = obs_data_get_string(root, "name");
        const bool needsName = !name || g_scene_collection_name != name;
        if (needsName) obs_data_set_string(root, "name", g_scene_collection_name.c_str());
        const bool saved = !needsName || obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
        obs_data_release(root);
        if (!saved) return false;
    }
    return save_collection_selection(g_scene_file_name, g_scene_collection_name);
}

void load_single_plugin(const char *soName, const char *dataSubdir)
{
    std::string bin = g_lib_dir + "/" + soName;
    struct stat st{};
    // Support both extracted nativeLibraryDir (legacy) and uncompressed APK mmap (useLegacyPackaging=false).
    const char *openPath = (stat(bin.c_str(), &st) == 0) ? bin.c_str() : soName;
    std::string data = (dataSubdir && *dataSubdir)
        ? (g_files_dir + "/obs-modules/core/" + dataSubdir)
        : g_files_dir;
    obs_module_t *mod = nullptr;
    int rc = obs_open_module(&mod, openPath, data.c_str());
    if (rc == MODULE_SUCCESS && mod) {
        if (obs_init_module(mod)) {
            __android_log_print(ANDROID_LOG_INFO, "ObsDirectEngine", "Loaded plugin: %s", soName);
        }
    } else {
        __android_log_print(ANDROID_LOG_WARN, "ObsDirectEngine", "Skipped plugin %s (rc=%d)", soName, rc);
    }
}

void register_android_builtin_sources()
{
    if (g_fe_android_registered) { android_scene_warmup_start(); return; }
    g_fe_android_registered = true;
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
}

void load_scene_collection_from_disk()
{
    std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");

    if (root) android_frontend_save(root, false, true);
    const bool savedCollection = root != nullptr;
    std::string loadedProg, loadedPrev, sharedTransitionName;
    bool sharedTransition = false;
    obs_data_t *sharedTransitionSettings = nullptr;
    g_transition_id = "fade_transition";
    g_transition_duration = 300;
    g_stinger_path.clear();
    g_stinger_point_ms = 300;
    if (root) {
        // Restore the secondary scene namespace before libobs resolves each scene's canvas UUID.
        obs_data_array_t *canvases = obs_data_get_array(root, "canvases");
        for (size_t i = 0; i < obs_data_array_count(canvases) && !g_vertical_layout_canvas; ++i) {
            obs_data_t *entry = obs_data_array_item(canvases, i);
            obs_data_t *data = obs_data_get_obj(entry, "info");
            if (data && strcmp(obs_data_get_string(data, "name"), "OBS Android 9:16") == 0)
                g_vertical_layout_canvas = obs_load_canvas(data);
            obs_data_release(data);
            obs_data_release(entry);
        }
        obs_data_array_release(canvases);
        // Load global desktop/aux audio channels (1..6) and track their UUIDs/names
        // so we never create duplicate "Mic/Aux 3" / "Audio del escritorio 3" entries.
        std::unordered_set<std::string> globalUuids;
        std::unordered_set<std::string> globalNames;
        const char *chNames[6] = {
            "DesktopAudioDevice1", "DesktopAudioDevice2",
            "AuxAudioDevice1", "AuxAudioDevice2", "AuxAudioDevice3", "AuxAudioDevice4"
        };
        for (int i = 0; i < 6; ++i) {
            obs_source_t *existingCh = obs_get_output_source(uint32_t(i + 1));
            if (existingCh) {
                const char *eu = obs_source_get_uuid(existingCh);
                const char *en = obs_source_get_name(existingCh);
                if (eu && *eu) globalUuids.insert(eu);
                if (en && *en) globalNames.insert(en);
                obs_source_release(existingCh);
                continue;
            }
            obs_data_t *chObj = obs_data_get_obj(root, chNames[i]);
            if (chObj) {
                const char *cu = obs_data_get_string(chObj, "uuid");
                const char *cn = obs_data_get_string(chObj, "name");
                if (cu && *cu) globalUuids.insert(cu);
                if (cn && *cn) globalNames.insert(cn);
                obs_source_t *src = obs_load_source(chObj);
                if (src) {
                    obs_set_output_source(uint32_t(i + 1), src);
                    obs_source_release(src);
                }
                obs_data_release(chObj);
            }
        }

        // Qt stores groups separately. All objects must exist before any scene items load.
        obs_data_array_t *sources = obs_data_array_create();
        for (const char *key : {"sources", "groups"}) {
            obs_data_array_t *part = obs_data_get_array(root, key);
            if (part) obs_data_array_push_back_array(sources, part);
            obs_data_array_release(part);
        }
        obs_data_array_t *dedup = obs_data_array_create();
        for (size_t i = 0; i < obs_data_array_count(sources); ++i) {
            obs_data_t *item = obs_data_array_item(sources, i);
            const char *uuid = obs_data_get_string(item, "uuid");
            const char *name = obs_data_get_string(item, "name");
            const bool duplicate = (uuid && *uuid && globalUuids.count(uuid))
                || (name && *name && globalNames.count(name));
            if (!duplicate) {
                obs_data_array_push_back(dedup, item);
                if (uuid && *uuid) globalUuids.insert(uuid);
                if (name && *name) globalNames.insert(name);
            }
            obs_data_release(item);
        }
        obs_load_sources(dedup, nullptr, nullptr);
        obs_data_array_release(dedup);
        obs_data_array_release(sources);

        const char *cp = obs_data_get_string(root, "current_program_scene");
        const char *cs = obs_data_get_string(root, "current_scene");
        if (cp && *cp) loadedProg = cp;
        if (cs && *cs) loadedPrev = cs;
        if (loadedProg.empty()) loadedProg = loadedPrev;
        if (loadedPrev.empty()) loadedPrev = loadedProg;
        sharedTransitionName = obs_data_get_string(root, "current_transition");
        if (!sharedTransitionName.empty()) {
            sharedTransition = true;
            const char *stableId = obs_data_get_string(root, "android_current_transition_id");
            if (stableId && *stableId) g_transition_id = stableId;
            else if (sharedTransitionName == "Cut" || sharedTransitionName == "Corte") g_transition_id = "cut_transition";
            obs_data_array_t *entries = obs_data_get_array(root, "transitions");
            for (size_t i = 0; i < obs_data_array_count(entries); ++i) {
                obs_data_t *entry = obs_data_array_item(entries, i);
                if (sharedTransitionName == obs_data_get_string(entry, "name")) {
                    const char *id = obs_data_get_string(entry, "id");
                    if (id && *id) g_transition_id = id;
                    sharedTransitionSettings = obs_data_get_obj(entry, "settings");
                    obs_data_release(entry);
                    break;
                }
                obs_data_release(entry);
            }
            obs_data_array_release(entries);
            const int duration = int(obs_data_get_int(root, "transition_duration"));
            if (duration >= 50 && duration <= 5000) g_transition_duration = duration;
            if (sharedTransitionSettings && g_transition_id == "obs_stinger_transition") {
                g_stinger_path = obs_data_get_string(sharedTransitionSettings, "path");
                g_stinger_point_ms = int(obs_data_get_int(sharedTransitionSettings, "transition_point"));
            }
        }
    }

    // Collect available scenes
    std::vector<std::string> sceneNames;
    obs_enum_scenes(
        [](void *param, obs_source_t *src) -> bool {
            if (!obs_source_is_scene(src)) return true;
            auto *vec = static_cast<std::vector<std::string> *>(param);
            const char *nm = obs_source_get_name(src);
            if (nm && *nm) vec->emplace_back(nm);
            return true;
        },
        &sceneNames);

    // First-run fallback if no scenes exist on disk yet
    if (sceneNames.empty()) {
        obs_scene_t *s1 = obs_scene_create("Escena 1");
        if (s1) {
            obs_source_t *cam = obs_source_create("android_camera", "Cámara (Android)", nullptr, nullptr);
            if (cam) {
                obs_sceneitem_t *camItem = obs_scene_add(s1, cam);
                obs_video_info ovi{};
                if (camItem && obs_get_video_info(&ovi) && ovi.base_width > 0 && ovi.base_height > 0) {
                    obs_transform_info tf{};
                    vec2_set(&tf.pos, 0.0f, 0.0f);
                    vec2_set(&tf.scale, 1.0f, 1.0f);
                    vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                    tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                    tf.bounds_alignment = OBS_ALIGN_CENTER;
                    tf.bounds_type = OBS_BOUNDS_SCALE_INNER;
                    obs_sceneitem_set_info2(camItem, &tf);
                    obs_sceneitem_set_scale_filter(camItem, OBS_SCALE_BICUBIC);
                }
                obs_source_release(cam);
            }
            sceneNames.emplace_back("Escena 1");
            obs_scene_release(s1);
        }
        obs_source_t *mic = savedCollection ? nullptr
            : obs_source_create("android_microphone", "Micrófono", nullptr, nullptr);
        if (mic) {
            obs_set_output_source(3, mic);
            obs_source_release(mic);
        }
    }

    if (loadedProg.empty() || std::find(sceneNames.begin(), sceneNames.end(), loadedProg) == sceneNames.end()) {
        loadedProg = sceneNames.front();
    }
    if (loadedPrev.empty() || std::find(sceneNames.begin(), sceneNames.end(), loadedPrev) == sceneNames.end()) {
        loadedPrev = loadedProg;
    }

    g_active_scene_name = loadedProg;
    g_preview_scene_name = loadedPrev;

    // Migrate the former mobile-only preferences only when the collection has no selection.
    if (!sharedTransition) {
        std::string trPath = obs_config_root() + "/android-flutter-transitions.json";
        obs_data_t *trJson = obs_data_create_from_json_file_safe(trPath.c_str(), "bak");
        if (trJson) {
            const char *tid = obs_data_get_string(trJson, "id");
            if (tid && *tid) g_transition_id = tid;
            int dur = int(obs_data_get_int(trJson, "duration"));
            if (dur >= 50 && dur <= 5000) g_transition_duration = dur;
            const char *sp = obs_data_get_string(trJson, "stingerPath");
            if (sp) g_stinger_path = sp;
            int spm = int(obs_data_get_int(trJson, "stingerPointMs"));
            if (spm >= 0 && spm <= 15000) g_stinger_point_ms = spm;
            obs_data_release(trJson);
        }
    }

    auto friendly_tr_name = [](const std::string &id) -> std::string {
        if (id == "cut_transition") return "Corte";
        if (id == "fade_transition") return "Fundido";
        if (id == "android_move_transition") return "Move Transition";
        if (id == "obs_stinger_transition") return "Stinger";
        if (id == "swipe_transition") return "Deslizamiento";
        if (id == "slide_transition") return "Diapositiva";
        if (id == "fade_to_color_transition") return "Desvanecimiento a color";
        if (id == "wipe_transition") return "Luma Wipe";
        return id;
    };
    g_transition_name = sharedTransitionName.empty() ? friendly_tr_name(g_transition_id) : sharedTransitionName;

    obs_data_t *tSet = sharedTransitionSettings ? sharedTransitionSettings : obs_data_create();
    if (g_transition_id == "obs_stinger_transition" && !g_stinger_path.empty()) {
        obs_data_set_string(tSet, "path", g_stinger_path.c_str());
        obs_data_set_int(tSet, "transition_point", g_stinger_point_ms);
        obs_data_set_int(tSet, "tp_type", 0);
    }
    g_transition = obs_source_create_private(g_transition_id.c_str(), g_transition_name.c_str(), tSet);
    obs_data_release(tSet);
    if (!g_transition) {
        g_transition_id = "fade_transition";
        g_transition_name = "Fundido";
        g_transition = obs_source_create_private("fade_transition", "Fundido", nullptr);
    }
    if (!g_transition) {
        g_transition_id = "cut_transition";
        g_transition_name = "Corte";
        g_transition = obs_source_create_private("cut_transition", "Corte", nullptr);
    }
    if (g_transition) {
        obs_source_t *progSrc = obs_get_source_by_name(g_active_scene_name.c_str());
        if (progSrc) {
            obs_transition_set(g_transition, progSrc);
            obs_source_release(progSrc);
        }
        obs_set_output_source(0, g_transition);
    }
    sync_studio_preview_showing_locked();
    obs_flutter_sync_vertical(true);
    if (root) android_frontend_save(root, false);
    obs_data_release(root);
    android_frontend_event(OBS_FRONTEND_EVENT_SCENE_COLLECTION_CHANGED);
}

bool apply_direct_transition_locked(const std::string &id, int durationMs,
                                    const std::string &stingerPath, int stingerPointMs)
{
    if (!obs_initialized()) return false;
    std::string targetId = id.empty() ? g_transition_id : id;
    int dur = std::clamp(durationMs > 0 ? durationMs : g_transition_duration, 50, 5000);
    std::string sp = !stingerPath.empty() ? stingerPath : g_stinger_path;
    int spm = (stingerPointMs >= 0) ? std::clamp(stingerPointMs, 0, 15000) : g_stinger_point_ms;

    auto friendly_name = [](const std::string &tid) -> std::string {
        if (tid == "cut_transition") return "Corte";
        if (tid == "fade_transition") return "Fundido";
        if (tid == "android_move_transition") return "Move Transition";
        if (tid == "obs_stinger_transition") return "Stinger";
        if (tid == "swipe_transition") return "Deslizamiento";
        if (tid == "slide_transition") return "Diapositiva";
        if (tid == "fade_to_color_transition") return "Desvanecimiento a color";
        if (tid == "wipe_transition") return "Luma Wipe";
        return tid;
    };
    std::string name = friendly_name(targetId);

    obs_data_t *tSet = obs_data_create();
    if (targetId == "obs_stinger_transition" && !sp.empty()) {
        obs_data_set_string(tSet, "path", sp.c_str());
        obs_data_set_int(tSet, "transition_point", spm);
        obs_data_set_int(tSet, "tp_type", 0);
    }
    obs_source_t *next = obs_source_create_private(targetId.c_str(), name.c_str(), tSet);
    obs_data_release(tSet);
    if (!next) return false;

    obs_source_t *progSrc = obs_get_source_by_name(g_active_scene_name.c_str());
    if (progSrc) {
        obs_transition_set(next, progSrc);
        obs_source_release(progSrc);
    }
    obs_set_output_source(0, next);
    if (g_override_transition) {
        obs_source_release(g_override_transition);
        g_override_transition = nullptr;
    }
    if (g_transition) {
        obs_source_release(g_transition);
    }
    g_transition = next;
    g_transition_id = targetId;
    g_transition_name = name;
    g_transition_duration = dur;
    g_stinger_path = sp;
    g_stinger_point_ms = spm;

    // Keep the collection as the shared authority used by Qt, Compose and Flutter.
    const bool collectionSaved = save_scene_collection_merged_locked();
    // Retain a legacy fallback for collections created by older builds.
    ensure_dir_recursive(obs_config_root());
    obs_data_t *trJson = obs_data_create();
    obs_data_set_string(trJson, "id", g_transition_id.c_str());
    obs_data_set_int(trJson, "duration", g_transition_duration);
    obs_data_set_string(trJson, "stingerPath", g_stinger_path.c_str());
    obs_data_set_int(trJson, "stingerPointMs", g_stinger_point_ms);
    obs_data_save_json_safe(trJson, (obs_config_root() + "/android-flutter-transitions.json").c_str(), "tmp", "bak");
    obs_data_release(trJson);
    return collectionSaved;
}

static void start_transition_to_scene_locked(obs_source_t *targetScene, bool forceCut = false)
{
    if (!targetScene) return;
    obs_source_t *activeTr = g_override_transition ? g_override_transition : g_transition;
    if (forceCut) {
        if (g_override_transition && g_transition) {
            obs_set_output_source(0, g_transition);
            obs_source_release(g_override_transition);
            g_override_transition = nullptr;
        }
        if (g_transition) obs_transition_set(g_transition, targetScene);
        return;
    }

    std::string ovId;
    int ovDur = g_transition_duration;
    std::string ovStingerPath;
    int ovStingerPoint = 0;
    if (obs_data_t *priv = obs_source_get_private_settings(targetScene)) {
        const char *idStr = obs_data_get_string(priv, "android_transition_id");
        if (idStr && *idStr && std::strcmp(idStr, "default") != 0) {
            ovId = idStr;
            int d = int(obs_data_get_int(priv, "transition_duration"));
            if (d >= 50 && d <= 20000) ovDur = d;
            const char *sp = obs_data_get_string(priv, "android_stinger_path");
            if (sp && *sp) ovStingerPath = sp;
            ovStingerPoint = int(obs_data_get_int(priv, "android_stinger_point"));
        }
        obs_data_release(priv);
    }

    if (!ovId.empty()) {
        obs_data_t *tSet = obs_data_create();
        if (ovId == "obs_stinger_transition" && !ovStingerPath.empty()) {
            obs_data_set_string(tSet, "path", ovStingerPath.c_str());
            obs_data_set_int(tSet, "transition_point", std::clamp(ovStingerPoint, 0, 15000));
            obs_data_set_int(tSet, "tp_type", 0);
        }
        obs_source_t *ovTr = obs_source_create_private(ovId.c_str(), "SceneOverride", tSet);
        obs_data_release(tSet);
        if (ovTr) {
            obs_source_t *curSrc = activeTr ? obs_transition_get_active_source(activeTr) : nullptr;
            if (curSrc) {
                obs_transition_set(ovTr, curSrc);
                obs_source_release(curSrc);
            }
            obs_set_output_source(0, ovTr);
            if (g_override_transition) obs_source_release(g_override_transition);
            g_override_transition = ovTr;
            obs_transition_start(ovTr, OBS_TRANSITION_MODE_AUTO, uint32_t(ovDur), targetScene);
            return;
        }
    }

    if (g_override_transition && g_transition) {
        obs_source_t *curSrc = obs_transition_get_active_source(g_override_transition);
        if (curSrc) {
            obs_transition_set(g_transition, curSrc);
            obs_source_release(curSrc);
        }
        obs_set_output_source(0, g_transition);
        obs_source_release(g_override_transition);
        g_override_transition = nullptr;
    }
    if (g_transition) {
        obs_transition_start(g_transition, OBS_TRANSITION_MODE_AUTO, uint32_t(g_transition_duration), targetScene);
    }
}

std::string bug_config_path()
{
    return obs_config_root() + "/android-bugs.json";
}

bool file_exists_nonempty(const std::string &p)
{
    if (p.empty()) return false;
    struct stat st{};
    return stat(p.c_str(), &st) == 0 && st.st_size > 0;
}

void clear_bug_layer_locked()
{
    if (g_bug_scene) {
        obs_set_output_source(kDirectBugChannel, nullptr);
        obs_scene_release(g_bug_scene);
        g_bug_scene = nullptr;
    }
    for (size_t i = 0; i < g_bug_priv_src.size(); ++i) {
        if (g_bug_priv_src[i]) {
            obs_source_release(g_bug_priv_src[i]);
            g_bug_priv_src[i] = nullptr;
        }
        g_bug_priv_path[i].clear();
    }
}

void save_bug_slots_to_disk_locked()
{
    ensure_dir_recursive(obs_config_root());
    obs_data_t *root = obs_data_create();
    obs_data_array_t *arr = obs_data_array_create();
    for (const auto &slot : g_bug_slots) {
        obs_data_t *e = obs_data_create();
        obs_data_set_string(e, "source", slot.uuid.c_str());
        obs_data_set_string(e, "sourceName", slot.sourceName.c_str());
        obs_data_set_string(e, "filePath", slot.filePath.c_str());
        obs_data_set_bool(e, "isVideo", slot.isVideo);
        obs_data_set_int(e, "x", slot.x);
        obs_data_set_int(e, "y", slot.y);
        obs_data_set_int(e, "width", slot.width);
        obs_data_set_int(e, "height", slot.height);
        obs_data_set_bool(e, "visible", slot.visible);
        obs_data_array_push_back(arr, e);
        obs_data_release(e);
    }
    obs_data_set_array(root, "slots", arr);
    obs_data_save_json_safe(root, bug_config_path().c_str(), "tmp", "bak");
    obs_data_array_release(arr);
    obs_data_release(root);
}

bool load_bug_slots_from_disk_locked()
{
    obs_data_t *root = obs_data_create_from_json_file_safe(bug_config_path().c_str(), "bak");
    if (!root) return false;
    obs_data_array_t *arr = obs_data_get_array(root, "slots");
    bool anyLoaded = false;
    if (arr) {
        size_t cnt = obs_data_array_count(arr);
        for (size_t i = 0; i < g_bug_slots.size() && i < cnt; ++i) {
            obs_data_t *e = obs_data_array_item(arr, i);
            if (!e) continue;
            DirectBugSlot &slot = g_bug_slots[i];
            slot = {};
            const char *u = obs_data_get_string(e, "source");
            const char *n = obs_data_get_string(e, "sourceName");
            const char *fp = obs_data_get_string(e, "filePath");
            if (u) slot.uuid = u;
            if (n) slot.sourceName = n;
            if (fp) slot.filePath = fp;
            slot.isVideo = obs_data_get_bool(e, "isVideo");
            slot.x = int(std::clamp<int64_t>(obs_data_has_user_value(e, "x") ? obs_data_get_int(e, "x") : 86, 0, 100));
            slot.y = int(std::clamp<int64_t>(obs_data_has_user_value(e, "y") ? obs_data_get_int(e, "y") : 12, 0, 100));
            slot.width = int(std::clamp<int64_t>(obs_data_has_user_value(e, "width") ? obs_data_get_int(e, "width") : 20, 1, 100));
            slot.height = int(std::clamp<int64_t>(obs_data_has_user_value(e, "height") ? obs_data_get_int(e, "height") : 20, 1, 100));
            slot.visible = obs_data_get_bool(e, "visible");
            if (slot.hasContent()) anyLoaded = true;
            obs_data_release(e);
        }
        obs_data_array_release(arr);
    }
    obs_data_release(root);
    return anyLoaded;
}

// Returns an OWNED reference (caller must obs_source_release) or nullptr.
obs_source_t *resolve_bug_source_locked(size_t index, bool allowCreate)
{
    if (index >= g_bug_slots.size()) return nullptr;
    const DirectBugSlot &slot = g_bug_slots[index];
    if (!slot.uuid.empty()) {
        obs_source_t *byUuid = obs_get_source_by_uuid(slot.uuid.c_str());
        if (byUuid) return byUuid;
    }
    if (!slot.sourceName.empty()) {
        obs_source_t *byName = obs_get_source_by_name(slot.sourceName.c_str());
        if (byName) return byName;
    }
    if (!slot.filePath.empty() && file_exists_nonempty(slot.filePath)) {
        if (g_bug_priv_src[index] && g_bug_priv_path[index] == slot.filePath) {
            return obs_source_get_ref(g_bug_priv_src[index]);
        }
        if (!allowCreate) return nullptr;
        if (g_bug_priv_src[index]) {
            obs_source_release(g_bug_priv_src[index]);
            g_bug_priv_src[index] = nullptr;
            g_bug_priv_path[index].clear();
        }
        obs_data_t *st = obs_data_create();
        obs_data_set_string(st, slot.isVideo ? "local_file" : "file", slot.filePath.c_str());
        if (slot.isVideo) {
            obs_data_set_bool(st, "is_local_file", true);
            obs_data_set_bool(st, "looping", true);
            obs_data_set_bool(st, "restart_on_activate", true);
            obs_data_set_bool(st, "close_when_inactive", true);
        } else {
            obs_data_set_bool(st, "unload", false);
        }
        std::string title = "Mosca " + std::to_string(index + 1);
        obs_source_t *created = nullptr;
        if (slot.isVideo) {
            created = obs_source_create_private("android_hw_video", title.c_str(), st);
            if (!created) created = obs_source_create_private("ffmpeg_source", title.c_str(), st);
            if (created) obs_source_set_muted(created, true);
        } else {
            created = obs_source_create_private("image_source", title.c_str(), st);
        }
        obs_data_release(st);
        if (created) {
            g_bug_priv_src[index] = created; // own 1 ref in g_bug_priv_src
            g_bug_priv_path[index] = slot.filePath;
            return obs_source_get_ref(created);
        }
    }
    return nullptr;
}

obs_sceneitem_t *find_bug_item_locked(obs_scene_t *scene, size_t index)
{
    struct Lookup { int64_t key; obs_sceneitem_t *item; } lk{int64_t(index) + 1, nullptr};
    obs_scene_enum_items(
        scene,
        [](obs_scene_t *, obs_sceneitem_t *item, void *opaque) -> bool {
            auto *l = static_cast<Lookup *>(opaque);
            obs_data_t *info = obs_sceneitem_get_private_settings(item);
            int64_t k = obs_data_get_int(info, "android_bug_slot");
            obs_data_release(info);
            if (k == l->key) {
                l->item = item;
                return false;
            }
            return true;
        },
        &lk);
    return lk.item;
}

bool apply_bug_slot_locked(size_t index)
{
    if (index >= g_bug_slots.size() || !obs_initialized()) return false;
    const DirectBugSlot &slot = g_bug_slots[index];
    obs_source_t *content = resolve_bug_source_locked(index, true);
    if (slot.hasContent() && !content) return false;

    if (!g_bug_scene && content) {
        g_bug_scene = obs_scene_create_private("OBS Android · Moscas");
        if (!g_bug_scene) {
            obs_source_release(content);
            return false;
        }
        obs_set_output_source(kDirectBugChannel, obs_scene_get_source(g_bug_scene));
    }
    if (!g_bug_scene) {
        if (content) obs_source_release(content);
        return true;
    }

    obs_sceneitem_t *oldItem = find_bug_item_locked(g_bug_scene, index);
    obs_sceneitem_t *item = oldItem;
    if (content && (!oldItem || obs_sceneitem_get_source(oldItem) != content)) {
        item = obs_scene_add(g_bug_scene, content);
        if (!item) {
            obs_source_release(content);
            return false;
        }
        obs_data_t *info = obs_sceneitem_get_private_settings(item);
        obs_data_set_int(info, "android_bug_slot", int64_t(index) + 1);
        obs_data_release(info);
    }
    if (oldItem && (oldItem != item || !content)) {
        obs_sceneitem_remove(oldItem);
    }
    if (!content) {
        if (g_bug_priv_src[index]) {
            obs_source_release(g_bug_priv_src[index]);
            g_bug_priv_src[index] = nullptr;
            g_bug_priv_path[index].clear();
        }
        return true;
    }

    obs_video_info video{};
    if (obs_get_video_info(&video)) {
        const float w = float(video.base_width);
        const float h = float(video.base_height);
        obs_transform_info frame{};
        vec2_set(&frame.pos, w * slot.x / 100.0f, h * slot.y / 100.0f);
        vec2_set(&frame.bounds, w * slot.width / 100.0f, h * slot.height / 100.0f);
        vec2_set(&frame.scale, 1.0f, 1.0f);
        frame.alignment = OBS_ALIGN_CENTER;
        frame.bounds_alignment = OBS_ALIGN_CENTER;
        frame.bounds_type = OBS_BOUNDS_SCALE_INNER;
        obs_sceneitem_set_info2(item, &frame);
    }
    obs_sceneitem_set_visible(item, slot.visible);
    for (size_t i = 0; i < g_bug_slots.size(); ++i) {
        if (auto *ordered = find_bug_item_locked(g_bug_scene, i)) {
            obs_sceneitem_set_order(ordered, OBS_ORDER_MOVE_TOP);
        }
    }
    obs_source_release(content);
    return true;
}

void restore_all_bug_slots_locked()
{
    clear_bug_layer_locked();
    for (size_t i = 0; i < g_bug_slots.size(); ++i) {
        if (g_bug_slots[i].hasContent()) {
            bool ok = apply_bug_slot_locked(i);
            __android_log_print(ANDROID_LOG_INFO, "ObsDirectEngine",
                "Mosca %zu restored ok=%d visible=%d name='%s' file='%s'",
                i + 1, ok ? 1 : 0, g_bug_slots[i].visible ? 1 : 0,
                g_bug_slots[i].sourceName.c_str(), g_bug_slots[i].filePath.c_str());
        }
    }
}

obs_output_t *g_mt_out = nullptr;
obs_encoder_t *g_mt_venc = nullptr;
obs_encoder_t *g_mt_aenc = nullptr;
bool g_hls_lan_active = false;

static void cleanup_hls_lan_files_locked()
{
    if (g_files_dir.empty()) return;
    std::string hlsDir = g_files_dir + "/hls";
    DIR *d = opendir(hlsDir.c_str());
    if (!d) return;
    while (struct dirent *ent = readdir(d)) {
        if (ent->d_name[0] == '.') continue;
        std::string full = hlsDir + "/" + ent->d_name;
        std::remove(full.c_str());
    }
    closedir(d);
}

static void fe_stop_multitrack_locked()
{
    if (g_mt_out) {
        obs_output_stop(g_mt_out);
        const uint64_t dl = os_gettime_ns() + 1500000000ULL;
        while (obs_output_active(g_mt_out) && os_gettime_ns() < dl) os_sleep_ms(10);
        if (obs_output_active(g_mt_out)) obs_output_force_stop(g_mt_out);
        obs_output_release(g_mt_out);
        g_mt_out = nullptr;
    }
    if (g_mt_venc) {
        obs_encoder_release(g_mt_venc);
        g_mt_venc = nullptr;
    }
    if (g_mt_aenc) {
        obs_encoder_release(g_mt_aenc);
        g_mt_aenc = nullptr;
    }
}

void fe_stop_stream_locked()
{
    g_stream_start_ms = 0;
    g_last_stream_bytes = 0;
    g_last_stream_bytes_ms = 0;
    g_stream_bitrate_kbps = 0.0;
    const bool wasHlsLan = g_hls_lan_active;
    g_hls_lan_active = false;
    fe_stop_multitrack_locked();
    if (g_stream_out) {
        obs_output_stop(g_stream_out);
        const uint64_t dl = os_gettime_ns() + 2000000000ULL;
        while (obs_output_active(g_stream_out) && os_gettime_ns() < dl) os_sleep_ms(10);
        if (obs_output_active(g_stream_out)) obs_output_force_stop(g_stream_out);
        obs_output_release(g_stream_out);
        g_stream_out = nullptr;
    }
    if (wasHlsLan) cleanup_hls_lan_files_locked();
    if (g_stream_svc) {
        obs_service_release(g_stream_svc);
        g_stream_svc = nullptr;
    }
    if (g_stream_venc) {
        obs_encoder_release(g_stream_venc);
        g_stream_venc = nullptr;
    }
    if (g_stream_aenc) {
        obs_encoder_release(g_stream_aenc);
        g_stream_aenc = nullptr;
    }
    android_sync_broadcast_keepalive();
}

static void fe_wait_record_stop_unlocked(obs_output_t *out, int max_ms)
{
    if (!out) return;
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(max_ms);
    std::unique_lock<std::mutex> lk(g_rec_stop_mtx);
    while ((!g_rec_stopped.load(std::memory_order_acquire) || obs_output_active(out)) &&
           std::chrono::steady_clock::now() < deadline) {
        g_rec_stop_cv.wait_for(lk, std::chrono::milliseconds(25));
    }
}

bool fe_stop_record_locked()
{
    if (g_rec_out && obs_output_active(g_rec_out)) {
        obs_output_stop(g_rec_out);
        fe_wait_record_stop_unlocked(g_rec_out, 15000);
        if (!g_rec_stopped.load(std::memory_order_acquire) || obs_output_active(g_rec_out)) {
            g_rec_error = "La grabación sigue cerrándose. Esperá antes de salir o volver a grabar.";
            return false; // Keep every owner and the private file; never export an unfinished recording.
        }
    }
    g_rec_start_ms = 0;
    g_rec_pause_started_ms = 0;
    g_rec_paused_total_ms = 0;
    std::string finishedFile = g_rec_current_file;
    g_rec_current_file.clear();
    const bool success = finishedFile.empty() || g_rec_stop_code.load() == OBS_OUTPUT_SUCCESS;
    if (!success) {
        const char *error = g_rec_out ? obs_output_get_last_error(g_rec_out) : nullptr;
        g_rec_error = error && *error ? error : "La grabación falló. Se conservó el archivo privado para recuperarlo.";
    }
    if (g_rec_out) {
        signal_handler_disconnect(obs_output_get_signal_handler(g_rec_out), "stop", fe_record_stop_cb, nullptr);
        obs_output_release(g_rec_out);
        g_rec_out = nullptr;
    }
    if (g_rec_venc) {
        obs_encoder_release(g_rec_venc);
        g_rec_venc = nullptr;
    }
    for (auto &encoder : g_rec_aenc) {
        if (encoder) {
            obs_encoder_release(encoder);
            encoder = nullptr;
        }
    }
    android_sync_broadcast_keepalive();
    if (!finishedFile.empty() && g_rec_stop_code.load() == OBS_OUTPUT_SUCCESS) {
        obs_android_on_recording_finished(finishedFile.c_str());
    }
    return success;
}

inline bool validate_stream_endpoint(const std::string &server, const std::string &key,
                                     const std::string &platform, std::string &errOut)
{
    return obs_flutter_validate_stream_endpoint(server, key, platform, errOut);
}

void fe_stream_stop_cb(void *, calldata_t *cd)
{
    int64_t code = calldata_int(cd, "code");
    const char *err = calldata_string(cd, "last_error");
    if (code != OBS_OUTPUT_SUCCESS) {
        if (err && *err) {
            set_stream_error(err);
        } else {
            set_stream_error(obs_flutter_describe_stream_stop_code(code));
        }
        blog(LOG_ERROR, "[obs-direct] Stream stopped with code=%lld error='%s'",
             (long long)code, (err && *err) ? err : obs_flutter_describe_stream_stop_code(code).c_str());
    }
    g_stream_stopping.store(true);
    bump_state_rev();
}

bool fe_start_stream_locked(const std::string &overrideServer, const std::string &overrideKey,
                            const std::string &overridePlatform)
{
    if (g_stream_out && obs_output_active(g_stream_out)) return true;
    fe_stop_stream_locked();
    clear_stream_error();
    g_stream_stopping.store(false);

    if (!overrideServer.empty()) g_cfg.server = normalize_stream_server(overrideServer);
    else g_cfg.server = normalize_stream_server(g_cfg.server);
    if (!overrideKey.empty() || !overrideServer.empty()) g_cfg.key = trim_whitespace(overrideKey);
    if (!overridePlatform.empty()) g_cfg.platform = overridePlatform;
    if (!g_cfg.server.empty() || !g_cfg.key.empty()) {
        g_cfg.streamProfiles[g_cfg.platform] = {g_cfg.server, g_cfg.key};
        save_stream_profiles_config();
    }
    save_profile_and_service_config();

    std::string validationErr;
    if (!validate_stream_endpoint(g_cfg.server, g_cfg.key, g_cfg.platform, validationErr)) {
        set_stream_error(validationErr);
        return false;
    }

    const bool isSrt = (g_cfg.server.rfind("srt://", 0) == 0);
    const bool isRist = (g_cfg.server.rfind("rist://", 0) == 0);
    const bool isHlsLan = (g_cfg.server.rfind("hls://", 0) == 0 || g_cfg.platform == "hls_lan");
    const bool isHlsRemote = !isHlsLan && (g_cfg.server.find("http_upload_hls") != std::string::npos ||
                                           (g_cfg.server.size() > 5 && g_cfg.server.rfind(".m3u8") == g_cfg.server.size() - 5));
    const bool isHls = isHlsLan || isHlsRemote;
    const bool isWhip = !isHls && (g_cfg.server.rfind("whip://", 0) == 0 ||
                         g_cfg.server.rfind("https://", 0) == 0 ||
                         g_cfg.server.rfind("http://", 0) == 0 ||
                         g_cfg.platform == "whip");

    obs_data_t *vSet = obs_data_create();
    obs_data_set_int(vSet, "bitrate", std::clamp(g_cfg.vBitrate, 500, 25000));
    obs_data_set_int(vSet, "keyint_sec", 2);
    if (g_cfg.hdr10 && (g_cfg.encoder == "android_mediacodec_hevc" || g_cfg.encoder == "android_mediacodec_av1")) {
        obs_data_set_bool(vSet, "hdr_10bit", true);
    }
    if (isWhip) {
        obs_data_set_int(vSet, "bf", 0);
        obs_data_set_bool(vSet, "repeat_headers", true);
    }
    const char *encId = "android_mediacodec_h264";
    if (g_cfg.encoder == "android_mediacodec_hevc") encId = "android_mediacodec_hevc";
    else if (g_cfg.encoder == "android_mediacodec_av1") encId = "android_mediacodec_av1";
    else if (g_cfg.encoder == "android_cpu_h264") {
        encId = "android_cpu_h264";
        obs_data_set_bool(vSet, "hardware", false);
    } else if (g_cfg.encoder == "obs_x264") {
        encId = "obs_x264";
        obs_data_set_string(vSet, "rate_control", "CBR");
        obs_data_set_string(vSet, "preset", "veryfast");
        obs_data_set_string(vSet, "profile", "main");
    }
    g_stream_venc = obs_video_encoder_create(encId, "Direct Video Encoder", vSet, nullptr);
    if (!g_stream_venc && strcmp(encId, "android_mediacodec_h264") != 0) {
        obs_data_set_bool(vSet, "hardware", true);
        g_stream_venc = obs_video_encoder_create("android_mediacodec_h264", "Direct H264 Fallback", vSet, nullptr);
    }
    obs_data_release(vSet);

    obs_data_t *aSet = obs_data_create();
    obs_data_set_int(aSet, "bitrate", std::clamp(g_cfg.aBitrate, 96, 320));
    if (isWhip) {
        g_stream_aenc = obs_audio_encoder_create("ffmpeg_opus", "Direct Opus", aSet, 0, nullptr);
    } else {
        g_stream_aenc = obs_audio_encoder_create("android_mediacodec_aac", "Direct AAC", aSet, 0, nullptr);
        if (!g_stream_aenc) {
            obs_data_set_int(aSet, "bitrate", 128);
            g_stream_aenc = obs_audio_encoder_create("android_mediacodec_aac", "Direct AAC Fallback", aSet, 0, nullptr);
        }
    }
    obs_data_release(aSet);

    if (!g_stream_venc || !g_stream_aenc) {
        set_stream_error(isWhip ? "No se pudo crear el codificador de video o audio Opus para WHIP."
                                : "No se pudo crear el codificador hardware de video/audio.");
        fe_stop_stream_locked();
        return false;
    }
    obs_encoder_set_video(g_stream_venc, obs_get_video());
    obs_encoder_set_audio(g_stream_aenc, obs_get_audio());

    obs_data_t *savedService = obs_data_create_from_json_file_safe(
        (profile_dir_path() + "/service.json").c_str(), "bak");
    obs_data_t *svcSet = savedService ? obs_data_get_obj(savedService, "settings") : nullptr;
    if (!svcSet) svcSet = obs_data_create();
    obs_data_release(savedService);
    if (isWhip) {
        std::string whipUrl = g_cfg.server;
        if (whipUrl.rfind("whip://", 0) == 0) {
            whipUrl = "https://" + whipUrl.substr(7);
        }
        obs_data_set_string(svcSet, "server", whipUrl.c_str());
        obs_data_set_string(svcSet, "bearer_token", g_cfg.key.c_str());
        g_stream_svc = obs_service_create("whip_custom", "Direct WHIP Service", svcSet, nullptr);
    } else {
        obs_data_set_string(svcSet, "server", g_cfg.server.c_str());
        obs_data_set_string(svcSet, "key", g_cfg.key.c_str());
        g_stream_svc = obs_service_create("rtmp_custom", "Direct Stream Service", svcSet, nullptr);
    }
    obs_data_release(svcSet);

    if (isSrt) {
        obs_data_t *outSet = obs_data_create();
        obs_data_set_string(outSet, "host", g_cfg.server.c_str());
        if (!g_cfg.key.empty()) {
            obs_data_set_string(outSet, "streamid", g_cfg.key.c_str());
        }
        obs_data_set_int(outSet, "bitrate_kbps", std::clamp(g_cfg.vBitrate, 500, 25000));
        g_stream_out = obs_output_create("android_srt_output", "Direct SRT Output", outSet, nullptr);
        obs_data_release(outSet);
    } else if (isRist) {
        obs_data_t *outSet = obs_data_create();
        obs_data_set_string(outSet, "url", g_cfg.server.c_str());
        if (!g_cfg.key.empty()) {
            obs_data_set_string(outSet, "secret", g_cfg.key.c_str());
        }
        obs_data_set_int(outSet, "bitrate_kbps", std::clamp(g_cfg.vBitrate, 500, 25000));
        g_stream_out = obs_output_create("android_rist_output", "Direct RIST Output", outSet, nullptr);
        obs_data_release(outSet);
    } else if (isHls) {
        std::string hlsPath;
        if (isHlsLan) {
            std::string hlsDir = g_files_dir + "/hls";
            ensure_dir_recursive(hlsDir);
            hlsPath = hlsDir + "/live.m3u8";
            g_hls_lan_active = true;
        } else {
            hlsPath = g_cfg.server;
            if (!g_cfg.key.empty() && hlsPath.find("cid=") == std::string::npos && hlsPath.find('?') == std::string::npos) {
                hlsPath += "?cid=" + g_cfg.key;
            }
        }
        obs_data_t *outSet = obs_data_create();
        obs_data_set_string(outSet, "path", hlsPath.c_str());
        if (isHlsLan) obs_data_set_bool(outSet, "hls_live", true);
        g_stream_out = obs_output_create("ffmpeg_muxer", "Direct HLS Output", outSet, nullptr);
        obs_data_release(outSet);
    } else if (isWhip) {
        g_stream_out = obs_output_create("whip_output", "Direct WHIP Output", nullptr, nullptr);
    } else {
        g_stream_out = obs_output_create("rtmp_output", "Direct RTMP Output", nullptr, nullptr);
    }

    const bool usesService = !isSrt && !isHls;
    if (!g_stream_out || (usesService && !g_stream_svc)) {
        set_stream_error("No se pudo crear la salida de transmisión.");
        fe_stop_stream_locked();
        return false;
    }

    signal_handler_connect(obs_output_get_signal_handler(g_stream_out), "stop", fe_stream_stop_cb, nullptr);
    obs_output_set_video_encoder(g_stream_out, g_stream_venc);
    obs_output_set_audio_encoder(g_stream_out, g_stream_aenc, 0);
    if (usesService) {
        obs_output_set_service(g_stream_out, g_stream_svc);
    }
    if (g_cfg.reconnect) {
        obs_output_set_reconnect_settings(g_stream_out, 20, 2);
    }

    connect_frontend_output_events(g_stream_out, false);
    if (!obs_output_start(g_stream_out)) {
        const char *err = obs_output_get_last_error(g_stream_out);
        set_stream_error((err && *err) ? err : "No se pudo conectar con el servidor de transmisión.");
        fe_stop_stream_locked();
        return false;
    }
    g_stream_start_ms = monotonic_ms();
    g_last_stream_bytes = 0;
    g_last_stream_bytes_ms = g_stream_start_ms;
    g_stream_bitrate_kbps = 0.0;
#ifdef OBS_RUST_CORE
    const int baseBr = std::clamp(g_cfg.vBitrate, 600, 25000);
    obs_rust_bitrate_ctrl_init(&g_stream_br_ctrl, baseBr, std::min(600, baseBr));
    g_last_br_ctrl_ms = g_stream_start_ms;
    g_last_applied_net_kbps = baseBr;
#endif
    // Multitrack Video (Enhanced ABR ladder): launch secondary scaled HW track + atomic HLS master playlist
    if (g_cfg.multitrackVideo) {
        std::string hlsDir = g_files_dir + "/hls";
        ensure_dir_recursive(hlsDir);
        const bool portrait = g_cfg.outH > g_cfg.outW;
        const uint32_t longEdge = std::max(g_cfg.outW, g_cfg.outH);
        const double scale = (longEdge >= 1920u) ? (1280.0 / double(longEdge)) : (2.0 / 3.0);
        uint32_t subW = std::max(360u, uint32_t(std::lround(double(g_cfg.outW) * scale)) & ~1u);
        uint32_t subH = std::max(360u, uint32_t(std::lround(double(g_cfg.outH) * scale)) & ~1u);
        if (!portrait && subW > 1280u) subW = 1280u;
        if (portrait && subH > 1280u) subH = 1280u;
        const int subBr = std::clamp(g_cfg.multitrackSubBitrate, 500, std::max(800, g_cfg.vBitrate / 2));
        obs_data_t *mtVSet = obs_data_create();
        obs_data_set_int(mtVSet, "bitrate", subBr);
        obs_data_set_int(mtVSet, "keyint_sec", 2);
        g_mt_venc = obs_video_encoder_create("android_mediacodec_h264", "Multitrack Sub Video", mtVSet, nullptr);
        obs_data_release(mtVSet);
        obs_encoder_t *mtAudioEnc = g_stream_aenc;
        if (isWhip) {
            obs_data_t *mtASet = obs_data_create();
            obs_data_set_int(mtASet, "bitrate", std::clamp(g_cfg.aBitrate, 96, 192));
            g_mt_aenc = obs_audio_encoder_create("android_mediacodec_aac", "Multitrack Sub AAC", mtASet, 0, nullptr);
            obs_data_release(mtASet);
            if (g_mt_aenc) obs_encoder_set_audio(g_mt_aenc, obs_get_audio());
            mtAudioEnc = g_mt_aenc;
        }
        if (g_mt_venc && mtAudioEnc) {
            obs_encoder_set_scaled_size(g_mt_venc, subW, subH);
            obs_encoder_set_video(g_mt_venc, obs_get_video());
            obs_data_t *mtOutSet = obs_data_create();
            std::string subM3u8 = hlsDir + "/track_sub.m3u8";
            obs_data_set_string(mtOutSet, "path", subM3u8.c_str());
            obs_data_set_bool(mtOutSet, "hls_live", true);
            g_mt_out = obs_output_create("ffmpeg_muxer", "Multitrack Sub HLS Output", mtOutSet, nullptr);
            obs_data_release(mtOutSet);
            if (g_mt_out) {
                obs_output_set_video_encoder(g_mt_out, g_mt_venc);
                obs_output_set_audio_encoder(g_mt_out, mtAudioEnc, 0);
                if (obs_output_start(g_mt_out)) {
                    // Generate RFC 8216 Adaptive Bitrate HLS master playlist atomically (tmp + rename)
                    std::string tmpPath = hlsDir + "/master.m3u8.tmp";
                    std::string masterPath = hlsDir + "/master.m3u8";
                    FILE *mf = fopen(tmpPath.c_str(), "wb");
                    if (mf) {
                        fprintf(mf, "#EXTM3U\n#EXT-X-VERSION:3\n");
                        if (isHlsLan) {
                            fprintf(mf, "#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%ux%u,FRAME-RATE=%u.000,CODECS=\"avc1.640028,mp4a.40.2\"\nlive.m3u8\n",
                                    (g_cfg.vBitrate + g_cfg.aBitrate) * 1000, g_cfg.outW, g_cfg.outH, g_cfg.fps);
                        }
                        fprintf(mf, "#EXT-X-STREAM-INF:BANDWIDTH=%d,RESOLUTION=%ux%u,FRAME-RATE=%u.000,CODECS=\"avc1.4d401f,mp4a.40.2\"\ntrack_sub.m3u8\n",
                                (subBr + g_cfg.aBitrate) * 1000, subW, subH, g_cfg.fps);
                        fclose(mf);
                        rename(tmpPath.c_str(), masterPath.c_str());
                    }
                    g_hls_lan_active = true;
                    blog(LOG_INFO, "[obs-direct] Multitrack Video active: primary %ux%u@%dkbps + sub %ux%u@%dkbps",
                         g_cfg.outW, g_cfg.outH, g_cfg.vBitrate, subW, subH, subBr);
                } else {
                    fe_stop_multitrack_locked();
                }
            } else {
                fe_stop_multitrack_locked();
            }
        } else {
            fe_stop_multitrack_locked();
        }
    }
    android_sync_broadcast_keepalive();
    return true;
}

static std::string recording_directory_locked()
{
    std::string dir = g_cfg.recPath.empty() ? (g_files_dir + "/recordings") : g_cfg.recPath;
    ensure_dir_recursive(dir);
    // Fallback to internal recordings dir if external Movies dir isn't writable
    std::string testProbe = dir + "/.obs_write_probe";
    FILE *pf = fopen(testProbe.c_str(), "wb");
    if (pf) {
        fclose(pf);
        remove(testProbe.c_str());
    } else {
        dir = g_files_dir + "/recordings";
        ensure_dir_recursive(dir);
    }

    return dir;
}


bool fe_start_record_locked()
{
    if (g_rec_out && obs_output_active(g_rec_out)) return true;
    if (!fe_stop_record_locked()) return false;
    g_rec_error.clear();

    std::string dir = recording_directory_locked();

    // Prevent starting a recording when storage is critically low (staging + finalization headroom).
    constexpr uint64_t kMinStartFreeBytes = 150ULL * 1024ULL * 1024ULL;
    const uint64_t freeBytes = os_get_free_disk_space(dir.c_str());
    if (freeBytes > 0 && freeBytes < kMinStartFreeBytes) {
        g_rec_error = "Espacio insuficiente en disco (< 150 MB) para iniciar la grabación.";
        blog(LOG_ERROR, "[obs-direct] Refusing to start recording: free disk space=%llu bytes in %s",
             (unsigned long long)freeBytes, dir.c_str());
        return false;
    }

    time_t now = time(nullptr);
    struct tm tmv{};
    localtime_r(&now, &tmv);
    char stamp[64];
    strftime(stamp, sizeof(stamp), "%Y-%m-%d_%H-%M-%S", &tmv);
    const bool isFlv = (g_cfg.recFormat == "flv");
    const bool isHybridMp4 = (g_cfg.recFormat == "hybrid_mp4");
    const bool isHybridMov = (g_cfg.recFormat == "hybrid_mov");
    const bool isMov = (g_cfg.recFormat == "mov" || isHybridMov);
    const bool isFfmpeg = isHybridMp4 || isHybridMov || g_cfg.recFormat == "mkv" || g_cfg.recFormat == "ts" || g_cfg.recFormat == "hls";
    std::string ext = isHybridMp4 ? "mp4"
                    : isHybridMov ? "mov"
                    : (g_cfg.recFormat == "hls" ? "m3u8"
                       : (g_cfg.recFormat == "mkv" || g_cfg.recFormat == "ts") ? g_cfg.recFormat
                       : isFlv ? "flv" : (isMov ? "mov" : "mp4"));
    std::string outPath = dir + "/OBS_" + stamp + "_" + std::to_string(monotonic_ms()) + "." + ext;

    // Reuse active stream video encoder in Simple mode when streaming is already live to halve VPU load.
    if (g_stream_out && obs_output_active(g_stream_out) && g_stream_venc) {
        g_rec_venc = obs_encoder_get_ref(g_stream_venc);
    }
    if (!g_rec_venc) {
        obs_data_t *vSet = obs_data_create();
        obs_data_set_int(vSet, "bitrate", std::clamp(g_cfg.vBitrate, 1000, 25000));
        obs_data_set_int(vSet, "keyint_sec", 2);
        if (g_cfg.hdr10 && (g_cfg.encoder == "android_mediacodec_hevc" || g_cfg.encoder == "android_mediacodec_av1")) {
            obs_data_set_bool(vSet, "hdr_10bit", true);
        }
        const char *encId = "android_mediacodec_h264";
        if (g_cfg.encoder == "android_mediacodec_hevc") encId = "android_mediacodec_hevc";
        else if (g_cfg.encoder == "android_mediacodec_av1") encId = "android_mediacodec_av1";
        else if (g_cfg.encoder == "android_cpu_h264") {
            encId = "android_cpu_h264";
            obs_data_set_bool(vSet, "hardware", false);
        } else if (g_cfg.encoder == "obs_x264") {
            encId = "obs_x264";
            obs_data_set_string(vSet, "rate_control", "CBR");
            obs_data_set_string(vSet, "preset", "veryfast");
            obs_data_set_string(vSet, "profile", "high");
        }
        g_rec_venc = obs_video_encoder_create(encId, "Direct Rec Video", vSet, nullptr);
        if (!g_rec_venc) {
            obs_data_set_bool(vSet, "hardware", true);
            g_rec_venc = obs_video_encoder_create("android_mediacodec_h264", "Direct Rec H264", vSet, nullptr);
        }
        obs_data_release(vSet);
    }

    uint32_t recTracks = g_cfg.recTracks & 0x3F;
    if (isFlv) recTracks &= 1;
    if (recTracks == 0) recTracks = 1;
    obs_data_t *aSet = obs_data_create();
    obs_data_set_int(aSet, "bitrate", std::clamp(g_cfg.aBitrate, 96, 320));
    bool audioEncodersReady = true;
    for (uint32_t track = 0; track < g_rec_aenc.size(); ++track) {
        if ((recTracks & (1u << track)) == 0) continue;
        std::string name = "Direct Rec AAC Track " + std::to_string(track + 1);
        g_rec_aenc[track] = obs_audio_encoder_create("android_mediacodec_aac", name.c_str(), aSet, track, nullptr);
        if (!g_rec_aenc[track]) {
            obs_data_set_int(aSet, "bitrate", 128);
            g_rec_aenc[track] = obs_audio_encoder_create("android_mediacodec_aac", name.c_str(), aSet, track, nullptr);
        }
        if (!g_rec_aenc[track]) audioEncodersReady = false;
    }
    obs_data_release(aSet);

    obs_data_t *outSet = obs_data_create();
    obs_data_set_string(outSet, "path", outPath.c_str());
    const char *muxId = isFfmpeg ? "ffmpeg_muxer" : isFlv ? "flv_output" : (isMov ? "mov_output" : "mp4_output");
    g_rec_out = obs_output_create(muxId, "Direct Rec Output", outSet, nullptr);
    obs_data_release(outSet);

    if (!g_rec_venc || !audioEncodersReady || !g_rec_out) {
        g_rec_error = "No se pudo iniciar el grabador.";
        fe_stop_record_locked();
        return false;
    }

    if (!obs_encoder_active(g_rec_venc)) {
        obs_encoder_set_video(g_rec_venc, obs_get_video());
    }
    obs_output_set_video_encoder(g_rec_out, g_rec_venc);
    for (uint32_t track = 0; track < g_rec_aenc.size(); ++track) {
        if (!g_rec_aenc[track]) continue;
        obs_encoder_set_audio(g_rec_aenc[track], obs_get_audio());
        obs_output_set_audio_encoder(g_rec_out, g_rec_aenc[track], track);
    }

    g_rec_stopped.store(false);
    g_rec_stop_code.store(OBS_OUTPUT_SUCCESS);
    signal_handler_connect(obs_output_get_signal_handler(g_rec_out), "stop", fe_record_stop_cb, nullptr);
    connect_frontend_output_events(g_rec_out, true);
    if (!obs_output_start(g_rec_out)) {
        const char *err = obs_output_get_last_error(g_rec_out);
        g_rec_error = (err && *err) ? err : "No se pudo iniciar la grabación.";
        fe_stop_record_locked();
        return false;
    }

    g_rec_current_file = outPath;
    g_rec_start_ms = monotonic_ms();
    g_rec_pause_started_ms = 0;
    g_rec_paused_total_ms = 0;
    android_sync_broadcast_keepalive();
    return true;
}

std::string build_direct_settings_json_locked()
{
    obs_data_t *j = obs_data_create();
    obs_data_set_string(j, "platform", g_cfg.platform.c_str());
    obs_data_set_string(j, "server", g_cfg.server.c_str());
    obs_data_set_string(j, "key", g_cfg.key.c_str());
    obs_data_set_bool(j, "reconnect", g_cfg.reconnect);
    obs_data_set_int(j, "vBitrate", g_cfg.vBitrate);
    obs_data_set_int(j, "aBitrate", g_cfg.aBitrate);
    obs_data_set_string(j, "encoder", g_cfg.encoder.c_str());
    obs_data_set_bool(j, "hdr10", g_cfg.hdr10);
    obs_data_set_string(j, "hdrTransfer", g_cfg.hdrTransfer.c_str());
    obs_data_set_bool(j, "multitrackVideo", g_cfg.multitrackVideo);
    obs_data_set_int(j, "multitrackSubBitrate", g_cfg.multitrackSubBitrate);
    obs_data_set_string(j, "recFormat", g_cfg.recFormat.c_str());
    obs_data_set_string(j, "recPath", g_cfg.recPath.c_str());
    obs_data_set_int(j, "recTracks", g_cfg.recTracks & 0x3F);
    obs_data_set_int(j, "baseW", g_cfg.baseW);
    obs_data_set_int(j, "baseH", g_cfg.baseH);
    obs_data_set_int(j, "outW", g_cfg.outW);
    obs_data_set_int(j, "outH", g_cfg.outH);
    obs_data_set_int(j, "fps", g_cfg.fps);
    obs_data_set_int(j, "sampleRate", g_cfg.sampleRate);
    obs_data_set_string(j, "channels", g_cfg.channels.c_str());
    obs_data_set_string(j, "theme", g_cfg.themeId.c_str());
    obs_data_set_string(j, "language", g_cfg.language.c_str());
    obs_data_t *profilesObj = obs_data_create();
    for (const auto &kv : g_cfg.streamProfiles) {
        if (kv.first.empty() || (kv.second.server.empty() && kv.second.key.empty())) continue;
        obs_data_t *entry = obs_data_create();
        obs_data_set_string(entry, "server", kv.second.server.c_str());
        obs_data_set_string(entry, "key", kv.second.key.c_str());
        obs_data_set_obj(profilesObj, kv.first.c_str(), entry);
        obs_data_release(entry);
    }
    obs_data_set_obj(j, "streamProfiles", profilesObj);
    obs_data_release(profilesObj);
    if (g_fe_active && !g_fe_reconfiguring) {
        obs_enter_graphics();
        const char *renderer = gs_get_renderer();
        if (renderer && *renderer) obs_data_set_string(j, "graphicsRenderer", renderer);
        obs_leave_graphics();
    }
    std::string out = obs_data_get_json(j);
    obs_data_release(j);
    return out;
}

std::string build_direct_state_json_locked(bool include_scene_details = true, const char *prefetched_health_json = nullptr)
{
    if (g_fe_reconfiguring) return "{\"ready\":false,\"reconfiguring\":true}";
    if (!obs_initialized() || !g_fe_active) return "";

    if (g_stream_stopping.load() && g_stream_out && !obs_output_active(g_stream_out)) {
        fe_stop_stream_locked();
        g_stream_stopping.store(false);
    }

    if (g_rec_out && g_rec_stopped.load(std::memory_order_acquire) && !obs_output_active(g_rec_out))
        fe_stop_record_locked();

    obs_data_t *j = obs_data_create();
    const bool isStreaming = (g_stream_out && obs_output_active(g_stream_out));
    bool isRecording = (g_rec_out && obs_output_active(g_rec_out));
    const uint64_t nowMs = monotonic_ms();
    static uint64_t s_last_disk_check_ms = 0;
    static int64_t s_cached_free_disk_mb = -1;
    if (nowMs >= s_last_disk_check_ms + 5000ULL || s_cached_free_disk_mb < 0) {
        s_last_disk_check_ms = nowMs;
        std::string checkDir = g_cfg.recPath.empty() ? (g_files_dir + "/recordings") : g_cfg.recPath;
        uint64_t freeBytes = os_get_free_disk_space(checkDir.c_str());
        if (freeBytes == 0 && !g_files_dir.empty()) {
            freeBytes = os_get_free_disk_space(g_files_dir.c_str());
        }
        if (freeBytes > 0) {
            s_cached_free_disk_mb = int64_t(freeBytes / (1024ULL * 1024ULL));
            constexpr uint64_t kMinRunningFreeBytes = 80ULL * 1024ULL * 1024ULL;
            if (isRecording && freeBytes < kMinRunningFreeBytes) {
                blog(LOG_ERROR, "[obs-direct] Stopping recording due to low disk space (%llu bytes)",
                     (unsigned long long)freeBytes);
                fe_stop_record_locked();
                g_rec_error = "Grabación detenida por poco espacio libre en disco (< 80 MB).";
                isRecording = false;
            }
        }
    }
    int64_t streamSec = (isStreaming && g_stream_start_ms > 0 && nowMs >= g_stream_start_ms)
        ? int64_t((nowMs - g_stream_start_ms) / 1000ULL) : 0;
    const bool isRecPaused = isRecording && obs_output_paused(g_rec_out);
    const bool canPauseRec = isRecording && obs_output_can_pause(g_rec_out);
    uint64_t pausedMs = g_rec_paused_total_ms;
    if (isRecPaused && g_rec_pause_started_ms > 0 && nowMs >= g_rec_pause_started_ms) {
        pausedMs += (nowMs - g_rec_pause_started_ms);
    }
    int64_t recSec = (isRecording && g_rec_start_ms > 0 && nowMs >= g_rec_start_ms + pausedMs)
        ? int64_t((nowMs - g_rec_start_ms - pausedMs) / 1000ULL) : 0;
    int droppedFrames = 0;
    int totalStreamFrames = 0;
    float streamCongestion = 0.0f;
    const int thermalTier = obs_android_get_thermal_tier();
    const bool isReconnecting = g_stream_out && obs_output_reconnecting(g_stream_out);
    if (isStreaming && g_stream_out) {
        uint64_t curBytes = obs_output_get_total_bytes(g_stream_out);
        if (g_last_stream_bytes_ms > 0 && nowMs > g_last_stream_bytes_ms + 300 && curBytes >= g_last_stream_bytes) {
            double dt = double(nowMs - g_last_stream_bytes_ms) / 1000.0;
            g_stream_bitrate_kbps = (double(curBytes - g_last_stream_bytes) * 8.0) / (dt * 1000.0);
            g_last_stream_bytes = curBytes;
            g_last_stream_bytes_ms = nowMs;
        }
        droppedFrames = obs_output_get_frames_dropped(g_stream_out);
        totalStreamFrames = obs_output_get_total_frames(g_stream_out);
        float rawCong = obs_output_get_congestion(g_stream_out);
        if (std::isfinite(rawCong)) streamCongestion = std::clamp(rawCong, 0.0f, 1.0f);
#ifdef OBS_RUST_CORE
        if (g_stream_venc && !isReconnecting &&
            nowMs >= g_last_br_ctrl_ms + 1000ULL && totalStreamFrames > 15) {
            g_last_br_ctrl_ms = nowMs;
            const int targetKbps = obs_rust_bitrate_ctrl_step(
                &g_stream_br_ctrl, droppedFrames, totalStreamFrames, 0.0f,
                streamCongestion, thermalTier, true);
            if (targetKbps > 0 && targetKbps != g_last_applied_net_kbps) {
                g_last_applied_net_kbps = targetKbps;
                obs_data_t *upd = obs_data_create();
                obs_data_set_int(upd, "android_network_bitrate", targetKbps);
                obs_encoder_update(g_stream_venc, upd);
                obs_data_release(upd);
                blog(LOG_INFO, "[obs-direct] Rust AIMD bitrate -> %d kbps (cong=%.2f dropped=%d/%d thermal=%d)",
                     targetKbps, double(streamCongestion), droppedFrames, totalStreamFrames, thermalTier);
            }
        }
#endif
    } else {
        g_stream_bitrate_kbps = 0.0;
    }
    const float dropRatio = (totalStreamFrames > 0)
        ? (float(droppedFrames) / float(totalStreamFrames))
        : 0.0f;
#ifdef OBS_RUST_CORE
    const int streamHealth = isStreaming
        ? obs_rust_stream_health_level(dropRatio, streamCongestion, thermalTier, isReconnecting)
        : (thermalTier >= 3 ? 2 : (thermalTier >= 2 ? 1 : 0));
    const int adaptiveKbps = (isStreaming && g_stream_br_ctrl.current_kbps > 0)
        ? g_stream_br_ctrl.current_kbps
        : g_cfg.vBitrate;
#else
    const int streamHealth = isReconnecting ? 2 : (streamCongestion >= 0.65f ? 2 : (streamCongestion >= 0.30f ? 1 : 0));
    const int adaptiveKbps = g_cfg.vBitrate;
#endif

    obs_video_info curOvi{};
    uint32_t curBaseW = g_cfg.baseW;
    uint32_t curBaseH = g_cfg.baseH;
    if (obs_get_video_info(&curOvi) && curOvi.base_width > 0 && curOvi.base_height > 0) {
        curBaseW = curOvi.base_width;
        curBaseH = curOvi.base_height;
    }
    video_t *vidOut = obs_get_video();
    uint32_t skippedFrames = vidOut ? video_output_get_skipped_frames(vidOut) : 0;
    uint32_t totalEncodedFrames = vidOut ? video_output_get_total_frames(vidOut) : 0;
    obs_data_set_string(j, "engineMode", "direct");
    obs_data_set_int(j, "stateRev", int64_t(g_state_rev.load(std::memory_order_relaxed)));
    obs_data_set_bool(j, "streaming", isStreaming);
    obs_data_set_bool(j, "reconnecting", g_stream_out && obs_output_reconnecting(g_stream_out));
    obs_data_set_bool(j, "recording", isRecording);
    obs_data_set_bool(j, "recordingPaused", isRecPaused);
    obs_data_set_bool(j, "canPauseRecording", canPauseRec);
    obs_data_set_bool(j, "replayActive", fe_is_replay_active());
    obs_data_set_int(j, "extraActiveCount", obs_android_multistream_active_count());
    obs_data_set_bool(j, "hlsLanActive", g_hls_lan_active);
    obs_data_set_bool(j, "multitrackActive", g_mt_out && obs_output_active(g_mt_out));
    obs_data_set_bool(j, "studioMode", g_fe_studio_mode);
    obs_data_set_double(j, "fps", obs_get_active_fps());
    obs_data_set_double(j, "cpu", 0.0);
    obs_data_set_double(j, "render_ms", double(obs_get_average_frame_time_ns()) / 1e6);
    obs_data_set_int(j, "streamSec", streamSec);
    obs_data_set_int(j, "recSec", recSec);
    obs_data_set_double(j, "streamBitrateKbps", g_stream_bitrate_kbps);
    obs_data_set_int(j, "adaptiveBitrateKbps", adaptiveKbps);
    obs_data_set_double(j, "streamCongestion", double(streamCongestion));
    obs_data_set_int(j, "thermalTier", thermalTier);
    obs_data_set_int(j, "streamHealth", streamHealth);
    obs_data_set_int(j, "droppedFrames", droppedFrames);
    obs_data_set_int(j, "totalStreamFrames", totalStreamFrames);
    obs_data_set_int(j, "laggedFrames", int64_t(obs_get_lagged_frames()));
    obs_data_set_int(j, "totalRenderedFrames", int64_t(obs_get_total_frames()));
    obs_data_set_int(j, "skippedFrames", int64_t(skippedFrames));
    obs_data_set_int(j, "totalEncodedFrames", int64_t(totalEncodedFrames));
    obs_data_set_int(j, "baseW", int64_t(curBaseW));
    obs_data_set_int(j, "baseH", int64_t(curBaseH));
    obs_data_set_string(j, "sceneCollection", g_scene_collection_name.c_str());
    obs_data_set_string(j, "activeScene", g_active_scene_name.c_str());
    obs_data_set_string(j, "programScene", g_active_scene_name.c_str());
    obs_data_set_string(j, "previewScene", g_preview_scene_name.c_str());
    obs_data_set_string(j, "platform", g_cfg.platform.c_str());
    obs_data_set_string(j, "server", g_cfg.server.c_str());
    obs_data_set_bool(j, "hasStreamConfig", !g_cfg.server.empty());
    obs_data_set_string(j, "streamError", get_stream_error().c_str());
    obs_data_set_int(j, "streamErrorSeq", int64_t(g_stream_error_seq.load(std::memory_order_relaxed)));
    obs_data_set_string(j, "recError", g_rec_error.c_str());
    if (s_cached_free_disk_mb >= 0) {
        obs_data_set_int(j, "freeDiskMb", s_cached_free_disk_mb);
    }
    obs_data_set_string(j, "theme", g_cfg.themeId.c_str());
    const unsigned history = obs_android_editor_history_flags();
    obs_data_set_bool(j, "canUndo", (history & 1u) != 0);
    obs_data_set_bool(j, "canRedo", (history & 2u) != 0);
    obs_data_set_string(j, "transitionId", g_transition_id.c_str());
    obs_data_set_string(j, "transitionName", g_transition_name.c_str());
    obs_data_set_int(j, "transitionDuration", g_transition_duration);
    obs_data_set_string(j, "stingerPath", g_stinger_path.c_str());
    obs_data_set_int(j, "stingerPointMs", g_stinger_point_ms);

    if (prefetched_health_json && prefetched_health_json[0]) {
        obs_data_t *hObj = obs_data_create_from_json(prefetched_health_json);
        if (hObj) {
            obs_data_set_obj(j, "health", hObj);
            obs_data_release(hObj);
        }
    } else {
        char healthBuf[16384] = {};
        if (obs_android_get_device_health(healthBuf, sizeof(healthBuf)) && healthBuf[0]) {
            obs_data_t *hObj = obs_data_create_from_json(healthBuf);
            if (hObj) {
                obs_data_set_obj(j, "health", hObj);
                obs_data_release(hObj);
            }
        }
    }

    if (!include_scene_details) {
        std::string result = obs_data_get_json(j);
        obs_data_release(j);
        return result;
    }

    // Scenes list (both string array "scenes" for Web Remote / Floating Overlay & "sceneObjs")
    obs_data_array_t *scenesArr = obs_data_array_create();
    struct SceneCollect {
        obs_data_array_t *arr;
        std::vector<std::string> names;
    };
    SceneCollect sc{scenesArr, {}};
    obs_enum_scenes(
        [](void *param, obs_source_t *src) -> bool {
            if (!obs_source_is_scene(src)) return true;
            auto *c = static_cast<SceneCollect *>(param);
            const char *nm = obs_source_get_name(src);
            if (nm && *nm) {
                obs_data_t *item = obs_data_create();
                obs_data_set_string(item, "name", nm);
                if (obs_data_t *priv = obs_source_get_private_settings(src)) {
                    const char *ovId = obs_data_get_string(priv, "android_transition_id");
                    if (ovId && *ovId && std::strcmp(ovId, "default") != 0) {
                        obs_data_set_string(item, "transitionId", ovId);
                        int dur = int(obs_data_get_int(priv, "transition_duration"));
                        if (dur >= 50 && dur <= 20000) obs_data_set_int(item, "transitionDuration", dur);
                        const char *sp = obs_data_get_string(priv, "android_stinger_path");
                        if (sp && *sp) obs_data_set_string(item, "stingerPath", sp);
                        int spm = int(obs_data_get_int(priv, "android_stinger_point"));
                        if (spm > 0) obs_data_set_int(item, "stingerPointMs", spm);
                    }
                    obs_data_release(priv);
                }
                obs_data_array_push_back(c->arr, item);
                obs_data_release(item);
                c->names.emplace_back(nm);
            }
            return true;
        },
        &sc);
    obs_data_set_array(j, "sceneObjs", scenesArr);
    obs_data_array_release(scenesArr);

    // Sources of active/preview scene
    obs_data_array_t *srcArr = obs_data_array_create();
    const std::string &inspectScene = (g_fe_studio_mode && !g_preview_scene_name.empty())
        ? g_preview_scene_name : g_active_scene_name;
    obs_source_t *sceneSrc = obs_get_source_by_name(inspectScene.c_str());
    if (sceneSrc) {
        obs_scene_t *scene = obs_scene_from_source(sceneSrc);
        if (scene) {
            obs_flutter_collect_scene_items(scene, srcArr);
        }
        obs_source_release(sceneSrc);
    }
    obs_data_set_array(j, "sources", srcArr);
    obs_data_array_release(srcArr);

    // Audio mixer channels
    obs_data_array_t *audArr = obs_data_array_create();
    obs_enum_sources(
        [](void *param, obs_source_t *src) -> bool {
            auto *arr = static_cast<obs_data_array_t *>(param);
            if ((obs_source_get_output_flags(src) & OBS_SOURCE_AUDIO) != 0) {
                const char *nm = obs_source_get_name(src);
                if (nm && *nm) {
                    obs_data_t *e = obs_data_create();
                    obs_data_set_string(e, "name", nm);
                    obs_data_set_double(e, "volume", obs_source_get_volume(src));
                    obs_data_set_bool(e, "muted", obs_source_muted(src));
                    obs_data_set_double(e, "balance", obs_source_get_balance_value(src));
                    obs_data_set_int(e, "syncOffsetMs", obs_source_get_sync_offset(src) / 1000000LL);
                    obs_data_set_int(e, "monitoring", obs_source_get_monitoring_enabled(src) ? 2 : 0);
                    obs_data_set_int(e, "audioMixers", obs_source_get_audio_mixers(src) & 0x3F);
                    struct AudioFilterProbe {
                        bool vocalOn{false};
                        bool duckingOn{false};
                        std::string duckingSource;
                    } probe{};
                    obs_source_enum_filters(
                        src,
                        [](obs_source_t *, obs_source_t *flt, void *p) {
                            auto *pr = static_cast<AudioFilterProbe *>(p);
                            const char *fid = obs_source_get_id(flt);
                            if (!fid || !obs_source_enabled(flt)) return;
                            if (std::strcmp(fid, "android_vocal_chain") == 0) {
                                pr->vocalOn = true;
                            } else if (std::strcmp(fid, "compressor_filter") == 0) {
                                obs_data_t *fs = obs_source_get_settings(flt);
                                if (fs) {
                                    const char *sc = obs_data_get_string(fs, "sidechain_source");
                                    if (sc && *sc && std::strcmp(sc, "none") != 0) {
                                        pr->duckingOn = true;
                                        pr->duckingSource = sc;
                                    }
                                    obs_data_release(fs);
                                }
                            }
                        },
                        &probe);
                    obs_data_set_bool(e, "vocalPro", probe.vocalOn);
                    obs_data_set_bool(e, "ducking", probe.duckingOn);
                    if (!probe.duckingSource.empty()) {
                        obs_data_set_string(e, "duckingSource", probe.duckingSource.c_str());
                    }
                    obs_data_array_push_back(arr, e);
                    obs_data_release(e);
                }
            }
            return true;
        },
        audArr);
    obs_data_set_array(j, "audio", audArr);
    obs_data_array_release(audArr);

    // Global Moscas (channel 63, synced with android-bugs.json)
    obs_data_array_t *bugsArr = obs_data_array_create();
    for (size_t i = 0; i < g_bug_slots.size(); ++i) {
        const DirectBugSlot &sl = g_bug_slots[i];
        obs_source_t *resolved = resolve_bug_source_locked(i, false);
        bool assigned = (resolved != nullptr) || (!sl.filePath.empty() && file_exists_nonempty(sl.filePath));
        std::string label = "Sin asignar";
        if (resolved) {
            const char *rn = obs_source_get_name(resolved);
            if (rn && *rn) label = rn;
            obs_source_release(resolved);
        } else if (!sl.sourceName.empty()) {
            label = sl.sourceName;
        } else if (!sl.filePath.empty()) {
            size_t slash = sl.filePath.find_last_of('/');
            label = (slash != std::string::npos) ? sl.filePath.substr(slash + 1) : sl.filePath;
        }
        obs_data_t *b = obs_data_create();
        obs_data_set_int(b, "index", int64_t(i));
        obs_data_set_bool(b, "assigned", assigned);
        obs_data_set_bool(b, "visible", assigned && sl.visible);
        obs_data_set_string(b, "label", label.c_str());
        obs_data_set_string(b, "uuid", sl.uuid.c_str());
        obs_data_set_string(b, "sourceName", sl.sourceName.c_str());
        obs_data_set_string(b, "filePath", sl.filePath.c_str());
        obs_data_set_bool(b, "isVideo", sl.isVideo);
        obs_data_set_int(b, "x", sl.x);
        obs_data_set_int(b, "y", sl.y);
        obs_data_set_int(b, "width", sl.width);
        obs_data_set_int(b, "height", sl.height);
        obs_data_array_push_back(bugsArr, b);
        obs_data_release(b);
    }
    obs_data_set_array(j, "bugs", bugsArr);
    obs_data_array_release(bugsArr);

    // All non-scene video sources (for assigning a Mosca slot)
    obs_data_array_t *vidArr = obs_data_array_create();
    obs_enum_sources(
        [](void *param, obs_source_t *src) -> bool {
            auto *arr = static_cast<obs_data_array_t *>(param);
            uint32_t flags = obs_source_get_output_flags(src);
            if ((flags & OBS_SOURCE_VIDEO) && !obs_scene_from_source(src) && !obs_group_from_source(src)) {
                const char *nm = obs_source_get_name(src);
                const char *uu = obs_source_get_uuid(src);
                if (nm && *nm) {
                    obs_data_t *e = obs_data_create();
                    obs_data_set_string(e, "name", nm);
                    obs_data_set_string(e, "uuid", uu ? uu : "");
                    obs_data_array_push_back(arr, e);
                    obs_data_release(e);
                }
            }
            return true;
        },
        vidArr);
    obs_data_set_array(j, "allVideoSources", vidArr);
    obs_data_array_release(vidArr);

    std::string json = obs_data_get_json(j);
    obs_data_release(j);

    // Inject plain string array "scenes":[...] for Web Remote & Floating Overlay compatibility
    if (!json.empty() && json.front() == '{') {
        std::string scenesJson = "\"scenes\":[";
        for (size_t i = 0; i < sc.names.size(); ++i) {
            if (i > 0) scenesJson.push_back(',');
            scenesJson.push_back('"');
            for (unsigned char c : sc.names[i]) {
                if (c == '"') scenesJson += "\\\"";
                else if (c == '\\') scenesJson += "\\\\";
                else if (c == '\n') scenesJson += "\\n";
                else if (c == '\r') scenesJson += "\\r";
                else if (c == '\t') scenesJson += "\\t";
                else if (c >= 0x20) scenesJson.push_back(char(c));
            }
            scenesJson.push_back('"');
        }
        scenesJson += "]";
        if (json.size() > 2) scenesJson.push_back(',');
        json.insert(1, scenesJson);
    }
    return json;
}

std::string execute_direct_action_locked(const std::string &raw)
{
    if (g_fe_reconfiguring) {
        return "{\"ok\":false,\"error\":\"El video se está reconfigurando. Intentá nuevamente.\"}";
    }
    if (!g_fe_active || !obs_initialized()) {
        return "{\"ok\":false,\"error\":\"Motor no iniciado\"}";
    }
    obs_data_t *req = obs_data_create_from_json(raw.c_str());
    if (!req) return "{\"ok\":false}";

    std::string act = obs_data_get_string(req, "action");
    bool ok = false;
    std::string errMsg;

    const std::string previousProgram = g_active_scene_name, previousPreview = g_preview_scene_name;
    const bool previousStudio = g_fe_studio_mode;
    if (act == "set_program_scene" || act == "set_preview_scene") {
        std::string nm = obs_data_get_string(req, "scene");
        obs_source_t *source = obs_get_source_by_name(nm.c_str());
        if (source && obs_scene_from_source(source) && (act != "set_preview_scene" || g_fe_studio_mode)) {
            if (act == "set_preview_scene") g_preview_scene_name = nm;
            else {
                g_active_scene_name = nm;
                if (!g_fe_studio_mode) g_preview_scene_name = nm;
                start_transition_to_scene_locked(source, obs_data_get_bool(req, "forceCut"));
            }
            sync_studio_preview_showing_locked(); g_fe_scenes_dirty = true; ok = true;
        }
        obs_source_release(source);
    } else if (act == "set_studio_mode") {
        g_fe_studio_mode = obs_data_get_bool(req, "enabled");
        if (!g_fe_studio_mode) g_preview_scene_name = g_active_scene_name;
        sync_studio_preview_showing_locked(); ok = true;
    } else if (act == "set_transition_duration") {
        g_transition_duration = std::clamp(int(obs_data_get_int(req, "duration")), 50, 20000);
        g_fe_scenes_dirty = true; ok = true;
        android_frontend_event(OBS_FRONTEND_EVENT_TRANSITION_DURATION_CHANGED);
    } else if (act == "save_collection") {
        ok = save_scene_collection_merged_locked();
    } else if (act == "switch_scene" || act == "director_scene") {
        std::string nm = obs_data_get_string(req, "scene");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s && !obs_scene_from_source(s)) { obs_source_release(s); s = nullptr; }
        if (s) {
            if (g_fe_studio_mode && act != "director_scene") {
                g_preview_scene_name = nm;
            } else {
                g_active_scene_name = nm;
                g_preview_scene_name = nm;
                start_transition_to_scene_locked(s);
            }
            sync_studio_preview_showing_locked();
            g_fe_scenes_dirty = true;
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "transition") {
        obs_source_t *s = obs_get_source_by_name(g_preview_scene_name.c_str());
        if (s && g_transition) {
            g_active_scene_name = g_preview_scene_name;
            start_transition_to_scene_locked(s);
            sync_studio_preview_showing_locked();
            g_fe_scenes_dirty = true;
            ok = true;
        }
        if (s) obs_source_release(s);
    } else if (act == "cut") {
        obs_source_t *s = obs_get_source_by_name(g_preview_scene_name.c_str());
        if (s && g_transition) {
            g_active_scene_name = g_preview_scene_name;
            start_transition_to_scene_locked(s, true);
            sync_studio_preview_showing_locked();
            g_fe_scenes_dirty = true;
            ok = true;
        }
        if (s) obs_source_release(s);
    } else if (act == "set_scene_transition") {
        std::string sceneName = obs_data_get_string(req, "scene");
        std::string tid = obs_data_get_string(req, "id");
        int dur = obs_data_has_user_value(req, "duration") ? int(obs_data_get_int(req, "duration")) : g_transition_duration;
        std::string sp = obs_data_has_user_value(req, "stingerPath") ? obs_data_get_string(req, "stingerPath") : "";
        int spm = obs_data_has_user_value(req, "stingerPointMs") ? int(obs_data_get_int(req, "stingerPointMs")) : 0;
        obs_source_t *sc = obs_get_source_by_name(sceneName.c_str());
        if (sc && obs_scene_from_source(sc)) {
            if (obs_data_t *priv = obs_source_get_private_settings(sc)) {
                if (tid.empty() || tid == "default") {
                    obs_data_unset_user_value(priv, "android_transition_id");
                    obs_data_unset_user_value(priv, "transition_duration");
                    obs_data_unset_user_value(priv, "android_stinger_path");
                    obs_data_unset_user_value(priv, "android_stinger_point");
                } else {
                    obs_data_set_string(priv, "android_transition_id", tid.c_str());
                    obs_data_set_int(priv, "transition_duration", std::clamp(dur, 50, 20000));
                    if (tid == "obs_stinger_transition" && !sp.empty()) {
                        obs_data_set_string(priv, "android_stinger_path", sp.c_str());
                        obs_data_set_int(priv, "android_stinger_point", std::clamp(spm, 0, 15000));
                    }
                }
                obs_data_release(priv);
                g_fe_scenes_dirty = true;
                save_scene_collection_merged_locked();
                ok = true;
            }
        }
        if (sc) obs_source_release(sc);
        if (!ok) errMsg = "No se encontró la escena para asignar la transición.";
    } else if (act == "set_transition") {
        std::string tid = obs_data_get_string(req, "id");
        int dur = obs_data_has_user_value(req, "duration") ? int(obs_data_get_int(req, "duration")) : g_transition_duration;
        std::string sp = obs_data_has_user_value(req, "stingerPath") ? obs_data_get_string(req, "stingerPath") : "";
        int spm = obs_data_has_user_value(req, "stingerPointMs") ? int(obs_data_get_int(req, "stingerPointMs")) : -1;
        ok = apply_direct_transition_locked(tid, dur, sp, spm);
        if (!ok) errMsg = "No se pudo aplicar la transición seleccionada.";
    } else if (act == "set_theme") {
        std::string thm = obs_data_get_string(req, "theme");
        if (!thm.empty()) {
            g_cfg.themeId = thm;
            save_theme_config();
            ok = true;
        }
    } else if (act == "toggle_studio") {
        g_fe_studio_mode = !g_fe_studio_mode;
        if (!g_fe_studio_mode) g_preview_scene_name = g_active_scene_name;
        sync_studio_preview_showing_locked();
        ok = true;
    } else if (act == "set_source_visible") {
        int64_t id = obs_data_get_int(req, "id");
        int64_t groupId = obs_data_has_user_value(req, "groupId") ? obs_data_get_int(req, "groupId") : -1;
        bool vis = obs_data_get_bool(req, "visible");
        const std::string &targetScene = (g_fe_studio_mode && !g_preview_scene_name.empty())
            ? g_preview_scene_name : g_active_scene_name;
        obs_source_t *sc = obs_get_source_by_name(targetScene.c_str());
        if (sc) {
            obs_scene_t *scene = obs_scene_from_source(sc);
            if (scene) {
                obs_sceneitem_t *it = nullptr;
                if (groupId > 0) {
                    obs_sceneitem_t *grp = obs_scene_find_sceneitem_by_id(scene, groupId);
                    if (grp && obs_sceneitem_is_group(grp)) {
                        obs_scene_t *gs = obs_sceneitem_group_get_scene(grp);
                        if (gs) it = obs_scene_find_sceneitem_by_id(gs, id);
                    }
                } else {
                    it = obs_scene_find_sceneitem_by_id(scene, id);
                }
                if (it) {
                    obs_sceneitem_set_visible(it, vis);
                    g_fe_scenes_dirty = true;
                    ok = true;
                }
            }
            obs_source_release(sc);
        }
    } else if (act == "set_volume") {
        std::string nm = obs_data_get_string(req, "source");
        double vol = obs_data_get_double(req, "volume");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_set_volume(s, float(std::clamp(vol, 0.0, 1.0)));
            g_fe_scenes_dirty = true;
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "set_mute") {
        std::string nm = obs_data_get_string(req, "source");
        if (nm.empty()) nm = obs_data_get_string(req, "name");
        bool muted = obs_data_get_bool(req, "muted");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_set_muted(s, muted);
            g_fe_scenes_dirty = true;
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "toggle_mute") {
        std::string nm = obs_data_get_string(req, "source");
        if (nm.empty()) nm = obs_data_get_string(req, "name");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_set_muted(s, !obs_source_muted(s));
            g_fe_scenes_dirty = true;
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "set_audio_advanced") {
        std::string nm = obs_data_get_string(req, "source");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            if (obs_data_has_user_value(req, "balance")) {
                float bal = float(std::clamp(obs_data_get_double(req, "balance"), 0.0, 1.0));
                obs_source_set_balance_value(s, bal);
            }
            if (obs_data_has_user_value(req, "syncOffsetMs")) {
                int64_t ms = std::clamp<int64_t>(obs_data_get_int(req, "syncOffsetMs"), -950, 5000);
                obs_source_set_sync_offset(s, ms * 1000000LL);
            }
            if (obs_data_has_user_value(req, "monitoring")) {
                int m = int(std::clamp<int64_t>(obs_data_get_int(req, "monitoring"), 0, 2));
                if (m != 0 && !obs_audio_monitoring_available()) {
                    errMsg = "La monitorización de audio no está disponible en este dispositivo.";
                } else {
                    obs_source_set_monitoring_enabled(s, m != 0);
                }
            }
            if (obs_data_has_user_value(req, "audioMixers")) {
                const uint32_t mixers = uint32_t(std::clamp<int64_t>(obs_data_get_int(req, "audioMixers"), 0, 0x3F));
                obs_source_set_audio_mixers(s, mixers);
            }
            obs_source_release(s);
            g_fe_scenes_dirty = true;
            ok = errMsg.empty();
        }
    } else if (act == "toggle_vocal_pro") {
        std::string nm = obs_data_get_string(req, "source");
        bool wantOn = obs_data_get_bool(req, "enabled");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_t *found = nullptr;
            obs_source_enum_filters(
                s,
                [](obs_source_t *, obs_source_t *flt, void *p) {
                    auto **out = static_cast<obs_source_t **>(p);
                    if (*out) return;
                    const char *fid = obs_source_get_id(flt);
                    if (fid && std::strcmp(fid, "android_vocal_chain") == 0) {
                        *out = obs_source_get_ref(flt);
                    }
                },
                &found);
            if (!found && wantOn) {
                found = obs_source_create("android_vocal_chain", "Voz Pro (Rust)", nullptr, nullptr);
                if (found) {
                    obs_source_filter_add(s, found);
                }
            }
            if (found) {
                obs_source_set_enabled(found, wantOn);
                obs_source_release(found);
                g_fe_scenes_dirty = true;
                ok = true;
            } else if (!wantOn) {
                ok = true;
            }
            obs_source_release(s);
        }
    } else if (act == "set_audio_ducking") {
        std::string nm = obs_data_get_string(req, "source");
        bool wantOn = obs_data_get_bool(req, "enabled");
        std::string scSrc = obs_data_get_string(req, "sidechainSource");
        double threshold = obs_data_has_user_value(req, "threshold") ? obs_data_get_double(req, "threshold") : -26.0;
        double ratio = obs_data_has_user_value(req, "ratio") ? obs_data_get_double(req, "ratio") : 6.0;
        int attackMs = obs_data_has_user_value(req, "attack") ? int(obs_data_get_int(req, "attack")) : 20;
        int releaseMs = obs_data_has_user_value(req, "release") ? int(obs_data_get_int(req, "release")) : 350;
        if (wantOn && scSrc.empty()) {
            struct MicSearch { std::string exclude; std::string found; } ms{nm, ""};
            obs_enum_sources(
                [](void *p, obs_source_t *src) -> bool {
                    auto *m = static_cast<MicSearch *>(p);
                    if ((obs_source_get_output_flags(src) & OBS_SOURCE_AUDIO) == 0) return true;
                    const char *sn = obs_source_get_name(src);
                    const char *id = obs_source_get_id(src);
                    if (!sn || !*sn || m->exclude == sn) return true;
                    if (id && (std::strcmp(id, "android_audio_input") == 0 || std::strstr(id, "mic") != nullptr)) {
                        m->found = sn;
                        return false;
                    }
                    if (m->found.empty()) m->found = sn;
                    return true;
                },
                &ms);
            scSrc = ms.found;
        }
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_t *found = nullptr;
            obs_source_enum_filters(
                s,
                [](obs_source_t *, obs_source_t *flt, void *p) {
                    auto **out = static_cast<obs_source_t **>(p);
                    if (*out) return;
                    const char *fid = obs_source_get_id(flt);
                    const char *fname = obs_source_get_name(flt);
                    if (fid && std::strcmp(fid, "compressor_filter") == 0) {
                        if (fname && std::strcmp(fname, "Audio Ducking") == 0) {
                            *out = obs_source_get_ref(flt);
                        } else {
                            obs_data_t *fs = obs_source_get_settings(flt);
                            const char *sc = fs ? obs_data_get_string(fs, "sidechain_source") : nullptr;
                            if (sc && *sc && std::strcmp(sc, "none") != 0) *out = obs_source_get_ref(flt);
                            if (fs) obs_data_release(fs);
                        }
                    }
                },
                &found);
            if (wantOn && scSrc.empty()) {
                errMsg = "Agrega una fuente de micrófono para usar Audio Ducking.";
            } else {
                if (!found && wantOn) {
                    obs_data_t *cs = obs_data_create();
                    obs_data_set_double(cs, "ratio", std::clamp(ratio, 2.0, 20.0));
                    obs_data_set_double(cs, "threshold", std::clamp(threshold, -50.0, -5.0));
                    obs_data_set_int(cs, "attack_time", std::clamp(attackMs, 1, 200));
                    obs_data_set_int(cs, "release_time", std::clamp(releaseMs, 50, 1000));
                    obs_data_set_double(cs, "output_gain", 0.0);
                    obs_data_set_string(cs, "sidechain_source", scSrc.c_str());
                    found = obs_source_create("compressor_filter", "Audio Ducking", cs, nullptr);
                    obs_data_release(cs);
                    if (found) obs_source_filter_add(s, found);
                } else if (found && wantOn) {
                    obs_data_t *cs = obs_source_get_settings(found);
                    obs_data_set_double(cs, "ratio", std::clamp(ratio, 2.0, 20.0));
                    obs_data_set_double(cs, "threshold", std::clamp(threshold, -50.0, -5.0));
                    obs_data_set_int(cs, "attack_time", std::clamp(attackMs, 1, 200));
                    obs_data_set_int(cs, "release_time", std::clamp(releaseMs, 50, 1000));
                    obs_data_set_string(cs, "sidechain_source", scSrc.c_str());
                    obs_source_update(found, cs);
                    obs_data_release(cs);
                }
                if (found) {
                    obs_source_set_enabled(found, wantOn);
                    obs_source_release(found);
                    g_fe_scenes_dirty = true;
                    ok = true;
                } else if (!wantOn) {
                    ok = true;
                }
            }
            obs_source_release(s);
        }
    } else if (act == "reload_studio_state") {
        if (obs_video_active()) {
            errMsg = "Detené la transmisión o grabación antes de restaurar el backup.";
        } else {
            load_profile_and_service_config();
            reset_non_global_scenes_locked();
            load_scene_collection_from_disk();
            if (load_bug_slots_from_disk_locked()) {
                restore_all_bug_slots_locked();
            }
            sync_studio_preview_showing_locked();
            g_fe_scenes_dirty = false;
            ok = true;
        }
    } else if (act == "media_control") {
        std::string nm = obs_data_get_string(req, "source");
        std::string cmd = obs_data_get_string(req, "cmd");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            if (cmd == "play") obs_source_media_play_pause(s, false);
            else if (cmd == "pause") obs_source_media_play_pause(s, true);
            else if (cmd == "play_pause") {
                bool playing = obs_source_media_get_state(s) == OBS_MEDIA_STATE_PLAYING;
                obs_source_media_play_pause(s, playing);
            } else if (cmd == "restart") obs_source_media_restart(s);
            else if (cmd == "stop") obs_source_media_stop(s);
            else if (cmd == "next") obs_source_media_next(s);
            else if (cmd == "previous") obs_source_media_previous(s);
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "start_replay") {
        if (fe_is_replay_active()) {
            ok = true;
        } else {
            int secs = obs_data_has_user_value(req, "seconds")
                ? int(std::clamp<int64_t>(obs_data_get_int(req, "seconds"), 10, 120)) : 30;
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STARTING);
            ok = obs_android_replay_start(
                "__PROGRAM__", secs, int(g_cfg.outW), int(g_cfg.outH), std::clamp(g_cfg.vBitrate, 1500, 12000));
            if (ok) android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STARTED);
            else { android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPED); errMsg = "No se pudo iniciar el búfer de repetición."; }
        }
    } else if (act == "stop_replay") {
        if (fe_is_replay_active()) {
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPING);
            obs_android_replay_stop();
            if (obs_android_vertical_is_backtrack_active()) obs_android_vertical_stop_backtrack();
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPED);
        }
        ok = true;
    } else if (act == "toggle_replay") {
        if (fe_is_replay_active()) {
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPING);
            obs_android_replay_stop();
            if (obs_android_vertical_is_backtrack_active()) obs_android_vertical_stop_backtrack();
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPED);
            ok = true;
        } else {
            int secs = obs_data_has_user_value(req, "seconds")
                ? int(std::clamp<int64_t>(obs_data_get_int(req, "seconds"), 10, 120)) : 30;
            android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STARTING);
            ok = obs_android_replay_start(
                "__PROGRAM__", secs, int(g_cfg.outW), int(g_cfg.outH), std::clamp(g_cfg.vBitrate, 1500, 12000));
            if (ok) android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STARTED);
            else { android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_STOPPED); errMsg = "No se pudo iniciar el búfer de repetición."; }
        }
    } else if (act == "save_replay") {
        if (!fe_is_replay_active()) {
            errMsg = "Activa primero el búfer de repetición.";
        } else {
            std::string dir = g_cfg.recPath.empty() ? (g_files_dir + "/recordings") : g_cfg.recPath;
            ensure_dir_recursive(dir);
            std::string probe = dir + "/.obs_bt_probe";
            FILE *pf = fopen(probe.c_str(), "wb");
            if (pf) { fclose(pf); remove(probe.c_str()); }
            else { dir = g_files_dir + "/recordings"; ensure_dir_recursive(dir); }
            time_t now = time(nullptr);
            struct tm tmv{};
            localtime_r(&now, &tmv);
            char stamp[64];
            strftime(stamp, sizeof(stamp), "%Y-%m-%d_%H-%M-%S", &tmv);
            std::string outPath = dir + "/Replay_" + stamp + ".mp4";
            int clipSecs = obs_data_has_user_value(req, "seconds")
                ? int(std::clamp<int64_t>(obs_data_get_int(req, "seconds"), 5, 120)) : 30;
            ok = obs_android_replay_save_clip(clipSecs, outPath.c_str());
            if (!ok && obs_android_vertical_is_backtrack_active()) {
                ok = obs_android_vertical_save_backtrack(outPath.c_str());
            }
            if (ok) {
                g_last_replay_file = outPath;
                obs_android_on_recording_finished(outPath.c_str());
                android_frontend_event(OBS_FRONTEND_EVENT_REPLAY_BUFFER_SAVED);
            } else {
                errMsg = "Aún no hay suficientes fotogramas en el búfer.";
            }
        }
    } else if (act == "start_stream") {
        std::string srv = obs_data_get_string(req, "server");
        std::string key = obs_data_get_string(req, "key");
        std::string plat = obs_data_get_string(req, "platform");
        ok = fe_start_stream_locked(srv, key, plat);
        if (!ok) errMsg = get_stream_error();
    } else if (act == "stop_stream") {
        fe_stop_stream_locked();
        ok = true;
    } else if (act == "stop_all_streams") {
        fe_stop_stream_locked();
        obs_android_multistream_stop_all();
        ok = true;
    } else if (act == "clear_stream_error") {
        clear_stream_error();
        ok = true;
    } else if (act == "toggle_stream") {
        if (g_stream_out && obs_output_active(g_stream_out)) {
            fe_stop_stream_locked();
            ok = true;
        } else {
            ok = fe_start_stream_locked("", "", "");
            if (!ok) errMsg = get_stream_error();
        }
    } else if (act == "start_record") {
        ok = fe_start_record_locked();
        if (!ok) errMsg = g_rec_error;
    } else if (act == "stop_record") {
        ok = fe_stop_record_locked();
        if (!ok) errMsg = g_rec_error;
    } else if (act == "toggle_record") {
        if (g_rec_out && (obs_output_active(g_rec_out) || !g_rec_current_file.empty())) {
            ok = fe_stop_record_locked();
            if (!ok) errMsg = g_rec_error;
        } else {
            ok = fe_start_record_locked();
            if (!ok) errMsg = g_rec_error;
        }
    } else if (act == "pause_record" || act == "unpause_record" || act == "toggle_pause_record") {
        if (!g_rec_out || !obs_output_active(g_rec_out)) {
            errMsg = "No hay una grabación activa para pausar.";
        } else if (!obs_output_can_pause(g_rec_out)) {
            errMsg = "El formato de grabación actual no admite pausa.";
        } else {
            const bool curPaused = obs_output_paused(g_rec_out);
            const bool wantPause = (act == "pause_record") ? true : (act == "unpause_record" ? false : !curPaused);
            if (wantPause == curPaused) {
                ok = true;
            } else if (obs_output_pause(g_rec_out, wantPause)) {
                const uint64_t nowMs = monotonic_ms();
                if (wantPause) {
                    g_rec_pause_started_ms = nowMs;
                    android_frontend_event(OBS_FRONTEND_EVENT_RECORDING_PAUSED);
                } else {
                    if (g_rec_pause_started_ms > 0 && nowMs >= g_rec_pause_started_ms) {
                        g_rec_paused_total_ms += (nowMs - g_rec_pause_started_ms);
                    }
                    g_rec_pause_started_ms = 0;
                    android_frontend_event(OBS_FRONTEND_EVENT_RECORDING_UNPAUSED);
                }
                bump_state_rev();
                ok = true;
            } else {
                errMsg = wantPause ? "No se pudo pausar la grabación." : "No se pudo reanudar la grabación.";
            }
        }
    } else if (act == "toggle_bug") {
        int idx = int(obs_data_get_int(req, "index"));
        if (idx >= 0 && idx < int(g_bug_slots.size())) {
            DirectBugSlot &sl = g_bug_slots[size_t(idx)];
            if (sl.hasContent()) {
                sl.visible = !sl.visible;
                if (!apply_bug_slot_locked(size_t(idx))) {
                    sl.visible = false;
                    errMsg = "No se pudo aplicar la Mosca en el Programa.";
                } else {
                    save_bug_slots_to_disk_locked();
                    ok = true;
                }
            } else {
                errMsg = "Esta Mosca no tiene contenido asignado.";
            }
        }
    } else if (act == "configure_bug") {
        int idx = int(obs_data_get_int(req, "index"));
        if (idx >= 0 && idx < int(g_bug_slots.size())) {
            DirectBugSlot prev = g_bug_slots[size_t(idx)];
            DirectBugSlot next = prev;
            if (obs_data_get_bool(req, "clear")) {
                next.uuid.clear();
                next.sourceName.clear();
                next.filePath.clear();
                next.isVideo = false;
                next.visible = false;
            } else {
                if (obs_data_has_user_value(req, "x")) next.x = int(std::clamp<int64_t>(obs_data_get_int(req, "x"), 0, 100));
                if (obs_data_has_user_value(req, "y")) next.y = int(std::clamp<int64_t>(obs_data_get_int(req, "y"), 0, 100));
                if (obs_data_has_user_value(req, "width")) next.width = int(std::clamp<int64_t>(obs_data_get_int(req, "width"), 1, 100));
                if (obs_data_has_user_value(req, "height")) next.height = int(std::clamp<int64_t>(obs_data_get_int(req, "height"), 1, 100));
                if (obs_data_has_user_value(req, "filePath")) {
                    std::string fp = obs_data_get_string(req, "filePath");
                    if (!fp.empty()) {
                        next.filePath = fp;
                        next.isVideo = obs_data_get_bool(req, "isVideo");
                        next.uuid.clear();
                        next.sourceName.clear();
                    }
                }
                if (obs_data_has_user_value(req, "uuid") || obs_data_has_user_value(req, "sourceName")) {
                    std::string uu = obs_data_get_string(req, "uuid");
                    std::string sn = obs_data_get_string(req, "sourceName");
                    if (!uu.empty() || !sn.empty()) {
                        next.uuid = uu;
                        next.sourceName = sn;
                        next.filePath.clear();
                        next.isVideo = false;
                    }
                }
                if (obs_data_has_user_value(req, "visible")) {
                    next.visible = obs_data_get_bool(req, "visible") && next.hasContent();
                } else {
                    next.visible = prev.hasContent() ? prev.visible : next.hasContent();
                }
            }
            g_bug_slots[size_t(idx)] = next;
            if (!apply_bug_slot_locked(size_t(idx))) {
                g_bug_slots[size_t(idx)] = prev;
                errMsg = "No se pudo aplicar la Mosca en el Programa.";
            } else {
                save_bug_slots_to_disk_locked();
                ok = true;
            }
        }
    }

    if (previousProgram != g_active_scene_name) {
        obs_flutter_sync_vertical(false, g_transition, g_transition_duration);
        android_frontend_event(OBS_FRONTEND_EVENT_SCENE_CHANGED);
    }
    if (previousPreview != g_preview_scene_name) android_frontend_event(OBS_FRONTEND_EVENT_PREVIEW_SCENE_CHANGED);
    if (previousStudio != g_fe_studio_mode) android_frontend_event(g_fe_studio_mode ? OBS_FRONTEND_EVENT_STUDIO_MODE_ENABLED : OBS_FRONTEND_EVENT_STUDIO_MODE_DISABLED);
    obs_data_release(req);
    obs_data_t *resp = obs_data_create();
    obs_data_set_bool(resp, "ok", ok);
    if (!errMsg.empty()) obs_data_set_string(resp, "error", errMsg.c_str());
    std::string out = obs_data_get_json(resp);
    obs_data_release(resp);
    return out;
}

bool fe_remote_state_cb(char *buf, size_t cap)
{
    if (!buf || cap == 0) return false;
    char healthBuf[16384] = {};
    obs_android_get_device_health(healthBuf, sizeof(healthBuf));
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    std::string json = build_direct_state_json_locked(true, healthBuf);
    if (json.empty()) return false;
    size_t n = std::min(json.size(), cap - 1);
    memcpy(buf, json.data(), n);
    buf[n] = '\0';
    return true;
}

bool fe_remote_action_cb(const char *body, char *out, size_t cap)
{
    if (!out || cap == 0) return false;
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    std::string resp = execute_direct_action_locked(body ? body : "{}");
    size_t n = std::min(resp.size(), cap - 1);
    memcpy(out, resp.data(), n);
    out[n] = '\0';
    return true;
}

} // namespace

#ifdef OBS_ANDROID_EGM_TEST
void obs_android_egm_inject_stream_error(const char *message)
{
    if (!message) {
        clear_stream_error();
        g_stream_stopping.store(false);
        return;
    }
    calldata_t data;
    calldata_init(&data);
    calldata_set_int(&data, "code", OBS_OUTPUT_DISCONNECTED);
    calldata_set_string(&data, "last_error", message);
    fe_stream_stop_cb(nullptr, &data);
    calldata_free(&data);
}
#endif

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_flutterStartEngine(JNIEnv *env, jclass,
                                                         jstring jFiles, jstring jData, jstring jLibs)
{
    std::lock_guard<std::mutex> lifecycle(g_fe_lifecycle_mutex);
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (g_fe_active && obs_initialized()) return JNI_TRUE;

    g_files_dir = j2s(env, jFiles);
    g_data_dir = j2s(env, jData);
    g_lib_dir = j2s(env, jLibs);
    if (g_files_dir.empty() || g_data_dir.empty() || g_lib_dir.empty()) return JNI_FALSE;

    open_flutter_session_log(obs_config_root());
    base_set_log_handler(fe_log_handler, nullptr);
    load_profile_and_service_config();

    if (!obs_android_set_paths(g_files_dir.c_str(), g_data_dir.c_str(), g_lib_dir.c_str()))
        return JNI_FALSE;

    std::string cfgRoot = obs_config_root();
    ensure_dir_recursive(cfgRoot);
    const bool reusingEngine = obs_initialized();
    const std::string activeLang = normalize_language_code(g_cfg.language.c_str());
    g_cfg.language = activeLang;
    if (!reusingEngine && !obs_startup(activeLang.c_str(), cfgRoot.c_str(), nullptr))
        return JNI_FALSE;
    if (reusingEngine) {
        obs_set_locale(activeLang.c_str());
    }

    if (!reusingEngine) {
        obs_audio_info ai{};
        ai.samples_per_sec = g_cfg.sampleRate;
        ai.speakers = (g_cfg.channels == "Mono") ? SPEAKERS_MONO : SPEAKERS_STEREO;
        obs_reset_audio(&ai);

        std::string glMod = g_lib_dir + "/libobs-opengl.so";
        struct stat glSt{};
        if (stat(glMod.c_str(), &glSt) != 0) glMod = "libobs-opengl.so";
        obs_video_info ovi{};
        ovi.graphics_module = glMod.c_str();
        ovi.fps_num = g_cfg.fps;
        ovi.fps_den = 1;
        ovi.base_width = g_cfg.baseW;
        ovi.base_height = g_cfg.baseH;
        ovi.output_width = g_cfg.outW;
        ovi.output_height = g_cfg.outH;
        const bool wantHdrCanvas = g_cfg.hdr10 &&
            (g_cfg.encoder == "android_mediacodec_hevc" || g_cfg.encoder == "android_mediacodec_av1");
        ovi.output_format = wantHdrCanvas ? VIDEO_FORMAT_P010 : VIDEO_FORMAT_NV12;
        ovi.colorspace = wantHdrCanvas
            ? (g_cfg.hdrTransfer == "hlg" ? VIDEO_CS_2100_HLG : VIDEO_CS_2100_PQ)
            : VIDEO_CS_709;
        ovi.range = VIDEO_RANGE_PARTIAL;
        ovi.gpu_conversion = true;
        ovi.scale_type = OBS_SCALE_BICUBIC;

        int vr = obs_reset_video(&ovi);
        if (vr != OBS_VIDEO_SUCCESS && wantHdrCanvas) {
            blog(LOG_WARNING, "[obs-direct] P010 HDR canvas unsupported (rc=%d); falling back to NV12 Rec.709", vr);
            ovi.output_format = VIDEO_FORMAT_NV12;
            ovi.colorspace = VIDEO_CS_709;
            g_cfg.hdr10 = false;
            vr = obs_reset_video(&ovi);
        }
        if (vr != OBS_VIDEO_SUCCESS) {
            obs_shutdown();
            return JNI_FALSE;
        }

    }

    android_frontend_init();

    // Load ONLY pure libobs plugins (strictly ZERO Qt6 libraries loaded in Flutter/Compose process!)
    if (!reusingEngine) {
        load_single_plugin("libimage-source.so", "image-source");
        load_single_plugin("libobs-transitions.so", "obs-transitions");
        load_single_plugin("libobs-filters.so", "obs-filters");
        load_single_plugin("libobs-ffmpeg.so", "obs-ffmpeg");
        load_single_plugin("libobs-outputs.so", "obs-outputs");
        load_single_plugin("libobs-x264.so", "obs-x264");
        load_single_plugin("libobs-webrtc.so", "obs-webrtc");
        load_single_plugin("libvlc-video.so", "vlc-video");
        load_single_plugin("libsource-clone.so", "source-clone");
        load_single_plugin("libomtplugin.so", nullptr);

        register_android_builtin_sources();
        android_load_mobile_plugins(g_lib_dir, g_files_dir);
        obs_post_load_modules();
    }

    load_scene_collection_from_disk();
    if (load_bug_slots_from_disk_locked()) {
        restore_all_bug_slots_locked();
    }
    g_fe_scenes_dirty = false;
    g_fe_active = true;
    android_frontend_event(OBS_FRONTEND_EVENT_FINISHED_LOADING);
    obs_android_register_save_handler(fe_save_state_cb);
    obs_android_register_ui_switch_handler(save_collection_for_ui_switch);
    obs_android_register_remote_handlers(fe_remote_state_cb, fe_remote_action_cb);
    __android_log_print(ANDROID_LOG_INFO, "ObsDirectEngine",
        "Direct libobs engine ready (NO Qt6) %ux%u @ %u FPS, collection='%s' file='%s' scene='%s'",
        g_cfg.baseW, g_cfg.baseH, g_cfg.fps, g_scene_collection_name.c_str(),
        g_scene_file_name.c_str(), g_active_scene_name.c_str());
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_flutterStopEngine(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lifecycle(g_fe_lifecycle_mutex);
    android_frontend_stop_events();
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (!g_fe_active) return;

    if (g_fe_scenes_dirty) {
        save_scene_collection_merged_locked();
    }
    clear_all_volmeters();
    {
        std::lock_guard<std::mutex> dl(g_studio_disp_mutex);
        detach_flutter_studio_preview_locked();
    }
    {
        std::lock_guard<std::mutex> lk(g_multiview_mutex);
        detach_flutter_multiview_locked();
    }
    if (g_override_transition) {
        obs_source_release(g_override_transition);
        g_override_transition = nullptr;
    }
    std::atomic_store(&g_preview_render_source, std::shared_ptr<obs_source_t>{});
    if (g_preview_showing_src) {
        obs_source_dec_showing(g_preview_showing_src);
        obs_source_release(g_preview_showing_src);
        g_preview_showing_src = nullptr;
    }
    obs_android_replay_stop();
    if (obs_android_vertical_is_recording()) obs_android_vertical_stop_record();
    if (obs_android_vertical_is_streaming()) obs_android_vertical_stop_stream();
    if (obs_android_vertical_is_backtrack_active()) {
        obs_android_vertical_stop_backtrack();
    }
    save_profile_and_service_config();
    save_bug_slots_to_disk_locked();
    fe_stop_stream_locked();
    if (!fe_stop_record_locked()) return;
    reset_non_global_scenes_locked();

    obs_android_register_remote_handlers(nullptr, nullptr);
    obs_android_register_save_handler(nullptr);
    obs_android_register_ui_switch_handler(nullptr);
    obs_android_prepare_shutdown();
    android_encoders_drain_retired();
    close_flutter_session_log();
    g_fe_active = false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetState(JNIEnv *env, jclass)
{
    char healthBuf[16384] = {};
    obs_android_get_device_health(healthBuf, sizeof(healthBuf));
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return env->NewStringUTF(build_direct_state_json_locked(true, healthBuf).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetStateCompact(JNIEnv *env, jclass)
{
    char healthBuf[16384] = {};
    obs_android_get_device_health(healthBuf, sizeof(healthBuf));
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return env->NewStringUTF(build_direct_state_json_locked(false, healthBuf).c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetSettings(JNIEnv *env, jclass)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return env->NewStringUTF(build_direct_settings_json_locked().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterSaveSettings(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lifecycle(g_fe_lifecycle_mutex);
    std::unique_lock<std::recursive_mutex> lock(g_fe_mutex);
    const auto previousConfig = g_cfg;
    std::string raw = j2s(env, jJson);
    obs_data_t *req = obs_data_create_from_json(raw.c_str());
    if (!req) return env->NewStringUTF("{\"ok\":false,\"error\":\"JSON inválido\"}");

    bool videoChanged = false;
    if (obs_data_has_user_value(req, "platform")) g_cfg.platform = obs_data_get_string(req, "platform");
    if (obs_data_has_user_value(req, "server")) g_cfg.server = normalize_stream_server(obs_data_get_string(req, "server"));
    if (obs_data_has_user_value(req, "key")) g_cfg.key = trim_whitespace(obs_data_get_string(req, "key"));
    if (obs_data_has_user_value(req, "reconnect")) g_cfg.reconnect = obs_data_get_bool(req, "reconnect");
    {
        auto parsedReq = nlohmann::json::parse(raw, nullptr, false);
        if (parsedReq.is_object() && parsedReq.contains("streamProfiles") && parsedReq["streamProfiles"].is_object()) {
            std::map<std::string, SavedStreamProfile> nextProfiles;
            const auto &sp = parsedReq["streamProfiles"];
            for (auto it = sp.begin(); it != sp.end(); ++it) {
                if (!it.value().is_object() || it.key().empty()) continue;
                std::string srv = normalize_stream_server(it.value().value("server", std::string{}));
                std::string ky = trim_whitespace(it.value().value("key", std::string{}));
                if (!srv.empty() || !ky.empty()) {
                    nextProfiles[it.key()] = {srv, ky};
                }
            }
            g_cfg.streamProfiles = std::move(nextProfiles);
        }
        if (!g_cfg.platform.empty()) {
            if (!g_cfg.server.empty() || !g_cfg.key.empty()) {
                g_cfg.streamProfiles[g_cfg.platform] = {g_cfg.server, g_cfg.key};
            } else {
                g_cfg.streamProfiles.erase(g_cfg.platform);
            }
        }
    }
    if (obs_data_has_user_value(req, "vBitrate")) g_cfg.vBitrate = int(std::clamp<int64_t>(obs_data_get_int(req, "vBitrate"), 500, 25000));
    if (obs_data_has_user_value(req, "aBitrate")) g_cfg.aBitrate = int(std::clamp<int64_t>(obs_data_get_int(req, "aBitrate"), 64, 320));
    if (obs_data_has_user_value(req, "encoder")) g_cfg.encoder = obs_data_get_string(req, "encoder");
    if (obs_data_has_user_value(req, "hdr10")) g_cfg.hdr10 = obs_data_get_bool(req, "hdr10");
    if (obs_data_has_user_value(req, "hdrTransfer")) {
        const std::string tr = obs_data_get_string(req, "hdrTransfer");
        if (tr == "pq" || tr == "hlg") g_cfg.hdrTransfer = tr;
    }
    if (obs_data_has_user_value(req, "multitrackVideo")) g_cfg.multitrackVideo = obs_data_get_bool(req, "multitrackVideo");
    if (obs_data_has_user_value(req, "multitrackSubBitrate")) {
        g_cfg.multitrackSubBitrate = int(std::clamp<int64_t>(obs_data_get_int(req, "multitrackSubBitrate"), 500, 8000));
    }
    if (obs_data_has_user_value(req, "recFormat")) {
        const std::string format = obs_data_get_string(req, "recFormat");
        if (format == "hybrid_mp4" || format == "hybrid_mov" || format == "mp4" || format == "mov" || format == "flv" || format == "mkv" || format == "ts" || format == "hls") g_cfg.recFormat = format;
    }
    if (obs_data_has_user_value(req, "recPath")) g_cfg.recPath = obs_data_get_string(req, "recPath");
    if (obs_data_has_user_value(req, "recTracks")) {
        g_cfg.recTracks = uint32_t(std::clamp<int64_t>(obs_data_get_int(req, "recTracks"), 1, 0x3F));
    }
    if (obs_data_has_user_value(req, "sampleRate")) g_cfg.sampleRate = uint32_t(obs_data_get_int(req, "sampleRate"));
    if (obs_data_has_user_value(req, "channels")) g_cfg.channels = obs_data_get_string(req, "channels");
    if (obs_data_has_user_value(req, "theme")) g_cfg.themeId = obs_data_get_string(req, "theme");
    if (obs_data_has_user_value(req, "language")) {
        g_cfg.language = normalize_language_code(obs_data_get_string(req, "language"));
    }

    uint32_t newBW = obs_data_has_user_value(req, "baseW") ? uint32_t(obs_data_get_int(req, "baseW")) : g_cfg.baseW;
    uint32_t newBH = obs_data_has_user_value(req, "baseH") ? uint32_t(obs_data_get_int(req, "baseH")) : g_cfg.baseH;
    uint32_t newOW = obs_data_has_user_value(req, "outW") ? uint32_t(obs_data_get_int(req, "outW")) : g_cfg.outW;
    uint32_t newOH = obs_data_has_user_value(req, "outH") ? uint32_t(obs_data_get_int(req, "outH")) : g_cfg.outH;
    uint32_t newFps = obs_data_has_user_value(req, "fps") ? uint32_t(obs_data_get_int(req, "fps")) : g_cfg.fps;
    if (newBW != g_cfg.baseW || newBH != g_cfg.baseH || newOW != g_cfg.outW || newOH != g_cfg.outH || newFps != g_cfg.fps) {
        g_cfg.baseW = std::clamp(newBW, 320u, 3840u);
        g_cfg.baseH = std::clamp(newBH, 240u, 2160u);
        g_cfg.outW = std::clamp(newOW, 320u, 3840u);
        g_cfg.outH = std::clamp(newOH, 240u, 2160u);
        g_cfg.fps = std::clamp(newFps, 15u, 60u);
        videoChanged = true;
    }
    const bool prevWantHdr = previousConfig.hdr10 &&
        (previousConfig.encoder == "android_mediacodec_hevc" || previousConfig.encoder == "android_mediacodec_av1");
    const bool nextWantHdr = g_cfg.hdr10 &&
        (g_cfg.encoder == "android_mediacodec_hevc" || g_cfg.encoder == "android_mediacodec_av1");
    if (prevWantHdr != nextWantHdr || (nextWantHdr && previousConfig.hdrTransfer != g_cfg.hdrTransfer)) {
        videoChanged = true;
    }
    obs_data_release(req);

    const bool busy = obs_initialized() && obs_video_active();
    if (videoChanged && busy) {
        g_cfg = previousConfig;
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Detené las salidas antes de cambiar resolución, FPS o HDR.\"}");
    }
    if (videoChanged && g_fe_active && obs_initialized()) {
        std::string glMod = g_lib_dir + "/libobs-opengl.so";
        struct stat glSt{};
        if (stat(glMod.c_str(), &glSt) != 0) glMod = "libobs-opengl.so";
        obs_video_info previousVideo{};
        const bool canRestore = obs_get_video_info(&previousVideo);
        previousVideo.graphics_module = glMod.c_str();
        obs_video_info ovi{};
        ovi.graphics_module = glMod.c_str();
        ovi.fps_num = g_cfg.fps;
        ovi.fps_den = 1;
        ovi.base_width = g_cfg.baseW;
        ovi.base_height = g_cfg.baseH;
        ovi.output_width = g_cfg.outW;
        ovi.output_height = g_cfg.outH;
        ovi.output_format = nextWantHdr ? VIDEO_FORMAT_P010 : VIDEO_FORMAT_NV12;
        ovi.colorspace = nextWantHdr
            ? (g_cfg.hdrTransfer == "hlg" ? VIDEO_CS_2100_HLG : VIDEO_CS_2100_PQ)
            : VIDEO_CS_709;
        ovi.range = VIDEO_RANGE_PARTIAL;
        ovi.gpu_conversion = true;
        ovi.scale_type = OBS_SCALE_BICUBIC;
        g_fe_reconfiguring = true;
        // stop_video joins the render thread. Neither this wait nor render may need g_fe_mutex.
        // The lifecycle lock and the Java engine executor serialize reconfiguration with shutdown.
        lock.unlock();
#ifdef OBS_ANDROID_EGM_TEST
        obs_android_egm_before_video_reset();
#endif
        const int result = obs_reset_video(&ovi);
        if (result != OBS_VIDEO_SUCCESS && canRestore) obs_reset_video(&previousVideo);
        lock.lock();
        g_fe_reconfiguring = false;
        if (result != OBS_VIDEO_SUCCESS) {
            g_cfg = previousConfig;
            __android_log_print(ANDROID_LOG_ERROR, "ObsDirectEngine", "Video reset failed: %d", result);
            return env->NewStringUTF("{\"ok\":false,\"error\":\"No se pudo reconfigurar el video. Los ajustes no se guardaron.\"}");
        }
        restore_all_bug_slots_locked();
    }
    ensure_dir_recursive(profile_dir_path());
    save_basic_config(previousConfig);
    if (g_cfg.themeId != previousConfig.themeId) save_theme_config();
    if (g_cfg.language != previousConfig.language) {
        save_language_config();
        if (obs_initialized()) obs_set_locale(g_cfg.language.c_str());
    }
    save_stream_profiles_config();
    save_profile_and_service_config();

    return env->NewStringUTF("{\"ok\":true}");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_flutterSetLanguage(JNIEnv *env, jclass, jstring jLang)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    const std::string raw = j2s(env, jLang);
    g_cfg.language = normalize_language_code(raw.c_str());
    const bool saved = !g_files_dir.empty() ? save_language_config() : true;
    if (obs_initialized()) {
        obs_set_locale(g_cfg.language.c_str());
    }
    return saved ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterExecuteAction(JNIEnv *env, jclass, jstring jJson)
{
    const std::string raw = j2s(env, jJson);
    // Avoid blocking g_fe_mutex up to 15 s while a recording drains on stop_record / toggle_record.
    if (raw.find("\"stop_record\"") != std::string::npos || raw.find("\"toggle_record\"") != std::string::npos) {
        obs_output_t *stoppingRec = nullptr;
        {
            std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
            if (g_rec_out && obs_output_active(g_rec_out)) {
                stoppingRec = obs_output_get_ref(g_rec_out);
                if (stoppingRec) obs_output_stop(stoppingRec);
            }
        }
        if (stoppingRec) {
            fe_wait_record_stop_unlocked(stoppingRec, 15000);
            obs_output_release(stoppingRec);
        }
    }
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    std::string out = execute_direct_action_locked(raw);
    bump_state_rev();
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetBrowserDocks(JNIEnv *env, jclass)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    std::string userIni = obs_config_root() + "/user.ini";
    config_t *cfg = nullptr;
    std::string out = "[]";
    if (config_open(&cfg, userIni.c_str(), CONFIG_OPEN_EXISTING) == CONFIG_SUCCESS && cfg) {
        const char *val = config_get_string(cfg, "BasicWindow", "ExtraBrowserDocks");
        if (val && *val) out = val;
        config_close(cfg);
    }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_flutterSaveBrowserDocks(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    std::string raw = j2s(env, jJson);
    if (raw.empty()) raw = "[]";
    ensure_dir_recursive(obs_config_root());
    std::string userIni = obs_config_root() + "/user.ini";
    config_t *cfg = nullptr;
    if (config_open(&cfg, userIni.c_str(), CONFIG_OPEN_ALWAYS) != CONFIG_SUCCESS || !cfg) {
        return JNI_FALSE;
    }
    config_set_string(cfg, "BasicWindow", "ExtraBrowserDocks", raw.c_str());
    bool ok = (config_save_safe(cfg, "tmp", nullptr) == CONFIG_SUCCESS);
    config_close(cfg);
    return ok ? JNI_TRUE : JNI_FALSE;
}

std::string obs_flutter_config_root()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return obs_config_root();
}

std::string obs_flutter_active_scene()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return g_active_scene_name;
}

std::string obs_flutter_target_scene()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return (g_fe_studio_mode && !g_preview_scene_name.empty())
        ? g_preview_scene_name : g_active_scene_name;
}

void obs_flutter_switch_scene_by_name(const std::string &name)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    obs_source_t *s = obs_get_source_by_name(name.c_str());
    if (!s) return;
    if (g_fe_studio_mode) {
        g_preview_scene_name = name;
    } else {
        g_active_scene_name = name;
        g_preview_scene_name = name;
        if (g_transition) {
            obs_transition_start(g_transition, OBS_TRANSITION_MODE_AUTO, uint32_t(g_transition_duration), s);
        }
        obs_flutter_sync_vertical(false, g_transition, g_transition_duration);
    }
    sync_studio_preview_showing_locked();
    g_fe_scenes_dirty = true;
    obs_source_release(s);
}

void obs_flutter_notify_scene_renamed(const std::string &oldName, const std::string &newName)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (g_active_scene_name == oldName) g_active_scene_name = newName;
    if (g_preview_scene_name == oldName) g_preview_scene_name = newName;
    sync_studio_preview_showing_locked();
}

void obs_flutter_stop_main_stream_if_active()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (g_stream_out && obs_output_active(g_stream_out)) {
        fe_stop_stream_locked();
    }
}

bool obs_flutter_is_main_stream_active()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return g_stream_out && obs_output_active(g_stream_out);
}

void obs_flutter_report_stream_error(const std::string &error)
{
    set_stream_error(error);
}

static obs_data_t *serialize_scene_item_entry(obs_sceneitem_t *item, int64_t parentGroupId,
                                              const char *parentGroupName)
{
    obs_source_t *s = obs_sceneitem_get_source(item);
    if (!s) return nullptr;
    obs_data_t *e = obs_data_create();
    const int64_t itemId = obs_sceneitem_get_id(item);
    obs_data_set_int(e, "id", itemId);
    const char *nm = obs_source_get_name(s);
    obs_data_set_string(e, "name", nm ? nm : "");
    const char *kindId = obs_source_get_id(s);
    obs_data_set_string(e, "kind", kindId ? kindId : "");
    const bool isGroup = obs_sceneitem_is_group(item);
    obs_data_set_bool(e, "isGroup", isGroup);
    obs_data_set_int(e, "parentGroupId", parentGroupId);
    obs_data_set_string(e, "parentGroupName", parentGroupName ? parentGroupName : "");
    if (isGroup) {
        obs_data_t *priv = obs_sceneitem_get_private_settings(item);
        const bool collapsed = priv && obs_data_get_bool(priv, "collapse");
        if (priv) obs_data_release(priv);
        obs_data_set_bool(e, "groupCollapsed", collapsed);
    }
    if (kindId && std::strcmp(kindId, "android_camera") == 0) {
        obs_data_t *cs = obs_source_get_settings(s);
        double cz = cs ? obs_data_get_double(cs, "zoom") : 1.0;
        int64_t cev = cs ? obs_data_get_int(cs, "exposure") : 0;
        bool cstab = cs && (obs_data_get_bool(cs, "cam_stab") || obs_data_get_bool(cs, "cam_stabilization"));
        bool caelock = cs && obs_data_get_bool(cs, "cam_ae_lock");
        bool ctorch = cs && obs_data_get_bool(cs, "cam_torch");
        if (cs) obs_data_release(cs);
        obs_data_set_double(e, "cameraZoom", cz > 0.1 ? cz : 1.0);
        obs_data_set_int(e, "cameraEv", std::clamp<int64_t>(cev, -6, 6));
        obs_data_set_bool(e, "cameraStab", cstab);
        obs_data_set_bool(e, "cameraAeLock", caelock);
        obs_data_set_bool(e, "cameraTorch", ctorch);
    }
    obs_data_set_bool(e, "visible", obs_sceneitem_visible(item));
    obs_data_set_bool(e, "locked", obs_sceneitem_locked(item));
    float vx = 0, vy = 0, vw = 0, vh = 0;
    obs_transform_info tf{};
    obs_sceneitem_crop crop{};
    uint32_t sw = 0, sh = 0;
    compute_sceneitem_visual_rect(item, vx, vy, vw, vh, tf, crop, sw, sh);
    obs_data_set_double(e, "x", vx);
    obs_data_set_double(e, "y", vy);
    obs_data_set_double(e, "w", vw);
    obs_data_set_double(e, "h", vh);
    obs_data_set_double(e, "posX", tf.pos.x);
    obs_data_set_double(e, "posY", tf.pos.y);
    obs_data_set_double(e, "scaleX", tf.scale.x);
    obs_data_set_double(e, "scaleY", tf.scale.y);
    obs_data_set_double(e, "rot", tf.rot);
    obs_data_set_int(e, "boundsType", int64_t(tf.bounds_type));
    obs_data_set_double(e, "boundsW", tf.bounds.x);
    obs_data_set_double(e, "boundsH", tf.bounds.y);
    obs_data_set_int(e, "cropLeft", crop.left);
    obs_data_set_int(e, "cropTop", crop.top);
    obs_data_set_int(e, "cropRight", crop.right);
    obs_data_set_int(e, "cropBottom", crop.bottom);
    obs_data_set_int(e, "srcW", int64_t(sw));
    obs_data_set_int(e, "srcH", int64_t(sh));
    if (isGroup && parentGroupId < 0) {
        struct GroupChildCtx {
            obs_data_array_t *arr;
            int64_t groupId;
            const char *groupName;
        } ctx{obs_data_array_create(), itemId, nm ? nm : ""};
        obs_sceneitem_group_enum_items(
            item,
            [](obs_scene_t *, obs_sceneitem_t *child, void *param) -> bool {
                auto *c = static_cast<GroupChildCtx *>(param);
                obs_data_t *ce = serialize_scene_item_entry(child, c->groupId, c->groupName);
                if (ce) {
                    obs_data_array_push_back(c->arr, ce);
                    obs_data_release(ce);
                }
                return true;
            },
            &ctx);
        obs_data_set_array(e, "children", ctx.arr);
        obs_data_array_release(ctx.arr);
    }
    return e;
}

void obs_flutter_collect_scene_items(obs_scene_t *scene, obs_data_array_t *srcArr)
{
    obs_scene_enum_items(
        scene,
        [](obs_scene_t *, obs_sceneitem_t *item, void *param) -> bool {
            auto *arr = static_cast<obs_data_array_t *>(param);
            obs_data_t *e = serialize_scene_item_entry(item, -1, "");
            if (e) {
                obs_data_array_push_back(arr, e);
                obs_data_release(e);
            }
            return true;
        },
        srcArr);
}

obs_canvas_t *obs_flutter_ensure_vertical_canvas()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (!g_fe_active) return nullptr;
    if (!g_vertical_layout_canvas)
        g_vertical_layout_canvas = obs_canvas_create("OBS Android 9:16", nullptr, SCENE_REF);
    return obs_canvas_get_ref(g_vertical_layout_canvas);
}

std::string obs_flutter_vertical_path(bool clip)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    const auto dir = recording_directory_locked();
    const uint64_t free = os_get_free_disk_space(dir.c_str());
    if (free && free < 150ULL * 1024 * 1024) return {};
    return dir + (clip ? "/OBS_Vertical_Clip_" : "/OBS_Vertical_") + std::to_string(os_gettime_ns()) + ".mp4";
}

bool obs_flutter_save_collection_merged()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return save_scene_collection_merged_locked();
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetAudioLevels(JNIEnv *env, jclass)
{
    if (!obs_initialized()) return env->NewStringUTF("{}");
    std::vector<std::pair<std::string, obs_source_t *>> audioSrcs;
    obs_enum_sources(
        [](void *param, obs_source_t *src) -> bool {
            if ((obs_source_get_output_flags(src) & OBS_SOURCE_AUDIO) != 0) {
                const char *nm = obs_source_get_name(src);
                if (nm && *nm) {
                    auto *vec = static_cast<std::vector<std::pair<std::string, obs_source_t *>> *>(param);
                    obs_source_t *ref = obs_source_get_ref(src);
                    if (ref) vec->emplace_back(nm, ref);
                }
            }
            return true;
        },
        &audioSrcs);

    std::unordered_set<std::string> liveNames;
    std::string out = "{";
    {
        std::lock_guard<std::mutex> lock(g_vm_mutex);
        bool first = true;
        for (const auto &pr : audioSrcs) {
            liveNames.insert(pr.first);
            auto it = g_volmeters.find(pr.first);
            if (it == g_volmeters.end()) {
                auto entry = std::make_unique<FlutterVolMeter>();
                entry->vm = obs_volmeter_create(OBS_FADER_LOG);
                if (entry->vm) {
                    obs_volmeter_add_callback(entry->vm, fe_volmeter_cb, entry.get());
                    obs_volmeter_attach_source(entry->vm, pr.second);
                }
                it = g_volmeters.emplace(pr.first, std::move(entry)).first;
            }
            float mL = it->second->magL.load(std::memory_order_relaxed);
            float mR = it->second->magR.load(std::memory_order_relaxed);
            float pL = it->second->peakL.load(std::memory_order_relaxed);
            float pR = it->second->peakR.load(std::memory_order_relaxed);
            if (obs_source_muted(pr.second) ||
                os_gettime_ns() > it->second->updated.load(std::memory_order_relaxed) + 500000000ULL)
                pL = pR = mL = mR = -60.0f;
            auto qdb = [](float v) -> float {
                if (v <= -59.5f) return -60.0f;
                if (v >= 0.0f) return 0.0f;
                return std::round(v * 2.0f) * 0.5f;
            };
            mL = qdb(mL); mR = qdb(mR); pL = qdb(pL); pR = qdb(pR);
            if (!first) out.push_back(',');
            first = false;
            out.push_back('"');
            for (unsigned char c : pr.first) {
                if (c == '"') out += "\\\"";
                else if (c == '\\') out += "\\\\";
                else if (c >= 0x20) out.push_back(char(c));
            }
            char nums[96];
            snprintf(nums, sizeof(nums), "\":[%.1f,%.1f,%.1f,%.1f]", mL, mR, pL, pR);
            out += nums;
        }
        // Prune volmeters whose audio source no longer exists
        for (auto it = g_volmeters.begin(); it != g_volmeters.end(); ) {
            if (liveNames.count(it->first) == 0) {
                if (it->second && it->second->vm) {
                    obs_volmeter_remove_callback(it->second->vm, fe_volmeter_cb, it->second.get());
                    obs_volmeter_detach_source(it->second->vm);
                    obs_volmeter_destroy(it->second->vm);
                }
                it = g_volmeters.erase(it);
            } else {
                ++it;
            }
        }
    }
    for (auto &pr : audioSrcs) obs_source_release(pr.second);
    out.push_back('}');
    return env->NewStringUTF(out.c_str());
}

static jboolean attach_studio_surface(JNIEnv *env, jobject surface, jint width, jint height, obs_source_t *editor)
{
    std::lock_guard<std::mutex> lock(g_studio_disp_mutex);
    if (!obs_initialized() || !surface || width <= 0 || height <= 0)
        return JNI_FALSE;
    detach_flutter_studio_preview_locked();
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win) return JNI_FALSE;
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
    if (editor) {
        g_editor_source = obs_source_get_ref(editor);
        obs_source_inc_showing(g_editor_source);
    }
    obs_display_add_draw_callback(disp, draw_flutter_studio_preview, g_editor_source);
    g_studio_preview_window = win;
    g_studio_preview_display = disp;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachFlutterStudioPreview(JNIEnv *env, jclass, jobject surface, jint w, jint h)
{
    return attach_studio_surface(env, surface, w, h, nullptr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachFlutterVerticalPreview(JNIEnv *env, jclass, jobject surface,
                                                                 jint w, jint h, jstring scene)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (!g_fe_active || !scene) return JNI_FALSE;
    const char *name = env->GetStringUTFChars(scene, nullptr);
    if (!name) return JNI_FALSE;
    auto *source = obs_flutter_vertical_preview(name);
    env->ReleaseStringUTFChars(scene, name);
    if (!source) return JNI_FALSE;
    const auto result = attach_studio_surface(env, surface, w, h, source);
    obs_source_release(source);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_detachFlutterStudioPreview(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_studio_disp_mutex);
    detach_flutter_studio_preview_locked();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_attachFlutterMultiview(JNIEnv *env, jclass, jobject surface,
                                                           jint width, jint height, jobjectArray sceneNames)
{
    if (!obs_initialized() || !surface || width <= 0 || height <= 0)
        return JNI_FALSE;
    std::vector<obs_source_t *> nextScenes;
    if (sceneNames) {
        jsize count = env->GetArrayLength(sceneNames);
        jsize cap = std::min<jsize>(count, 9);
        for (jsize i = 0; i < cap; ++i) {
            auto jname = static_cast<jstring>(env->GetObjectArrayElement(sceneNames, i));
            if (!jname) continue;
            const char *cstr = env->GetStringUTFChars(jname, nullptr);
            if (cstr && *cstr) {
                obs_source_t *s = obs_get_source_by_name(cstr);
                if (s && obs_scene_from_source(s)) {
                    obs_source_inc_showing(s);
                    nextScenes.push_back(s);
                } else if (s) {
                    obs_source_release(s);
                }
            }
            if (cstr) env->ReleaseStringUTFChars(jname, cstr);
            env->DeleteLocalRef(jname);
        }
    }
    if (nextScenes.empty()) return JNI_FALSE;

    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win) {
        for (obs_source_t *s : nextScenes) { obs_source_dec_showing(s); obs_source_release(s); }
        return JNI_FALSE;
    }

    gs_init_data info{};
    info.window.android_window = win;
    info.cx = uint32_t(width);
    info.cy = uint32_t(height);
    info.format = GS_BGRA;
    info.zsformat = GS_ZS_NONE;
    obs_display_t *disp = obs_display_create(&info, 0x0B0B0D);
    if (!disp) {
        ANativeWindow_release(win);
        for (obs_source_t *s : nextScenes) { obs_source_dec_showing(s); obs_source_release(s); }
        return JNI_FALSE;
    }

    const int n = int(nextScenes.size());
    const int cols = (n <= 4) ? 2 : 3;
    const int rows = (n <= 2) ? 1 : (n <= 6 ? 2 : 3);
    {
        std::lock_guard<std::mutex> lock(g_multiview_mutex);
        detach_flutter_multiview_locked();
        g_multiview_scenes = std::move(nextScenes);
        g_multiview_cols = cols;
        g_multiview_rows = rows;
        g_multiview_window = win;
        g_multiview_display = disp;
    }
    obs_display_add_draw_callback(disp, draw_flutter_multiview, nullptr);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_detachFlutterMultiview(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_multiview_mutex);
    detach_flutter_multiview_locked();
}

std::string obs_flutter_list_collections_json()
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    auto entries = read_collections();
    if (std::none_of(entries.begin(), entries.end(), [](const CollectionEntry &entry) {
        return entry.file == g_scene_file_name;
    })) {
        entries.push_back({g_scene_file_name, g_scene_collection_name});
    }
    std::sort(entries.begin(), entries.end(), [](const CollectionEntry &a, const CollectionEntry &b) {
        return a.name == b.name ? a.file < b.file : a.name < b.name;
    });
    obs_data_t *out = obs_data_create();
    obs_data_set_string(out, "current", g_scene_file_name.c_str());
    obs_data_array_t *arr = obs_data_array_create();
    for (const auto &entry : entries) {
        obs_data_t *e = obs_data_create();
        obs_data_set_string(e, "id", entry.file.c_str());
        obs_data_set_string(e, "name", entry.name.c_str());
        obs_data_array_push_back(arr, e);
        obs_data_release(e);
    }
    obs_data_set_array(out, "collections", arr);
    obs_data_array_release(arr);
    obs_data_array_t *templates = android_scene_template_catalog();
    obs_data_set_array(out, "templates", templates);
    obs_data_array_release(templates);
    std::string json = obs_data_get_json(out);
    obs_data_release(out);
    return json;
}

static std::string sanitize_collection_filename(const std::string &name)
{
    std::string out;
    for (unsigned char c : name) {
        if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
            out.push_back('_');
        } else if (c >= 0x20) {
            out.push_back(char(c));
        }
    }
    if (out.empty()) out = "Coleccion";
    return out;
}

static bool valid_collection_name(const std::string &name)
{
    return !name.empty() && name.size() <= 200 && name != "." && name != ".."
        && std::none_of(name.begin(), name.end(), [](unsigned char c) { return c < 0x20; });
}

static bool collection_name_taken(const std::string &name, const std::string &except = {})
{
    const auto entries = read_collections();
    return std::any_of(entries.begin(), entries.end(), [&](const CollectionEntry &entry) {
        return entry.name == name && entry.file != except;
    });
}

static void reset_non_global_scenes_locked()
{
    clear_all_volmeters();
    if (g_preview_showing_src) {
        obs_source_dec_showing(g_preview_showing_src);
        obs_source_release(g_preview_showing_src);
        g_preview_showing_src = nullptr;
    }
    clear_bug_layer_locked();
    obs_set_output_source(0, nullptr);
    if (g_transition) {
        obs_source_release(g_transition);
        g_transition = nullptr;
    }
    {
        std::lock_guard<std::mutex> lk(g_multiview_mutex);
        detach_flutter_multiview_locked();
    }
    if (g_override_transition) {
        obs_source_release(g_override_transition);
        g_override_transition = nullptr;
    }
    std::atomic_store(&g_preview_render_source, std::shared_ptr<obs_source_t>{});
    // Global audio is global within a collection, not across collections.
    for (uint32_t ch = 1; ch <= 6; ++ch) obs_set_output_source(ch, nullptr);
    std::vector<obs_source_t *> toRemove;
    const auto collectScene = [](void *p, obs_source_t *s) -> bool {
        if (!obs_source_is_scene(s)) return true;
        auto *v = static_cast<std::vector<obs_source_t *> *>(p);
        if (obs_source_t *r = obs_source_get_ref(s)) v->push_back(r);
        return true;
    };
    obs_enum_scenes(collectScene, &toRemove);
    if (g_vertical_layout_canvas)
        obs_canvas_enum_scenes(g_vertical_layout_canvas, collectScene, &toRemove);
    obs_enum_sources(
        [](void *p, obs_source_t *s) -> bool {
            auto *v = static_cast<std::vector<obs_source_t *> *>(p);
            if (obs_source_t *r = obs_source_get_ref(s)) v->push_back(r);
            return true;
        },
        &toRemove);
    for (obs_source_t *s : toRemove) {
        obs_source_remove(s);
        obs_source_release(s);
    }
    if (g_vertical_layout_canvas) {
        obs_canvas_remove(g_vertical_layout_canvas);
        obs_canvas_release(g_vertical_layout_canvas);
        g_vertical_layout_canvas = nullptr;
    }
    // Group destruction can release more sources asynchronously. Do not load the
    // incoming collection while old UUIDs/names still belong to the destroy queue.
    while (obs_wait_for_destroy_queue()) {}
}

bool obs_flutter_switch_collection(const std::string &id, std::string &errOut)
{
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    const std::string targetFile = collection_filename(id);
    if (targetFile.empty()) { errOut = "Colección no válida."; return false; }
    if (targetFile == g_scene_file_name) return true;
    if (obs_video_active()) {
        errOut = "Detené las salidas antes de cambiar de colección.";
        return false;
    }
    const std::string fullPath = obs_config_root() + "/basic/scenes/" + targetFile;
    obs_data_t *target = obs_data_create_from_json_file_safe(fullPath.c_str(), "bak");
    if (!target) {
        errOut = "No se pudo leer la colección seleccionada.";
        return false;
    }
    const std::string name = collection_name(target, targetFile);
    obs_data_release(target);
    if (!save_scene_collection_merged_locked() || !save_collection_selection(targetFile, name)) {
        errOut = "No se pudo guardar la selección de colección.";
        return false;
    }
    reset_non_global_scenes_locked();
    g_scene_file_name = targetFile;
    g_scene_collection_name = name;
    load_scene_collection_from_disk();
    restore_all_bug_slots_locked();
    sync_studio_preview_showing_locked();
    return true;
}

bool obs_flutter_create_collection(const std::string &name, std::string &errOut, const std::string &templateId)
{
    if (!valid_collection_name(name)) { errOut = "Ingresá un nombre válido para la colección."; return false; }
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (obs_video_active()) {
        errOut = "Detené las salidas antes de crear una colección.";
        return false;
    }
    if (name == g_scene_collection_name || collection_name_taken(name)) {
        errOut = "Ya existe una colección con ese nombre.";
        return false;
    }
    const std::string fileBase = sanitize_collection_filename(name);
    std::string targetFile = fileBase + ".json";
    const std::string dirPath = obs_config_root() + "/basic/scenes";
    ensure_dir_recursive(dirPath);
    for (size_t suffix = 2; os_file_exists((dirPath + "/" + targetFile).c_str())
        || os_file_exists((dirPath + "/" + targetFile + ".bak").c_str()); ++suffix) {
        targetFile = fileBase + std::to_string(suffix) + ".json";
    }
    std::unique_ptr<obs_data_t, decltype(&obs_data_release)> draft(nullptr, obs_data_release);
    if (!templateId.empty()) {
        obs_video_info video{};
        if (!obs_get_video_info(&video)) {
            errOut = "No se pudo leer el tamaño del lienzo.";
            return false;
        }
        draft.reset(android_scene_template_create(templateId, name, video.base_width, video.base_height));
        if (!draft) {
            errOut = "La plantilla seleccionada no está disponible.";
            return false;
        }
    }
    if (!save_scene_collection_merged_locked()) {
        errOut = "No se pudo guardar la colección actual.";
        return false;
    }
    const std::string targetPath = dirPath + "/" + targetFile;
    if (draft && !obs_data_save_json_safe(draft.get(), targetPath.c_str(), "tmp", nullptr)) {
        errOut = "No se pudo escribir la plantilla.";
        return false;
    }
    const std::string previousFile = g_scene_file_name;
    const std::string previousName = g_scene_collection_name;
    reset_non_global_scenes_locked();
    g_scene_file_name = targetFile;
    g_scene_collection_name = name;
    load_scene_collection_from_disk();
    if (!save_scene_collection_merged_locked() || !save_collection_selection(targetFile, name)) {
        // Only this operation could have created this path. Restore the previous live scene.
        std::remove(targetPath.c_str());
        std::remove((targetPath + ".bak").c_str());
        reset_non_global_scenes_locked();
        g_scene_file_name = previousFile;
        g_scene_collection_name = previousName;
        load_scene_collection_from_disk();
        restore_all_bug_slots_locked();
        sync_studio_preview_showing_locked();
        errOut = "No se pudo guardar la nueva colección.";
        return false;
    }
    restore_all_bug_slots_locked();
    sync_studio_preview_showing_locked();
    return true;
}

bool obs_flutter_rename_collection(const std::string &id, const std::string &newName, std::string &errOut)
{
    const std::string file = collection_filename(id);
    if (file.empty() || !valid_collection_name(newName)) {
        errOut = "Ingresá un nombre válido para la colección.";
        return false;
    }
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    if (obs_video_active()) {
        errOut = "Detené las salidas antes de renombrar la colección.";
        return false;
    }
    if (collection_name_taken(newName, file) || (file != g_scene_file_name && newName == g_scene_collection_name)) {
        errOut = "Ya existe una colección con ese nombre.";
        return false;
    }
    const bool active = file == g_scene_file_name;
    if (active && !save_scene_collection_merged_locked()) {
        errOut = "No se pudo guardar la colección actual.";
        return false;
    }
    const std::string path = obs_config_root() + "/basic/scenes/" + file;
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");
    if (!root) {
        errOut = "No se pudo leer la colección.";
        return false;
    }
    // Keep the file ID and backup together. Qt uses the document name for its menu.
    const std::string previousName = collection_name(root, file);
    obs_data_set_string(root, "name", newName.c_str());
    bool saved = obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
    if (saved && active && !save_collection_selection(file, newName)) {
        obs_data_set_string(root, "name", previousName.c_str());
        obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
        saved = false;
    }
    obs_data_release(root);
    if (saved && active) g_scene_collection_name = newName;
    if (!saved) errOut = "No se pudo guardar el nuevo nombre de la colección.";
    return saved;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetCollections(JNIEnv *env, jclass)
{
    return env->NewStringUTF(obs_flutter_list_collections_json().c_str());
}

AndroidFrontendSnapshot obs_flutter_frontend_snapshot() {
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    AndroidFrontendSnapshot snap{};
    snap.program_scene = g_active_scene_name;
    snap.preview_scene = g_preview_scene_name;
    snap.collection = g_scene_collection_name;
    snap.profile = g_profile_dir_name;
    snap.last_recording = g_rec_current_file;
    snap.last_replay = g_last_replay_file;
    snap.transition_duration = g_transition_duration;
    snap.studio_mode = g_fe_studio_mode;
    snap.streaming = g_stream_out && obs_output_active(g_stream_out);
    snap.recording = g_rec_out && obs_output_active(g_rec_out);
    snap.replay_active = fe_is_replay_active();
    return snap;
}
std::string obs_flutter_frontend_state() {
    const auto snap = obs_flutter_frontend_snapshot();
    obs_data_t *state = obs_data_create();
    obs_data_set_string(state, "programScene", snap.program_scene.c_str());
    obs_data_set_string(state, "previewScene", snap.preview_scene.c_str());
    obs_data_set_string(state, "collection", snap.collection.c_str());
    obs_data_set_string(state, "profile", snap.profile.c_str());
    obs_data_set_int(state, "transitionDuration", snap.transition_duration);
    obs_data_set_bool(state, "studioMode", snap.studio_mode);
    obs_data_set_bool(state, "streaming", snap.streaming);
    obs_data_set_bool(state, "recording", snap.recording);
    obs_data_set_bool(state, "replayActive", snap.replay_active);
    obs_data_set_string(state, "lastRecording", snap.last_recording.c_str());
    obs_data_set_string(state, "lastReplay", snap.last_replay.c_str());
    std::string json = obs_data_get_json(state); obs_data_release(state); return json;
}
void obs_flutter_frontend_action(const std::string &action) {
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    execute_direct_action_locked(action);
}
obs_output_t *obs_flutter_frontend_output(int kind) {
    if (kind == 2) return obs_android_vertical_get_backtrack_output_ref();
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    obs_output_t *output = kind == 0 ? g_stream_out : kind == 1 ? g_rec_out : nullptr;
    return obs_output_get_ref(output);
}
obs_source_t *obs_flutter_frontend_transition() {
    std::lock_guard<std::recursive_mutex> lock(g_fe_mutex);
    return obs_source_get_ref(g_transition);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_remuxRecordingToPath(JNIEnv *env, jclass, jint inFd, jstring jOutPath, jstring extHint)
{
    const std::string outPath = j2s(env, jOutPath);
    const std::string hint = j2s(env, extHint);
    std::string err;
    int64_t packets = 0;
    int64_t durationMs = 0;
    const bool ok = android_ffmpeg_remux_to_file(inFd, outPath.c_str(), hint.empty() ? nullptr : hint.c_str(),
                                                 err, &packets, &durationMs);
    nlohmann::json res = {
        {"ok", ok},
        {"packets", packets},
        {"durationMs", durationMs},
        {"error", ok ? "" : err}
    };
    return env->NewStringUTF(res.dump().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_remuxRecordingFd(JNIEnv *env, jclass, jint inFd, jint outFd, jstring extHint)
{
    const std::string hint = j2s(env, extHint);
    std::string err;
    int64_t packets = 0;
    int64_t durationMs = 0;
    const bool ok = android_ffmpeg_remux_fd(inFd, outFd, hint.empty() ? nullptr : hint.c_str(),
                                            err, &packets, &durationMs);
    nlohmann::json res = {
        {"ok", ok},
        {"packets", packets},
        {"durationMs", durationMs},
        {"error", ok ? "" : err}
    };
    return env->NewStringUTF(res.dump().c_str());
}
