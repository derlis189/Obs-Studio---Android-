// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-scene-warmup.h"
#include <jni.h>
#include <dlfcn.h>
#include <link.h>
#include <cstdint>
#include <string>
#include <vector>

extern "C" bool obs_android_audio_monitor_stats(char *, size_t);

extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_getProductionPerformanceStats(JNIEnv *env, jclass) {
    char warmup[384]{}, audio[512]{};
    android_scene_warmup_stats(warmup, sizeof(warmup));
    obs_android_audio_monitor_stats(audio, sizeof(audio));
    std::string json = std::string("{\"warmup\":") + warmup + ",\"audio_monitor\":" + audio + "}";
    return env->NewStringUTF(json.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_dumpPgoProfiles(JNIEnv *, jclass) {
    struct Module { std::string path; uintptr_t base; };
    std::vector<Module> modules;
    dl_iterate_phdr([](dl_phdr_info *info, size_t, void *data) {
        if (info->dlpi_name && info->dlpi_name[0])
            static_cast<std::vector<Module> *>(data)->push_back({info->dlpi_name, info->dlpi_addr});
        return 0;
    }, &modules);
    int written = 0;
    for (const auto &module : modules) {
        void *handle = dlopen(module.path.c_str(), RTLD_NOW | RTLD_NOLOAD);
        if (!handle) continue;
        auto dump = reinterpret_cast<int (*)()>(dlsym(handle, "obs_android_pgo_dump_module"));
        Dl_info owner{};
        // dlsym can find a dependency's wrapper. Only dump the actual owner.
        if (dump && dladdr(reinterpret_cast<void *>(dump), &owner) &&
            reinterpret_cast<uintptr_t>(owner.dli_fbase) == module.base && dump() == 0) ++written;
        dlclose(handle);
    }
    return written;
}
