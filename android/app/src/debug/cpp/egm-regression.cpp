// SPDX-License-Identifier: GPL-2.0-or-later
// Exercises the real engine in an isolated process and data directory. No capture hosts or network output.
#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <obs.h>
#include <util/platform-android.h>
#include <util/platform.h>
#include <nlohmann/json.hpp>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <stdexcept>
#include <thread>
#include <unordered_set>
#include "obs-flutter-engine.h"
#include "android-iso-replay.h"
#include "android-multistream.h"
#include "android-frontend-api-shim.h"
#include "android-uvc-clock.h"
extern "C" {
#include <libavformat/avformat.h>
}

extern "C" {
jboolean Java_org_obsandroid_port_NativeBridge_flutterStartEngine(JNIEnv *, jclass, jstring, jstring, jstring);
void Java_org_obsandroid_port_NativeBridge_flutterStopEngine(JNIEnv *, jclass);
jstring Java_org_obsandroid_port_NativeBridge_flutterExecuteAction(JNIEnv *, jclass, jstring);
jstring Java_org_obsandroid_port_NativeBridge_flutterFilterAction(JNIEnv *, jclass, jstring);
jint Java_org_obsandroid_port_NativeBridge_cameraHardwareBuffer(
    JNIEnv *, jclass, jobject, jint, jint, jlong, jint, jboolean, jboolean, jstring);
jstring Java_org_obsandroid_port_NativeBridge_flutterMultistreamAction(JNIEnv *, jclass, jstring);
jstring Java_org_obsandroid_port_NativeBridge_flutterSaveSettings(JNIEnv *, jclass, jstring);
jstring Java_org_obsandroid_port_NativeBridge_flutterGetState(JNIEnv *, jclass);
jstring Java_org_obsandroid_port_NativeBridge_flutterSceneSourceAction(JNIEnv *, jclass, jstring);
jstring Java_org_obsandroid_port_NativeBridge_flutterGetCollections(JNIEnv *, jclass);
jboolean Java_org_obsandroid_port_NativeBridge_attachFlutterStudioPreview(JNIEnv *, jclass, jobject, jint, jint);
void Java_org_obsandroid_port_NativeBridge_detachFlutterStudioPreview(JNIEnv *, jclass);
jboolean Java_org_obsandroid_port_NativeBridge_beginUiSwitch(JNIEnv *, jclass);
void Java_org_obsandroid_port_NativeBridge_reopenSession(JNIEnv *, jclass);
void obs_android_iso_stop();
bool obs_android_iso_start(const char *);
bool obs_android_iso_get_stats(char *, size_t);
}

void obs_android_egm_inject_stream_error(const char *message);

namespace {
using json = nlohmann::json;
std::atomic<bool> hold_preview{false}, preview_entered{false}, reset_entered{false};
std::atomic<bool> hold_iso{false}, iso_entered{false};
std::atomic<bool> hold_record_export{false}, record_export_entered{false};
using namespace std::chrono_literals;
void require(bool value, const char *reason) { if (!value) throw std::runtime_error(reason); }
bool await(const std::atomic<bool> &flag) {
    auto until = std::chrono::steady_clock::now() + 5s;
    while (!flag.load() && std::chrono::steady_clock::now() < until) std::this_thread::sleep_for(1ms);
    return flag.load();
}
std::string str(JNIEnv *env, jstring value) {
    const char *text = env->GetStringUTFChars(value, nullptr);
    std::string out(text ? text : "");
    if (text) env->ReleaseStringUTFChars(value, text);
    return out;
}
std::string read(const std::string &path) {
    std::ifstream in(path); return {std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>()};
}
void write(const std::string &path, const std::string &value) {
    std::filesystem::create_directories(std::filesystem::path(path).parent_path());
    std::ofstream out(path); out << value; require(out.good(), "fixture write failed");
}
json call(JNIEnv *env, jstring (*fn)(JNIEnv *, jclass, jstring), const json &request) {
    jstring arg = env->NewStringUTF(request.dump().c_str());
    jstring result = fn(env, nullptr, arg);
    auto out = json::parse(str(env, result));
    env->DeleteLocalRef(arg); env->DeleteLocalRef(result);
    if (!out.value("ok", false))
        throw std::runtime_error("action failed: " + request.dump() + " response=" + out.dump());
    return out;
}
std::array<unsigned, 4> sample_source_corners(obs_source_t *source, uint32_t width, uint32_t height)
{
    std::array<unsigned, 4> pixels{};
    obs_enter_graphics();
    auto *render = gs_texrender_create(GS_RGBA, GS_ZS_NONE);
    auto *stage = gs_stagesurface_create(width, height, GS_RGBA);
    if (render && stage && gs_texrender_begin(render, width, height)) {
        gs_ortho(0, float(width), 0, float(height), -1, 1);
        obs_source_video_render(source);
        gs_texrender_end(render);
        gs_stage_texture(stage, gs_texrender_get_texture(render));
        uint8_t *data = nullptr;
        uint32_t stride = 0;
        if (gs_stagesurface_map(stage, &data, &stride)) {
            const std::array<uint32_t, 4> xs{4, width - 5, 4, width - 5}, ys{4, 4, height - 5, height - 5};
            for (size_t i = 0; i < pixels.size(); ++i) {
                const auto *pixel = data + stride * ys[i] + 4 * xs[i];
                if (pixel[3] > 200)
                    pixels[i] = (pixel[0] > 200 ? 1u : 0u) |
                        (pixel[1] > 200 ? 2u : 0u) | (pixel[2] > 200 ? 4u : 0u);
            }
            gs_stagesurface_unmap(stage);
        }
    }
    gs_stagesurface_destroy(stage);
    gs_texrender_destroy(render);
    obs_leave_graphics();
    return pixels;
}

bool test_camera_orientation(JNIEnv *env)
{
    constexpr uint32_t width = 64, height = 32;
    auto desc = AHardwareBuffer_Desc{};
    desc.width = width;
    desc.height = height;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
    AHardwareBuffer *buffer = nullptr;
    if (AHardwareBuffer_allocate(&desc, &buffer) != 0) return false;
    AHardwareBuffer_describe(buffer, &desc);
    void *raw = nullptr;
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, nullptr, &raw) != 0) {
        AHardwareBuffer_release(buffer);
        return false;
    }
    auto *pixels = static_cast<uint32_t *>(raw);
    for (uint32_t y = 0; y < height; ++y)
        for (uint32_t x = 0; x < width; ++x)
            pixels[y * desc.stride + x] = y < height / 2 ? (x < width / 2 ? 0xff0000ffu : 0xff00ff00u)
                                                         : (x < width / 2 ? 0xffff0000u : 0xffffffffu);
    AHardwareBuffer_unlock(buffer, nullptr);
    auto *hardware_buffer = AHardwareBuffer_toHardwareBuffer(env, buffer);
    auto *source = obs_source_create_private("android_camera", "Camera rotation test", nullptr);
    constexpr std::array expected{
        std::array<unsigned, 4>{1, 2, 4, 7},
        std::array<unsigned, 4>{4, 1, 7, 2},
        std::array<unsigned, 4>{7, 4, 2, 1},
        std::array<unsigned, 4>{2, 7, 1, 4}
    };
    auto push = [&](int angle) {
        return Java_org_obsandroid_port_NativeBridge_cameraHardwareBuffer(
            env, nullptr, hardware_buffer, width, height, 0, angle, JNI_FALSE, JNI_FALSE, nullptr) == -1;
    };
    bool ok = source && hardware_buffer;
    if (ok) for (unsigned turn = 0; turn < expected.size(); ++turn) {
        const auto w = turn % 2 == 0 ? width : height;
        const auto h = turn % 2 == 0 ? height : width;
        const bool pushed = push(int(turn) * 90);
        const auto actual = sample_source_corners(source, w, h);
        if (!pushed || obs_source_get_width(source) != w || obs_source_get_height(source) != h || actual != expected[turn]) {
            blog(LOG_ERROR, "Camera rotation %u yielded corners [%u %u %u %u] and dimensions %ux%u",
                turn * 90, actual[0], actual[1], actual[2], actual[3],
                obs_source_get_width(source), obs_source_get_height(source));
            ok = false;
        }
    }
    if (ok) {
        auto *settings = obs_data_create();
        obs_data_set_bool(settings, "cam_follow_orientation", false);
        obs_source_update(source, settings);
        obs_data_release(settings);
        ok = push(90);
        for (unsigned i = 0; i < 50 && obs_source_get_width(source) != width; ++i)
            std::this_thread::sleep_for(20ms);
        ok = ok && obs_source_get_width(source) == width && obs_source_get_height(source) == height
            && sample_source_corners(source, width, height) == expected[0];
    }
    if (source) obs_source_release(source);
    if (hardware_buffer) env->DeleteLocalRef(hardware_buffer);
    AHardwareBuffer_release(buffer);
    return ok;
}

