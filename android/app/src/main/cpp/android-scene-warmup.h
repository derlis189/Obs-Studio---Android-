// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstddef>
void android_scene_warmup_start();
void android_scene_warmup_stop();
bool android_scene_warmup_stats(char *out, size_t capacity);
