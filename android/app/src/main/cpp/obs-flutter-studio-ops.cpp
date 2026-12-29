// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <obs.h>
#include <obs-properties.h>
#include <util/platform.h>
#include <android/log.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <atomic>
#include <optional>
#include <cmath>
#include <ctime>
#include <fstream>
#include <mutex>
#include <string>
#include <vector>

#include "android-multistream.h"
#include "android-iso-replay.h"
#include "android-srt.h"
#include "android-ndi.h"
#include "obs-flutter-engine.h"
#include "obs-flutter-vertical.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif

using namespace flutter_vertical;
#include "android-output-keepalive.h"

extern "C" void obs_android_set_broadcast_keepalive(bool active);

namespace {

using json = nlohmann::json;
std::mutex g_ops_mutex;

void apply_requested_transform(obs_sceneitem_t *it, const json &req)
{
    obs_transform_info tf{};
    obs_sceneitem_get_info2(it, &tf);
    // get_info2 returns absolute coordinates. Reapplying an unchanged
    // transform rounds relative positions, even for a crop-only edit.
    bool infoChanged = false;
    auto updateFloat = [&](const char *key, float &value) {
        if (!req.contains(key)) return;
        const float next = float(req.value(key, double(value)));
        if (std::isfinite(next) && next != value) {
            value = next;
            infoChanged = true;
        }
    };
    updateFloat("posX", tf.pos.x);
    updateFloat("posY", tf.pos.y);
    updateFloat("scaleX", tf.scale.x);
    updateFloat("scaleY", tf.scale.y);
    updateFloat("rot", tf.rot);
    if (req.contains("boundsW") && req.contains("boundsH") && tf.bounds_type != OBS_BOUNDS_NONE) {
        const float width = std::clamp(float(req.value("boundsW", double(tf.bounds.x))), 16.0f, 7680.0f);
        const float height = std::clamp(float(req.value("boundsH", double(tf.bounds.y))), 16.0f, 4320.0f);
        infoChanged |= width != tf.bounds.x || height != tf.bounds.y;
        tf.bounds.x = width;
        tf.bounds.y = height;
    }
    if (infoChanged) obs_sceneitem_set_info2(it, &tf);
    if (req.contains("cropLeft") || req.contains("cropTop") ||
        req.contains("cropRight") || req.contains("cropBottom")) {
        obs_sceneitem_crop crop{};
        obs_sceneitem_get_crop(it, &crop);
        if (req.contains("cropLeft")) crop.left = std::max(0, req.value("cropLeft", crop.left));
        if (req.contains("cropTop")) crop.top = std::max(0, req.value("cropTop", crop.top));
        if (req.contains("cropRight")) crop.right = std::max(0, req.value("cropRight", crop.right));
        if (req.contains("cropBottom")) crop.bottom = std::max(0, req.value("cropBottom", crop.bottom));
        obs_source_t *source = obs_sceneitem_get_source(it);
        const int width = int(obs_source_get_width(source));
        const int height = int(obs_source_get_height(source));
        if (width > 0) {
            crop.left = std::clamp(crop.left, 0, width - 1);
            crop.right = std::clamp(crop.right, 0, width - crop.left - 1);
        }
        if (height > 0) {
            crop.top = std::clamp(crop.top, 0, height - 1);
            crop.bottom = std::clamp(crop.bottom, 0, height - crop.top - 1);
        }
        obs_sceneitem_set_crop(it, &crop);
    }
}

struct EditorState {
    obs_transform_info info{};
    obs_sceneitem_crop crop{};
};
struct EditorEdit {
    std::string sceneUuid;
    int64_t itemId;
    int64_t groupId{-1};
    EditorState before, after;
};
std::vector<EditorEdit> editorUndo, editorRedo;
std::optional<EditorEdit> pendingEdit;
std::atomic<unsigned> editorHistoryFlags{0};

obs_sceneitem_t *find_target_sceneitem(obs_scene_t *scene, int64_t itemId, int64_t groupId)
{
    if (!scene || itemId < 0) return nullptr;
    if (groupId > 0) {
        obs_sceneitem_t *grp = obs_scene_find_sceneitem_by_id(scene, groupId);
        if (grp && obs_sceneitem_is_group(grp)) {
            obs_scene_t *gs = obs_sceneitem_group_get_scene(grp);
            return gs ? obs_scene_find_sceneitem_by_id(gs, itemId) : nullptr;
        }
        return nullptr;
    }
    return obs_scene_find_sceneitem_by_id(scene, itemId);
}

EditorState editor_state(obs_sceneitem_t *item)
{
    EditorState value;
    obs_sceneitem_get_info2(item, &value.info);
    obs_sceneitem_get_crop(item, &value.crop);
    return value;
}
bool same_editor_info(const obs_transform_info &a, const obs_transform_info &b)
{
    return a.pos.x == b.pos.x && a.pos.y == b.pos.y && a.scale.x == b.scale.x && a.scale.y == b.scale.y &&
        a.rot == b.rot && a.alignment == b.alignment && a.bounds_type == b.bounds_type &&
        a.bounds.x == b.bounds.x && a.bounds.y == b.bounds.y && a.bounds_alignment == b.bounds_alignment &&
        a.crop_to_bounds == b.crop_to_bounds;
}
bool same_editor_state(const EditorState &a, const EditorState &b)
{
    return same_editor_info(a.info, b.info) && a.crop.left == b.crop.left && a.crop.right == b.crop.right &&
        a.crop.top == b.crop.top && a.crop.bottom == b.crop.bottom;
}
void update_history_flags()
{
    editorHistoryFlags.store((editorUndo.empty() ? 0u : 1u) | (editorRedo.empty() ? 0u : 2u));
}
void commit_editor_gesture()
{
    if (pendingEdit && !same_editor_state(pendingEdit->before, pendingEdit->after)) {
        if (editorUndo.size() >= 64) editorUndo.erase(editorUndo.begin());
        editorUndo.push_back(*pendingEdit);
        editorRedo.clear();
    }
    pendingEdit.reset();
    update_history_flags();
}
std::optional<EditorEdit> capture_editor_item(const json &req)
{
    std::string name = req.value("scene", obs_flutter_target_scene());
    if (name.empty()) name = obs_flutter_target_scene();
    obs_source_t *source = obs_get_source_by_name(name.c_str());
    if (!source) return {};
    obs_scene_t *scene = obs_scene_from_source(source);
    const int64_t groupId = req.value("groupId", int64_t(-1));
    obs_sceneitem_t *item = find_target_sceneitem(scene, req.value("id", int64_t(-1)), groupId);
    std::optional<EditorEdit> out;
    if (item && !obs_sceneitem_locked(item)) {
        EditorEdit entry;
        entry.sceneUuid = obs_source_get_uuid(source);
        entry.itemId = obs_sceneitem_get_id(item);
        entry.groupId = groupId;
        entry.before = entry.after = editor_state(item);
        out = entry;
    }
    obs_source_release(source);
    return out;
}
bool restore_editor_history(bool redo)
{
    commit_editor_gesture();
    auto &from = redo ? editorRedo : editorUndo;
    auto &to = redo ? editorUndo : editorRedo;
    if (from.empty()) return false;
    EditorEdit edit = from.back();
    obs_source_t *source = obs_get_source_by_uuid(edit.sceneUuid.c_str());
    obs_scene_t *scene = source ? obs_scene_from_source(source) : nullptr;
    obs_sceneitem_t *item = find_target_sceneitem(scene, edit.itemId, edit.groupId);
    if (!item) {
        if (source) obs_source_release(source);
        from.pop_back(); update_history_flags(); return false;
    }
    const auto &state = redo ? edit.after : edit.before;
    const auto current = editor_state(item);
    // Crop undo must not normalize or round the item's relative coordinates.
    if (!same_editor_info(current.info, state.info)) obs_sceneitem_set_info2(item, &state.info);
    obs_sceneitem_set_crop(item, &state.crop);
    obs_source_release(source);
    from.pop_back(); to.push_back(edit); update_history_flags();
    obs_flutter_save_collection_merged();
    return true;
}


std::string j2s(JNIEnv *env, jstring s)
{
    if (!s) return "";
    const char *utf = env->GetStringUTFChars(s, nullptr);
    std::string out = utf ? utf : "";
    if (utf) env->ReleaseStringUTFChars(s, utf);
    return out;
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
        char errBuf[512] = {};
        if (!id.empty()) obs_android_multistream_get_last_error(id.c_str(), errBuf, sizeof(errBuf));
        if (active) ++extraActive;
        outTargets.push_back({
            {"id", id},
            {"name", t.value("name", "Destino")},
            {"server", t.value("server", "")},
            {"key", t.value("key", "")},
            {"bitrate", t.value("bitrate", 4000)},
            {"vertical", t.value("vertical", false)},
            {"active", active},
            {"reconnecting", reconn},
            {"lastError", std::string(errBuf)}
        });
    }
    const auto &vc = cfg["vertical"];
    bool vertActive = obs_android_vertical_is_streaming();
    bool vertReconn = obs_android_vertical_is_reconnecting();
    char vertErrBuf[512] = {};
    obs_android_vertical_get_last_error(vertErrBuf, sizeof(vertErrBuf));
    if (vertActive || vertReconn) ++extraActive;
    if (obs_android_vertical_is_recording()) ++extraActive;
    if (obs_android_vertical_is_backtrack_active()) ++extraActive;
    auto vertical = flutter_vertical::state(vc);
    vertical["active"] = vertActive;
    vertical["reconnecting"] = vertReconn;
    vertical["lastError"] = std::string(vertErrBuf);
    json resp = {{"targets", outTargets}, {"vertical", vertical}, {"extraActiveCount", extraActive}};
    return resp.dump();
}