bool test_shader_filter_pixels()
{
    constexpr uint32_t size = 64;
    obs_source_info input{};
    input.id = "android_regression_quadrants";
    input.type = OBS_SOURCE_TYPE_INPUT;
    input.output_flags = OBS_SOURCE_VIDEO;
    input.get_name = [](void *) { return "Regression quadrants"; };
    input.get_width = [](void *) { return size; };
    input.get_height = [](void *) { return size; };
    input.create = [](obs_data_t *, obs_source_t *) -> void * {
        std::array<uint32_t, size * size> data{};
        for (uint32_t y = 0; y < size; ++y)
            for (uint32_t x = 0; x < size; ++x)
                data[y * size + x] = y < 16 ? (x < 16 ? 0xff0000ffu : 0xff00ff00u)
                                             : (x < 16 ? 0xffff0000u : 0xffffffffu);
        const uint8_t *bytes = reinterpret_cast<uint8_t *>(data.data());
        obs_enter_graphics();
        auto *texture = gs_texture_create(size, size, GS_RGBA, 1, &bytes, 0);
        obs_leave_graphics();
        return texture;
    };
    input.destroy = [](void *data) {
        obs_enter_graphics();
        gs_texture_destroy(static_cast<gs_texture_t *>(data));
        obs_leave_graphics();
    };
    input.video_render = [](void *data, gs_effect_t *) {
        obs_source_draw(static_cast<gs_texture_t *>(data), 0, 0, size, size, false);
    };
    obs_register_source(&input);
    obs_source_t *source = obs_source_create_private(input.id, "Shader pixels", nullptr);
    if (!source) return false;



    const auto base = sample_source_corners(source, size, size);
    bool ok = base == std::array<unsigned, 4>{1, 2, 4, 7};
    const std::array<std::array<unsigned, 4>, 4> expected{
        std::array<unsigned, 4>{7, 7, 7, 7},
        {base[1], base[0], base[3], base[2]},
        {base[2], base[3], base[0], base[1]},
        {base[3], base[2], base[1], base[0]}
    };
    for (int preset = 8; preset <= 11; ++preset) {
        obs_data_t *settings = obs_data_create();
        obs_data_set_int(settings, "preset", preset);
        obs_data_set_int(settings, "pixel_size", 64);
        auto *filter = obs_source_create_private("android_shader_filter", "Test shader preset", settings);
        obs_data_release(settings);
        if (!filter) { ok = false; break; }
        obs_source_filter_add(source, filter);
        const auto actual = sample_source_corners(source, size, size);
        if (actual != expected[preset - 8]) {
            blog(LOG_ERROR, "Shader test preset %d yielded [%u %u %u %u]; baseline [%u %u %u %u]",
                preset, actual[0], actual[1], actual[2], actual[3], base[0], base[1], base[2], base[3]);
            ok = false;
        }
        obs_source_filter_remove(source, filter);
        obs_source_release(filter);
    }
    obs_source_release(source);
    return ok;
}
json fixture(const std::string &label, bool mic) {
    json data = {{"current_scene", "Scene"}, {"current_program_scene", "Scene"},
        {"sources", json::array({
            {{"id", "color_source_v3"}, {"name", "Color"}, {"settings", {{"width", 320}, {"height", 240}, {"color", 4294901760u}}},
             {"filters", json::array({{{"id", "egm_missing_filter"}, {"name", "Unloaded"}, {"settings", {{"sentinel", "keep"}}}}})}},
            {{"id", "scene"}, {"name", "Scene"}, {"settings", {{"items", json::array({{{"id", 1}, {"name", "Color"}, {"visible", true}}})}}}}
        })}};
    if (mic) data["AuxAudioDevice1"] = {{"id", "android_mic_audio"}, {"name", "Mic " + label},
        {"muted", label == "B"}, {"settings", {{"enabled", false}, {"device_id", "builtin"}}}};
    return data;
}
constexpr const char *groupUuid = "39bd92da-d6e6-42fc-a700-dcf05404fe43";
json grouped_fixture(bool duplicate) {
    auto data = fixture("G", true);
    data["sources"][0]["uuid"] = "c0b0cd7b-75d0-40d5-bb90-53dd371c6689";
    data["sources"][1]["uuid"] = "587177b7-f9ae-4ce1-b75b-6402e4644257";
    data["sources"][1]["settings"]["items"].push_back({{"id", 2}, {"name", "Group"},
        {"source_uuid", groupUuid}, {"visible", true}, {"pos", {{"x", 37.0}, {"y", 59.0}}},
        {"scale", {{"x", 0.8}, {"y", 0.8}}}, {"rot", 15.0}});
    data["groups"] = json::array({{{"id", "group"}, {"name", "Group"}, {"uuid", groupUuid},
        {"filters", json::array({{{"id", "egm_missing_filter"}, {"name", "Group Unloaded"}, {"settings", {{"sentinel", "group-keep"}}}}})},
        {"settings", {{"items", json::array({{{"id", 7}, {"name", "Color"},
            {"source_uuid", "c0b0cd7b-75d0-40d5-bb90-53dd371c6689"}, {"visible", false}, {"locked", true},
            {"pos", {{"x", 11.0}, {"y", 23.0}}}, {"scale", {{"x", 0.5}, {"y", 0.5}}}}})}}}}});
    if (duplicate) data["sources"].push_back(data["groups"][0]);
    return data;
}
json transform(obs_sceneitem_t *item) {
    obs_transform_info info{}; obs_sceneitem_get_info2(item, &info);
    return {{"x", info.pos.x}, {"y", info.pos.y}, {"sx", info.scale.x}, {"sy", info.scale.y}, {"rot", info.rot}};
}
void same_transform(const json &expected, const json &actual) {
    for (const auto &key : {"x", "y", "sx", "sy", "rot"})
        require(std::abs(expected.at(key).get<double>() - actual.at(key).get<double>()) < 0.05, "group transform changed on reload");
}
void verify_group_file(const json &data, const std::string &groupName) {
    require(data.contains("groups") && data["groups"].size() == 1, "group not saved exactly once");
    require(data["groups"][0].value("uuid", "") == groupUuid, "group UUID changed");
    require(data["groups"][0].value("name", "") == groupName, "group rename not saved");
    std::unordered_set<std::string> identities;
    bool groupReference = false;
    for (const auto &src : data["sources"]) {
        require(src.value("id", "") != "group", "group also saved in sources");
        if (src.contains("uuid")) require(identities.insert(src["uuid"].get<std::string>()).second, "duplicate source UUID");
        if (src.value("id", "") == "scene") for (const auto &item : src["settings"]["items"])
            if (item.value("source_uuid", "") == groupUuid) groupReference = true;
    }
    require(groupReference && identities.insert(groupUuid).second, "group reference lost or duplicated");
    const auto &child = data["groups"][0]["settings"]["items"][0];
    require(!child.value("visible", true) && child.value("locked", false), "group child flags lost");
    unsigned filters = 0;
    for (const auto &filter : data["groups"][0].value("filters", json::array()))
        if (filter.value("id", "") == "egm_missing_filter" && filter["settings"].value("sentinel", "") == "group-keep") ++filters;
    require(filters == 1, "group unavailable filter lost/duplicated");
}

}

