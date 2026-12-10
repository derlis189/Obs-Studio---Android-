// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <obs-frontend-api.h>
#include <string>
void android_frontend_init();
void android_frontend_stop_events();
void android_frontend_event(obs_frontend_event event);
void android_frontend_save(obs_data_t *data, bool saving, bool preload = false);
std::string obs_flutter_frontend_state();
void obs_flutter_frontend_action(const std::string &action);
obs_output_t *obs_flutter_frontend_output(int kind);
obs_source_t *obs_flutter_frontend_transition();
