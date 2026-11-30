// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <obs.h>
#include <obs-properties.h>
#include <util/platform.h>
#include <android/log.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cmath>
#include <ctime>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#include "android-multistream.h"
#include "obs-flutter-engine.h"

extern "C" void obs_android_set_broadcast_keepalive(bool active);

namespace {

using json = nlohmann::json;
std::mutex g_ops_mutex;

std::string j2s(JNIEnv *env, jstring s)
{
    if (!s) return "";
    const char *utf = env->GetStringUTFChars(s, nullptr);
    std::string out = utf ? utf : "";
    if (utf) env->ReleaseStringUTFChars(s, utf);
    return out;
}

std::string multi_config_path()
{
    return obs_flutter_config_root() + "/android-multistream.json";
}

json load_multi_config()
{
    json cfg = {
        {"targets", json::array()},
        {"vertical", {
            {"server", ""}, {"key", ""}, {"res", 0}, {"bitrate", 3500},
            {"scene", ""}, {"fit", 1}, {"background", ""},
            {"cropX", 0}, {"posX", 0}, {"posY", 0}, {"scale", 100},
            {"blur", 40}, {"backtrackSecs", 30}, {"scenes", json::array()}, {"links", json::object()}
        }}
    };
    std::ifstream f(multi_config_path());
    if (!f.is_open()) return cfg;
    try {
        json parsed = json::parse(f);
        if (parsed.is_object()) {
            if (parsed.contains("targets") && parsed["targets"].is_array()) {
                cfg["targets"] = parsed["targets"];
            }
            if (parsed.contains("vertical") && parsed["vertical"].is_object()) {
                for (auto it = parsed["vertical"].begin(); it != parsed["vertical"].end(); ++it) {
                    cfg["vertical"][it.key()] = it.value();
                }
            }
        }
    } catch (...) {}
    return cfg;
}

bool save_multi_config(const json &cfg)
{
    std::string path = multi_config_path();
    std::string tmp = path + ".tmp";
    std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
    if (!out.is_open()) return false;
    out << cfg.dump(2);
    out.flush();
    bool ok = out.good();
    out.close();
    if (!ok) return false;
    return rename(tmp.c_str(), path.c_str()) == 0;
}

void push_vertical_params_from_cfg(const json &vc)
{
    std::string bg = vc.value("background", "");
    if (!bg.empty()) obs_android_vertical_set_background(bg.c_str());
    int cropX = vc.value("cropX", 0);
    int posX = vc.value("posX", 0);
    int posY = vc.value("posY", 0);
    int scale = vc.value("scale", 100);
    int blur = vc.value("blur", 40);
    obs_android_vertical_set_transform(cropX, posX, posY, scale, blur);
}

void refresh_broadcast_keepalive(const json &cfg)
{
    bool any = obs_flutter_is_main_stream_active() || obs_android_vertical_is_streaming();
    if (!any && cfg.contains("targets") && cfg["targets"].is_array()) {
        for (const auto &t : cfg["targets"]) {
            std::string id = t.value("id", "");
            if (!id.empty() && obs_android_multistream_is_active(id.c_str())) {
                any = true;
                break;
            }
        }
    }
    obs_android_set_broadcast_keepalive(any);
}

std::string build_multistream_state_json()
{
    json cfg = load_multi_config();
    json outTargets = json::array();
    int extraActive = 0;
    for (const auto &t : cfg["targets"]) {
        if (!t.is_object()) continue;
        std::string id = t.value("id", "");
        bool active = !id.empty() && obs_android_multistream_is_active(id.c_str());
        bool reconn = !id.empty() && obs_android_multistream_is_reconnecting(id.c_str());
        if (active) ++extraActive;
        outTargets.push_back({
            {"id", id},
            {"name", t.value("name", "Destino")},
            {"server", t.value("server", "")},
            {"key", t.value("key", "")},
            {"bitrate", t.value("bitrate", 4000)},
            {"vertical", t.value("vertical", false)},
            {"active", active},
            {"reconnecting", reconn}
        });
    }
    const auto &vc = cfg["vertical"];
    bool vertActive = obs_android_vertical_is_streaming();
    bool vertReconn = obs_android_vertical_is_reconnecting();
    if (vertActive) ++extraActive;
    std::string vServer = vc.value("server", "");
    std::string vKey = vc.value("key", "");
    json resp = {
        {"targets", outTargets},
        {"vertical", {
            {"configured", !vServer.empty()},
            {"server", vServer},
            {"key", vKey},
            {"bitrate", vc.value("bitrate", 3500)},
            {"res", vc.value("res", 0)},
            {"fit", vc.value("fit", 1)},
            {"active", vertActive},
            {"reconnecting", vertReconn}
        }},
        {"extraActiveCount", extraActive}
    };
    return resp.dump();
}

// Resolve a source or filter on a source; caller MUST obs_source_release the returned pointer!
obs_source_t *resolve_source_or_filter(const std::string &sourceName, const std::string &filterName)
{
    obs_source_t *src = obs_get_source_by_name(sourceName.c_str());
    if (!src) return nullptr;
    if (filterName.empty()) return src;
    obs_source_t *flt = obs_source_get_filter_by_name(src, filterName.c_str());
    obs_source_release(src);
    return flt;
}

void serialize_properties_list(obs_properties_t *props, obs_data_t *settings, json &outArr)
{
    if (!props) return;
    for (obs_property_t *p = obs_properties_first(props); p; obs_property_next(&p)) {
        if (!obs_property_visible(p)) continue;
        const char *name = obs_property_name(p);
        const char *desc = obs_property_description(p);
        if (!name || !*name) continue;
        obs_property_type t = obs_property_get_type(p);
        if (t == OBS_PROPERTY_GROUP) {
            obs_properties_t *sub = obs_property_group_content(p);
            if (obs_property_group_type(p) == OBS_GROUP_CHECKABLE) {
                outArr.push_back({
                    {"name", name},
                    {"label", desc ? desc : name},
                    {"type", "bool"},
                    {"value", obs_data_get_bool(settings, name)},
                    {"enabled", obs_property_enabled(p)}
                });
            }
            serialize_properties_list(sub, settings, outArr);
            continue;
        }
        json item = {
            {"name", name},
            {"label", desc ? desc : name},
            {"enabled", obs_property_enabled(p)}
        };
        switch (t) {
            case OBS_PROPERTY_BOOL:
                item["type"] = "bool";
                item["value"] = obs_data_get_bool(settings, name);
                break;
            case OBS_PROPERTY_INT: {
                item["type"] = "int";
                item["slider"] = (obs_property_int_type(p) == OBS_NUMBER_SLIDER);
                item["min"] = obs_property_int_min(p);
                item["max"] = obs_property_int_max(p);
                item["step"] = std::max(1, obs_property_int_step(p));
                const char *suf = obs_property_int_suffix(p);
                item["suffix"] = suf ? suf : "";
                item["value"] = obs_data_get_int(settings, name);
                break;
            }
            case OBS_PROPERTY_FLOAT: {
                item["type"] = "float";
                item["slider"] = (obs_property_float_type(p) == OBS_NUMBER_SLIDER);
                item["min"] = obs_property_float_min(p);
                item["max"] = obs_property_float_max(p);
                item["step"] = obs_property_float_step(p) > 0.0 ? obs_property_float_step(p) : 0.01;
                const char *suf = obs_property_float_suffix(p);
                item["suffix"] = suf ? suf : "";
                item["value"] = obs_data_get_double(settings, name);
                break;
            }
            case OBS_PROPERTY_TEXT: {
                obs_text_type tt = obs_property_text_type(p);
                if (tt == OBS_TEXT_INFO) {
                    item["type"] = "info";
                    item["value"] = desc ? desc : "";
                } else {
                    item["type"] = "text";
                    item["password"] = (tt == OBS_TEXT_PASSWORD);
                    item["multiline"] = (tt == OBS_TEXT_MULTILINE);
                    const char *v = obs_data_get_string(settings, name);
                    item["value"] = v ? v : "";
                }
                break;
            }
            case OBS_PROPERTY_PATH: {
                item["type"] = "path";
                const char *v = obs_data_get_string(settings, name);
                item["value"] = v ? v : "";
                break;
            }
            case OBS_PROPERTY_LIST: {
                item["type"] = "list";
                obs_combo_format fmt = obs_property_list_format(p);
                json opts = json::array();
                size_t cnt = obs_property_list_item_count(p);
                for (size_t i = 0; i < cnt; ++i) {
                    if (obs_property_list_item_disabled(p, i)) continue;
                    const char *on = obs_property_list_item_name(p, i);
                    json o = {{"label", on ? on : ""}};
                    if (fmt == OBS_COMBO_FORMAT_INT) {
                        o["value"] = obs_property_list_item_int(p, i);
                    } else if (fmt == OBS_COMBO_FORMAT_FLOAT) {
                        o["value"] = obs_property_list_item_float(p, i);
                    } else if (fmt == OBS_COMBO_FORMAT_BOOL) {
                        o["value"] = obs_property_list_item_bool(p, i);
                    } else {
                        const char *sv = obs_property_list_item_string(p, i);
                        o["value"] = sv ? sv : "";
                    }
                    opts.push_back(o);
                }
                item["options"] = opts;
                if (fmt == OBS_COMBO_FORMAT_INT) {
                    item["format"] = "int";
                    item["value"] = obs_data_get_int(settings, name);
                } else if (fmt == OBS_COMBO_FORMAT_FLOAT) {
                    item["format"] = "float";
                    item["value"] = obs_data_get_double(settings, name);
                } else if (fmt == OBS_COMBO_FORMAT_BOOL) {
                    item["format"] = "bool";
                    item["value"] = obs_data_get_bool(settings, name);
                } else {
                    item["format"] = "string";
                    const char *sv = obs_data_get_string(settings, name);
                    item["value"] = sv ? sv : "";
                }
                break;
            }
            case OBS_PROPERTY_COLOR:
            case OBS_PROPERTY_COLOR_ALPHA: {
                item["type"] = "color";
                item["hasAlpha"] = (t == OBS_PROPERTY_COLOR_ALPHA);
                item["value"] = obs_data_get_int(settings, name);
                break;
            }
            case OBS_PROPERTY_BUTTON: {
                item["type"] = "button";
                break;
            }
            default:
                continue;
        }
        outArr.push_back(item);
    }
}

std::string unique_source_name(const std::string &base)
{
    std::string candidate = base.empty() ? "Fuente" : base;
    obs_source_t *check = obs_get_source_by_name(candidate.c_str());
    if (!check) return candidate;
    obs_source_release(check);
    for (int i = 2; i < 200; ++i) {
        std::string alt = candidate + " " + std::to_string(i);
        obs_source_t *c = obs_get_source_by_name(alt.c_str());
        if (!c) return alt;
        obs_source_release(c);
    }
    return candidate + "_" + std::to_string(time(nullptr));
}

} // namespace

