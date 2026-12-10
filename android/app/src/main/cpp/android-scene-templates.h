// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <obs.h>
#include <string>

obs_data_array_t *android_scene_template_catalog();
obs_data_t *android_scene_template_create(const std::string &id, const std::string &name,
                                         uint32_t width, uint32_t height);

