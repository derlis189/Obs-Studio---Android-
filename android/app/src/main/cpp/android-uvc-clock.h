// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <algorithm>
#include <cstdint>
#include <cmath>

/** Maps wrapping UVC device PTS to monotonic time; rejects discontinuities and bounds drift. */
struct AndroidUvcClock {
    bool initialized{};
    uint32_t previous{};
    int64_t ticks{};
    double offset{}, correction{};
    uint64_t last{};
    uint64_t timestamp(uint32_t pts, uint32_t frequency, uint64_t arrival) {
        if (!frequency) return arrival;
        int32_t delta = int32_t(pts - previous);
        if (!initialized || delta < 0 || uint64_t(delta) > uint64_t(frequency) * 2) {
            initialized = true; ticks = 0; offset = double(arrival); correction = 0;
        } else ticks += delta;
        previous = pts;
        double device = double(ticks) * 1e9 / frequency;
        double error = double(arrival) - (offset + device);
        if (std::abs(error) > 500e6) { offset = double(arrival) - device; correction = 0; }
        else {
            correction = std::clamp(correction + error * 0.00001, -100000.0, 100000.0);
            offset += std::clamp(error * 0.01 + correction, -1000000.0, 1000000.0);
        }
        uint64_t result = uint64_t(std::max(0.0, offset + device));
        last = std::max(last + 1, result); return last;
    }
};
