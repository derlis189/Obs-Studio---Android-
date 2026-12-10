// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <string>

std::string obs_flutter_config_root();
std::string obs_flutter_active_scene();
std::string obs_flutter_target_scene();
void obs_flutter_switch_scene_by_name(const std::string &name);
void obs_flutter_save_collection_merged();
void obs_flutter_notify_scene_renamed(const std::string &oldName, const std::string &newName);
void obs_flutter_stop_main_stream_if_active();
bool obs_flutter_is_main_stream_active();
std::string obs_flutter_list_collections_json();
bool obs_flutter_switch_collection(const std::string &name, std::string &errOut);
bool obs_flutter_create_collection(const std::string &name, std::string &errOut, const std::string &templateId = {});
bool obs_flutter_rename_collection(const std::string &oldName, const std::string &newName, std::string &errOut);
