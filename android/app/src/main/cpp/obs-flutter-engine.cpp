// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <obs.h>
#include <util/config-file.h>
#include <util/dstr.h>
#include <util/platform.h>
#include <util/platform-android.h>
#include <android/log.h>
#include <sys/stat.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <mutex>
#include <string>
#include <vector>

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
#include "android-move-transition.h"
#include "android-frame-style-filter.h"
#include "android-bg-removal-filter.h"
#include "android-vmix-color-filter.h"
#include "android-session-gate.h"
#include "obs-flutter-engine.h"

extern "C" void obs_android_prepare_shutdown();
extern "C" void obs_android_set_broadcast_keepalive(bool active);
extern "C" void obs_android_on_recording_finished(const char *path);
extern "C" bool obs_android_get_device_health(char *out_buf, size_t out_cap);
extern "C" void obs_android_register_remote_handlers(
    bool (*state_cb)(char *, size_t), bool (*action_cb)(const char *, char *, size_t));

namespace {

std::mutex g_fe_mutex;
bool g_fe_active = false;
bool g_fe_android_registered = false;
bool g_fe_studio_mode = false;
bool g_fe_scenes_dirty = false;

std::string g_files_dir;
std::string g_data_dir;
std::string g_lib_dir;
std::string g_profile_dir_name = "Sin_título";
std::string g_scene_file_name = "Sin_título.json";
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
std::string g_stream_error;
std::atomic<bool> g_stream_stopping{false};

obs_output_t *g_rec_out = nullptr;
obs_encoder_t *g_rec_venc = nullptr;
obs_encoder_t *g_rec_aenc = nullptr;
std::string g_rec_current_file;
std::string g_rec_error;

// Profile settings mirror (kept synced with basic.ini + service.json)
struct DirectSettings {
    std::string platform = "custom_rtmp";
    std::string server;
    std::string key;
    bool reconnect = true;

    int vBitrate = 6000;
    int aBitrate = 160;
    std::string encoder = "android_mediacodec_h264";
    std::string recFormat = "mp4";
    std::string recPath = "/storage/emulated/0/Movies/OBS Studio";

    uint32_t baseW = 1280;
    uint32_t baseH = 720;
    uint32_t outW = 1280;
    uint32_t outH = 720;
    uint32_t fps = 30;

