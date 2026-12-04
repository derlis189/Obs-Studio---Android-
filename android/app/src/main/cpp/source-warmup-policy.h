// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
inline unsigned long long source_warmup_charge(unsigned w, unsigned h, unsigned filters) {
    if (!w || !h || filters > 4 || (unsigned long long)w * h > 1920ULL * 1080ULL) return 0;
    return (unsigned long long)w * h * 4 * (1 + 2 * filters);
}
constexpr unsigned long long source_warmup_limit = 32ULL * 1024 * 1024;
