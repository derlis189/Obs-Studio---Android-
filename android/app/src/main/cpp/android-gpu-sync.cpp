// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-gpu-sync.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <jni.h>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <poll.h>
#include <unistd.h>

namespace {
std::atomic<unsigned long long> exported{0}, synchronous{0}, failures{0}, wait_ns{0};
bool has_extension(const char *list, const char *name) {
    if (!list) return false;
    const size_t length = std::strlen(name);
    for (auto p = list; (p = std::strstr(p, name)); p += length)
        if ((p == list || p[-1] == ' ') && (p[length] == ' ' || p[length] == '\0')) return true;
    return false;
}
struct Functions {
    PFNEGLCREATESYNCKHRPROC create = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(eglGetProcAddress("eglCreateSyncKHR"));
    PFNEGLDESTROYSYNCKHRPROC destroy = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(eglGetProcAddress("eglDestroySyncKHR"));
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC duplicate = reinterpret_cast<PFNEGLDUPNATIVEFENCEFDANDROIDPROC>(eglGetProcAddress("eglDupNativeFenceFDANDROID"));
};
}

int android_gpu_release_fence(bool allow_async) {
    EGLDisplay display = eglGetCurrentDisplay();
    if (allow_async && display != EGL_NO_DISPLAY && eglGetCurrentContext() != EGL_NO_CONTEXT) {
        static const Functions fn;
        // Capabilities belong to the selected EGL implementation, not the GPU model.
        if (fn.create && fn.destroy && fn.duplicate &&
            has_extension(eglQueryString(display, EGL_EXTENSIONS), "EGL_ANDROID_native_fence_sync")) {
            const EGLint attrs[] = {EGL_NONE};
            EGLSyncKHR fence = fn.create(display, EGL_SYNC_NATIVE_FENCE_ANDROID, attrs);
            if (fence != EGL_NO_SYNC_KHR) {
                glFlush(); // Publish the copy without waiting on the CPU.
                int fd = fn.duplicate(display, fence);
                fn.destroy(display, fence);
                if (fd >= 0) { ++exported; return fd; }
            }
            ++failures;
        }
    }
    const auto start = std::chrono::steady_clock::now();
    glFinish(); // Required before returning ownership when no release fence is available.
    wait_ns.fetch_add(std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now() - start).count(), std::memory_order_relaxed);
    ++synchronous;
    return -1;
}

bool android_gpu_wait_close_fence(int fd) {
    if (fd < 0) return true;
    pollfd item{fd, POLLIN, 0};
    int result;
    do { result = poll(&item, 1, -1); } while (result < 0 && errno == EINTR);
    // POLLERR indicates a signaled fence whose GPU work failed; it is terminal too.
    const bool completed = result > 0 && (item.revents & (POLLIN | POLLERR | POLLHUP));
    close(fd);
    return completed;
}

bool android_gpu_sync_stats(char *out, size_t capacity) {
    if (!out || !capacity) return false;
    auto count = synchronous.load();
    int size = std::snprintf(out, capacity,
        "{\"async_releases\":%llu,\"sync_releases\":%llu,\"export_failures\":%llu,\"sync_wait_avg_ms\":%.6f}",
        exported.load(), count, failures.load(), count ? double(wait_ns.load()) / double(count) / 1e6 : 0.0);
    return size >= 0 && size_t(size) < capacity;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_GpuImageLease_waitAndCloseFence(JNIEnv *, jclass, jint fd) {
    return android_gpu_wait_close_fence(fd) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jstring JNICALL
Java_org_obsandroid_port_NativeBridge_getGpuTransferStats(JNIEnv *env, jclass) {
    char buffer[512]{};
    return env->NewStringUTF(android_gpu_sync_stats(buffer, sizeof(buffer)) ? buffer : "{}");
}
