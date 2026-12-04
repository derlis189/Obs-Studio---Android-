// SPDX-License-Identifier: GPL-2.0-or-later
#include "../app/src/main/cpp/source-warmup-policy.h"
#define CHECK(value) if (!(value)) return __LINE__
int main() {
    CHECK(source_warmup_charge(0, 1080, 0) == 0);
    CHECK(source_warmup_charge(3840, 2160, 0) == 0);
    CHECK(source_warmup_charge(1920, 1080, 5) == 0);
    CHECK(source_warmup_charge(1920, 1080, 0) == 8294400);
    CHECK(source_warmup_charge(1920, 1080, 4) > source_warmup_limit);
    CHECK(source_warmup_charge(640, 360, 4) < source_warmup_limit);
    CHECK(source_warmup_charge(0xffffffffu, 0xffffffffu, 0) == 0);
    return 0;
}
