// SPDX-License-Identifier: GPL-2.0-or-later
// Uses the upstream C ABI. No Qt symbols or QWidget objects are exposed.
#include "android-frontend-api-shim.h"
#include <obs-frontend-internal.hpp>
#include <util/bmem.h>
#include <algorithm>
#include <cstring>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <thread>
#include <utility>
namespace {
struct MobileFrontend final : obs_frontend_callbacks {
    std::recursive_mutex callbackMutex;
    std::vector<std::pair<obs_frontend_event_cb, void *>> events;
    std::vector<std::pair<obs_frontend_save_cb, void *>> saves, preloads;
    template<class F> void add(std::vector<std::pair<F, void *>> &list, F fn, void *data) {
        if (!fn) return;
        std::lock_guard<std::recursive_mutex> lock(callbackMutex);
        auto value = std::make_pair(fn, data);
        if (std::find(list.begin(), list.end(), value) == list.end()) list.push_back(value);
    }
    template<class F> void remove(std::vector<std::pair<F, void *>> &list, F fn, void *data) {
        std::lock_guard<std::recursive_mutex> lock(callbackMutex);
        list.erase(std::remove(list.begin(), list.end(), std::make_pair(fn, data)), list.end());
    }
    void dispatch(obs_frontend_event event) {
        std::vector<std::pair<obs_frontend_event_cb, void *>> copy;
        { std::lock_guard<std::recursive_mutex> lock(callbackMutex); copy = events; }
        for (auto entry : copy) {
            bool registered;
            { std::lock_guard<std::recursive_mutex> lock(callbackMutex); registered = std::find(events.begin(), events.end(), entry) != events.end(); }
            if (registered) entry.first(event, entry.second);
        }
    }
    void save(obs_data_t *data, bool saving, bool preload) {
        std::vector<std::pair<obs_frontend_save_cb, void *>> copy;
        { std::lock_guard<std::recursive_mutex> lock(callbackMutex); copy = preload ? preloads : saves; }
        for (auto entry : copy) {
            bool registered;
            { std::lock_guard<std::recursive_mutex> lock(callbackMutex); auto &list = preload ? preloads : saves; registered = std::find(list.begin(), list.end(), entry) != list.end(); }
            if (registered) entry.first(data, saving, entry.second);
        }
    }
    static obs_data_t *state() { return obs_data_create_from_json(obs_flutter_frontend_state().c_str()); }
    static obs_source_t *scene(const char *key) {
        auto *data = state(); auto *source = obs_get_source_by_name(obs_data_get_string(data, key)); obs_data_release(data); return source;
    }
    static bool boolValue(const char *key) { auto *data = state(); bool value = obs_data_get_bool(data, key); obs_data_release(data); return value; }
    static int intValue(const char *key, int fallback) { auto *data = state(); int value = obs_data_has_user_value(data, key) ? int(obs_data_get_int(data, key)) : fallback; obs_data_release(data); return value; }
    static char *stringValue(const char *key) { auto *data = state(); char *value = bstrdup(obs_data_get_string(data, key)); obs_data_release(data); return value; }
    static void action(const char *name, const char *key = nullptr, int value = 0) {
        auto *data = obs_data_create(); obs_data_set_string(data, "action", name);
        if (key) { if (strcmp(key, "enabled") == 0) obs_data_set_bool(data, key, value != 0); else obs_data_set_int(data, key, value); }
        obs_flutter_frontend_action(obs_data_get_json(data)); obs_data_release(data);
    }
    static void sourceAction(const char *name, obs_source_t *source) {
        if (!source || !obs_scene_from_source(source)) return;
        auto *data = obs_data_create(); obs_data_set_string(data, "action", name); obs_data_set_string(data, "scene", obs_source_get_name(source));
        obs_flutter_frontend_action(obs_data_get_json(data)); obs_data_release(data);
    }
    void *obs_frontend_get_main_window(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void *obs_frontend_get_main_window_handle(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void *obs_frontend_get_system_tray(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_get_scenes(struct obs_frontend_source_list *sources) override { obs_enum_scenes([](void *p, obs_source_t *s) { auto *list = static_cast<obs_frontend_source_list *>(p); obs_source_t *ref = obs_source_get_ref(s); da_push_back(list->sources, &ref); return true; }, sources); }
    obs_source_t *obs_frontend_get_current_scene(void) override { return scene("programScene"); }
    void obs_frontend_set_current_scene(obs_source_t *scene) override { sourceAction("set_program_scene", scene); }
    void obs_frontend_get_transitions(struct obs_frontend_source_list *sources) override { if (auto *s = obs_flutter_frontend_transition()) da_push_back(sources->sources, &s); }
    obs_source_t *obs_frontend_get_current_transition(void) override { return obs_flutter_frontend_transition(); }
    void obs_frontend_set_current_transition(obs_source_t *transition) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    int obs_frontend_get_transition_duration(void) override { return intValue("transitionDuration", 300); }
    void obs_frontend_set_transition_duration(int duration) override { action("set_transition_duration", "duration", duration); }
    void obs_frontend_release_tbar(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    int obs_frontend_get_tbar_position(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return 0; }
    void obs_frontend_set_tbar_position(int position) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_get_scene_collections(std::vector<std::string> &strings) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    char *obs_frontend_get_current_scene_collection(void) override { return stringValue("collection"); }
    void obs_frontend_set_current_scene_collection(const char *collection) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_add_scene_collection(const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_get_profiles(std::vector<std::string> &strings) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    char *obs_frontend_get_current_profile(void) override { return stringValue("profile"); }
    char *obs_frontend_get_current_profile_path(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_set_current_profile(const char *profile) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_create_profile(const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_duplicate_profile(const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_delete_profile(const char *profile) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_streaming_start(void) override { action("start_stream"); }
    void obs_frontend_streaming_stop(void) override { action("stop_stream"); }
    bool obs_frontend_streaming_active(void) override { return boolValue("streaming"); }
    void obs_frontend_recording_start(void) override { if (!boolValue("recording")) action("toggle_record"); }
    void obs_frontend_recording_stop(void) override { action("stop_record"); }
    bool obs_frontend_recording_active(void) override { return boolValue("recording"); }
    void obs_frontend_recording_pause(bool pause) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_recording_paused(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    bool obs_frontend_recording_split_file(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    bool obs_frontend_recording_add_chapter(const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_replay_buffer_start(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_replay_buffer_save(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_replay_buffer_stop(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_replay_buffer_active(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void *obs_frontend_add_tools_menu_qaction(const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_add_tools_menu_item(const char *name, obs_frontend_cb callback, void *private_data) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_add_dock_by_id(const char *id, const char *title, void *widget) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_remove_dock(const char *id) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_add_custom_qdock(const char *id, void *dock) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_add_event_callback(obs_frontend_event_cb callback, void *private_data) override { add(events, callback, private_data); }
    void obs_frontend_remove_event_callback(obs_frontend_event_cb callback, void *private_data) override { remove(events, callback, private_data); }
    obs_output_t *obs_frontend_get_streaming_output(void) override { return obs_flutter_frontend_output(0); }
    obs_output_t *obs_frontend_get_recording_output(void) override { return obs_flutter_frontend_output(1); }
    obs_output_t *obs_frontend_get_replay_buffer_output(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    config_t *obs_frontend_get_profile_config(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    config_t *obs_frontend_get_app_config(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    config_t *obs_frontend_get_user_config(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_open_projector(const char *type, int monitor, const char *geometry, const char *name) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_save(void) override { action("save_collection"); }
    void obs_frontend_defer_save_begin(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_defer_save_end(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_add_save_callback(obs_frontend_save_cb callback, void *private_data) override { add(saves, callback, private_data); }
    void obs_frontend_remove_save_callback(obs_frontend_save_cb callback, void *private_data) override { remove(saves, callback, private_data); }
    void obs_frontend_add_preload_callback(obs_frontend_save_cb callback, void *private_data) override { add(preloads, callback, private_data); }
    void obs_frontend_remove_preload_callback(obs_frontend_save_cb callback, void *private_data) override { remove(preloads, callback, private_data); }
    void obs_frontend_push_ui_translation(obs_frontend_translate_ui_cb translate) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_pop_ui_translation(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    obs_service_t *obs_frontend_get_streaming_service(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_set_streaming_service(obs_service_t *service) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_save_streaming_service() override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_preview_program_mode_active(void) override { return boolValue("studioMode"); }
    void obs_frontend_set_preview_program_mode(bool enable) override { action("set_studio_mode", "enabled", enable); }
    void obs_frontend_preview_program_trigger_transition(void) override { action("transition"); }
    bool obs_frontend_preview_enabled(void) override { return true; }
    void obs_frontend_set_preview_enabled(bool enable) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    obs_source_t *obs_frontend_get_current_preview_scene(void) override { return scene("previewScene"); }
    void obs_frontend_set_current_preview_scene(obs_source_t *scene) override { sourceAction("set_preview_scene", scene); }
    void on_load(obs_data_t *settings) override { save(settings, false, false); }
    void on_preload(obs_data_t *settings) override { save(settings, false, true); }
    void on_save(obs_data_t *settings) override { save(settings, true, false); }
    void on_event(enum obs_frontend_event event) override { dispatch(event); }
    void obs_frontend_take_screenshot() override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_take_source_screenshot(obs_source_t *source) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    obs_output_t *obs_frontend_get_virtualcam_output(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_start_virtualcam(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_stop_virtualcam(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_virtualcam_active(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_reset_video(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_open_source_properties(obs_source_t *source) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_open_source_filters(obs_source_t *source) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_open_source_interaction(obs_source_t *source) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_open_sceneitem_edit_transform(obs_sceneitem_t *item) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    char *obs_frontend_get_current_record_output_path(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    const char *obs_frontend_get_locale_string(const char *string) override { return string; }
    bool obs_frontend_is_theme_dark(void) override { return true; }
    char *obs_frontend_get_last_recording(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    char *obs_frontend_get_last_screenshot(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    char *obs_frontend_get_last_replay(void) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    void obs_frontend_add_undo_redo_action(const char *name, const undo_redo_cb undo, const undo_redo_cb redo, const char *undo_data, const char *redo_data, bool repeatable) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    obs_canvas_t *obs_frontend_add_canvas(const char *name, obs_video_info *ovi, int flags) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return nullptr; }
    bool obs_frontend_remove_canvas(obs_canvas_t *canvas) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_get_canvases(obs_frontend_canvas_list *canvas_list) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    void obs_frontend_copy_sceneitem(obs_sceneitem_t *item) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_can_paste_sceneitem(bool duplicate) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); return false; }
    void obs_frontend_paste_sceneitem(obs_scene_t *scene, bool duplicate) override { blog(LOG_DEBUG, "Mobile frontend: %s is unavailable", __func__); }
    bool obs_frontend_is_safe_mode_enabled(void) override { return false; }
};
MobileFrontend *frontend = nullptr; // Owned by upstream obs_frontend_set_callbacks_internal.
std::mutex queueMutex;
std::condition_variable queueReady;
std::deque<obs_frontend_event> pending;
std::thread worker;
bool stopping = true;
}
void android_frontend_init() {
    if (!frontend) { frontend = new MobileFrontend; obs_frontend_set_callbacks_internal(frontend); }
    std::lock_guard<std::mutex> lock(queueMutex);
    if (worker.joinable()) return;
    stopping = false;
    worker = std::thread([] {
        for (;;) {
            obs_frontend_event event;
            { std::unique_lock<std::mutex> lock(queueMutex); queueReady.wait(lock, [] { return stopping || !pending.empty(); });
              if (stopping) break; event = pending.front(); pending.pop_front(); }
            frontend->dispatch(event);
        }
    });
}
void android_frontend_stop_events() {
    { std::lock_guard<std::mutex> lock(queueMutex); stopping = true; pending.clear(); }
    queueReady.notify_all();
    if (worker.joinable()) worker.join();
}
void android_frontend_event(obs_frontend_event event) {
    { std::lock_guard<std::mutex> lock(queueMutex); if (stopping) return; pending.push_back(event); }
    queueReady.notify_one();
}
void android_frontend_save(obs_data_t *data, bool saving, bool preload) {
    if (frontend) frontend->save(data, saving, preload);
}