    uint32_t sampleRate = 48000;
    std::string channels = "Stereo";
    std::string themeId = "com.obsproject.Yami.Default";
};
DirectSettings g_cfg;

std::string j2s(JNIEnv *env, jstring s)
{
    if (!s) return {};
    const char *u = env->GetStringUTFChars(s, nullptr);
    if (!u) return {};
    std::string out(u);
    env->ReleaseStringUTFChars(s, u);
    return out;
}

void fe_log_handler(int level, const char *format, va_list args, void *)
{
    char buf[4096];
    vsnprintf(buf, sizeof(buf), format, args);
    int prio = level <= LOG_ERROR ? ANDROID_LOG_ERROR
             : level <= LOG_WARNING ? ANDROID_LOG_WARN
             : level <= LOG_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    __android_log_write(prio, "ObsDirectEngine", buf);
}

std::string obs_config_root()
{
    return g_files_dir + "/obs-studio";
}

std::string profile_dir_path()
{
    return obs_config_root() + "/basic/profiles/" + g_profile_dir_name;
}

std::string scene_file_path()
{
    return obs_config_root() + "/basic/scenes/" + g_scene_file_name;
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

std::string infer_platform_from_server(const std::string &server, const std::string &savedService)
{
    auto contains_ci = [](const std::string &hay, const char *needle) {
        std::string h = hay, n = needle;
        std::transform(h.begin(), h.end(), h.begin(), ::tolower);
        std::transform(n.begin(), n.end(), n.begin(), ::tolower);
        return h.find(n) != std::string::npos;
    };
    if (contains_ci(server, "srt://")) return "srt";
    if (contains_ci(server, "youtube.com") || contains_ci(savedService, "youtube")) return "youtube";
    if (contains_ci(server, "twitch.tv") || contains_ci(savedService, "twitch")) return "twitch";
    if (contains_ci(server, "facebook.com") || contains_ci(savedService, "facebook")) return "facebook";
    if (contains_ci(server, "live-video.net") || contains_ci(server, "kick") || contains_ci(savedService, "kick")) return "kick";
    if (contains_ci(server, "tiktok") || contains_ci(savedService, "tiktok")) return "tiktok";
    return "custom_rtmp";
}

void load_profile_and_service_config()
{
    // 1. Read user.ini to discover active ProfileDir and SceneCollectionFile
    config_t *userCfg = nullptr;
    std::string userIni = obs_config_root() + "/user.ini";
    if (config_open(&userCfg, userIni.c_str(), CONFIG_OPEN_EXISTING) == CONFIG_SUCCESS && userCfg) {
        const char *pdir = config_get_string(userCfg, "Basic", "ProfileDir");
        if (pdir && *pdir) g_profile_dir_name = pdir;
        const char *sfile = config_get_string(userCfg, "Basic", "SceneCollectionFile");
        if (sfile && *sfile) g_scene_file_name = sfile;
        const char *thm = config_get_string(userCfg, "Appearance", "Theme");
        if (thm && *thm) g_cfg.themeId = thm;
        config_close(userCfg);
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

        uint64_t vb = config_get_uint(basicCfg, "SimpleOutput", "VBitrate");
        if (vb >= 500 && vb <= 25000) g_cfg.vBitrate = int(vb);
        uint64_t ab = config_get_uint(basicCfg, "SimpleOutput", "ABitrate");
        if (ab >= 64 && ab <= 320) g_cfg.aBitrate = int(ab);

        const char *enc = config_get_string(basicCfg, "SimpleOutput", "StreamEncoder");
        if (!enc || !*enc) enc = config_get_string(basicCfg, "AdvOut", "Encoder");
        if (enc && *enc) g_cfg.encoder = enc;

        const char *rpath = config_get_string(basicCfg, "SimpleOutput", "FilePath");
        if (!rpath || !*rpath) rpath = config_get_string(basicCfg, "AdvOut", "RecFilePath");
        if (rpath && *rpath) g_cfg.recPath = rpath;

        const char *rfmt = config_get_string(basicCfg, "SimpleOutput", "RecFormat2");
        if (rfmt && *rfmt) {
            if (strstr(rfmt, "mkv")) g_cfg.recFormat = "mkv";
            else if (strstr(rfmt, "flv")) g_cfg.recFormat = "flv";
            else g_cfg.recFormat = "mp4";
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

    // 3. Read service.json for streaming platform/server/key
    std::string svcPath = profile_dir_path() + "/service.json";
    obs_data_t *svcJson = obs_data_create_from_json_file_safe(svcPath.c_str(), "bak");
    if (svcJson) {
        obs_data_t *s = obs_data_get_obj(svcJson, "settings");
        if (s) {
            const char *srv = obs_data_get_string(s, "server");
            const char *key = obs_data_get_string(s, "key");
            const char *svcName = obs_data_get_string(s, "service");
            if (srv) g_cfg.server = srv;
            if (key) g_cfg.key = key;
            g_cfg.platform = infer_platform_from_server(g_cfg.server, svcName ? svcName : "");
            obs_data_release(s);
        }
        obs_data_release(svcJson);
    }
}

void save_profile_and_service_config()
{
    ensure_dir_recursive(profile_dir_path());

    // Save Theme into user.ini so Qt Escritorio & Flutter share the exact OBS Studio theme
    if (!g_cfg.themeId.empty()) {
        config_t *userCfg = nullptr;
        std::string userIni = obs_config_root() + "/user.ini";
        if (config_open(&userCfg, userIni.c_str(), CONFIG_OPEN_ALWAYS) == CONFIG_SUCCESS && userCfg) {
            config_set_string(userCfg, "Appearance", "Theme", g_cfg.themeId.c_str());
            config_save_safe(userCfg, "tmp", nullptr);
            config_close(userCfg);
        }
    }

    // Save basic.ini preserving existing keys for Qt compatibility
    config_t *basicCfg = nullptr;
    std::string basicIni = profile_dir_path() + "/basic.ini";
    if (config_open(&basicCfg, basicIni.c_str(), CONFIG_OPEN_ALWAYS) == CONFIG_SUCCESS && basicCfg) {
        config_set_uint(basicCfg, "Video", "BaseCX", g_cfg.baseW);
        config_set_uint(basicCfg, "Video", "BaseCY", g_cfg.baseH);
        config_set_uint(basicCfg, "Video", "OutputCX", g_cfg.outW);
        config_set_uint(basicCfg, "Video", "OutputCY", g_cfg.outH);
        config_set_string(basicCfg, "Video", "FPSCommon", std::to_string(g_cfg.fps).c_str());

        config_set_uint(basicCfg, "SimpleOutput", "VBitrate", g_cfg.vBitrate);
        config_set_uint(basicCfg, "SimpleOutput", "ABitrate", g_cfg.aBitrate);
        config_set_string(basicCfg, "SimpleOutput", "StreamEncoder", g_cfg.encoder.c_str());
        config_set_string(basicCfg, "SimpleOutput", "RecEncoder", g_cfg.encoder.c_str());
        config_set_string(basicCfg, "SimpleOutput", "FilePath", g_cfg.recPath.c_str());
        const char *fmtVal = g_cfg.recFormat == "mkv" ? "mkv"
                           : g_cfg.recFormat == "flv" ? "flv" : "hybrid_mp4";
        config_set_string(basicCfg, "SimpleOutput", "RecFormat2", fmtVal);

        config_set_string(basicCfg, "AdvOut", "Encoder", g_cfg.encoder.c_str());
        config_set_string(basicCfg, "AdvOut", "RecFilePath", g_cfg.recPath.c_str());
        config_set_string(basicCfg, "AdvOut", "RecFormat2", fmtVal);
        config_set_uint(basicCfg, "AdvOut", "FFVBitrate", g_cfg.vBitrate);
        config_set_bool(basicCfg, "Output", "Reconnect", g_cfg.reconnect);

        config_set_uint(basicCfg, "Audio", "SampleRate", g_cfg.sampleRate);
        config_set_string(basicCfg, "Audio", "ChannelSetup", g_cfg.channels.c_str());

        config_save_safe(basicCfg, "tmp", nullptr);
        config_close(basicCfg);
    }

    // Save service.json (100% compatible with OBS Qt!)
    std::string svcPath = profile_dir_path() + "/service.json";
    obs_data_t *svcJson = obs_data_create();
    obs_data_set_string(svcJson, "type", "rtmp_custom");
    obs_data_t *s = obs_data_create();
    obs_data_set_string(s, "server", g_cfg.server.c_str());
    obs_data_set_string(s, "key", g_cfg.key.c_str());
    obs_data_set_bool(s, "use_auth", false);
    obs_data_set_bool(s, "bwtest", false);
    obs_data_set_obj(svcJson, "settings", s);
    obs_data_save_json_safe(svcJson, svcPath.c_str(), "tmp", "bak");
    obs_data_release(s);
    obs_data_release(svcJson);
}

void save_scene_collection_non_destructive()
{
    if (!obs_initialized() || !g_fe_active) return;
    ensure_dir_recursive(obs_config_root() + "/basic/scenes");
    std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");
    if (!root) {
        // First-run collection created by Flutter: save full sources
        root = obs_data_create();
        obs_data_array_t *sources = obs_save_sources();
        if (sources) {
            obs_data_set_array(root, "sources", sources);
            obs_data_array_release(sources);
        }
    }
    if (!g_active_scene_name.empty()) {
        obs_data_set_string(root, "current_program_scene", g_active_scene_name.c_str());
        obs_data_set_string(root, "current_scene",
            (g_fe_studio_mode && !g_preview_scene_name.empty())
                ? g_preview_scene_name.c_str()
                : g_active_scene_name.c_str());
    }
    // Preserve global audio device states (channels 1..6)
    const char *chNames[6] = {
        "DesktopAudioDevice1", "DesktopAudioDevice2",
        "AuxAudioDevice1", "AuxAudioDevice2", "AuxAudioDevice3", "AuxAudioDevice4"
    };
    for (int i = 0; i < 6; ++i) {
        obs_source_t *src = obs_get_output_source(uint32_t(i + 1));
        if (src) {
            obs_data_t *d = obs_save_source(src);
            if (d) {
                obs_data_set_obj(root, chNames[i], d);
                obs_data_release(d);
            }
            obs_source_release(src);
        }
    }
    obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
    obs_data_release(root);
}

void load_single_plugin(const char *soName, const char *dataSubdir)
{
    std::string bin = g_lib_dir + "/" + soName;
    struct stat st{};
    if (stat(bin.c_str(), &st) != 0) return;
    std::string data = g_files_dir + "/obs-modules/core/" + dataSubdir;
    obs_module_t *mod = nullptr;
    int rc = obs_open_module(&mod, bin.c_str(), data.c_str());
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
    if (g_fe_android_registered) return;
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
    android_move_transition_register();
    android_frame_style_filter_register();
    android_bg_removal_filter_register();
    android_vmix_color_filter_register();
}

void load_scene_collection_from_disk()
{
    std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");

    std::string loadedProg, loadedPrev;
    if (root) {
        // Load global desktop/aux audio channels (1..6)
        const char *chNames[6] = {
            "DesktopAudioDevice1", "DesktopAudioDevice2",
            "AuxAudioDevice1", "AuxAudioDevice2", "AuxAudioDevice3", "AuxAudioDevice4"
        };
        for (int i = 0; i < 6; ++i) {
            obs_data_t *chObj = obs_data_get_obj(root, chNames[i]);
            if (chObj) {
                obs_source_t *src = obs_load_source(chObj);
                if (src) {
                    obs_set_output_source(uint32_t(i + 1), src);
                    obs_source_release(src);
                }
                obs_data_release(chObj);
            }
        }

        obs_data_array_t *sources = obs_data_get_array(root, "sources");
        if (sources) {
            obs_load_sources(sources, nullptr, nullptr);
            obs_data_array_release(sources);
        }

        const char *cp = obs_data_get_string(root, "current_program_scene");
        const char *cs = obs_data_get_string(root, "current_scene");
        if (cp && *cp) loadedProg = cp;
        if (cs && *cs) loadedPrev = cs;
        if (loadedProg.empty()) loadedProg = loadedPrev;
        if (loadedPrev.empty()) loadedPrev = loadedProg;
        obs_data_release(root);
    }

    // Collect available scenes
    std::vector<std::string> sceneNames;
    obs_enum_scenes(
        [](void *param, obs_source_t *src) -> bool {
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
                obs_scene_add(s1, cam);
                obs_source_release(cam);
            }
            sceneNames.emplace_back("Escena 1");
            obs_scene_release(s1);
        }
        obs_source_t *mic = obs_source_create("android_mic_audio", "Micrófono", nullptr, nullptr);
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

    // Load saved transition preferences (or fall back to fade_transition)
    {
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
    g_transition_name = friendly_tr_name(g_transition_id);

    obs_data_t *tSet = obs_data_create();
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
    if (g_transition) {
        obs_source_release(g_transition);
    }
    g_transition = next;
    g_transition_id = targetId;
    g_transition_name = name;
    g_transition_duration = dur;
    g_stinger_path = sp;
    g_stinger_point_ms = spm;

    // Persist transition settings
    ensure_dir_recursive(obs_config_root());
    obs_data_t *trJson = obs_data_create();
    obs_data_set_string(trJson, "id", g_transition_id.c_str());
    obs_data_set_int(trJson, "duration", g_transition_duration);
    obs_data_set_string(trJson, "stingerPath", g_stinger_path.c_str());
    obs_data_set_int(trJson, "stingerPointMs", g_stinger_point_ms);
    obs_data_save_json_safe(trJson, (obs_config_root() + "/android-flutter-transitions.json").c_str(), "tmp", "bak");
    obs_data_release(trJson);
    return true;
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

void fe_stop_stream_locked()
{
    if (g_stream_out) {
        obs_output_stop(g_stream_out);
        obs_output_force_stop(g_stream_out);
        obs_output_release(g_stream_out);
        g_stream_out = nullptr;
    }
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
    if (!g_rec_out) obs_android_set_broadcast_keepalive(false);
}

void fe_stop_record_locked()
{
    std::string finishedFile = g_rec_current_file;
    g_rec_current_file.clear();
    if (g_rec_out) {
        obs_output_stop(g_rec_out);
        obs_output_release(g_rec_out);
        g_rec_out = nullptr;
    }
    if (g_rec_venc) {
        obs_encoder_release(g_rec_venc);
        g_rec_venc = nullptr;
    }
    if (g_rec_aenc) {
        obs_encoder_release(g_rec_aenc);
        g_rec_aenc = nullptr;
    }
    if (!g_stream_out) obs_android_set_broadcast_keepalive(false);
    if (!finishedFile.empty()) {
        obs_android_on_recording_finished(finishedFile.c_str());
    }
}

void fe_stream_stop_cb(void *, calldata_t *cd)
{
    int64_t code = calldata_int(cd, "code");
    const char *err = calldata_string(cd, "last_error");
    if (code != 0 && err && *err) {
        g_stream_error = err;
    }
    g_stream_stopping.store(true);
}

bool fe_start_stream_locked(const std::string &overrideServer, const std::string &overrideKey,
                            const std::string &overridePlatform)
{
    if (g_stream_out && obs_output_active(g_stream_out)) return true;
    fe_stop_stream_locked();
    g_stream_error.clear();
    g_stream_stopping.store(false);

    if (!overrideServer.empty()) g_cfg.server = overrideServer;
    if (!overrideKey.empty() || !overrideServer.empty()) g_cfg.key = overrideKey;
    if (!overridePlatform.empty()) g_cfg.platform = overridePlatform;
    save_profile_and_service_config();

    if (g_cfg.server.empty()) {
        g_stream_error = "Configura el servidor y clave en Emisión antes de transmitir.";
        return false;
    }

    const bool isSrt = (g_cfg.server.rfind("srt://", 0) == 0);
    const bool isRtmp = (g_cfg.server.rfind("rtmp://", 0) == 0 || g_cfg.server.rfind("rtmps://", 0) == 0);
    if (!isSrt && !isRtmp) {
        g_stream_error = "El servidor debe iniciar con rtmp://, rtmps:// o srt://";
        return false;
    }

    obs_data_t *vSet = obs_data_create();
    obs_data_set_int(vSet, "bitrate", std::clamp(g_cfg.vBitrate, 500, 25000));
    obs_data_set_int(vSet, "keyint_sec", 2);
    const char *encId = g_cfg.encoder == "android_mediacodec_hevc"
        ? "android_mediacodec_hevc" : "android_mediacodec_h264";
    g_stream_venc = obs_video_encoder_create(encId, "Direct Video Encoder", vSet, nullptr);
    if (!g_stream_venc && strcmp(encId, "android_mediacodec_h264") != 0) {
        g_stream_venc = obs_video_encoder_create("android_mediacodec_h264", "Direct H264 Fallback", vSet, nullptr);
    }
    obs_data_release(vSet);

    obs_data_t *aSet = obs_data_create();
    obs_data_set_int(aSet, "bitrate", std::clamp(g_cfg.aBitrate, 96, 320));
    g_stream_aenc = obs_audio_encoder_create("android_mediacodec_aac", "Direct AAC", aSet, 0, nullptr);
    if (!g_stream_aenc) {
        g_stream_aenc = obs_audio_encoder_create("ffmpeg_aac", "Direct FFmpeg AAC", aSet, 0, nullptr);
    }
    obs_data_release(aSet);

    if (!g_stream_venc || !g_stream_aenc) {
        g_stream_error = "No se pudo crear el codificador hardware de video/audio.";
        fe_stop_stream_locked();
        return false;
    }
    obs_encoder_set_video(g_stream_venc, obs_get_video());
    obs_encoder_set_audio(g_stream_aenc, obs_get_audio());

    obs_data_t *svcSet = obs_data_create();
    obs_data_set_string(svcSet, "server", g_cfg.server.c_str());
    obs_data_set_string(svcSet, "key", g_cfg.key.c_str());
    obs_data_set_bool(svcSet, "use_auth", false);
    g_stream_svc = obs_service_create("rtmp_custom", "Direct Stream Service", svcSet, nullptr);
    obs_data_release(svcSet);

    if (isSrt) {
        obs_data_t *outSet = obs_data_create();
        obs_data_set_string(outSet, "path", g_cfg.server.c_str());
        g_stream_out = obs_output_create("ffmpeg_mpegts_muxer", "Direct SRT Output", outSet, nullptr);
        obs_data_release(outSet);
    } else {
        g_stream_out = obs_output_create("rtmp_output", "Direct RTMP Output", nullptr, nullptr);
    }

    if (!g_stream_out || !g_stream_svc) {
        g_stream_error = "No se pudo crear la salida de transmisión.";
        fe_stop_stream_locked();
        return false;
    }

    signal_handler_connect(obs_output_get_signal_handler(g_stream_out), "stop", fe_stream_stop_cb, nullptr);
    obs_output_set_video_encoder(g_stream_out, g_stream_venc);
    obs_output_set_audio_encoder(g_stream_out, g_stream_aenc, 0);
    if (!isSrt) {
        obs_output_set_service(g_stream_out, g_stream_svc);
    }
    if (g_cfg.reconnect) {
        obs_output_set_reconnect_settings(g_stream_out, 20, 2);
    }

    if (!obs_output_start(g_stream_out)) {
        const char *err = obs_output_get_last_error(g_stream_out);
        g_stream_error = (err && *err) ? err : "No se pudo conectar con el servidor de transmisión.";
        fe_stop_stream_locked();
        return false;
    }
    obs_android_set_broadcast_keepalive(true);
    return true;
}

bool fe_start_record_locked()
{
    if (g_rec_out && obs_output_active(g_rec_out)) return true;
    fe_stop_record_locked();
    g_rec_error.clear();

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

    time_t now = time(nullptr);
    struct tm tmv{};
    localtime_r(&now, &tmv);
    char stamp[64];
    strftime(stamp, sizeof(stamp), "%Y-%m-%d_%H-%M-%S", &tmv);
    const bool isFlv = (g_cfg.recFormat == "flv");
    std::string ext = isFlv ? "flv" : "mp4";
    std::string outPath = dir + "/OBS_" + stamp + "." + ext;

    obs_data_t *vSet = obs_data_create();
    obs_data_set_int(vSet, "bitrate", std::clamp(g_cfg.vBitrate, 1000, 25000));
    obs_data_set_int(vSet, "keyint_sec", 2);
    const char *encId = g_cfg.encoder == "android_mediacodec_hevc"
        ? "android_mediacodec_hevc" : "android_mediacodec_h264";
    g_rec_venc = obs_video_encoder_create(encId, "Direct Rec Video", vSet, nullptr);
    if (!g_rec_venc) {
        g_rec_venc = obs_video_encoder_create("android_mediacodec_h264", "Direct Rec H264", vSet, nullptr);
    }
    obs_data_release(vSet);

    obs_data_t *aSet = obs_data_create();
    obs_data_set_int(aSet, "bitrate", std::clamp(g_cfg.aBitrate, 96, 320));
    g_rec_aenc = obs_audio_encoder_create("android_mediacodec_aac", "Direct Rec AAC", aSet, 0, nullptr);
    if (!g_rec_aenc) {
        g_rec_aenc = obs_audio_encoder_create("ffmpeg_aac", "Direct Rec FFmpeg AAC", aSet, 0, nullptr);
    }
    obs_data_release(aSet);

    obs_data_t *outSet = obs_data_create();
    obs_data_set_string(outSet, "path", outPath.c_str());
    const char *muxId = isFlv ? "flv_output" : "mp4_output";
    g_rec_out = obs_output_create(muxId, "Direct Rec Output", outSet, nullptr);
    if (!g_rec_out && !isFlv) {
        g_rec_out = obs_output_create("flv_output", "Direct Rec FLV Fallback", outSet, nullptr);
    }
    obs_data_release(outSet);

    if (!g_rec_venc || !g_rec_aenc || !g_rec_out) {
        g_rec_error = "No se pudo iniciar el grabador.";
        fe_stop_record_locked();
        return false;
    }

    obs_encoder_set_video(g_rec_venc, obs_get_video());
    obs_encoder_set_audio(g_rec_aenc, obs_get_audio());
    obs_output_set_video_encoder(g_rec_out, g_rec_venc);
    obs_output_set_audio_encoder(g_rec_out, g_rec_aenc, 0);

    if (!obs_output_start(g_rec_out)) {
        const char *err = obs_output_get_last_error(g_rec_out);
        g_rec_error = (err && *err) ? err : "No se pudo iniciar la grabación.";
        fe_stop_record_locked();
        return false;
    }

    g_rec_current_file = outPath;
    obs_android_set_broadcast_keepalive(true);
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
    obs_data_set_string(j, "recFormat", g_cfg.recFormat.c_str());
    obs_data_set_string(j, "recPath", g_cfg.recPath.c_str());
    obs_data_set_int(j, "baseW", g_cfg.baseW);
    obs_data_set_int(j, "baseH", g_cfg.baseH);
    obs_data_set_int(j, "outW", g_cfg.outW);
    obs_data_set_int(j, "outH", g_cfg.outH);
    obs_data_set_int(j, "fps", g_cfg.fps);
    obs_data_set_int(j, "sampleRate", g_cfg.sampleRate);
    obs_data_set_string(j, "channels", g_cfg.channels.c_str());
    obs_data_set_string(j, "theme", g_cfg.themeId.c_str());
    std::string out = obs_data_get_json(j);
    obs_data_release(j);
    return out;
}

std::string build_direct_state_json_locked()
{
    if (!obs_initialized() || !g_fe_active) return "";

    if (g_stream_stopping.load() && g_stream_out && !obs_output_active(g_stream_out)) {
        fe_stop_stream_locked();
        g_stream_stopping.store(false);
    }

    obs_data_t *j = obs_data_create();
    obs_data_set_string(j, "engineMode", "direct");
    obs_data_set_bool(j, "streaming", g_stream_out && obs_output_active(g_stream_out));
    obs_data_set_bool(j, "reconnecting", g_stream_out && obs_output_reconnecting(g_stream_out));
    obs_data_set_bool(j, "recording", g_rec_out && obs_output_active(g_rec_out));
    obs_data_set_bool(j, "studioMode", g_fe_studio_mode);
    obs_data_set_double(j, "fps", obs_get_active_fps());
    obs_data_set_double(j, "cpu", 0.0);
    obs_data_set_double(j, "render_ms", double(obs_get_average_frame_time_ns()) / 1e6);
    obs_data_set_string(j, "activeScene", g_active_scene_name.c_str());
    obs_data_set_string(j, "programScene", g_active_scene_name.c_str());
    obs_data_set_string(j, "previewScene", g_preview_scene_name.c_str());
    obs_data_set_string(j, "platform", g_cfg.platform.c_str());
    obs_data_set_string(j, "server", g_cfg.server.c_str());
    obs_data_set_bool(j, "hasStreamConfig", !g_cfg.server.empty());
    obs_data_set_string(j, "streamError", g_stream_error.c_str());
    obs_data_set_string(j, "recError", g_rec_error.c_str());
    obs_data_set_string(j, "theme", g_cfg.themeId.c_str());
    obs_data_set_string(j, "transitionId", g_transition_id.c_str());
    obs_data_set_string(j, "transitionName", g_transition_name.c_str());
    obs_data_set_int(j, "transitionDuration", g_transition_duration);
    obs_data_set_string(j, "stingerPath", g_stinger_path.c_str());
    obs_data_set_int(j, "stingerPointMs", g_stinger_point_ms);

    char healthBuf[2048] = {};
    if (obs_android_get_device_health(healthBuf, sizeof(healthBuf)) && healthBuf[0]) {
        obs_data_t *hObj = obs_data_create_from_json(healthBuf);
        if (hObj) {
            obs_data_set_obj(j, "health", hObj);
            obs_data_release(hObj);
        }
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
            auto *c = static_cast<SceneCollect *>(param);
            const char *nm = obs_source_get_name(src);
            if (nm && *nm) {
                obs_data_t *item = obs_data_create();
                obs_data_set_string(item, "name", nm);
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
            obs_scene_enum_items(
                scene,
                [](obs_scene_t *, obs_sceneitem_t *item, void *param) -> bool {
                    auto *arr = static_cast<obs_data_array_t *>(param);
                    obs_source_t *s = obs_sceneitem_get_source(item);
                    if (s) {
                        obs_data_t *e = obs_data_create();
                        obs_data_set_int(e, "id", obs_sceneitem_get_id(item));
                        const char *nm = obs_source_get_name(s);
                        obs_data_set_string(e, "name", nm ? nm : "");
                        obs_data_set_bool(e, "visible", obs_sceneitem_visible(item));
                        obs_data_array_push_back(arr, e);
                        obs_data_release(e);
                    }
                    return true;
                },
                srcArr);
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
    if (!g_fe_active || !obs_initialized()) {
        return "{\"ok\":false,\"error\":\"Motor no iniciado\"}";
    }
    obs_data_t *req = obs_data_create_from_json(raw.c_str());
    if (!req) return "{\"ok\":false}";

    std::string act = obs_data_get_string(req, "action");
    bool ok = false;
    std::string errMsg;

    if (act == "switch_scene") {
        std::string nm = obs_data_get_string(req, "scene");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            if (g_fe_studio_mode) {
                g_preview_scene_name = nm;
            } else {
                g_active_scene_name = nm;
                g_preview_scene_name = nm;
                if (g_transition) {
                    obs_transition_start(g_transition, OBS_TRANSITION_MODE_AUTO, uint32_t(g_transition_duration), s);
                }
            }
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "transition") {
        obs_source_t *s = obs_get_source_by_name(g_preview_scene_name.c_str());
        if (s && g_transition) {
            g_active_scene_name = g_preview_scene_name;
            obs_transition_start(g_transition, OBS_TRANSITION_MODE_AUTO, uint32_t(g_transition_duration), s);
            ok = true;
        }
        if (s) obs_source_release(s);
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
            save_profile_and_service_config();
            ok = true;
        }
    } else if (act == "toggle_studio") {
        g_fe_studio_mode = !g_fe_studio_mode;
        if (!g_fe_studio_mode) g_preview_scene_name = g_active_scene_name;
        ok = true;
    } else if (act == "set_source_visible") {
        int64_t id = obs_data_get_int(req, "id");
        bool vis = obs_data_get_bool(req, "visible");
        const std::string &targetScene = (g_fe_studio_mode && !g_preview_scene_name.empty())
            ? g_preview_scene_name : g_active_scene_name;
        obs_source_t *sc = obs_get_source_by_name(targetScene.c_str());
        if (sc) {
            obs_scene_t *scene = obs_scene_from_source(sc);
            if (scene) {
                obs_sceneitem_t *it = obs_scene_find_sceneitem_by_id(scene, id);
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
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "set_mute") {
        std::string nm = obs_data_get_string(req, "source");
        bool muted = obs_data_get_bool(req, "muted");
        obs_source_t *s = obs_get_source_by_name(nm.c_str());
        if (s) {
            obs_source_set_muted(s, muted);
            obs_source_release(s);
            ok = true;
        }
    } else if (act == "start_stream") {
        std::string srv = obs_data_get_string(req, "server");
        std::string key = obs_data_get_string(req, "key");
        std::string plat = obs_data_get_string(req, "platform");
        ok = fe_start_stream_locked(srv, key, plat);
        if (!ok) errMsg = g_stream_error;
    } else if (act == "stop_stream") {
        fe_stop_stream_locked();
        ok = true;
    } else if (act == "toggle_stream") {
        if (g_stream_out && obs_output_active(g_stream_out)) {
            fe_stop_stream_locked();
            ok = true;
        } else {
            ok = fe_start_stream_locked("", "", "");
            if (!ok) errMsg = g_stream_error;
        }
    } else if (act == "toggle_record") {
        if (g_rec_out && obs_output_active(g_rec_out)) {
            fe_stop_record_locked();
            ok = true;
        } else {
            ok = fe_start_record_locked();
            if (!ok) errMsg = g_rec_error;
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
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    std::string json = build_direct_state_json_locked();
    if (json.empty()) return false;
    size_t n = std::min(json.size(), cap - 1);
    memcpy(buf, json.data(), n);
    buf[n] = '\0';
    return true;
}

bool fe_remote_action_cb(const char *body, char *out, size_t cap)
{
    if (!out || cap == 0) return false;
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    std::string resp = execute_direct_action_locked(body ? body : "{}");
    size_t n = std::min(resp.size(), cap - 1);
    memcpy(out, resp.data(), n);
    out[n] = '\0';
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_flutterStartEngine(JNIEnv *env, jclass,
                                                         jstring jFiles, jstring jData, jstring jLibs)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    if (g_fe_active && obs_initialized()) return JNI_TRUE;

    g_files_dir = j2s(env, jFiles);
    g_data_dir = j2s(env, jData);
    g_lib_dir = j2s(env, jLibs);
    if (g_files_dir.empty() || g_data_dir.empty() || g_lib_dir.empty()) return JNI_FALSE;

    base_set_log_handler(fe_log_handler, nullptr);
    load_profile_and_service_config();

    if (!obs_android_set_paths(g_files_dir.c_str(), g_data_dir.c_str(), g_lib_dir.c_str()))
        return JNI_FALSE;

    std::string cfgRoot = obs_config_root();
    ensure_dir_recursive(cfgRoot);
    if (!obs_startup("es-ES", cfgRoot.c_str(), nullptr))
        return JNI_FALSE;

    obs_audio_info ai{};
    ai.samples_per_sec = g_cfg.sampleRate;
    ai.speakers = (g_cfg.channels == "Mono") ? SPEAKERS_MONO : SPEAKERS_STEREO;
    obs_reset_audio(&ai);

    std::string glMod = g_lib_dir + "/libobs-opengl.so";
    obs_video_info ovi{};
    ovi.graphics_module = glMod.c_str();
    ovi.fps_num = g_cfg.fps;
    ovi.fps_den = 1;
    ovi.base_width = g_cfg.baseW;
    ovi.base_height = g_cfg.baseH;
    ovi.output_width = g_cfg.outW;
    ovi.output_height = g_cfg.outH;
    ovi.output_format = VIDEO_FORMAT_NV12;
    ovi.colorspace = VIDEO_CS_709;
    ovi.range = VIDEO_RANGE_PARTIAL;
    ovi.gpu_conversion = true;
    ovi.scale_type = OBS_SCALE_BICUBIC;

    if (obs_reset_video(&ovi) != OBS_VIDEO_SUCCESS) {
        obs_shutdown();
        return JNI_FALSE;
    }

    // Load ONLY pure libobs plugins (strictly ZERO Qt6 libraries loaded in Flutter process!)
    load_single_plugin("libimage-source.so", "image-source");
    load_single_plugin("libobs-transitions.so", "obs-transitions");
    load_single_plugin("libobs-filters.so", "obs-filters");
    load_single_plugin("libobs-ffmpeg.so", "obs-ffmpeg");
    load_single_plugin("libobs-outputs.so", "obs-outputs");
    load_single_plugin("libvlc-video.so", "vlc-video");
    load_single_plugin("libsource-clone.so", "source-clone");

    register_android_builtin_sources();
    obs_post_load_modules();

    load_scene_collection_from_disk();
    if (load_bug_slots_from_disk_locked()) {
        restore_all_bug_slots_locked();
    }
    g_fe_scenes_dirty = false;
    g_fe_active = true;
    obs_android_register_remote_handlers(fe_remote_state_cb, fe_remote_action_cb);
    __android_log_print(ANDROID_LOG_INFO, "ObsDirectEngine",
        "Direct libobs engine ready (NO Qt6) %ux%u @ %u FPS, scene='%s'",
        g_cfg.baseW, g_cfg.baseH, g_cfg.fps, g_active_scene_name.c_str());
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_flutterStopEngine(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    if (!g_fe_active) return;

    if (g_fe_scenes_dirty) {
        save_scene_collection_non_destructive();
        g_fe_scenes_dirty = false;
    }
    save_profile_and_service_config();
    save_bug_slots_to_disk_locked();
    fe_stop_stream_locked();
    fe_stop_record_locked();

    obs_android_register_remote_handlers(nullptr, nullptr);
    obs_android_prepare_shutdown();
    g_fe_active = false;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetState(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return env->NewStringUTF(build_direct_state_json_locked().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetSettings(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return env->NewStringUTF(build_direct_settings_json_locked().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterSaveSettings(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    std::string raw = j2s(env, jJson);
    obs_data_t *req = obs_data_create_from_json(raw.c_str());
    if (!req) return env->NewStringUTF("{\"ok\":false,\"error\":\"JSON inválido\"}");

    bool videoChanged = false;
    if (obs_data_has_user_value(req, "platform")) g_cfg.platform = obs_data_get_string(req, "platform");
    if (obs_data_has_user_value(req, "server")) g_cfg.server = obs_data_get_string(req, "server");
    if (obs_data_has_user_value(req, "key")) g_cfg.key = obs_data_get_string(req, "key");
    if (obs_data_has_user_value(req, "reconnect")) g_cfg.reconnect = obs_data_get_bool(req, "reconnect");
    if (obs_data_has_user_value(req, "vBitrate")) g_cfg.vBitrate = int(std::clamp<int64_t>(obs_data_get_int(req, "vBitrate"), 500, 25000));
    if (obs_data_has_user_value(req, "aBitrate")) g_cfg.aBitrate = int(std::clamp<int64_t>(obs_data_get_int(req, "aBitrate"), 64, 320));
    if (obs_data_has_user_value(req, "encoder")) g_cfg.encoder = obs_data_get_string(req, "encoder");
    if (obs_data_has_user_value(req, "recFormat")) g_cfg.recFormat = obs_data_get_string(req, "recFormat");
    if (obs_data_has_user_value(req, "recPath")) g_cfg.recPath = obs_data_get_string(req, "recPath");
    if (obs_data_has_user_value(req, "sampleRate")) g_cfg.sampleRate = uint32_t(obs_data_get_int(req, "sampleRate"));
    if (obs_data_has_user_value(req, "channels")) g_cfg.channels = obs_data_get_string(req, "channels");
    if (obs_data_has_user_value(req, "theme")) g_cfg.themeId = obs_data_get_string(req, "theme");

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
    obs_data_release(req);

    save_profile_and_service_config();

    bool busy = (g_stream_out && obs_output_active(g_stream_out)) || (g_rec_out && obs_output_active(g_rec_out));
    if (videoChanged && g_fe_active && obs_initialized() && !busy) {
        std::string glMod = g_lib_dir + "/libobs-opengl.so";
        obs_video_info ovi{};
        ovi.graphics_module = glMod.c_str();
        ovi.fps_num = g_cfg.fps;
        ovi.fps_den = 1;
        ovi.base_width = g_cfg.baseW;
        ovi.base_height = g_cfg.baseH;
        ovi.output_width = g_cfg.outW;
        ovi.output_height = g_cfg.outH;
        ovi.output_format = VIDEO_FORMAT_NV12;
        ovi.colorspace = VIDEO_CS_709;
        ovi.range = VIDEO_RANGE_PARTIAL;
        ovi.gpu_conversion = true;
        ovi.scale_type = OBS_SCALE_BICUBIC;
        obs_reset_video(&ovi);
        restore_all_bug_slots_locked();
    }

    return env->NewStringUTF("{\"ok\":true}");
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterExecuteAction(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    std::string out = execute_direct_action_locked(j2s(env, jJson));
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetBrowserDocks(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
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
    std::lock_guard<std::mutex> lock(g_fe_mutex);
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
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return obs_config_root();
}

std::string obs_flutter_active_scene()
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return g_active_scene_name;
}

std::string obs_flutter_target_scene()
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return (g_fe_studio_mode && !g_preview_scene_name.empty())
        ? g_preview_scene_name : g_active_scene_name;
}

void obs_flutter_switch_scene_by_name(const std::string &name)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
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
    }
    obs_source_release(s);
}

void obs_flutter_notify_scene_renamed(const std::string &oldName, const std::string &newName)
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    if (g_active_scene_name == oldName) g_active_scene_name = newName;
    if (g_preview_scene_name == oldName) g_preview_scene_name = newName;
}

void obs_flutter_stop_main_stream_if_active()
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    if (g_stream_out && obs_output_active(g_stream_out)) {
        fe_stop_stream_locked();
    }
}

bool obs_flutter_is_main_stream_active()
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    return g_stream_out && obs_output_active(g_stream_out);
}

void obs_flutter_save_collection_merged()
{
    std::lock_guard<std::mutex> lock(g_fe_mutex);
    if (!obs_initialized() || !g_fe_active) return;
    ensure_dir_recursive(obs_config_root() + "/basic/scenes");
    std::string path = scene_file_path();
    obs_data_t *root = obs_data_create_from_json_file_safe(path.c_str(), "bak");
    obs_data_array_t *prevSources = root ? obs_data_get_array(root, "sources") : nullptr;
    if (!root) root = obs_data_create();

    obs_data_array_t *newSources = obs_save_sources();
    if (newSources) {
        // Preserve any Qt-only plugin filters (e.g. composite-blur / advanced-masks / stroke-glow-shadow)
        // that weren't loaded in Flutter's pure-libobs process.
        if (prevSources) {
            size_t newCnt = obs_data_array_count(newSources);
            size_t prevCnt = obs_data_array_count(prevSources);
            for (size_t i = 0; i < newCnt; ++i) {
                obs_data_t *ns = obs_data_array_item(newSources, i);
                const char *nu = obs_data_get_string(ns, "uuid");
                const char *nn = obs_data_get_string(ns, "name");
                for (size_t j = 0; j < prevCnt; ++j) {
                    obs_data_t *ps = obs_data_array_item(prevSources, j);
                    const char *pu = obs_data_get_string(ps, "uuid");
                    const char *pn = obs_data_get_string(ps, "name");
                    bool match = (nu && *nu && pu && strcmp(nu, pu) == 0)
                              || (nn && *nn && pn && strcmp(nn, pn) == 0);
                    if (match) {
                        obs_data_array_t *pf = obs_data_get_array(ps, "filters");
                        if (pf) {
                            obs_data_array_t *nf = obs_data_get_array(ns, "filters");
                            if (!nf) {
                                nf = obs_data_array_create();
                                obs_data_set_array(ns, "filters", nf);
                            }
                            size_t pfCnt = obs_data_array_count(pf);
                            for (size_t k = 0; k < pfCnt; ++k) {
                                obs_data_t *fItem = obs_data_array_item(pf, k);
                                const char *fid = obs_data_get_string(fItem, "id");
                                if (fid && *fid && !obs_get_source_output_flags(fid)) {
                                    // Unloaded (Qt-only) filter: preserve untouched!
                                    obs_data_array_push_back(nf, fItem);
                                }
                                obs_data_release(fItem);
                            }
                            obs_data_array_release(nf);
                            obs_data_array_release(pf);
                        }
                        obs_data_release(ps);
                        break;
                    }
                    obs_data_release(ps);
                }
                obs_data_release(ns);
            }
        }
        obs_data_set_array(root, "sources", newSources);
        obs_data_array_release(newSources);
    }
    if (prevSources) obs_data_array_release(prevSources);

    if (!g_active_scene_name.empty()) {
        obs_data_set_string(root, "current_program_scene", g_active_scene_name.c_str());
        obs_data_set_string(root, "current_scene",
            (g_fe_studio_mode && !g_preview_scene_name.empty())
                ? g_preview_scene_name.c_str()
                : g_active_scene_name.c_str());
    }
    obs_data_save_json_safe(root, path.c_str(), "tmp", "bak");
    obs_data_release(root);
}
