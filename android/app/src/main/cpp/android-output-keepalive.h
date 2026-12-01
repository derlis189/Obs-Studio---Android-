// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <obs.h>

extern "C" void obs_android_set_broadcast_keepalive(bool active);

inline void android_sync_broadcast_keepalive()
{
    bool any = false;
    obs_enum_outputs([](void *param, obs_output_t *output) {
        if (obs_output_active(output)) *static_cast<bool *>(param) = true;
        return true;
    }, &any);
    obs_android_set_broadcast_keepalive(any);
}
