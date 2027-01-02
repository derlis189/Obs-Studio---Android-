// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstddef>
#include <obs.h>

void android_srt_register();
void android_srt_shutdown();
extern "C" {
bool obs_android_srt_output_start(
    const char *mode, const char *host, int port, int latency_ms,
    const char *streamid, const char *passphrase, int bitrate_kbps);
void obs_android_srt_output_stop();
bool obs_android_srt_output_status(char *out_buf, size_t out_cap);
size_t android_srt_diagnostics_json(char *out_buf, size_t out_cap);
}
