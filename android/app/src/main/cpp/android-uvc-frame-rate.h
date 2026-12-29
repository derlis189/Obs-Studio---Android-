/* SPDX-License-Identifier: GPL-2.0-or-later */
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace android_uvc {

constexpr uint32_t kTargetFrameInterval = 333333; // 30 fps in 100 ns units.
constexpr int64_t kLowFrameRatePenaltyPerFps = 100000;

inline int64_t low_frame_rate_penalty(uint32_t interval, int target_fps = 30)
{
	if (!interval)
		return 0;
	const uint32_t fps = 10000000 / interval;
	if (target_fps >= 50) {
		if (fps >= 50)
			return 0;
		if (fps >= 24)
			return 300000;
		if (fps >= 15)
			return 2000000;
		return 10000000;
	}
	return fps >= 30 ? 0 : int64_t(30 - fps) * kLowFrameRatePenaltyPerFps;
}

inline uint32_t read_le32(const uint8_t *data)
{
	return uint32_t(data[0]) | (uint32_t(data[1]) << 8) | (uint32_t(data[2]) << 16) |
	       (uint32_t(data[3]) << 24);
}

inline uint32_t select_frame_interval(const uint8_t *descriptor, size_t length, bool frame_based,
					     uint32_t default_interval, int target_fps = 30)
{
	const uint32_t target_iv = (target_fps >= 50) ? 166666u : kTargetFrameInterval;
	const uint32_t fallback = default_interval ? default_interval : target_iv;
	if (!descriptor || length < 26)
		return fallback;

	const size_t interval_type_offset = frame_based ? 21 : 25;
	const uint8_t interval_type = descriptor[interval_type_offset];
	if (interval_type > 0) {
		const size_t available = std::min<size_t>(interval_type, (length - 26) / 4);
		uint32_t best = 0;
		uint32_t best_dist = UINT32_MAX;
		const uint32_t fluid_limit = (target_fps >= 50) ? 220000u : 420000u;
		for (size_t i = 0; i < available; ++i) {
			const uint32_t interval = read_le32(descriptor + 26 + i * 4);
			if (interval < 83333u || interval > 10000000u)
				continue;
			const uint32_t dist = interval > target_iv ? (interval - target_iv) : (target_iv - interval);
			const bool cur_fluid = interval <= fluid_limit;
			const bool best_fluid = best != 0 && best <= fluid_limit;
			if (!best || (cur_fluid != best_fluid ? cur_fluid : dist < best_dist)) {
				best = interval;
				best_dist = dist;
			}
		}
		return best ? best : fallback;
	}

	// A zero interval type means the descriptor carries min, max and step values.
	if (length < 38)
		return fallback;
	uint32_t minimum = read_le32(descriptor + 26);
	uint32_t maximum = read_le32(descriptor + 30);
	const uint32_t step = read_le32(descriptor + 34);
	if (!minimum || !maximum)
		return fallback;
	if (minimum > maximum)
		std::swap(minimum, maximum);
	if (target_iv <= minimum)
		return minimum;
	if (target_iv >= maximum)
		return maximum;
	if (!step)
		return target_iv;

	const uint64_t delta = uint64_t(target_iv) - minimum;
	const uint64_t steps = (delta + step / 2) / step;
	const uint64_t selected = uint64_t(minimum) + steps * step;
	return uint32_t(std::min<uint64_t>(selected, maximum));
}

} // namespace android_uvc