// ---------------------------------------------------------------------------
// 1. Multistreaming + Vertical 9:16 JNI
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetMultistream(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    return env->NewStringUTF(build_multistream_state_json().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterMultistreamAction(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    std::string raw = j2s(env, jJson);
    json req = json::parse(raw, nullptr, false);
    if (req.is_discarded() || !req.is_object()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JSON inválido\"}");
    }
    std::string act = req.value("action", "");
    json cfg = load_multi_config();
    bool ok = false;
    std::string err;

    if (act == "save_target") {
        std::string id = req.value("id", "");
        std::string name = req.value("name", "Destino");
        std::string server = req.value("server", "");
        std::string key = req.value("key", "");
        int bitrate = std::clamp(req.value("bitrate", 4000), 500, 20000);
        bool vertical = req.value("vertical", false);
        if (server.empty()) {
            err = "Ingresa la URL del servidor RTMP/RTMPS.";
        } else {
            if (id.empty()) {
                id = "ms_" + std::to_string(uint64_t(os_gettime_ns() / 1000000ULL));
            }
            bool updated = false;
            for (auto &t : cfg["targets"]) {
                if (t.is_object() && t.value("id", "") == id) {
                    t["name"] = name;
                    t["server"] = server;
                    t["key"] = key;
                    t["bitrate"] = bitrate;
                    t["vertical"] = vertical;
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                cfg["targets"].push_back({
                    {"id", id}, {"name", name}, {"server", server},
                    {"key", key}, {"bitrate", bitrate}, {"vertical", vertical}
                });
            }
            ok = save_multi_config(cfg);
            if (!ok) err = "No se pudo guardar android-multistream.json";
        }
    } else if (act == "delete_target") {
        std::string id = req.value("id", "");
        if (!id.empty()) {
            if (obs_android_multistream_is_active(id.c_str())) {
                obs_android_multistream_stop_target(id.c_str());
            }
            json next = json::array();
            for (const auto &t : cfg["targets"]) {
                if (t.is_object() && t.value("id", "") != id) next.push_back(t);
            }
            cfg["targets"] = next;
            ok = save_multi_config(cfg);
            refresh_broadcast_keepalive(cfg);
        }
    } else if (act == "start_target") {
        std::string id = req.value("id", "");
        for (const auto &t : cfg["targets"]) {
            if (t.is_object() && t.value("id", "") == id) {
                if (obs_android_multistream_is_active(id.c_str())) {
                    ok = true;
                    break;
                }
                const auto &vc = cfg["vertical"];
                int vw = vc.value("res", 0) == 1 ? 1080 : 720;
                int vh = vc.value("res", 0) == 1 ? 1920 : 1280;
                int fit = vc.value("fit", 1);
                push_vertical_params_from_cfg(vc);
                std::string curScene = obs_flutter_active_scene();
                ok = obs_android_multistream_start_target_ex(
                    id.c_str(),
                    t.value("server", "").c_str(),
                    t.value("key", "").c_str(),
                    t.value("bitrate", 4000),
                    t.value("vertical", false),
                    vw, vh, curScene.c_str(), fit);
                if (!ok) err = "No se pudo conectar con " + t.value("name", id);
                refresh_broadcast_keepalive(cfg);
                break;
            }
        }
    } else if (act == "stop_target") {
        std::string id = req.value("id", "");
        if (!id.empty()) {
            obs_android_multistream_stop_target(id.c_str());
            ok = true;
            refresh_broadcast_keepalive(cfg);
        }
    } else if (act == "save_vertical") {
        cfg["vertical"]["server"] = req.value("server", "");
        cfg["vertical"]["key"] = req.value("key", "");
        cfg["vertical"]["bitrate"] = std::clamp(req.value("bitrate", 3500), 500, 15000);
        cfg["vertical"]["res"] = req.value("res", 0);
        ok = save_multi_config(cfg);
    } else if (act == "start_vertical") {
        const auto &vc = cfg["vertical"];
        std::string srv = vc.value("server", "");
        std::string key = vc.value("key", "");
        if (srv.empty()) {
            err = "Configura el servidor de Vertical 9:16 primero.";
        } else if (obs_android_vertical_is_streaming()) {
            ok = true;
        } else {
            int vw = vc.value("res", 0) == 1 ? 1080 : 720;
            int vh = vc.value("res", 0) == 1 ? 1920 : 1280;
            int br = vc.value("bitrate", 3500);
            int fit = vc.value("fit", 1);
            push_vertical_params_from_cfg(vc);
            std::string sc = vc.value("scene", "");
            if (sc.empty()) sc = obs_flutter_active_scene();
            ok = obs_android_vertical_start_stream(srv.c_str(), key.c_str(), vw, vh, br, sc.c_str(), fit);
            if (!ok) err = "No se pudo iniciar la transmisión Vertical 9:16.";
            refresh_broadcast_keepalive(cfg);
        }
    } else if (act == "stop_vertical") {
        obs_android_vertical_stop_stream();
        ok = true;
        refresh_broadcast_keepalive(cfg);
    } else if (act == "stop_all") {
        obs_flutter_stop_main_stream_if_active();
        for (const auto &t : cfg["targets"]) {
            std::string id = t.value("id", "");
            if (!id.empty() && obs_android_multistream_is_active(id.c_str())) {
                obs_android_multistream_stop_target(id.c_str());
            }
        }
        if (obs_android_vertical_is_streaming()) {
            obs_android_vertical_stop_stream();
        }
        obs_android_set_broadcast_keepalive(false);
        ok = true;
    }

    json resp = {{"ok", ok}};
    if (!err.empty()) resp["error"] = err;
    return env->NewStringUTF(resp.dump().c_str());
}

// ---------------------------------------------------------------------------
// 2. Catalog of available Source & Filter types
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetCatalog(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    json sources = json::array();
    json filters = json::array();
    if (obs_initialized()) {
        size_t idx = 0;
        const char *id = nullptr;
        while (obs_enum_input_types(idx++, &id)) {
            if (!id || !*id) continue;
            uint32_t caps = obs_get_source_output_flags(id);
            if (caps & OBS_SOURCE_CAP_DISABLED) continue;
            const char *disp = obs_source_get_display_name(id);
            sources.push_back({
                {"id", id},
                {"name", (disp && *disp) ? disp : id},
                {"video", (caps & OBS_SOURCE_VIDEO) != 0},
                {"audio", (caps & OBS_SOURCE_AUDIO) != 0}
            });
        }
        idx = 0;
        while (obs_enum_filter_types(idx++, &id)) {
            if (!id || !*id) continue;
            uint32_t caps = obs_get_source_output_flags(id);
            if (caps & OBS_SOURCE_CAP_DISABLED) continue;
            const char *disp = obs_source_get_display_name(id);
            filters.push_back({
                {"id", id},
                {"name", (disp && *disp) ? disp : id},
                {"video", (caps & OBS_SOURCE_VIDEO) != 0},
                {"audio", (caps & OBS_SOURCE_AUDIO) != 0}
            });
        }
    }
    json out = {{"sources", sources}, {"filters", filters}};
    return env->NewStringUTF(out.dump().c_str());
}

// ---------------------------------------------------------------------------
// 3. Scene & Source CRUD (create/rename/delete scenes, add/remove/reorder/fit sources)
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterSceneSourceAction(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Motor no iniciado\"}");
    }
    json req = json::parse(j2s(env, jJson), nullptr, false);
    if (req.is_discarded() || !req.is_object()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"JSON inválido\"}");
    }
    std::string act = req.value("action", "");
    bool ok = false;
    std::string err;
    std::string createdName;

    if (act == "create_scene") {
        std::string nm = unique_source_name(req.value("name", "Escena"));
        obs_scene_t *sc = obs_scene_create(nm.c_str());
        if (sc) {
            obs_scene_release(sc);
            obs_flutter_switch_scene_by_name(nm);
            obs_flutter_save_collection_merged();
            createdName = nm;
            ok = true;
        } else {
            err = "No se pudo crear la escena.";
        }
    } else if (act == "rename_scene") {
        std::string oldNm = req.value("oldName", "");
        std::string newNm = req.value("newName", "");
        if (!oldNm.empty() && !newNm.empty() && oldNm != newNm) {
            obs_source_t *existing = obs_get_source_by_name(newNm.c_str());
            if (existing) {
                obs_source_release(existing);
                err = "Ya existe una escena o fuente con ese nombre.";
            } else {
                obs_source_t *src = obs_get_source_by_name(oldNm.c_str());
                if (src) {
                    obs_source_set_name(src, newNm.c_str());
                    obs_source_release(src);
                    obs_flutter_notify_scene_renamed(oldNm, newNm);
                    obs_flutter_save_collection_merged();
                    ok = true;
                }
            }
        }
    } else if (act == "delete_scene") {
        std::string nm = req.value("name", "");
        std::vector<std::string> allScenes;
        obs_enum_scenes(
            [](void *p, obs_source_t *s) -> bool {
                auto *v = static_cast<std::vector<std::string> *>(p);
                const char *n = obs_source_get_name(s);
                if (n && *n) v->emplace_back(n);
                return true;
            },
            &allScenes);
        if (allScenes.size() <= 1) {
            err = "Debe quedar al menos una escena activa.";
        } else {
            std::string fallback;
            for (const auto &s : allScenes) {
                if (s != nm) { fallback = s; break; }
            }
            if (!fallback.empty() && nm == obs_flutter_active_scene()) {
                obs_flutter_switch_scene_by_name(fallback);
            }
            obs_source_t *target = obs_get_source_by_name(nm.c_str());
            if (target) {
                obs_source_remove(target);
                obs_source_release(target);
                obs_flutter_save_collection_merged();
                ok = true;
            }
        }
    } else if (act == "add_source") {
        std::string typeId = req.value("typeId", "");
        std::string baseName = req.value("name", "");
        if (baseName.empty()) {
            const char *dn = obs_source_get_display_name(typeId.c_str());
            baseName = (dn && *dn) ? dn : typeId;
        }
        std::string targetScene = obs_flutter_target_scene();
        obs_source_t *scSrc = obs_get_source_by_name(targetScene.c_str());
        if (scSrc && !typeId.empty()) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            std::string nm = unique_source_name(baseName);
            obs_source_t *newSrc = obs_source_create(typeId.c_str(), nm.c_str(), nullptr, nullptr);
            if (scene && newSrc) {
                obs_sceneitem_t *item = obs_scene_add(scene, newSrc);
                if (item) {
                    obs_video_info ovi{};
                    if (obs_get_video_info(&ovi) && (obs_source_get_output_flags(newSrc) & OBS_SOURCE_VIDEO)) {
                        obs_transform_info tf{};
                        vec2_set(&tf.pos, 0.0f, 0.0f);
                        vec2_set(&tf.scale, 1.0f, 1.0f);
                        vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                        tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                        tf.bounds_alignment = OBS_ALIGN_CENTER;
                        tf.bounds_type = OBS_BOUNDS_SCALE_INNER;
                        obs_sceneitem_set_info2(item, &tf);
                    }
                    createdName = nm;
                    obs_flutter_save_collection_merged();
                    ok = true;
                }
                obs_source_release(newSrc);
            } else {
                if (newSrc) obs_source_release(newSrc);
                err = "No se pudo crear la fuente.";
            }
            obs_source_release(scSrc);
        } else {
            if (scSrc) obs_source_release(scSrc);
            err = "Escena no encontrada.";
        }
    } else if (act == "remove_source") {
        int64_t itemId = req.value("id", int64_t(-1));
        std::string targetScene = obs_flutter_target_scene();
        obs_source_t *scSrc = obs_get_source_by_name(targetScene.c_str());
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = scene ? obs_scene_find_sceneitem_by_id(scene, itemId) : nullptr;
            if (it) {
                obs_sceneitem_remove(it);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "move_source_order") {
        int64_t itemId = req.value("id", int64_t(-1));
        std::string dir = req.value("direction", "up");
        std::string targetScene = obs_flutter_target_scene();
        obs_source_t *scSrc = obs_get_source_by_name(targetScene.c_str());
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = scene ? obs_scene_find_sceneitem_by_id(scene, itemId) : nullptr;
            if (it) {
                obs_order_movement mv = OBS_ORDER_MOVE_UP;
                if (dir == "down") mv = OBS_ORDER_MOVE_DOWN;
                else if (dir == "top") mv = OBS_ORDER_MOVE_TOP;
                else if (dir == "bottom") mv = OBS_ORDER_MOVE_BOTTOM;
                obs_sceneitem_set_order(it, mv);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "fit_source") {
        int64_t itemId = req.value("id", int64_t(-1));
        std::string targetScene = obs_flutter_target_scene();
        obs_source_t *scSrc = obs_get_source_by_name(targetScene.c_str());
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = scene ? obs_scene_find_sceneitem_by_id(scene, itemId) : nullptr;
            obs_video_info ovi{};
            if (it && obs_get_video_info(&ovi)) {
                obs_transform_info tf{};
                vec2_set(&tf.pos, 0.0f, 0.0f);
                vec2_set(&tf.scale, 1.0f, 1.0f);
                vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                tf.bounds_alignment = OBS_ALIGN_CENTER;
                tf.bounds_type = OBS_BOUNDS_SCALE_INNER;
                obs_sceneitem_set_info2(it, &tf);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    }

    json resp = {{"ok", ok}};
    if (!err.empty()) resp["error"] = err;
    if (!createdName.empty()) resp["name"] = createdName;
    return env->NewStringUTF(resp.dump().c_str());
}

// ---------------------------------------------------------------------------
// 4. Dynamic obs_properties_t reader / updater / button clicker
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetProperties(JNIEnv *env, jclass,
                                                           jstring jSource, jstring jFilter)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) return env->NewStringUTF("{\"properties\":[]}");
    std::string srcName = j2s(env, jSource);
    std::string fltName = j2s(env, jFilter);
    obs_source_t *target = resolve_source_or_filter(srcName, fltName);
    if (!target) return env->NewStringUTF("{\"properties\":[]}");

    obs_properties_t *props = obs_source_properties(target);
    obs_data_t *settings = obs_source_get_settings(target);
    json arr = json::array();
    if (props && settings) {
        obs_properties_apply_settings(props, settings);
        serialize_properties_list(props, settings, arr);
    }
    if (settings) obs_data_release(settings);
    if (props) obs_properties_destroy(props);
    const char *tid = obs_source_get_id(target);
    json out = {
        {"sourceName", srcName},
        {"filterName", fltName},
        {"typeId", tid ? tid : ""},
        {"properties", arr}
    };
    obs_source_release(target);
    return env->NewStringUTF(out.dump().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterUpdateProperties(JNIEnv *env, jclass,
                                                              jstring jSource, jstring jFilter, jstring jValues)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) return env->NewStringUTF("{\"ok\":false}");
    std::string srcName = j2s(env, jSource);
    std::string fltName = j2s(env, jFilter);
    json vals = json::parse(j2s(env, jValues), nullptr, false);
    if (vals.is_discarded() || !vals.is_object()) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Valores inválidos\"}");
    }
    obs_source_t *target = resolve_source_or_filter(srcName, fltName);
    if (!target) return env->NewStringUTF("{\"ok\":false,\"error\":\"Fuente no encontrada\"}");

    obs_data_t *settings = obs_source_get_settings(target);
    for (auto it = vals.begin(); it != vals.end(); ++it) {
        const std::string &k = it.key();
        const auto &v = it.value();
        if (v.is_boolean()) obs_data_set_bool(settings, k.c_str(), v.get<bool>());
        else if (v.is_number_integer()) obs_data_set_int(settings, k.c_str(), v.get<int64_t>());
        else if (v.is_number_float()) obs_data_set_double(settings, k.c_str(), v.get<double>());
        else if (v.is_string()) obs_data_set_string(settings, k.c_str(), v.get<std::string>().c_str());
    }
    obs_source_update(target, settings);
    obs_flutter_save_collection_merged();

    // Return refreshed properties (handles cascading OBS dynamic properties!)
    obs_properties_t *props = obs_source_properties(target);
    json arr = json::array();
    if (props) {
        obs_properties_apply_settings(props, settings);
        serialize_properties_list(props, settings, arr);
        obs_properties_destroy(props);
    }
    obs_data_release(settings);
    obs_source_release(target);

    json out = {{"ok", true}, {"properties", arr}};
    return env->NewStringUTF(out.dump().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterClickPropertyButton(JNIEnv *env, jclass,
                                                                 jstring jSource, jstring jFilter, jstring jProp)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) return env->NewStringUTF("{\"ok\":false}");
    obs_source_t *target = resolve_source_or_filter(j2s(env, jSource), j2s(env, jFilter));
    if (!target) return env->NewStringUTF("{\"ok\":false}");

    std::string propName = j2s(env, jProp);
    obs_properties_t *props = obs_source_properties(target);
    obs_data_t *settings = obs_source_get_settings(target);
    bool clicked = false;
    json arr = json::array();
    if (props && settings) {
        obs_properties_apply_settings(props, settings);
        obs_property_t *p = obs_properties_get(props, propName.c_str());
        if (p && obs_property_get_type(p) == OBS_PROPERTY_BUTTON) {
            obs_property_button_clicked(p, target);
            clicked = true;
        }
        serialize_properties_list(props, settings, arr);
    }
    if (settings) obs_data_release(settings);
    if (props) obs_properties_destroy(props);
    obs_source_release(target);
    json out = {{"ok", clicked}, {"properties", arr}};
    return env->NewStringUTF(out.dump().c_str());
}

