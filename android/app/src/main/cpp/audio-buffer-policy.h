// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

// Driver-sized bursts, bounded by the stream capacity. Called off callback.
struct AudioBufferPolicy {
    int burst{1}, capacity{1}, target{1};
    int previous_xruns{};
    unsigned long long stable_since{};
    void reset(int frames_per_burst, int capacity_frames, int xruns, unsigned long long now) {
        burst = frames_per_burst > 0 ? frames_per_burst : 1;
        capacity = capacity_frames > 0 ? capacity_frames : burst;
        target = burst * 2 < capacity ? burst * 2 : capacity;
        previous_xruns = xruns;
        stable_since = now;
    }
    int update(int xruns, unsigned long long now) {
        if (xruns < 0) return target;
        if (xruns > previous_xruns) {
            int ceiling = burst * 8 < capacity ? burst * 8 : capacity;
            target = target + burst < ceiling ? target + burst : ceiling;
            stable_since = now;
        } else if (now - stable_since >= 30000000000ULL) {
            int floor = burst * 2 < capacity ? burst * 2 : capacity;
            target = target - burst > floor ? target - burst : floor;
            stable_since = now;
        }
        previous_xruns = xruns;
        return target;
    }
};