void obs_android_egm_preview_barrier() {
    if (!hold_preview.load()) return;
    preview_entered = true;
    while (hold_preview.load()) std::this_thread::sleep_for(1ms);
}
void obs_android_egm_before_video_reset() { reset_entered = true; }
void obs_android_egm_iso_barrier() {
    if (!hold_iso.load()) return;
    iso_entered = true;
    while (hold_iso.load()) std::this_thread::sleep_for(1ms);
}
bool obs_android_egm_record_export_barrier() {
    if (!hold_record_export.load()) return false;
    record_export_entered = true;
    while (hold_record_export.load()) std::this_thread::sleep_for(1ms);
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_EgmRegressionActivity_runProbe(JNIEnv *env, jclass, jstring files, jstring data,
                                                       jstring libs, jobject surface, jboolean nativeOnly) {
    json report = {{"pass", false}, {"network", "not_started"}, {"capture_hosts", "not_registered"}};
    bool started = false;
    const auto root = str(env, files) + "/obs-studio";
    try {
        write(root + "/user.ini", "[Basic]\nProfileDir=Audit\nSceneCollectionFile=A.json\n");
        const std::string basicConfig =
            "[Video]\nBaseCX=320\nBaseCY=240\nOutputCX=320\nOutputCY=240\nFPSCommon=30\n"
            "[Output]\nMode=Advanced\n"
            "[SimpleOutput]\nStreamEncoder=qt-simple-sentinel\nRecEncoder=qt-rec-sentinel\nVBitrate=1234\nRecTracks=1\nRecFormat2=flv\nFilePath=/qt-simple-path\n"
            "[AdvOut]\nEncoder=android_mediacodec_h264\nRecEncoder=qt-advanced-rec-sentinel\nRecFormat2=hybrid_mp4\nFFVBitrate=9876\nRecTracks=3\nRecFilePath=" + str(env, files) + "/direct-recordings\n";
        write(root + "/basic/profiles/Audit/basic.ini", basicConfig);
        write(root + "/basic/profiles/Audit/streamEncoder.json", R"({"bitrate":2700,"sentinel":"keep"})");
        std::string service = R"({"type":"rtmp_custom","settings":{"server":"rtmp://example.invalid/test","key":"synthetic","use_auth":true,"username":"synthetic-user","password":"synthetic-password","extra":"keep"},"custom":"keep"})";
        write(root + "/basic/profiles/Audit/service.json", service);
        for (const auto &label : {"A", "B", "C"}) write(root + "/basic/scenes/" + label + ".json", fixture(label, label != std::string("C")).dump());
        write(root + "/basic/scenes/G.json", grouped_fixture(false).dump());
        write(root + "/basic/scenes/D.json", grouped_fixture(true).dump());
        started = Java_org_obsandroid_port_NativeBridge_flutterStartEngine(env, nullptr, files, data, libs);
        require(started, "direct engine startup failed");
        if (nativeOnly) {
            std::string error;
            require(obs_flutter_switch_collection("B", error), "filter test collection B unavailable");
            auto filter = [&](const char *action, const char *source, const char *name = "") {
                auto request = json{{"action", action}, {"source", source}, {"filter", name}};
                if (std::string(action) == "add_filter") {
                    request["typeId"] = "color_filter_v2";
                    request["name"] = name;
                }
                return call(env, Java_org_obsandroid_port_NativeBridge_flutterFilterAction, request);
            };
            filter("add_filter", "Color", "Original");
            obs_source_t *color = obs_get_source_by_name("Color");
            obs_source_t *original = obs_source_get_filter_by_name(color, "Original");
            require(original != nullptr, "original OBS filter missing");
            obs_data_t *filterSettings = obs_data_create();
            obs_data_set_double(filterSettings, "contrast", 0.5);
            obs_source_update(original, filterSettings);
            obs_data_release(filterSettings);
            obs_source_set_enabled(original, false);
            filter("copy_filter", "Color", "Original");
            require(filter("duplicate_filter", "Color", "Original").value("name", "") == "Original 2",
                    "duplicate filter name not made unique");
            filter("move_filter_down", "Color", "Original");
            obs_source_t *duplicate = obs_source_get_filter_by_name(color, "Original 2");
            require(duplicate && obs_source_filter_get_index(color, original) < obs_source_filter_get_index(color, duplicate),
                    "filter order was not changed by libobs");
            obs_source_release(duplicate);
            filter("reset_filter", "Color", "Original");
            filterSettings = obs_source_get_settings(original);
            require(!obs_data_has_user_value(filterSettings, "contrast") && !obs_source_enabled(original),
                    "reset did not preserve bypass or clear the setting");
            obs_data_release(filterSettings);
            obs_source_release(original);
            obs_source_release(color);
            filter("paste_filter", "Scene");
            require(obs_flutter_switch_collection("A", error) && obs_flutter_switch_collection("B", error),
                    "filter test collection did not reload");
            obs_source_t *sceneWithFilter = obs_get_source_by_name("Scene");
            obs_source_t *pasted = obs_source_get_filter_by_name(sceneWithFilter, "Original");
            require(pasted && std::string(obs_source_get_id(pasted)) == "color_filter_v2",
                    "pasted original OBS filter did not persist");
            filterSettings = obs_source_get_settings(pasted);
            require(obs_data_get_double(filterSettings, "contrast") == 0.5 && !obs_source_enabled(pasted),
                    "clipboard did not preserve copied settings and bypass");
            obs_data_release(filterSettings);
            obs_source_release(pasted);
            obs_source_release(sceneWithFilter);
            report["mobile_filter_duplicate_reorder_reset_copy_paste_reload"] = true;
            require(test_shader_filter_pixels(), "GPU pixelation/mirror output mismatch");
            report["shader_filter_pixelation_and_mirror_pixels"] = true;
            require(test_camera_orientation(env), "Camera source rotation or live toggle did not match");
            report["camera_rotation_source_pixels_dimensions_and_toggle"] = true;
            const auto collectionsJson = [&] {
                auto raw = Java_org_obsandroid_port_NativeBridge_flutterGetCollections(env, nullptr);
                auto data = json::parse(str(env, raw));
                env->DeleteLocalRef(raw);
                return data;
            };
            const std::array<const char *, 6> expectedSources{
                "Pantalla del juego", "Cámara del escenario", "Texto bíblico",
                "Marcador", "Cámara del invitado", "Vista del recorrido"};
            const auto templates = collectionsJson().at("templates");
            require(templates.size() == expectedSources.size(), "Template catalog is incomplete");
            auto createdTemplates = json::array();
            for (size_t i = 0; i < templates.size(); ++i) {
                const std::string id = templates[i].at("id");
                const std::string name = "Plantilla QA " + id;
                call(env, Java_org_obsandroid_port_NativeBridge_flutterSceneSourceAction,
                    {{"action", "create_collection"}, {"name", name}, {"template", id}});
                auto current = collectionsJson().at("current").get<std::string>();
                auto saved = json::parse(read(root + "/basic/scenes/" + current));
                require(saved.value("name", "") == name && saved.value("current_program_scene", "") == "Inicio",
                        "Template did not open on its intro scene");
                auto *special = obs_get_source_by_name(expectedSources[i]);
                auto *intro = obs_get_source_by_name("Inicio");
                auto *mic = obs_get_source_by_name("Micrófono");
                require(special && intro && mic, "Template source registrations did not load");
                auto *micSettings = obs_source_get_settings(mic);
                require(!obs_data_get_bool(micSettings, "enabled"), "Template unexpectedly activated the microphone");
                obs_data_release(micSettings);
                obs_source_release(mic);
                auto *introScene = obs_scene_from_source(intro);
                auto *titleItem = introScene ? obs_scene_find_source(introScene, "Título · Inicio") : nullptr;
                require(titleItem != nullptr, "Template intro title could not be loaded");
                vec2 bounds{};
                obs_sceneitem_get_bounds(titleItem, &bounds);
                require(bounds.x > 0.0f && bounds.y > 0.0f, "Template did not scale to the canvas");
                obs_source_release(intro);
                obs_source_release(special);
                createdTemplates.push_back(id);
            }
            require(!obs_flutter_create_collection("Plantilla QA gaming", error, "gaming"),
                    "Creating a template replaced an existing collection");
            require(!obs_flutter_create_collection("Plantilla QA inválida", error, "no-such-template"),
                    "Unknown template created a collection");
            require(obs_flutter_switch_collection("B", error), "Existing collection did not reopen after creating templates");
            auto *originalSource = obs_get_source_by_name("Color");
            require(originalSource != nullptr, "Template creation changed the existing collection");
            obs_source_release(originalSource);
            report["collection_templates_created_and_restored"] = std::move(createdTemplates);

            Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
            report["pass"] = true;
            return env->NewStringUTF(report.dump().c_str());
        }

        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "set_theme"}, {"theme", "Yami"}});
        require(read(root + "/basic/profiles/Audit/service.json") == service, "theme rewrote service/authentication");
        report["service_unchanged_on_theme"] = true;
        call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, json::object());
        require(read(root + "/basic/profiles/Audit/basic.ini") == basicConfig, "unchanged settings overwrote Qt output configuration");
        Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
        require(read(root + "/basic/profiles/Audit/basic.ini") == basicConfig, "shutdown overwrote Qt output configuration");
        Java_org_obsandroid_port_NativeBridge_reopenSession(env, nullptr);
        require(Java_org_obsandroid_port_NativeBridge_flutterStartEngine(env, nullptr, files, data, libs), "same-process engine restart failed");
        require(read(root + "/basic/profiles/Audit/basic.ini") == basicConfig, "restart rewrote Qt output configuration");
        report["advanced_output_preserved_on_unchanged_save_and_shutdown"] = true;
        report["same_process_restart"] = true;
        auto performanceStats = [] {
            char buffer[1024]{};
            require(obs_android_get_performance_hints_stats(buffer, sizeof(buffer)), "ADPF stats missing");
            return json::parse(buffer);
        };
        const int previousPreviewFps = obs_android_get_preview_fps();
        obs_android_set_preview_fps(30);
        obs_android_set_performance_hints_enabled(true);
        auto hintDeadline = std::chrono::steady_clock::now() + 2s;
        json hints;
        do {
            std::this_thread::sleep_for(20ms); hints = performanceStats();
        } while (hints.value("reportedFrames", 0) < 5 && hints.value("availability", 0) >= 0
            && hints.value("lastError", 0) == 0 && std::chrono::steady_clock::now() < hintDeadline);
        require(hints.value("availability", 0) != 0, "graphics thread never reached ADPF integration");
        report["adpf_initial"] = hints;
        if (hints.value("reportedFrames", 0) > 0 && hints.value("active", false)) {
            require(hints.value("targetNs", uint64_t(0)) == 33333333ULL, "ADPF target does not match 30 FPS workload");
            obs_android_set_performance_thermal_tier(2);
            std::this_thread::sleep_for(150ms);
            auto suspended = performanceStats();
            require(!suspended.value("active", true) && suspended.value("thermalSuspended", false), "ADPF did not suspend for thermal tier 2");
            require(suspended.value("sessionsClosed", 0) >= 1, "ADPF session not closed on thermal suspension");
            obs_android_set_performance_thermal_tier(0);
            auto resumeDeadline = std::chrono::steady_clock::now() + 2s;
            json resumed;
            do {
                std::this_thread::sleep_for(25ms);
                resumed = performanceStats();
            } while (resumed.value("reportedFrames", 0) <= hints.value("reportedFrames", 0)
                && std::chrono::steady_clock::now() < resumeDeadline);
            require(resumed.value("reportedFrames", 0) > hints.value("reportedFrames", 0), "ADPF did not resume after cooling");
            report["adpf_thermal_suspend_resume"] = true;
        } else if (hints.value("thermalSuspended", false)) {
            // Android can already be thermally throttling the handset; don't inject a
            // synthetic tier over the device's real thermal policy during this run.
            report["adpf_thermal_suspend_resume"] = "skipped_device_thermal_state";
        }
        obs_android_set_performance_hints_enabled(false);
        std::this_thread::sleep_for(150ms);
        require(!performanceStats().value("active", true), "ADPF did not close after disabling");
        obs_android_set_preview_fps(previousPreviewFps);
        report["adpf_disable_cleanup"] = true;
        for (int recording = 0; recording < 2; ++recording) {
            call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "toggle_record"}});
            std::this_thread::sleep_for(1500ms);
            auto stateText = Java_org_obsandroid_port_NativeBridge_flutterGetState(env, nullptr);
            auto recordingState = json::parse(str(env, stateText)); env->DeleteLocalRef(stateText);
            require(recordingState.value("recording", false), "recording stopped before the stop action");
            call(env, Java_org_obsandroid_port_NativeBridge_flutterMultistreamAction, {{"action", "stop_all"}});
            jclass host = env->FindClass("org/obsandroid/port/EgmRegressionActivity");
            jmethodID keepalive = env->GetStaticMethodID(host, "isBroadcastKeepaliveActive", "()Z");
            require(env->CallStaticBooleanMethod(host, keepalive), "stop_all disabled recording keepalive");
            jmethodID rejectDiagnostic = env->GetStaticMethodID(host, "diagnosticRejectsActiveOutputs", "()Z");
            require(env->CallStaticBooleanMethod(host, rejectDiagnostic), "graphics diagnostic started during an active output");
            report["graphics_probe_rejected_during_recording"] = true;
            env->DeleteLocalRef(host);
            call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "stop_record"}});
        }
        report["recording_files"] = json::array();
        for (const auto &entry : std::filesystem::directory_iterator(str(env, files) + "/direct-recordings")) {
            if (entry.path().extension() == ".mp4") {
                require(entry.file_size() > 1024, "recording is empty after stop");
                report["recording_files"].push_back(entry.path().string());
            }
        }
        require(report["recording_files"].size() == 2, "recording restart reused or lost a file");
        report["keepalive_preserved_while_recording"] = true;
        report["recording_tracks"] = 3; // One video and two independently assigned audio tracks.
        report["p2_muxer_files"] = json::array();
        for (const char *format : {"mkv", "ts"}) {
            call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, {{"recFormat", format}});
            call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "toggle_record"}});
            std::this_thread::sleep_for(1600ms);
            call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "stop_record"}});
            bool found = false;
            for (const auto &entry : std::filesystem::directory_iterator(str(env, files) + "/direct-recordings")) {
                if (entry.path().extension() != std::string(".") + format) continue;
                AVFormatContext *media = nullptr;
                require(avformat_open_input(&media, entry.path().string().c_str(), nullptr, nullptr) >= 0, "P2 muxer output cannot be opened");
                require(avformat_find_stream_info(media, nullptr) >= 0, "P2 muxer stream info unavailable");
                require(media->nb_streams == 3, "P2 muxer lost an audio track");
                AVPacket *packet = av_packet_alloc(); unsigned count = 0;
                while (av_read_frame(media, packet) >= 0) { ++count; av_packet_unref(packet); }
                av_packet_free(&packet); avformat_close_input(&media);
                require(count > 30, "P2 muxer did not preserve encoded packets");
                report["p2_muxer_files"].push_back(entry.path().string()); found = true;
            }
            require(found, "P2 muxer did not create its requested format");
        }
        call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, {{"recFormat", "mp4"}});
        // Share the actual running recording encoders with standard replay and HLS outputs.
        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "toggle_record"}});
        obs_output_t *mainRecording = obs_frontend_get_recording_output();
        require(mainRecording != nullptr, "Frontend recording-output reference missing");
        for (bool replay : {true, false}) {
            std::string directory = str(env, files) + "/p2-" + (replay ? "replay" : "hls");
            std::filesystem::create_directories(directory);
            obs_data_t *settings = obs_data_create();
            obs_data_set_string(settings, "path", (directory + "/playlist.m3u8").c_str());
            obs_data_set_string(settings, "directory", directory.c_str());
            obs_data_set_string(settings, "extension", "mkv");
            obs_data_set_int(settings, "max_time_sec", 3); obs_data_set_int(settings, "max_size_mb", 16);
            obs_output_t *output = obs_output_create(replay ? "replay_buffer" : "ffmpeg_muxer", "P2 muxer test", settings, nullptr);
            obs_data_release(settings); require(output != nullptr, "P2 muxer output is not registered");
            obs_output_set_video_encoder(output, obs_output_get_video_encoder(mainRecording));
            for (size_t i = 0; i < 6; ++i) if (auto *encoder = obs_output_get_audio_encoder(mainRecording, i)) obs_output_set_audio_encoder(output, encoder, i);
            std::atomic<int> stopped{-999};
            auto stopCallback = [](void *data, calldata_t *cd) { static_cast<std::atomic<int> *>(data)->store(int(calldata_int(cd, "code"))); };
            signal_handler_connect(obs_output_get_signal_handler(output), "stop", stopCallback, &stopped);
            require(obs_output_start(output), "P2 shared-encoder output did not start");
            std::this_thread::sleep_for(3200ms);
            std::string resultPath = directory + "/playlist.m3u8";
            if (replay) {
                calldata_t request; calldata_init(&request);
                proc_handler_call(obs_output_get_proc_handler(output), "save", &request);
                for (int poll = 0; poll < 500; ++poll) {
                    proc_handler_call(obs_output_get_proc_handler(output), "get_last_replay", &request);
                    resultPath = calldata_string(&request, "path");
                    if (!resultPath.empty()) break;
                    std::this_thread::sleep_for(10ms);
                }
                calldata_free(&request); require(!resultPath.empty(), "Standard replay did not save a clip");
            }
            obs_output_stop(output);
            for (int poll = 0; poll < 500 && (obs_output_active(output) || stopped.load() == -999); ++poll) std::this_thread::sleep_for(10ms);
            require(stopped.load() == OBS_OUTPUT_SUCCESS, "P2 replay/HLS stop did not finalize successfully");
            signal_handler_disconnect(obs_output_get_signal_handler(output), "stop", stopCallback, &stopped);
            obs_output_release(output);
            AVFormatContext *media = nullptr;
            require(avformat_open_input(&media, resultPath.c_str(), nullptr, nullptr) >= 0, "Replay/HLS cannot be reopened");
            require(avformat_find_stream_info(media, nullptr) >= 0 && media->nb_streams == 3, "Replay/HLS lost selected tracks");
            avformat_close_input(&media);
            report[replay ? "p2_standard_replay" : "p2_hls_playlist"] = resultPath;
            require(obs_output_active(mainRecording), "Stopping replay/HLS interrupted the shared recording");
        }
        obs_output_release(mainRecording);
        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "stop_record"}});
        obs_frontend_source_list frontendScenes{};
        obs_frontend_get_scenes(&frontendScenes);
        require(frontendScenes.sources.num > 0, "Mobile frontend API has no scenes");
        obs_source_t *program = obs_frontend_get_current_scene();
        require(program != nullptr, "Mobile frontend API has no current scene");
        obs_source_release(program); obs_frontend_source_list_free(&frontendScenes);
        std::atomic<unsigned> frontendEvents{0};
        auto eventCallback = [](obs_frontend_event event, void *data) {
            if (event == OBS_FRONTEND_EVENT_TRANSITION_DURATION_CHANGED) {
                obs_source_t *current = obs_frontend_get_current_scene(); // Reentrant query from plugin callback.
                if (current) { ++*static_cast<std::atomic<unsigned> *>(data); obs_source_release(current); }
            }
        };
        obs_frontend_add_event_callback(eventCallback, &frontendEvents);
        obs_frontend_add_event_callback(eventCallback, &frontendEvents);
        obs_frontend_set_transition_duration(350);
        for (int poll = 0; poll < 500 && frontendEvents.load() == 0; ++poll) std::this_thread::sleep_for(10ms);
        require(frontendEvents.load() > 0, "Mobile frontend event callback not delivered");
        obs_frontend_remove_event_callback(eventCallback, &frontendEvents);
        require(frontendEvents.load() == 1, "Mobile frontend callback was duplicated");
        report["p2_frontend_scenes_and_reentrant_events"] = true;
        require(read("/proc/self/maps").find("/libQt6") == std::string::npos, "Mobile frontend loaded native Qt libraries");
        report["p2_headless_without_qt_libraries"] = true;
        AndroidUvcClock uvcClock;
        uint64_t timestamp = uvcClock.timestamp(0xfffffff0, 90000, 1000000000);
        require(uvcClock.timestamp(0x00000ba8, 90000, 1033333333) > timestamp, "UVC clock failed 32-bit wrap");
        report["p2_uvc_wrapping_clock"] = true;

        Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
        std::string simpleConfig = basicConfig;
        simpleConfig.replace(simpleConfig.find("Mode=Advanced"), 13, "Mode=Simple");
        write(root + "/basic/profiles/Audit/basic.ini", simpleConfig);
        Java_org_obsandroid_port_NativeBridge_reopenSession(env, nullptr);
        require(Java_org_obsandroid_port_NativeBridge_flutterStartEngine(env, nullptr, files, data, libs), "simple-mode restart failed");
        call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, {{"recTracks", 5}});
        simpleConfig.replace(simpleConfig.find("RecTracks=1"), 11, "RecTracks=5");
        require(read(root + "/basic/profiles/Audit/basic.ini").find("RecTracks=5") != std::string::npos, "Simple recording tracks not saved");
        require(read(root + "/basic/profiles/Audit/basic.ini").find("FFVBitrate=9876") != std::string::npos, "Simple edit overwrote Advanced recording bitrate");
        require(read(root + "/basic/profiles/Audit/streamEncoder.json") == R"({"bitrate":2700,"sentinel":"keep"})", "Simple edit rewrote Advanced encoder settings");
        report["simple_tracks_preserve_advanced_encoder_settings"] = true;
        hold_record_export = true;
        std::thread stop_record([] { obs_android_vertical_stop_record(); });
        const bool export_entered = await(record_export_entered);
        std::atomic<bool> handoff_finished{false};
        jboolean handoff_result = JNI_FALSE;
        std::thread handoff([&] {
            handoff_result = Java_org_obsandroid_port_NativeBridge_beginUiSwitch(nullptr, nullptr);
            handoff_finished = true;
        });
        std::this_thread::sleep_for(50ms);
        const bool handoff_waited_for_export = !handoff_finished.load();
        hold_record_export = false;
        stop_record.join();
        handoff.join();
        require(export_entered && handoff_waited_for_export && handoff_result == JNI_TRUE,
                "UI handoff did not drain a recording export callback");
        Java_org_obsandroid_port_NativeBridge_reopenSession(env, nullptr);
        report["mode_switch_waits_for_recording_finished_callback"] = true;

        call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, {{"key", "synthetic-edited"}});
        auto editedService = json::parse(read(root + "/basic/profiles/Audit/service.json"));
        require(editedService["settings"].value("use_auth", false) &&
            editedService["settings"].value("password", "") == "synthetic-password" &&
            editedService["settings"].value("key", "") == "synthetic-edited" &&
            editedService.value("custom", "") == "keep", "explicit key edit dropped service fields");
        service = read(root + "/basic/profiles/Audit/service.json");
        report["explicit_key_edit_preserved_authentication"] = true;

        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "toggle_studio"}});
        require(Java_org_obsandroid_port_NativeBridge_attachFlutterStudioPreview(env, nullptr, surface, 320, 240), "preview attach failed");
        hold_preview = true;
        require(await(preview_entered), "preview callback not reached");
        std::atomic<bool> reset_seen{false};
        std::thread release_preview([&] {
            reset_seen = await(reset_entered);
            hold_preview = false;
        });
        // Actual render is paused; reset must wait for it without holding the controller lock.
        auto settings = env->NewStringUTF("{\"baseW\":640,\"baseH\":360,\"outW\":640,\"outH\":360,\"fps\":60}");
        auto response = Java_org_obsandroid_port_NativeBridge_flutterSaveSettings(env, nullptr, settings);
        release_preview.join();
        auto result = json::parse(str(env, response));
        env->DeleteLocalRef(settings); env->DeleteLocalRef(response);
        require(reset_seen && result.value("ok", false), "controlled preview/reset interleaving failed");
        for (int i = 0; i < 6; ++i) call(env, Java_org_obsandroid_port_NativeBridge_flutterSaveSettings, {{"fps", i % 2 ? 60 : 30}});
        Java_org_obsandroid_port_NativeBridge_detachFlutterStudioPreview(env, nullptr);
        report["preview_reset_controlled_interleaving"] = true;
        report["additional_video_resets"] = 6;

        std::string error;
        require(obs_flutter_switch_collection("B", error), "switch B failed");
        auto *mic = obs_get_output_source(3);
        const bool correctMic = mic && std::string(obs_source_get_name(mic)) == "Mic B" && obs_source_muted(mic);
        if (mic) obs_source_release(mic);
        require(correctMic, "B retained A audio");
        require(obs_flutter_switch_collection("C", error), "switch C failed");
        for (unsigned ch = 1; ch <= 6; ++ch) {
            auto *src = obs_get_output_source(ch);
            if (src) obs_source_release(src);
            require(!src, "silent collection retained global audio");
        }
        obs_flutter_save_collection_merged();
        require(!json::parse(read(root + "/basic/scenes/C.json")).contains("AuxAudioDevice1"), "silent collection saved old mic");
        report["audio_collections_B_and_silent_C"] = true;
        require(obs_flutter_switch_collection("A", error), "switch A failed");

        require(obs_flutter_switch_collection("G", error), "grouped collection load failed");
        auto *sceneSource = obs_get_source_by_name("Scene");
        auto *groupSource = obs_get_source_by_uuid(groupUuid);
        require(sceneSource && groupSource && obs_source_is_group(groupSource), "Qt group not loaded");
        auto *groupItem = obs_scene_find_sceneitem_by_id(obs_scene_from_source(sceneSource), 2);
        require(groupItem && obs_sceneitem_get_source(groupItem) == groupSource, "scene lost its group reference");
        auto *childItem = obs_scene_find_sceneitem_by_id(obs_sceneitem_group_get_scene(groupItem), 7);
        require(childItem && !obs_sceneitem_visible(childItem) && obs_sceneitem_locked(childItem), "group child not loaded");
        std::this_thread::sleep_for(100ms);
        const auto groupTransform = transform(groupItem);
        const auto childTransform = transform(childItem);
        obs_source_set_name(groupSource, "Renamed Group");
        obs_source_release(groupSource); obs_source_release(sceneSource);
        obs_flutter_save_collection_merged();
        verify_group_file(json::parse(read(root + "/basic/scenes/G.json")), "Renamed Group");
        require(obs_flutter_switch_collection("A", error) && obs_flutter_switch_collection("G", error), "grouped reload failed");
        sceneSource = obs_get_source_by_name("Scene");
        groupItem = obs_scene_find_sceneitem_by_id(obs_scene_from_source(sceneSource), 2);
        require(groupItem != nullptr, "group missing after reload");
        childItem = obs_scene_find_sceneitem_by_id(obs_sceneitem_group_get_scene(groupItem), 7);
        require(childItem != nullptr, "group child missing after reload");
        std::this_thread::sleep_for(100ms);
        same_transform(groupTransform, transform(groupItem));
        same_transform(childTransform, transform(childItem));
        obs_source_release(sceneSource);
        auto stateText = Java_org_obsandroid_port_NativeBridge_flutterGetState(env, nullptr);
        auto state = json::parse(str(env, stateText)); env->DeleteLocalRef(stateText);
        for (const auto &entry : state["sceneObjs"]) require(entry.value("name", "") != "Renamed Group", "group listed as switchable scene");
        report["groups_split_rename_transform_reload"] = true;

        require(obs_flutter_switch_collection("D", error), "legacy duplicate grouped load failed");
        obs_flutter_save_collection_merged();
        verify_group_file(json::parse(read(root + "/basic/scenes/D.json")), "Group");
        sceneSource = obs_get_source_by_name("Scene");
        groupSource = obs_get_source_by_uuid(groupUuid);
        groupItem = obs_scene_find_sceneitem_by_id(obs_scene_from_source(sceneSource), 2);
        require(groupSource && groupItem, "duplicate fixture group missing");
        obs_sceneitem_remove(groupItem);
        obs_source_remove(groupSource);
        obs_source_release(groupSource); obs_source_release(sceneSource);
        obs_flutter_save_collection_merged();
        require(json::parse(read(root + "/basic/scenes/D.json"))["groups"].empty(), "deleted group left stale data");
        require(obs_flutter_switch_collection("A", error) && obs_flutter_switch_collection("D", error), "deleted group reload failed");
        groupSource = obs_get_source_by_uuid(groupUuid);
        if (groupSource) obs_source_release(groupSource);
        require(!groupSource, "deleted group resurrected");
        report["groups_duplicate_input_and_delete_reload"] = true;
        require(obs_flutter_switch_collection("G", error), "final grouped collection reload failed");

        // Publish variable-length errors through the actual production stop callback while polling.
        const std::string messages[] = {"egm:short", std::string(4096, 'x'), std::string(1024, 'y')};
        obs_android_egm_inject_stream_error(messages[0].c_str());
        std::atomic<bool> beginErrors{false};
        std::thread errors([&] {
            while (!beginErrors.load()) std::this_thread::yield();
            for (unsigned i = 0; i < 6000; ++i) {
                obs_android_egm_inject_stream_error(messages[i % 3].c_str());
                if (i % 8 == 0) std::this_thread::sleep_for(50us);
            }
        });
        beginErrors = true;
        bool validErrors = true;
        for (unsigned i = 0; i < 500; ++i) {
            auto raw = Java_org_obsandroid_port_NativeBridge_flutterGetState(env, nullptr);
            auto value = json::parse(str(env, raw)); env->DeleteLocalRef(raw);
            const std::string message = value.value("streamError", "");
            if (message != messages[0] && message != messages[1] && message != messages[2]) validErrors = false;
        }
        errors.join();
        obs_android_egm_inject_stream_error(nullptr);
        require(validErrors, "network callback error torn during state polling");
        report["stream_error_callback_concurrent_publication"] = {{"writes", 6000}, {"polls", 500}};


        obs_output_info outputInfo{};
        outputInfo.id = "egm_regression_raw_output";
        outputInfo.flags = OBS_OUTPUT_VIDEO;
        outputInfo.get_name = [](void *) { return "EGM local synthetic output"; };
        outputInfo.create = [](obs_data_t *, obs_output_t *out) -> void * { return out; };
        outputInfo.destroy = [](void *) {};
        outputInfo.start = [](void *out) { return obs_output_begin_data_capture(static_cast<obs_output_t *>(out), 0); };
        outputInfo.stop = [](void *out, uint64_t) { obs_output_end_data_capture(static_cast<obs_output_t *>(out)); };
        outputInfo.raw_video = [](void *, video_data *) {};
        obs_register_output(&outputInfo);
        auto *output = obs_output_create(outputInfo.id, "EGM local synthetic output", nullptr, nullptr);
        require(output != nullptr, "local output create failed");
        obs_output_set_media(output, obs_get_video(), obs_get_audio());
        require(obs_output_start(output), "local output start failed");
        const bool active_switch_blocked = !Java_org_obsandroid_port_NativeBridge_beginUiSwitch(env, nullptr);
        auto activeSettings = env->NewStringUTF("{\"fps\":45}");
        auto activeResponse = Java_org_obsandroid_port_NativeBridge_flutterSaveSettings(env, nullptr, activeSettings);
        const bool active_reset_blocked = !json::parse(str(env, activeResponse)).value("ok", true);
        env->DeleteLocalRef(activeSettings); env->DeleteLocalRef(activeResponse);
        obs_output_stop(output); obs_output_release(output);
        require(active_switch_blocked && active_reset_blocked, "active output allowed mode switch/video reset");
        report["mode_switch_and_video_reset_rejected_during_output"] = true;

        hold_iso = true;
        std::thread stop_iso([] { obs_android_iso_stop(); });
        const bool entered = await(iso_entered);
        const bool switch_blocked = !Java_org_obsandroid_port_NativeBridge_beginUiSwitch(env, nullptr);
        std::atomic<bool> shutdown_finished{false};
        std::thread shutdown_iso([&] { android_iso_replay_shutdown(); shutdown_finished = true; });
        std::this_thread::sleep_for(50ms);
        const bool closed_early = shutdown_finished.load();
        hold_iso = false;
        stop_iso.join(); shutdown_iso.join();
        require(entered && switch_blocked && !closed_early && shutdown_finished, "ISO stop/shutdown duration barrier failed");
        require(!obs_android_iso_start("{}"), "ISO admitted new operation after close");
        char closedStats[1024] = {};
        require(!obs_android_iso_get_stats(closedStats, sizeof(closedStats)), "ISO stats entered after close");
        report["iso_shutdown_waited_for_retired_operation"] = true;
        report["mode_switch_rejected_during_iso_stop"] = true;

        auto finalStateText = Java_org_obsandroid_port_NativeBridge_flutterGetState(env, nullptr);
        auto finalState = json::parse(str(env, finalStateText)); env->DeleteLocalRef(finalStateText);
        int64_t colorItemId = -1;
        for (const auto &item : finalState.value("sources", json::array()))
            if (item.value("name", "") == "Color") colorItemId = item.value("id", int64_t(-1));
        require(colorItemId >= 0, "final grouped collection has no Color scene item in UI state");
        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "set_source_visible"}, {"id", colorItemId}, {"visible", false}});
        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "set_volume"}, {"source", "Mic G"}, {"volume", 0.37}});
        call(env, Java_org_obsandroid_port_NativeBridge_flutterExecuteAction, {{"action", "set_mute"}, {"source", "Mic G"}, {"muted", true}});
        // No CRUD/full save between these edits and the production stop path.
        Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
        started = false;
        auto saved = json::parse(read(root + "/basic/scenes/G.json"));
        verify_group_file(saved, "Renamed Group");
        report["grouped_collection_saved_on_production_stop"] = true;
        bool hidden = false, filter_kept = false;
        unsigned filter_count = 0;
        for (const auto &src : saved["sources"]) {
            if (src.value("id", "") == "scene") hidden = !src["settings"]["items"][0].value("visible", true);
            if (src.value("name", "") == "Color") for (const auto &filter : src.value("filters", json::array()))
                if (filter.value("id", "") == "egm_missing_filter") {
                    ++filter_count;
                    filter_kept = filter["settings"].value("sentinel", "") == "keep";
                }
        }
        require(hidden && filter_kept, "visibility/unloaded filter lost during shutdown");
        require(filter_count == 1, "unloaded filter duplicated across saves");
        require(saved["AuxAudioDevice1"].value("muted", false), "mute lost during shutdown");
        require(std::abs(saved["AuxAudioDevice1"].value("volume", 0.0) - 0.37) < 0.001, "volume lost during shutdown");
        require(read(root + "/basic/profiles/Audit/service.json") == service, "shutdown rewrote service/authentication");
        report["visibility_audio_and_unloaded_filter_saved_on_stop"] = true;
        report["service_unchanged_on_stop"] = true;
        report["pass"] = true;
    } catch (const std::exception &error) {
        obs_android_set_performance_hints_enabled(false);
        obs_android_set_performance_thermal_tier(0);
        hold_preview = false; hold_iso = false;
        report["error"] = error.what();
        if (started) Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
    }
    return env->NewStringUTF(report.dump().c_str());
}


