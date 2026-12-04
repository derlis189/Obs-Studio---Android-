// SPDX-License-Identifier: GPL-2.0-or-later
#include "../app/src/main/cpp/audio-buffer-policy.h"
#define CHECK(value) if (!(value)) return __LINE__
int main() {
    AudioBufferPolicy p;
    p.reset(192, 4096, 0, 0);
    CHECK(p.target == 384);
    CHECK(p.update(1, 1000000000ULL) == 576);
    CHECK(p.update(1, 2000000000ULL) == 576);
    for (int i=2;i<=100;++i) p.update(i, (unsigned long long)i * 1000000000ULL);
    CHECK(p.target == 1536);
    CHECK(p.update(-1, 150000000000ULL) == 1536);
    CHECK(p.update(100, 150000000000ULL) == 1344);
    for (int i=1;i<20;++i) p.update(100, 150000000000ULL + i * 30000000000ULL);
    CHECK(p.target == 384);
    p.reset(192, 256, 0, 0);
    CHECK(p.target == 256);
    CHECK(p.update(10, 1) == 256);
    p.reset(0, 0, 0, 0);
    CHECK(p.target == 1);
    return 0;
}
