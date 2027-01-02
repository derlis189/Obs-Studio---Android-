// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <stddef.h>
#include <obs.h>

void android_rist_register();
void android_rist_shutdown();
#ifdef __cplusplus
extern "C" {
#endif
size_t android_rist_diagnostics_json(char *out_buf, size_t out_cap);
#ifdef __cplusplus
}
#endif
