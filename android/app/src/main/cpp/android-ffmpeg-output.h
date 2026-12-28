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

struct AndroidReplayPacketView {
    const uint8_t *data;
    size_t size;
    int64_t pts_us;
    bool is_audio;
    bool keyframe;
};

bool android_ffmpeg_write_replay_mp4(const char *path,
                                     const char *video_codec,
                                     int width, int height, int sample_rate,
                                     const uint8_t *video_csd, size_t video_csd_size,
                                     const uint8_t *audio_csd, size_t audio_csd_size,
                                     const AndroidReplayPacketView *packets, size_t packet_count);