// ---------------------------------------------------------------------------
// 5. Per-Source Filters CRUD
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterGetFilters(JNIEnv *env, jclass, jstring jSource)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    json arr = json::array();
    if (obs_initialized()) {
        obs_source_t *src = obs_get_source_by_name(j2s(env, jSource).c_str());
        if (src) {
            obs_source_enum_filters(
                src,
                [](obs_source_t *, obs_source_t *flt, void *param) {
                    auto *a = static_cast<json *>(param);
                    const char *nm = obs_source_get_name(flt);
                    const char *id = obs_source_get_id(flt);
                    a->push_back({
                        {"name", nm ? nm : ""},
                        {"id", id ? id : ""},
                        {"enabled", obs_source_enabled(flt)}
                    });
                },
                &arr);
            obs_source_release(src);
        }
    }
    return env->NewStringUTF(arr.dump().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterFilterAction(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) return env->NewStringUTF("{\"ok\":false}");
    json req = json::parse(j2s(env, jJson), nullptr, false);
    if (req.is_discarded() || !req.is_object()) return env->NewStringUTF("{\"ok\":false}");

    std::string act = req.value("action", "");
    std::string srcName = req.value("source", "");
    obs_source_t *src = obs_get_source_by_name(srcName.c_str());
    if (!src) return env->NewStringUTF("{\"ok\":false,\"error\":\"Fuente no encontrada\"}");

    bool ok = false;
    std::string createdName;
    if (act == "add_filter") {
        std::string typeId = req.value("typeId", "");
        std::string nm = req.value("name", "");
        if (nm.empty()) {
            const char *dn = obs_source_get_display_name(typeId.c_str());
            nm = (dn && *dn) ? dn : typeId;
        }
        // Make filter name unique on this source
        std::string uniq = nm;
        for (int i = 2; i < 100; ++i) {
            obs_source_t *ex = obs_source_get_filter_by_name(src, uniq.c_str());
            if (!ex) break;
            obs_source_release(ex);
            uniq = nm + " " + std::to_string(i);
        }
        obs_source_t *flt = obs_source_create_private(typeId.c_str(), uniq.c_str(), nullptr);
        if (flt) {
            obs_source_filter_add(src, flt);
            obs_source_release(flt);
            obs_flutter_save_collection_merged();
            createdName = uniq;
            ok = true;
        }
    } else if (act == "remove_filter") {
        std::string fn = req.value("filter", "");
        obs_source_t *flt = obs_source_get_filter_by_name(src, fn.c_str());
        if (flt) {
            obs_source_filter_remove(src, flt);
            obs_source_release(flt);
            obs_flutter_save_collection_merged();
            ok = true;
        }
    } else if (act == "toggle_filter") {
        std::string fn = req.value("filter", "");
        bool en = req.value("enabled", true);
        obs_source_t *flt = obs_source_get_filter_by_name(src, fn.c_str());
        if (flt) {
            obs_source_set_enabled(flt, en);
            obs_source_release(flt);
            obs_flutter_save_collection_merged();
            ok = true;
        }
    }
    obs_source_release(src);
    json out = {{"ok", ok}};
    if (!createdName.empty()) out["name"] = createdName;
    return env->NewStringUTF(out.dump().c_str());
}