bool validate_ms_rtmp_endpoint(const std::string &server, const std::string &key,
                               const std::string &label, std::string &errOut)
{
#ifdef OBS_RUST_CORE
    const int32_t rc = obs_rust_validate_stream_endpoint(
        reinterpret_cast<const uint8_t *>(server.data()), server.size(),
        reinterpret_cast<const uint8_t *>(key.data()), key.size(),
        nullptr, 0, false);
    switch (rc) {
        case 0: return true;
        case 1: errOut = label + ": Falta configurar la URL del servidor."; return false;
        case 2: errOut = label + ": La URL debe comenzar con rtmp://, rtmps:// o rist://."; return false;
        case 3: errOut = label + ": La URL del servidor está incompleta."; return false;
        case 4:
        default: errOut = label + ": Falta la clave de transmisión (Stream Key)."; return false;
    }
#else
    if (server.empty()) {
        errOut = label + ": Falta configurar la URL del servidor.";
        return false;
    }
    const bool okScheme = (server.rfind("rtmp://", 0) == 0 ||
                           server.rfind("rtmps://", 0) == 0 ||
                           server.rfind("rist://", 0) == 0);
    if (!okScheme) {
        errOut = label + ": La URL debe comenzar con rtmp://, rtmps:// o rist://.";
        return false;
    }
    const size_t schemePos = server.find("://");
    const std::string rest = (schemePos != std::string::npos) ? server.substr(schemePos + 3) : std::string{};
    const size_t slashPos = rest.find('/');
    const std::string host = (slashPos == std::string::npos) ? rest : rest.substr(0, slashPos);
    if (host.empty() || host.find_first_of(" \t\r\n") != std::string::npos) {
        errOut = label + ": La URL del servidor está incompleta.";
        return false;
    }
    const bool isRtmp = (server.rfind("rtmp://", 0) == 0 || server.rfind("rtmps://", 0) == 0);
    if (isRtmp && key.empty()) {
        int segments = 0;
        if (slashPos != std::string::npos) {
            size_t i = slashPos + 1;
            while (i < rest.size()) {
                while (i < rest.size() && rest[i] == '/') ++i;
                if (i >= rest.size()) break;
                ++segments;
                while (i < rest.size() && rest[i] != '/') ++i;
            }
        }
        if ((!server.empty() && server.back() == '/') || segments < 2) {
            errOut = label + ": Falta la clave de transmisión (Stream Key).";
            return false;
        }
    }
    return true;
#endif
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
            case OBS_PROPERTY_EDITABLE_LIST: {
                item["type"] = "editable_list";
                obs_editable_list_type lt = obs_property_editable_list_type(p);
                item["listType"] = (lt == OBS_EDITABLE_LIST_TYPE_FILES)
                    ? "files"
                    : (lt == OBS_EDITABLE_LIST_TYPE_FILES_AND_URLS ? "files_and_urls" : "strings");
                const char *flt = obs_property_editable_list_filter(p);
                item["filter"] = flt ? flt : "";
                json listVal = json::array();
                obs_data_array_t *arr = obs_data_get_array(settings, name);
                if (arr) {
                    size_t cnt = obs_data_array_count(arr);
                    for (size_t i = 0; i < cnt; ++i) {
                        obs_data_t *entry = obs_data_array_item(arr, i);
                        if (entry) {
                            const char *val = obs_data_get_string(entry, "value");
                            if (val && *val) {
                                listVal.push_back({
                                    {"value", val},
                                    {"selected", obs_data_get_bool(entry, "selected")},
                                    {"hidden", obs_data_get_bool(entry, "hidden")}
                                });
                            }
                            obs_data_release(entry);
                        }
                    }
                    obs_data_array_release(arr);
                }
                item["value"] = listVal;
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
            android_sync_broadcast_keepalive();
        }
    } else if (act == "start_target") {
        std::string id = req.value("id", "");
        bool found = false;
        for (const auto &t : cfg["targets"]) {
            if (t.is_object() && t.value("id", "") == id) {
                found = true;
                if (obs_android_multistream_is_active(id.c_str())) {
                    ok = true;
                    break;
                }
                const std::string tName = t.value("name", id);
                const std::string tSrv = t.value("server", "");
                const std::string tKey = t.value("key", "");
                if (!validate_ms_rtmp_endpoint(tSrv, tKey, tName, err)) {
                    obs_flutter_report_stream_error(err);
                    break;
                }
                obs_android_multistream_set_target_label(id.c_str(), tName.c_str());
                const auto &vc = cfg["vertical"];
                int vw = vc.value("res", 0) == 1 ? 1080 : 720;
                int vh = vc.value("res", 0) == 1 ? 1920 : 1280;
                int fit = vc.value("fit", 1);
                push_vertical_params_from_cfg(vc);
                std::string curScene = resolve_scene(vc);
                ok = obs_android_multistream_start_target_ex(
                    id.c_str(),
                    tSrv.c_str(),
                    tKey.c_str(),
                    t.value("bitrate", 4000),
                    t.value("vertical", false),
                    vw, vh, curScene.c_str(), fit);
                if (!ok) {
                    char errBuf[512] = {};
                    obs_android_multistream_get_last_error(id.c_str(), errBuf, sizeof(errBuf));
                    err = errBuf[0]
                        ? (tName + ": " + std::string(errBuf))
                        : ("No se pudo conectar con " + tName + ". Verifica servidor, clave y conexión.");
                    obs_flutter_report_stream_error(err);
                }
                android_sync_broadcast_keepalive();
                break;
            }
        }
        if (!found && err.empty()) err = "Destino multistream no encontrado.";
    } else if (act == "stop_target") {
        std::string id = req.value("id", "");
        if (!id.empty()) {
            obs_android_multistream_stop_target(id.c_str());
            ok = true;
            android_sync_broadcast_keepalive();
        }
    } else if (act == "save_vertical" || act.rfind("layout_", 0) == 0) {
        ok = flutter_vertical::configure(cfg, req, err);
    } else if (act == "record_vertical" || act == "backtrack_vertical" || act == "clip_vertical" ||
               act == "stop_record_vertical" || act == "stop_backtrack_vertical") {
        const auto &vc = cfg["vertical"];
        const int w = vc.value("res", 0) == 1 ? 1080 : 720;
        const int h = w == 1080 ? 1920 : 1280;
        const auto scene = resolve_scene(vc);
        const int br = vc.value("bitrate", 3500), fit = vc.value("fit", 1);
        push_vertical_params_from_cfg(vc);
        if (act == "stop_record_vertical") ok = obs_android_vertical_stop_record();
        else if (act == "stop_backtrack_vertical") ok = obs_android_vertical_stop_backtrack();
        else if (act == "backtrack_vertical") {
            ok = obs_android_vertical_start_backtrack(w, h, br, scene.c_str(), fit, vc.value("backtrackSecs", 30));
        } else {
            const bool clip = act == "clip_vertical";
            const auto path = obs_flutter_vertical_path(clip);
            if (path.empty()) err = "Espacio insuficiente para guardar el video.";
            else ok = clip ? obs_android_vertical_save_backtrack(path.c_str())
                           : obs_android_vertical_start_record(path.c_str(), w, h, br, scene.c_str(), fit);
        }
        if (!ok && err.empty()) err = "No se pudo completar la operación de video vertical.";
        android_sync_broadcast_keepalive();
    } else if (act == "start_vertical") {
        const auto &vc = cfg["vertical"];
        std::string srv = vc.value("server", "");
        std::string key = vc.value("key", "");
        if (!validate_ms_rtmp_endpoint(srv, key, "Salida Vertical 9:16", err)) {
            obs_flutter_report_stream_error(err);
        } else if (obs_android_vertical_is_streaming()) {
            ok = true;
        } else {
            int vw = vc.value("res", 0) == 1 ? 1080 : 720;
            int vh = vc.value("res", 0) == 1 ? 1920 : 1280;
            int br = vc.value("bitrate", 3500);
            int fit = vc.value("fit", 1);
            push_vertical_params_from_cfg(vc);
            std::string sc = resolve_scene(vc);
            ok = obs_android_vertical_start_stream(srv.c_str(), key.c_str(), vw, vh, br, sc.c_str(), fit);
            if (!ok) {
                char vertErrBuf[512] = {};
                obs_android_vertical_get_last_error(vertErrBuf, sizeof(vertErrBuf));
                err = vertErrBuf[0]
                    ? ("Salida Vertical 9:16: " + std::string(vertErrBuf))
                    : "No se pudo iniciar la transmisión Vertical 9:16. Verifica servidor, clave y conexión.";
                obs_flutter_report_stream_error(err);
            }
            android_sync_broadcast_keepalive();
        }
    } else if (act == "stop_vertical") {
        obs_android_vertical_stop_stream();
        ok = true;
        android_sync_broadcast_keepalive();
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
        if (obs_android_vertical_is_recording()) obs_android_vertical_stop_record();
        if (obs_android_vertical_is_backtrack_active()) {
            obs_android_vertical_stop_backtrack();
        }
        obs_android_replay_stop();
        obs_android_iso_stop();
        obs_android_srt_output_stop();
        obs_android_ndi_output_stop();
        android_sync_broadcast_keepalive();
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

#ifdef OBS_ANDROID_EGM_TEST
    if (act == "test_vertical_layout") {
        const char *fixtureName = "OBS Android vertical isolation fixture";
        obs_canvas_t *canvas = obs_canvas_create(fixtureName, nullptr, SCENE_REF);
        obs_scene_t *horizontal = obs_scene_create_private("Horizontal isolation fixture");
        obs_scene_t *vertical = canvas ? obs_canvas_scene_create(canvas, fixtureName) : nullptr;
        obs_source_t *input = obs_source_create_private("color_source_v3", "Vertical test color", nullptr);
        bool isolated = false, saved = false;
        if (horizontal && vertical && input) {
            auto *source = obs_scene_get_source(vertical);
            obs_data_t *settings = obs_source_get_settings(source);
            obs_data_set_bool(settings, "custom_size", true);
            obs_data_set_int(settings, "cx", 720);
            obs_data_set_int(settings, "cy", 1280);
            obs_data_release(settings);
            obs_source_load2(source);
            auto *mainItem = obs_scene_add(horizontal, input);
            auto *portraitItem = obs_scene_add(vertical, input);
            auto *otherLayer = obs_scene_add(vertical, input);
            if (mainItem && portraitItem && otherLayer) {
                obs_data_t *original = obs_save_source(obs_scene_get_source(horizontal));
                const std::string baseline = obs_data_get_json(original);
                obs_data_release(original);
                apply_requested_transform(portraitItem, {{"posX", 240}, {"posY", 640}, {"cropLeft", 17}});
                obs_sceneitem_set_order(portraitItem, OBS_ORDER_MOVE_TOP);
                obs_sceneitem_set_visible(otherLayer, false);
                obs_sceneitem_set_locked(portraitItem, true);
                obs_data_t *end = obs_save_source(obs_scene_get_source(horizontal));
                obs_source_t *global = obs_get_source_by_name(fixtureName);
                obs_source_t *local = obs_canvas_get_source_by_name(canvas, fixtureName);
                isolated = baseline == obs_data_get_json(end) && !global && local == source &&
                    obs_source_get_width(source) == 720 && obs_source_get_height(source) == 1280;
                obs_source_release(global);
                obs_source_release(local);
                obs_data_release(end);
                obs_data_t *serialized = obs_save_source(source);
                obs_data_t *layout = obs_data_get_obj(serialized, "settings");
                obs_data_array_t *layers = obs_data_get_array(layout, "items");
                obs_data_t *savedTop = obs_data_array_item(layers, 1);
                saved = strcmp(obs_data_get_string(serialized, "canvas_uuid"), obs_canvas_get_uuid(canvas)) == 0 &&
                    obs_data_get_int(layout, "cx") == 720 && obs_data_get_int(layout, "cy") == 1280 &&
                    obs_data_get_int(savedTop, "crop_left") == 17 && obs_data_get_bool(savedTop, "locked");
                obs_data_release(savedTop);
                obs_data_array_release(layers);
                obs_data_release(layout);
                obs_data_release(serialized);
            }
        }
        obs_scene_release(vertical);
        obs_scene_release(horizontal);
        obs_source_release(input);
        obs_canvas_release(canvas);
        const auto report = json{{"ok", isolated && saved}, {"horizontal_unchanged", isolated}, {"serialized_layout", saved}}.dump();
        return env->NewStringUTF(report.c_str());
    }
    if (act == "test_editor_transform") {
        int passed = 0;
        for (int mode : {int(OBS_BOUNDS_NONE), int(OBS_BOUNDS_STRETCH), int(OBS_BOUNDS_SCALE_INNER)}) {
            for (float sign : {-1.0f, 1.0f}) {
                obs_data_t *settings = obs_data_create();
                obs_data_set_int(settings, "width", 1920);
                obs_data_set_int(settings, "height", 1080);
                obs_source_t *color = obs_source_create_private("color_source_v3", "Editor isolation fixture", settings);
                obs_data_release(settings);
                obs_scene_t *scene = obs_scene_create_private("Editor isolation scene");
                if (!scene || !color) {
                    if (scene) obs_scene_release(scene);
                    if (color) obs_source_release(color);
                    return env->NewStringUTF("{\"ok\":false,\"error\":\"Fixture unavailable\"}");
                }
                obs_sceneitem_t *item = obs_scene_add(scene, color);
                obs_transform_info info{};
                vec2_set(&info.pos, 881.019f, 331.333f);
                vec2_set(&info.scale, sign * .733f, .571f);
                info.rot = 27.25f;
                info.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                info.bounds_type = obs_bounds_type(mode);
                vec2_set(&info.bounds, 810.25f, 458.75f);
                obs_sceneitem_set_info2(item, &info);
                auto serialized = [&]() {
                    obs_data_t *saved = obs_save_source(obs_scene_get_source(scene));
                    json value = json::parse(obs_data_get_json(saved));
                    obs_data_release(saved);
                    return value["settings"]["items"][0];
                };
                json baseline = serialized();
                apply_requested_transform(item, {{"cropLeft", 700}, {"cropRight", 200}, {"cropTop", 75}, {"cropBottom", 88}});
                apply_requested_transform(item, {{"rot", double(info.rot)}, {"cropLeft", 0}, {"cropRight", 0}, {"cropTop", 0}, {"cropBottom", 0}});
                bool unchanged = serialized() == baseline;
                apply_requested_transform(item, {{"cropLeft", 1000000}, {"cropRight", 1000000}, {"cropTop", 1000000}, {"cropBottom", 1000000}});
                obs_sceneitem_crop crop{};
                obs_sceneitem_get_crop(item, &crop);
                bool bounded = crop.left + crop.right == 1919 && crop.top + crop.bottom == 1079;
                obs_scene_release(scene);
                obs_source_release(color);
                if (!unchanged || !bounded) {
                    const std::string result = json({{"ok", false}, {"case", passed}, {"unchanged", unchanged}, {"bounded", bounded}}).dump();
                    return env->NewStringUTF(result.c_str());
                }
                ++passed;
            }
        }
        const std::string result = json({{"ok", true}, {"cases", passed}, {"checks", "relative coordinates, crop-only no-op, reflection, rotation, bounds and one-pixel limits"}}).dump();
        return env->NewStringUTF(result.c_str());
    }
#endif

    const bool editAction = act == "transform_set" || act == "transform_delta" || act == "transform_preset";
    const bool portrait = req.contains("verticalScene");
    const auto verticalScene = req.value("verticalScene", "");
    if (act == "vertical_perspective") return env->NewStringUTF(perspective(req).dump().c_str());
    if (act == "vertical_details") return env->NewStringUTF(details(verticalScene).dump().c_str());
    auto targetSource = [&](std::string target = {}) {
        if (portrait) return find_layout(verticalScene);
        if (target.empty()) target = obs_flutter_target_scene();
        return obs_get_source_by_name(target.c_str());
    };
    auto canvasSize = [&](obs_video_info *info) {
        if (!portrait) return obs_get_video_info(info);
        info->base_width = 720;
        info->base_height = 1280;
        return true;
    };
    auto beforeEdit = editAction && !portrait ? capture_editor_item(req) : std::optional<EditorEdit>{};

    if (act == "undo_transform" || act == "redo_transform") {
        ok = restore_editor_history(act == "redo_transform");
        if (!ok) err = "No hay una edición disponible para restaurar.";
    } else if (act == "prepare_mobile_profile") {
        bool busy = false;
        obs_enum_outputs([](void *p, obs_output_t *output) {
            if (obs_output_active(output)) *static_cast<bool *>(p) = true;
            return true;
        }, &busy);
        const std::string profile = req.value("profile", "camera");
        if (busy) err = "Detén las salidas antes de preparar una escena.";
        else if (profile != "camera" && profile != "screen_camera") err = "Perfil desconocido.";
        else {
            obs_video_info video{};
            if (!obs_get_video_info(&video)) err = "El motor de video no está preparado.";
            else {
                const bool screen = profile == "screen_camera";
                const std::string sceneName = unique_source_name(screen ? "Pantalla + Cámara" : "Cámara 720p30");
                obs_scene_t *scene = obs_scene_create(sceneName.c_str());
                std::vector<obs_source_t *> created;
                auto addCapture = [&](const char *id, const char *label, bool pip) {
                    obs_data_t *settings = obs_data_create();
                    obs_data_set_bool(settings, "enabled", true);
                    obs_data_set_bool(settings, "auto_fit", false);
                    obs_data_set_int(settings, "cam_quality", 720);
                    obs_data_set_int(settings, "cam_fps", 30);
                    obs_data_set_int(settings, "screen_max_res", 1280);
                    // Avoid two microphones; the microphone is a separate source.
                    obs_data_set_bool(settings, "capture_audio", screen && std::string(id) == "android_screen");
                    const std::string name = unique_source_name(label);
                    obs_source_t *source = obs_source_create(id, name.c_str(), settings, nullptr);
                    obs_data_release(settings);
                    if (!source) return false;
                    created.push_back(source);
                    obs_sceneitem_t *item = obs_scene_add(scene, source);
                    if (!item) return false;
                    if (obs_source_get_output_flags(source) & OBS_SOURCE_VIDEO) {
                        obs_transform_info info{};
                        vec2_set(&info.pos, pip ? video.base_width * .68f : 0.f, pip ? video.base_height * .66f : 0.f);
                        vec2_set(&info.scale, 1.f, 1.f);
                        vec2_set(&info.bounds, video.base_width * (pip ? .3f : 1.f), video.base_height * (pip ? .3f : 1.f));
                        info.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                        info.bounds_alignment = OBS_ALIGN_CENTER;
                        info.bounds_type = OBS_BOUNDS_SCALE_INNER;
                        obs_sceneitem_set_info2(item, &info);
                    }
                    return true;
                };
                bool globalMicrophone = false;
                for (uint32_t channel = 1; channel <= 6; ++channel) {
                    obs_source_t *global = obs_get_output_source(channel);
                    if (global) {
                        globalMicrophone |= std::string(obs_source_get_id(global)) == "android_microphone";
                        obs_source_release(global);
                    }
                }
                ok = scene && (!screen || addCapture("android_screen", "Pantalla preparada", false)) &&
                    addCapture("android_camera", "Cámara preparada", screen) &&
                    (globalMicrophone || addCapture("android_microphone", "Micrófono preparado", false));
                if (ok) {
                    createdName = sceneName;
                    obs_flutter_switch_scene_by_name(sceneName);
                    obs_flutter_save_collection_merged();
                } else {
                    if (scene) obs_source_remove(obs_scene_get_source(scene));
                    for (auto *source : created) obs_source_remove(source);
                    err = "No se pudo preparar la escena. Comprueba las fuentes disponibles.";
                }
                if (scene) obs_scene_release(scene);
                for (auto *source : created) obs_source_release(source);
            }
        }
    } else if (act == "create_scene") {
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
                    update_main_link(oldNm, newNm);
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
                if (!obs_source_is_scene(s)) return true;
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
                update_main_link(nm, "");
                obs_source_release(target);
                obs_flutter_save_collection_merged();
                ok = true;
            }
        }
    } else if (act == "add_source") {
        std::string typeId = req.value("typeId", "");
        std::string baseName = req.value("name", "");
        const auto existing = portrait ? req.value("existing", "") : std::string{};
        if (baseName.empty() && existing.empty()) {
            const char *dn = obs_source_get_display_name(typeId.c_str());
            baseName = (dn && *dn) ? dn : typeId;
        }
        obs_source_t *scSrc = targetSource();
        if (scSrc && (!typeId.empty() || !existing.empty())) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            std::string nm = existing.empty() ? unique_source_name(baseName) : existing;
            obs_source_t *newSrc = existing.empty() ? obs_source_create(typeId.c_str(), nm.c_str(), nullptr, nullptr)
                                                    : obs_get_source_by_name(nm.c_str());
            if (scene && newSrc && (!portrait || (!obs_source_is_scene(newSrc) && !obs_source_is_group(newSrc)))) {
                obs_scene_t *destScene = scene;
                const int64_t targetGrpId = req.value("groupId", int64_t(-1));
                if (targetGrpId > 0) {
                    obs_sceneitem_t *grp = obs_scene_find_sceneitem_by_id(scene, targetGrpId);
                    if (grp && obs_sceneitem_is_group(grp)) {
                        obs_scene_t *gs = obs_sceneitem_group_get_scene(grp);
                        if (gs) destScene = gs;
                    }
                }
                obs_sceneitem_t *item = obs_scene_add(destScene, newSrc);
                if (item) {
                    obs_video_info ovi{};
                    if (canvasSize(&ovi) && (obs_source_get_output_flags(newSrc) & OBS_SOURCE_VIDEO)) {
                        obs_transform_info tf{};
                        vec2_set(&tf.pos, 0.0f, 0.0f);
                        vec2_set(&tf.scale, 1.0f, 1.0f);
                        vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                        tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                        tf.bounds_alignment = OBS_ALIGN_CENTER;
                        tf.bounds_type = OBS_BOUNDS_SCALE_INNER;
                        obs_sceneitem_set_info2(item, &tf);
                        const char *sid = obs_source_get_id(newSrc);
                        if (sid && (std::strcmp(sid, "android_camera") == 0 ||
                                    std::strcmp(sid, "android_usb_camera") == 0)) {
                            obs_sceneitem_set_scale_filter(item, OBS_SCALE_BICUBIC);
                        }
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
    } else if (act == "create_group") {
        std::string baseName = req.value("name", "Grupo");
        if (baseName.empty()) baseName = "Grupo";
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            if (scene) {
                std::string nm = unique_source_name(baseName);
                std::vector<obs_sceneitem_t *> toGroup;
                if (req.contains("itemIds") && req["itemIds"].is_array()) {
                    for (const auto &v : req["itemIds"]) {
                        if (!v.is_number_integer()) continue;
                        int64_t iid = v.get<int64_t>();
                        obs_sceneitem_t *it = obs_scene_find_sceneitem_by_id(scene, iid);
                        if (it && !obs_sceneitem_is_group(it)) {
                            toGroup.push_back(it);
                        }
                    }
                }
                obs_sceneitem_t *grp = toGroup.empty()
                    ? obs_scene_add_group2(scene, nm.c_str(), true)
                    : obs_scene_insert_group2(scene, nm.c_str(), toGroup.data(), toGroup.size(), true);
                if (grp) {
                    createdName = nm;
                    obs_flutter_save_collection_merged();
                    ok = true;
                } else {
                    err = "No se pudo crear el grupo de fuentes.";
                }
            }
            obs_source_release(scSrc);
        } else {
            err = "Escena no encontrada.";
        }
    } else if (act == "ungroup_source") {
        int64_t grpId = req.value("id", int64_t(-1));
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *grp = scene ? obs_scene_find_sceneitem_by_id(scene, grpId) : nullptr;
            if (grp && obs_sceneitem_is_group(grp)) {
                obs_sceneitem_group_ungroup2(grp, true);
                obs_flutter_save_collection_merged();
                ok = true;
            } else {
                err = "Grupo no encontrado.";
            }
            obs_source_release(scSrc);
        }
    } else if (act == "add_to_group") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t fromGroupId = req.value("groupId", int64_t(-1));
        int64_t targetGroupId = req.value("targetGroupId", int64_t(-1));
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *targetGrp = scene ? obs_scene_find_sceneitem_by_id(scene, targetGroupId) : nullptr;
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, fromGroupId);
            if (!targetGrp || !obs_sceneitem_is_group(targetGrp)) {
                err = "Grupo destino no encontrado.";
            } else if (!it) {
                err = "Fuente no encontrada.";
            } else if (obs_sceneitem_is_group(it)) {
                err = "OBS no permite anidar un grupo dentro de otro grupo.";
            } else if (fromGroupId == targetGroupId) {
                ok = true;
            } else {
                if (fromGroupId > 0) {
                    obs_sceneitem_t *oldGrp = obs_scene_find_sceneitem_by_id(scene, fromGroupId);
                    if (oldGrp && obs_sceneitem_is_group(oldGrp)) {
                        obs_sceneitem_group_remove_item(oldGrp, it);
                    }
                }
                obs_sceneitem_group_add_item(targetGrp, it);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "remove_from_group") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *grp = scene ? obs_scene_find_sceneitem_by_id(scene, groupId) : nullptr;
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            if (grp && obs_sceneitem_is_group(grp) && it) {
                obs_sceneitem_group_remove_item(grp, it);
                obs_flutter_save_collection_merged();
                ok = true;
            } else {
                err = "No se pudo sacar la fuente del grupo.";
            }
            obs_source_release(scSrc);
        }
    } else if (act == "toggle_group_collapsed") {
        int64_t grpId = req.value("id", int64_t(-1));
        bool collapsed = req.value("collapsed", false);
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *grp = scene ? obs_scene_find_sceneitem_by_id(scene, grpId) : nullptr;
            if (grp && obs_sceneitem_is_group(grp)) {
                obs_data_t *priv = obs_sceneitem_get_private_settings(grp);
                if (priv) {
                    obs_data_set_bool(priv, "collapse", collapsed);
                    obs_data_release(priv);
                }
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "rename_source") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        std::string newName = req.value("name", "");
        obs_source_t *scSrc = targetSource();
        if (scSrc && !newName.empty()) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            obs_source_t *src = it ? obs_sceneitem_get_source(it) : nullptr;
            if (src) {
                const char *curName = obs_source_get_name(src);
                if (!curName || newName != curName) {
                    std::string uniq = unique_source_name(newName);
                    obs_source_set_name(src, uniq.c_str());
                    createdName = uniq;
                    obs_flutter_save_collection_merged();
                }
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "remove_source") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            if (it) {
                obs_sceneitem_remove(it);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "move_source_order") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        std::string dir = req.value("direction", "up");
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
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
        int64_t groupId = req.value("groupId", int64_t(-1));
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            obs_video_info ovi{};
            if (it && canvasSize(&ovi)) {
                obs_transform_info tf{};
                vec2_set(&tf.pos, 0.0f, 0.0f);
                vec2_set(&tf.scale, 1.0f, 1.0f);
                vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                tf.bounds_alignment = OBS_ALIGN_CENTER;
                tf.bounds_type = OBS_BOUNDS_SCALE_INNER;
                obs_sceneitem_set_info2(it, &tf);
                obs_source_t *src = obs_sceneitem_get_source(it);
                const char *sid = src ? obs_source_get_id(src) : nullptr;
                if (sid && (std::strcmp(sid, "android_camera") == 0 ||
                            std::strcmp(sid, "android_usb_camera") == 0) &&
                    obs_sceneitem_get_scale_filter(it) == OBS_SCALE_DISABLE) {
                    obs_sceneitem_set_scale_filter(it, OBS_SCALE_BICUBIC);
                }
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "set_source_locked" || act == "set_source_visible") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        bool locked = req.value("locked", false);
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            if (it) {
                if (act == "set_source_visible") obs_sceneitem_set_visible(it, req.value("visible", true));
                else obs_sceneitem_set_locked(it, locked);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "transform_delta") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        float dx = float(req.value("dx", 0.0));
        float dy = float(req.value("dy", 0.0));
        float scaleFactor = float(req.value("scaleFactor", 1.0));
        bool shouldSave = req.value("save", false);
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            if (it && !obs_sceneitem_locked(it)) {
                obs_transform_info tf{};
                obs_sceneitem_get_info2(it, &tf);
                tf.pos.x += dx;
                tf.pos.y += dy;
                if (std::fabs(scaleFactor - 1.0f) > 0.0005f) {
                    float sf = std::clamp(scaleFactor, 0.25f, 4.0f);
                    if (tf.bounds_type != OBS_BOUNDS_NONE && tf.bounds.x > 0.0f && tf.bounds.y > 0.0f) {
                        float oldW = tf.bounds.x;
                        float oldH = tf.bounds.y;
                        float newW = std::clamp(oldW * sf, 24.0f, 7680.0f);
                        float newH = std::clamp(oldH * sf, 24.0f, 4320.0f);
                        if (tf.alignment & OBS_ALIGN_LEFT) tf.pos.x -= (newW - oldW) * 0.5f;
                        else if (tf.alignment & OBS_ALIGN_RIGHT) tf.pos.x += (newW - oldW) * 0.5f;
                        if (tf.alignment & OBS_ALIGN_TOP) tf.pos.y -= (newH - oldH) * 0.5f;
                        else if (tf.alignment & OBS_ALIGN_BOTTOM) tf.pos.y += (newH - oldH) * 0.5f;
                        tf.bounds.x = newW;
                        tf.bounds.y = newH;
                    } else {
                        obs_source_t *src = obs_sceneitem_get_source(it);
                        obs_sceneitem_crop crop{};
                        obs_sceneitem_get_crop(it, &crop);
                        uint32_t sw = src ? obs_source_get_width(src) : 0;
                        uint32_t sh = src ? obs_source_get_height(src) : 0;
                        float effW = float(sw > uint32_t(crop.left + crop.right) ? (sw - crop.left - crop.right) : sw);
                        float effH = float(sh > uint32_t(crop.top + crop.bottom) ? (sh - crop.top - crop.bottom) : sh);
                        float oldW = std::fabs(tf.scale.x) * (effW > 0.0f ? effW : 320.0f);
                        float oldH = std::fabs(tf.scale.y) * (effH > 0.0f ? effH : 180.0f);
                        float sxSign = tf.scale.x < 0.0f ? -1.0f : 1.0f;
                        float sySign = tf.scale.y < 0.0f ? -1.0f : 1.0f;
                        tf.scale.x = sxSign * std::clamp(std::fabs(tf.scale.x) * sf, 0.05f, 20.0f);
                        tf.scale.y = sySign * std::clamp(std::fabs(tf.scale.y) * sf, 0.05f, 20.0f);
                        float newW = std::fabs(tf.scale.x) * (effW > 0.0f ? effW : 320.0f);
                        float newH = std::fabs(tf.scale.y) * (effH > 0.0f ? effH : 180.0f);
                        if (tf.alignment & OBS_ALIGN_LEFT) tf.pos.x -= (newW - oldW) * 0.5f;
                        else if (tf.alignment & OBS_ALIGN_RIGHT) tf.pos.x += (newW - oldW) * 0.5f;
                        if (tf.alignment & OBS_ALIGN_TOP) tf.pos.y -= (newH - oldH) * 0.5f;
                        else if (tf.alignment & OBS_ALIGN_BOTTOM) tf.pos.y += (newH - oldH) * 0.5f;
                    }
                }
                obs_sceneitem_set_info2(it, &tf);
                if (shouldSave) obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "camera_zoom") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        double zoomVal = std::clamp(req.value("zoom", 1.0), 0.6, 10.0);
        bool shouldSave = req.value("save", false);
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            obs_source_t *src = it ? obs_sceneitem_get_source(it) : nullptr;
            const char *kindId = src ? obs_source_get_id(src) : nullptr;
            if (src && kindId && std::strcmp(kindId, "android_camera") == 0) {
                obs_data_t *s = obs_source_get_settings(src);
                if (s) {
                    obs_data_set_double(s, "zoom", zoomVal);
                    obs_source_update(src, s);
                    obs_data_release(s);
                    if (shouldSave) obs_flutter_save_collection_merged();
                    ok = true;
                }
            }
            obs_source_release(scSrc);
        }
    } else if (act == "camera_quick_controls") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        bool shouldSave = req.value("save", true);
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            obs_source_t *src = it ? obs_sceneitem_get_source(it) : nullptr;
            const char *kindId = src ? obs_source_get_id(src) : nullptr;
            if (src && kindId && std::strcmp(kindId, "android_camera") == 0) {
                obs_data_t *s = obs_source_get_settings(src);
                if (s) {
                    if (req.contains("zoom")) {
                        obs_data_set_double(s, "zoom", std::clamp(req.value("zoom", 1.0), 0.6, 10.0));
                    }
                    if (req.contains("ev")) {
                        obs_data_set_int(s, "exposure", std::clamp<int64_t>(req.value("ev", int64_t(0)), -6, 6));
                    }
                    if (req.contains("stabilization")) {
                        obs_data_set_bool(s, "cam_stabilization", req.value("stabilization", false));
                    }
                    if (req.contains("aeLock")) {
                        obs_data_set_bool(s, "cam_ae_lock", req.value("aeLock", false));
                    }
                    if (req.contains("torch")) {
                        obs_data_set_bool(s, "cam_torch", req.value("torch", false));
                    }
                    obs_source_update(src, s);
                    obs_data_release(s);
                    if (shouldSave) obs_flutter_save_collection_merged();
                    ok = true;
                }
            }
            obs_source_release(scSrc);
        }
    } else if (act == "transform_set") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        bool shouldSave = req.value("save", true);
        // A touch editor stays bound to the scene it opened, even if Preview changes.
        obs_source_t *scSrc = targetSource(req.value("scene", ""));
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            if (it && !obs_sceneitem_locked(it)) {
                apply_requested_transform(it, req);
                if (shouldSave) obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "transform_preset") {
        int64_t itemId = req.value("id", int64_t(-1));
        int64_t groupId = req.value("groupId", int64_t(-1));
        std::string preset = req.value("preset", "");
        obs_source_t *scSrc = targetSource();
        if (scSrc) {
            obs_scene_t *scene = obs_scene_from_source(scSrc);
            obs_sceneitem_t *it = find_target_sceneitem(scene, itemId, groupId);
            obs_video_info ovi{};
            if (it && !obs_sceneitem_locked(it) && canvasSize(&ovi)) {
                obs_transform_info tf{};
                obs_sceneitem_get_info2(it, &tf);
                obs_source_t *src = obs_sceneitem_get_source(it);
                obs_sceneitem_crop crop{};
                obs_sceneitem_get_crop(it, &crop);
                uint32_t sw = src ? obs_source_get_width(src) : 0;
                uint32_t sh = src ? obs_source_get_height(src) : 0;
                float effW = float(sw > uint32_t(crop.left + crop.right) ? (sw - crop.left - crop.right) : sw);
                float effH = float(sh > uint32_t(crop.top + crop.bottom) ? (sh - crop.top - crop.bottom) : sh);
                if (preset == "fit" || preset == "stretch") {
                    vec2_set(&tf.pos, 0.0f, 0.0f);
                    vec2_set(&tf.scale, 1.0f, 1.0f);
                    vec2_set(&tf.bounds, float(ovi.base_width), float(ovi.base_height));
                    tf.rot = 0.0f;
                    tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                    tf.bounds_alignment = OBS_ALIGN_CENTER;
                    tf.bounds_type = (preset == "stretch") ? OBS_BOUNDS_STRETCH : OBS_BOUNDS_SCALE_INNER;
                } else if (preset == "center") {
                    float curW = (tf.bounds_type != OBS_BOUNDS_NONE && tf.bounds.x > 0.0f)
                        ? tf.bounds.x : std::fabs(tf.scale.x) * (effW > 0.0f ? effW : 320.0f);
                    float curH = (tf.bounds_type != OBS_BOUNDS_NONE && tf.bounds.y > 0.0f)
                        ? tf.bounds.y : std::fabs(tf.scale.y) * (effH > 0.0f ? effH : 180.0f);
                    float left = (float(ovi.base_width) - curW) * 0.5f;
                    float top = (float(ovi.base_height) - curH) * 0.5f;
                    tf.pos.x = (tf.alignment & OBS_ALIGN_RIGHT) ? (left + curW)
                             : (tf.alignment & OBS_ALIGN_LEFT) ? left : (left + curW * 0.5f);
                    tf.pos.y = (tf.alignment & OBS_ALIGN_BOTTOM) ? (top + curH)
                             : (tf.alignment & OBS_ALIGN_TOP) ? top : (top + curH * 0.5f);
                } else if (preset == "flip_h" || preset == "flip_v") {
                    // Bounds modes ignore negative scale; convert cleanly to scale mode first if needed
                    if (tf.bounds_type != OBS_BOUNDS_NONE && effW > 0.0f && effH > 0.0f) {
                        float sx = tf.bounds.x / effW;
                        float sy = tf.bounds.y / effH;
                        if (tf.bounds_type == OBS_BOUNDS_SCALE_INNER) {
                            float u = std::min(sx, sy);
                            sx = u; sy = u;
                        }
                        float visW = sx * effW;
                        float visH = sy * effH;
                        float cx = tf.pos.x + ((tf.alignment & OBS_ALIGN_LEFT) ? tf.bounds.x * 0.5f : ((tf.alignment & OBS_ALIGN_RIGHT) ? -tf.bounds.x * 0.5f : 0.0f));
                        float cy = tf.pos.y + ((tf.alignment & OBS_ALIGN_TOP) ? tf.bounds.y * 0.5f : ((tf.alignment & OBS_ALIGN_BOTTOM) ? -tf.bounds.y * 0.5f : 0.0f));
                        tf.bounds_type = OBS_BOUNDS_NONE;
                        tf.alignment = OBS_ALIGN_CENTER;
                        tf.pos.x = cx;
                        tf.pos.y = cy;
                        tf.scale.x = sx;
                        tf.scale.y = sy;
                        (void)visW; (void)visH;
                    }
                    if (preset == "flip_h") tf.scale.x = -tf.scale.x;
                    else tf.scale.y = -tf.scale.y;
                } else if (preset == "rot90") {
                    tf.rot = std::fmod(tf.rot + 90.0f, 360.0f);
                } else if (preset == "reset") {
                    vec2_set(&tf.pos, 0.0f, 0.0f);
                    vec2_set(&tf.scale, 1.0f, 1.0f);
                    vec2_set(&tf.bounds, 0.0f, 0.0f);
                    tf.rot = 0.0f;
                    tf.alignment = OBS_ALIGN_TOP | OBS_ALIGN_LEFT;
                    tf.bounds_type = OBS_BOUNDS_NONE;
                    obs_sceneitem_crop zeroCrop{};
                    obs_sceneitem_set_crop(it, &zeroCrop);
                }
                obs_sceneitem_set_info2(it, &tf);
                obs_flutter_save_collection_merged();
                ok = true;
            }
            obs_source_release(scSrc);
        }
    } else if (act == "switch_collection") {
        std::string nm = req.value("name", "");
        ok = obs_flutter_switch_collection(nm, err);
    } else if (act == "create_collection") {
        std::string nm = req.value("name", "");
        const std::string templateId = req.value("template", "");
        ok = obs_flutter_create_collection(nm, err, templateId);
    } else if (act == "rename_collection") {
        std::string oldName = req.value("oldName", "");
        std::string newName = req.value("name", "");
        ok = obs_flutter_rename_collection(oldName, newName, err);
    }

    if (ok && beforeEdit) {
        auto afterEdit = capture_editor_item(req);
        if (afterEdit) {
            if (pendingEdit && (pendingEdit->sceneUuid != beforeEdit->sceneUuid || pendingEdit->itemId != beforeEdit->itemId || pendingEdit->groupId != beforeEdit->groupId))
                commit_editor_gesture();
            if (!pendingEdit) pendingEdit = beforeEdit;
            pendingEdit->after = afterEdit->after;
            if (req.value("save", act != "transform_delta")) commit_editor_gesture();
        }
    }
    if (ok && (act == "switch_collection" || act == "create_collection")) {
        pendingEdit.reset(); editorUndo.clear(); editorRedo.clear(); update_history_flags();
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
    if (fltName.empty() && (obs_source_get_output_flags(target) & OBS_SOURCE_CONTROLLABLE_MEDIA) != 0) {
        const char *tid0 = obs_source_get_id(target);
        arr.push_back({
            {"name", "__media_controls__"},
            {"label", "Controles de reproducción"},
            {"type", "media_controls"},
            {"hasPlaylist", tid0 && std::strcmp(tid0, "vlc_source") == 0},
            {"state", int(obs_source_media_get_state(target))},
            {"enabled", true}
        });
    }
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
        else if (v.is_array()) {
            obs_data_array_t *arr = obs_data_array_create();
            for (const auto &el : v) {
                obs_data_t *row = obs_data_create();
                if (el.is_string()) {
                    obs_data_set_string(row, "value", el.get<std::string>().c_str());
                    obs_data_set_bool(row, "selected", false);
                    obs_data_set_bool(row, "hidden", false);
                } else if (el.is_object()) {
                    obs_data_set_string(row, "value", el.value("value", std::string()).c_str());
                    obs_data_set_bool(row, "selected", el.value("selected", false));
                    obs_data_set_bool(row, "hidden", el.value("hidden", false));
                }
                obs_data_array_push_back(arr, row);
                obs_data_release(row);
            }
            obs_data_set_array(settings, k.c_str(), arr);
            obs_data_array_release(arr);
        }
    }
    obs_source_update(target, settings);
    obs_flutter_save_collection_merged();

    // Return refreshed properties (handles cascading OBS dynamic properties!)
    obs_properties_t *props = obs_source_properties(target);
    json arr = json::array();
    if (fltName.empty() && (obs_source_get_output_flags(target) & OBS_SOURCE_CONTROLLABLE_MEDIA) != 0) {
        const char *tid0 = obs_source_get_id(target);
        arr.push_back({
            {"name", "__media_controls__"},
            {"label", "Controles de reproducción"},
            {"type", "media_controls"},
            {"hasPlaylist", tid0 && std::strcmp(tid0, "vlc_source") == 0},
            {"state", int(obs_source_media_get_state(target))},
            {"enabled", true}
        });
    }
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
                    const uint32_t flags = obs_source_get_output_flags(flt);
                    a->push_back({
                        {"name", nm ? nm : ""},
                        {"id", id ? id : ""},
                        {"audio", (flags & OBS_SOURCE_AUDIO) != 0},
                        {"video", (flags & OBS_SOURCE_VIDEO) != 0},
                        {"enabled", obs_source_enabled(flt)}
                    });
                },
                &arr);
            obs_source_release(src);
        }
    }
    return env->NewStringUTF(arr.dump().c_str());
}

