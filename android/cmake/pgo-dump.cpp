// SPDX-License-Identifier: GPL-2.0-or-later
#include <atomic>
extern "C" int __llvm_profile_dump(void);
extern "C" __attribute__((visibility("default"), no_profile_instrument_function))
int obs_android_pgo_dump_module() {
    static std::atomic_flag dumped = ATOMIC_FLAG_INIT;
    if (dumped.test_and_set()) return -1;
    return __llvm_profile_dump();
}
