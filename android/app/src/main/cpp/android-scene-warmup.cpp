// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-scene-warmup.h"
#include "source-warmup-policy.h"
#include <obs.h>
#include <graphics/graphics.h>
#include <graphics/vec4.h>
#include <util/platform.h>
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>

extern "C" int obs_android_get_thermal_tier();
namespace {
std::mutex mutex;
std::deque<obs_weak_source_t *> pending;
bool running{};
gs_texrender_t *target{};
uint64_t next_work_ns{};
std::atomic<uint64_t> prepared{0}, skipped{0}, last_work_ns{0};
std::atomic<uint64_t> charged_bytes{0};

bool safe_filter(obs_source_t *filter) {
    const char *id = obs_source_get_unversioned_id(filter);
    for (const char *allowed : {"color_filter", "color_grade_filter", "sharpness_filter", "mask_filter",
                                "crop_filter", "chroma_key_filter", "color_key_filter", "luma_key_filter", "scroll_filter"})
        if (id && std::strcmp(id, allowed) == 0) return true;
    return false;
}
bool eligible(obs_source_t *source, unsigned *filter_count = nullptr) {
    const char *id = obs_source_get_unversioned_id(source);
    if (!id || (std::strcmp(id, "image_source") && std::strcmp(id, "color_source"))) return false;
    struct Check { bool safe{true}; unsigned count{}; } check;
    obs_source_enum_filters(source, [](obs_source_t *, obs_source_t *filter, void *data) {
        auto &check = *static_cast<Check *>(data);
        ++check.count;
        if (!safe_filter(filter)) check.safe = false;
    }, &check);
    if (filter_count) *filter_count = check.count;
    return check.safe && check.count <= 4;
}
void enqueue_source(obs_source_t *source) {
    if (!source || !eligible(source)) return;
    obs_weak_source_t *weak = obs_source_get_weak_source(source);
    if (!weak) return;
    std::lock_guard<std::mutex> lock(mutex);
    if (!running || pending.size() >= 32 || std::find(pending.begin(), pending.end(), weak) != pending.end()) {
        obs_weak_source_release(weak);
        return;
    }
    pending.push_back(weak);
}
void on_source(void *, calldata_t *data) {
    enqueue_source(static_cast<obs_source_t *>(calldata_ptr(data, "source")));
}
void warm(void *, float) {
    // Shader linking is unpredictable. Warm before going live; Preview's normal
    // render handles newly selected scenes during a transmission.
    const uint64_t now = os_gettime_ns();
    if (obs_video_active() || obs_android_get_thermal_tier() > 0 || now < next_work_ns) return;
    obs_weak_source_t *weak{};
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (!running || pending.empty()) return;
        weak = pending.front();
        pending.pop_front();
    }
    obs_source_t *source = obs_weak_source_get_source(weak);
    obs_weak_source_release(weak);
    if (!source) return;
    const uint32_t w = obs_source_get_width(source), h = obs_source_get_height(source);
    // No captures, decoders, pages, audio or arbitrary plugin callbacks.
    unsigned filters{};
    const bool safe = eligible(source, &filters);
    const uint64_t charge = source_warmup_charge(w, h, filters);
    if (safe && charge && charged_bytes.load() + charge <= source_warmup_limit) {
        charged_bytes.fetch_add(charge);
        const uint64_t started = os_gettime_ns();
        // Tick runs even when Compose/Flutter previews draw without composing
        // Program. It does not arrive with a current graphics context.
        obs_enter_graphics();
        if (!target) target = gs_texrender_create(GS_RGBA, GS_ZS_NONE);
        if (target) gs_texrender_reset(target);
        if (target && gs_texrender_begin(target, 64, 64)) {
            gs_projection_push();
            gs_matrix_push();
            gs_matrix_identity();
            gs_ortho(0, float(w), 0, float(h), -100, 100);
            gs_blend_state_push();
            vec4 clear{};
            gs_clear(GS_CLEAR_COLOR, &clear, 0, 0);
            obs_source_video_render(source);
            gs_blend_state_pop();
            gs_matrix_pop();
            gs_projection_pop();
            gs_texrender_end(target);
            ++prepared;
        } else ++skipped;
        obs_leave_graphics();
        last_work_ns.store(os_gettime_ns() - started);
    } else ++skipped;
    obs_source_release(source);
    next_work_ns = os_gettime_ns() + 500000000ULL;
}
}
void android_scene_warmup_start() {
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (running) return;
        running = true;
        charged_bytes.store(0);
    }
    for (const char *name : {"source_create", "source_create_canvas", "source_show", "source_update"})
        signal_handler_connect(obs_get_signal_handler(), name, on_source, nullptr);
    obs_add_tick_callback(warm, nullptr);
    obs_enum_sources([](void *, obs_source_t *source) { enqueue_source(source); return true; }, nullptr);
}
void android_scene_warmup_stop() {
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (!running) return;
        running = false;
    }
    for (const char *name : {"source_create", "source_create_canvas", "source_show", "source_update"})
        signal_handler_disconnect(obs_get_signal_handler(), name, on_source, nullptr);
    obs_remove_tick_callback(warm, nullptr);
    {
        std::lock_guard<std::mutex> lock(mutex);
        for (auto *weak : pending) obs_weak_source_release(weak);
        pending.clear();
    }
    // Never hold the queue mutex while waiting for the graphics context.
    obs_enter_graphics();
    gs_texrender_destroy(target);
    target = nullptr;
    obs_leave_graphics();
    next_work_ns = 0;
}
bool android_scene_warmup_stats(char *out, size_t cap) {
    std::lock_guard<std::mutex> lock(mutex);
    int count = std::snprintf(out, cap, "{\"prepared\":%llu,\"skipped\":%llu,\"pending\":%zu,\"last_work_ns\":%llu,\"estimated_bytes\":%llu}",
        (unsigned long long)prepared.load(), (unsigned long long)skipped.load(), pending.size(),
        (unsigned long long)last_work_ns.load(), (unsigned long long)charged_bytes.load());
    return count >= 0 && size_t(count) < cap;
}