namespace {
struct FilterClipboard {
    std::string id;
    std::string name;
    std::string settings;
    bool enabled;
};
std::optional<FilterClipboard> filterClipboard; // Protected by g_ops_mutex, no libobs references.

std::string unique_filter_name(obs_source_t *source, const std::string &base)
{
    std::string name = base;
    for (size_t suffix = 2; ; ++suffix) {
        obs_source_t *existing = obs_source_get_filter_by_name(source, name.c_str());
        if (!existing) return name;
        obs_source_release(existing);
        name = base + " " + std::to_string(suffix);
    }
}

bool registered_filter(const std::string &id)
{
    const char *registered = nullptr;
    for (size_t i = 0; obs_enum_filter_types(i, &registered); ++i)
        if (id == registered) return true;
    return false;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_flutterFilterAction(JNIEnv *env, jclass, jstring jJson)
{
    std::lock_guard<std::mutex> lock(g_ops_mutex);
    if (!obs_initialized()) return env->NewStringUTF("{\"ok\":false}");
    json req = json::parse(j2s(env, jJson), nullptr, false);
    if (req.is_discarded() || !req.is_object()) return env->NewStringUTF("{\"ok\":false}");

    for (const char *key : {"action", "source", "filter", "typeId", "name"})
        if (req.contains(key) && !req[key].is_string()) return env->NewStringUTF("{\"ok\":false}");
    if (req.contains("enabled") && !req["enabled"].is_boolean()) return env->NewStringUTF("{\"ok\":false}");

    const auto act = req.value("action", "");
    if (act == "filter_clipboard_status") {
        return env->NewStringUTF(filterClipboard ? "{\"ok\":true,\"available\":true}" : "{\"ok\":false,\"available\":false}");
    }

    const auto sourceName = req.value("source", "");
    obs_source_t *src = obs_get_source_by_name(sourceName.c_str());
    if (!src) return env->NewStringUTF("{\"ok\":false,\"error\":\"Fuente no encontrada\"}");

    const auto name = req.value("filter", "");
    obs_source_t *flt = name.empty() ? nullptr : obs_source_get_filter_by_name(src, name.c_str());
    const bool loadedFilter = flt && registered_filter(obs_source_get_id(flt));
    const bool canCopy = loadedFilter && (obs_source_get_output_flags(flt) & OBS_SOURCE_DO_NOT_DUPLICATE) == 0;
    bool ok = false;
    std::string createdName;
    const char *error = "No se pudo realizar la operación";
    if (act == "add_filter" || act == "paste_filter" || act == "duplicate_filter") {
        obs_source_t *created = nullptr;
        if (act == "duplicate_filter" && canCopy) {
            createdName = unique_filter_name(src, name);
            created = obs_source_duplicate(flt, createdName.c_str(), true);
            if (created) obs_source_set_enabled(created, obs_source_enabled(flt));
        } else if (act == "paste_filter" && filterClipboard && registered_filter(filterClipboard->id)) {
            createdName = unique_filter_name(src, filterClipboard->name);
            obs_data_t *settings = obs_data_create_from_json(filterClipboard->settings.c_str());
            if (settings) {
                created = obs_source_create_private(filterClipboard->id.c_str(), createdName.c_str(), settings);
                if (created) obs_source_set_enabled(created, filterClipboard->enabled);
                obs_data_release(settings);
            }
        } else if (act == "add_filter") {
            const auto id = req.value("typeId", "");
            if (registered_filter(id)) {
                const char *displayName = obs_source_get_display_name(id.c_str());
                auto base = req.value("name", "");
                if (base.empty()) base = displayName && *displayName ? displayName : id;
                createdName = unique_filter_name(src, base);
                created = obs_source_create_private(id.c_str(), createdName.c_str(), nullptr);
            }
        }
        if (created) {
            obs_source_filter_add(src, created);
            ok = obs_source_filter_get_index(src, created) >= 0;
            obs_source_release(created);
            if (!ok) error = "Este filtro no es compatible con la fuente";
        }
    } else if (flt) {
        if (act == "copy_filter" && canCopy) {
            obs_source_save(flt);
            obs_data_t *settings = obs_source_get_settings(flt);
            const char *settingsJson = obs_data_get_json(settings);
            if (settingsJson) {
                filterClipboard = FilterClipboard{obs_source_get_id(flt), name, settingsJson, obs_source_enabled(flt)};
                ok = true;
            }
            obs_data_release(settings);
        } else if (act == "remove_filter") {
            obs_source_filter_remove(src, flt);
            ok = true;
        } else if (act == "toggle_filter") {
            obs_source_set_enabled(flt, req.value("enabled", true));
            ok = true;
        } else if (act == "reset_filter" && loadedFilter) {
            obs_source_reset_settings(flt, nullptr);
            ok = true;
        } else if (act == "move_filter_up" || act == "move_filter_down") {
            const int before = obs_source_filter_get_index(src, flt);
            obs_source_filter_set_order(src, flt, act == "move_filter_up" ? OBS_ORDER_MOVE_UP : OBS_ORDER_MOVE_DOWN);
            ok = obs_source_filter_get_index(src, flt) != before;
            if (!ok) error = "El filtro ya está en el límite de su grupo";
        }
    }
    if (flt) obs_source_release(flt);
    obs_source_release(src);
    if (ok && act != "copy_filter") obs_flutter_save_collection_merged();

    json out = {{"ok", ok}};
    if (ok && !createdName.empty()) out["name"] = createdName;
    if (!ok) out["error"] = error;
    return env->NewStringUTF(out.dump().c_str());
}

extern "C" unsigned obs_android_editor_history_flags()
{
    return editorHistoryFlags.load();
}
