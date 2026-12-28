// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstdint>
#include <string>

void android_ffmpeg_outputs_register();
bool android_ffmpeg_remux_fd(int in_fd, int out_fd, const char *in_ext_hint,
                             std::string &error_out, int64_t *out_packets,
                             int64_t *out_duration_ms);
bool android_ffmpeg_remux_to_file(int in_fd, const char *out_path, const char *in_ext_hint,
                                  std::string &error_out, int64_t *out_packets,
                                  int64_t *out_duration_ms);
