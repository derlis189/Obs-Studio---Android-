// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <string>
#include <obs.h>

std::string obs_flutter_config_root();
std::string obs_flutter_active_scene();
std::string obs_flutter_target_scene();
void obs_flutter_switch_scene_by_name(const std::string &name);
bool obs_flutter_save_collection_merged();
obs_canvas_t *obs_flutter_ensure_vertical_canvas();
std::string obs_flutter_vertical_path(bool clip);
void obs_flutter_collect_scene_items(obs_scene_t *scene, obs_data_array_t *srcArr);
obs_source_t *obs_flutter_vertical_preview(const std::string &name);
void obs_flutter_sync_vertical(bool reset, obs_source_t *transition = nullptr, int duration = 0);
void obs_flutter_notify_scene_renamed(const std::string &oldName, const std::string &newName);
void obs_flutter_stop_main_stream_if_active();
bool obs_flutter_is_main_stream_active();
std::string obs_flutter_list_collections_json();
bool obs_flutter_switch_collection(const std::string &name, std::string &errOut);
bool obs_flutter_create_collection(const std::string &name, std::string &errOut, const std::string &templateId = {});
bool obs_flutter_rename_collection(const std::string &oldName, const std::string &newName, std::string &errOut);
std::string obs_flutter_describe_stream_stop_code(int64_t code);
void obs_flutter_report_stream_error(const std::string &error);
