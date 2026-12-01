// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstddef>

// Call with the context that sampled the input image current. The returned fd
// belongs to the caller; -1 means the work was completed synchronously.
int android_gpu_release_fence(bool allow_async = true);
bool android_gpu_wait_close_fence(int fd);
bool android_gpu_sync_stats(char *out, size_t capacity);
