// SPDX-License-Identifier: GPL-2.0-or-later
#include "../app/src/main/cpp/android-bitrate-policy.h"

int main()
{
    if (android_video_bitrate_target(6000, 0, 0, true) != 6000) return 1;
    if (android_video_bitrate_target(6000, 0, 2, true) != 4800) return 2;
    if (android_video_bitrate_target(6000, 0, 3, true) != 3900) return 3;
    if (android_video_bitrate_target(6000, 3000, 3, true) != 3000) return 4;
    if (android_video_bitrate_target(6000, 5000, 3, true) != 3900) return 5;
    if (android_video_bitrate_target(6000, 6000, 0, true) != 6000) return 6;
    if (android_video_bitrate_target(500, 0, 3, true) != 500) return 7;
    if (android_video_bitrate_target(6000, 300, 3, true) != 300) return 8;
    for (int i = 0; i < 1000; ++i)
        if (android_video_bitrate_target(6000, 3000, 3, true) != 3000) return 9;
    if (android_video_bitrate_target(2500, 10000, 2, true) != 2000) return 10;
    for (int level = 0; level <= 3; ++level) {
        if (android_video_bitrate_target(6000, 0, level, false) != 6000) return 11;
        if (android_video_bitrate_target(6000, 5000, level, false) != 5000) return 12;
    }
    return 0;
}
