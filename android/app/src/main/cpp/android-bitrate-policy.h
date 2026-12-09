// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

// Network congestion and thermal throttling independently limit the configured bitrate.
constexpr int android_video_bitrate_target(int base, int network, int thermal_tier, bool allow_thermal)
{
    if (!allow_thermal) thermal_tier = 0;
    const int percent = thermal_tier >= 3 ? 65 : thermal_tier == 2 ? 80 : 100;
    int thermal = (base * percent + 50) / 100;
    if (thermal < 600) thermal = 600;
    if (thermal > base) thermal = base;
    return network > 0 && network < thermal ? network : thermal;
}