// Separate scene used only by GpuCaptureRegression. Uses the production camera and decoder sources.
namespace {
obs_scene_t *gpu_capture_scene = nullptr;
obs_source_t *gpu_capture_source = nullptr;
void clear_gpu_capture_fixture() {
    obs_set_output_source(0, nullptr);
    if (gpu_capture_scene) obs_scene_release(gpu_capture_scene);
    if (gpu_capture_source) obs_source_release(gpu_capture_source);
    gpu_capture_scene = nullptr; gpu_capture_source = nullptr;
}
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_GpuCaptureRegression_begin(JNIEnv *env, jclass, jstring files, jstring data, jstring libs, jobject surface) {
    Java_org_obsandroid_port_NativeBridge_reopenSession(env, nullptr);
    if (!Java_org_obsandroid_port_NativeBridge_flutterStartEngine(env, nullptr, files, data, libs)) return JNI_FALSE;
    return Java_org_obsandroid_port_NativeBridge_attachFlutterStudioPreview(env, nullptr, surface, 320, 240);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_GpuCaptureRegression_selectSource(JNIEnv *env, jclass, jboolean camera, jstring file) {
    clear_gpu_capture_fixture();
    gpu_capture_scene = obs_scene_create_private("[GPU capture regression]");
    obs_data_t *settings = obs_data_create();
    obs_data_set_string(settings, "local_file", str(env, file).c_str());
    obs_data_set_bool(settings, "looping", true);
    obs_data_set_bool(settings, "close_when_inactive", true);
    gpu_capture_source = obs_source_create_private(camera ? "android_camera" : "android_hw_video", "[GPU capture source]", settings);
    obs_data_release(settings);
    if (!gpu_capture_scene || !gpu_capture_source) return JNI_FALSE;
    obs_sceneitem_t *item = obs_scene_add(gpu_capture_scene, gpu_capture_source);
    obs_video_info vi{};
    if (obs_get_video_info(&vi)) {
        vec2 bounds{float(vi.base_width), float(vi.base_height)};
        obs_sceneitem_set_bounds_type(item, OBS_BOUNDS_STRETCH);
        obs_sceneitem_set_bounds(item, &bounds);
    }
    obs_set_output_source(0, obs_scene_get_source(gpu_capture_scene));
    return JNI_TRUE;
}
extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_GpuCaptureRegression_end(JNIEnv *env, jclass) {
    clear_gpu_capture_fixture();
    Java_org_obsandroid_port_NativeBridge_detachFlutterStudioPreview(env, nullptr);
    Java_org_obsandroid_port_NativeBridge_flutterStopEngine(env, nullptr);
}

namespace {
obs_source_t *pair_sources[2]{};
obs_scene_t *pair_scene{};

void release_camera_pair()
{
    obs_set_output_source(0, nullptr);
    if (pair_scene) obs_scene_release(pair_scene);
    pair_scene = nullptr;
    for (auto &source : pair_sources) {
        if (source) obs_source_release(source);
        source = nullptr;
    }
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_CameraPairRegression_createSources(JNIEnv *, jclass)
{
    pair_scene = obs_scene_create_private("Camera pair test");
    if (!pair_scene) return JNI_FALSE;
    const char *selectors[] = {"back", "front"};
    for (size_t i = 0; i < 2; ++i) {
        obs_data_t *settings = obs_data_create();
        obs_data_set_string(settings, "device_id", selectors[i]);
        obs_data_set_bool(settings, "cam_follow_orientation", false);
        pair_sources[i] = obs_source_create_private("android_camera", selectors[i], settings);
        obs_data_release(settings);
        if (!pair_sources[i] || !obs_scene_add(pair_scene, pair_sources[i])) return JNI_FALSE;
    }
    obs_set_output_source(0, obs_scene_get_source(pair_scene));
    return JNI_TRUE;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_org_obsandroid_port_CameraPairRegression_sourceWidths(JNIEnv *env, jclass)
{
    const jint widths[] = {jint(obs_source_get_width(pair_sources[0])), jint(obs_source_get_width(pair_sources[1]))};
    jintArray result = env->NewIntArray(2);
    env->SetIntArrayRegion(result, 0, 2, widths);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_CameraPairRegression_releaseSources(JNIEnv *, jclass)
{
    release_camera_pair();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_PipProbeActivity_writeSafFile(JNIEnv *env, jclass, jstring path) {
    std::string filename = str(env, path); FILE *file = os_fopen(filename.c_str(), "wb");
    if (!file) return JNI_FALSE;
    const unsigned char bytes[] = {1, 2, 3, 4}; unsigned char replacement = 9;
    bool ok = fwrite(bytes, 1, 4, file) == 4 && os_fseeki64(file, 2, SEEK_SET) == 0 && fwrite(&replacement, 1, 1, file) == 1;
    return fclose(file) == 0 && ok ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_PipProbeActivity_colorScene(JNIEnv *, jclass) {
    auto *settings = obs_data_create(); obs_data_set_int(settings, "color", 0xff804020);
    obs_data_set_int(settings, "width", 1280); obs_data_set_int(settings, "height", 720);
    auto *color = obs_source_create("color_source_v3", "PiP color", settings, nullptr); obs_data_release(settings);
    auto *scene = obs_scene_create("PiP probe");
    if (!color || !scene) { obs_source_release(color); obs_scene_release(scene); return JNI_FALSE; }
    obs_scene_add(scene, color); obs_source_release(color);
    obs_flutter_switch_scene_by_name("PiP probe"); obs_scene_release(scene); return JNI_TRUE;
}
