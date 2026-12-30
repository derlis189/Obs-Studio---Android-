// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-freeze-filter.h"
#include "android-native-i18n.h"
#include <obs-module.h>
#include <graphics/graphics.h>
#include <algorithm>
#include <atomic>
#include <cstdint>

namespace {

struct FreezeFilter {
    obs_source_t *context{nullptr};
    gs_texrender_t *frozen_render{nullptr};
    uint32_t frozen_w{0};
    uint32_t frozen_h{0};
    std::atomic<bool> frozen_valid{false};
    std::atomic<bool> freeze_enabled{false};
    std::atomic<bool> capture_next{false};
    std::atomic<float> auto_unfreeze_sec{0.0f};
    float elapsed_frozen_sec{0.0f};
};

const char *freeze_name(void *) {
    return NTR("Congelar fotograma (Freeze Filter)", "Congelar quadro (Freeze Filter)", "Freeze Frame (Freeze Filter)");
}

void freeze_defaults(obs_data_t *settings) {
    obs_data_set_default_bool(settings, "freeze", true);
    obs_data_set_default_double(settings, "auto_unfreeze_sec", 0.0);
}

void freeze_update(void *data, obs_data_t *settings) {
    auto *f = static_cast<FreezeFilter *>(data);
    const bool want_freeze = obs_data_get_bool(settings, "freeze");
    f->auto_unfreeze_sec.store(std::clamp(float(obs_data_get_double(settings, "auto_unfreeze_sec")), 0.0f, 3600.0f), std::memory_order_relaxed);
    const bool was_enabled = f->freeze_enabled.exchange(want_freeze, std::memory_order_acq_rel);
    if (want_freeze && !was_enabled) {
        f->capture_next.store(true, std::memory_order_release);
        f->elapsed_frozen_sec = 0.0f;
    } else if (!want_freeze) {
        f->frozen_valid.store(false, std::memory_order_release);
        f->capture_next.store(false, std::memory_order_release);
        f->elapsed_frozen_sec = 0.0f;
    }
}

bool on_recapture_clicked(obs_properties_t *, obs_property_t *, void *data) {
    auto *f = static_cast<FreezeFilter *>(data);
    if (f) {
        f->capture_next.store(true, std::memory_order_release);
        f->elapsed_frozen_sec = 0.0f;
    }
    return false;
}

obs_properties_t *freeze_properties(void *data) {
    obs_properties_t *props = obs_properties_create();
    obs_properties_add_bool(props, "freeze", "Congelar fotograma actual");
    obs_property_t *dur = obs_properties_add_float_slider(
        props, "auto_unfreeze_sec", "Auto-descongelar (0 = manual)", 0.0, 60.0, 0.5);
    obs_property_float_set_suffix(dur, " s");
    obs_properties_add_button2(props, "recapture", "Capturar nuevo fotograma", on_recapture_clicked, data);
    return props;
}

void *freeze_create(obs_data_t *settings, obs_source_t *source) {
    auto *f = new FreezeFilter();
    f->context = source;
    freeze_update(f, settings);
    return f;
}

void freeze_destroy(void *data) {
    auto *f = static_cast<FreezeFilter *>(data);
    if (!f) return;
    if (f->frozen_render) {
        obs_enter_graphics();
        gs_texrender_destroy(f->frozen_render);
        obs_leave_graphics();
        f->frozen_render = nullptr;
    }
    delete f;
}

void freeze_tick(void *data, float seconds) {
    auto *f = static_cast<FreezeFilter *>(data);
    const float auto_sec = f ? f->auto_unfreeze_sec.load(std::memory_order_relaxed) : 0.0f;
    if (!f || !f->freeze_enabled.load(std::memory_order_acquire) || auto_sec <= 0.0f || !f->frozen_valid.load(std::memory_order_acquire)) return;
    f->elapsed_frozen_sec += seconds;
    if (f->elapsed_frozen_sec >= auto_sec) {
        f->freeze_enabled.store(false, std::memory_order_release);
        f->frozen_valid.store(false, std::memory_order_release);
        f->elapsed_frozen_sec = 0.0f;
        obs_data_t *s = obs_source_get_settings(f->context);
        if (s) {
            obs_data_set_bool(s, "freeze", false);
            obs_data_release(s);
        }
    }
}

void freeze_render(void *data, gs_effect_t *effect) {
    auto *f = static_cast<FreezeFilter *>(data);
    if (!f || !f->context) return;

    obs_source_t *target = obs_filter_get_target(f->context);
    if (!target) {
        obs_source_skip_video_filter(f->context);
        return;
    }

    if (!f->freeze_enabled.load(std::memory_order_acquire)) {
        if (f->frozen_render) {
            gs_texrender_destroy(f->frozen_render);
            f->frozen_render = nullptr;
            f->frozen_w = 0;
            f->frozen_h = 0;
            f->frozen_valid.store(false, std::memory_order_release);
        }
        obs_source_skip_video_filter(f->context);
        return;
    }

    const uint32_t w = obs_source_get_base_width(target);
    const uint32_t h = obs_source_get_base_height(target);
    if (w == 0 || h == 0) {
        obs_source_skip_video_filter(f->context);
        return;
    }

    if (f->capture_next.load(std::memory_order_acquire) || !f->frozen_valid.load(std::memory_order_acquire) || f->frozen_w != w || f->frozen_h != h) {
        if (!f->frozen_render) {
            f->frozen_render = gs_texrender_create(GS_RGBA, GS_ZS_NONE);
        }
        if (f->frozen_render) {
            gs_texrender_reset(f->frozen_render);
            if (gs_texrender_begin(f->frozen_render, w, h)) {
                struct vec4 clear_color;
                vec4_zero(&clear_color);
                gs_clear(GS_CLEAR_COLOR, &clear_color, 0.0f, 0);
                gs_ortho(0.0f, float(w), 0.0f, float(h), -100.0f, 100.0f);
                obs_source_video_render(target);
                gs_texrender_end(f->frozen_render);
                f->frozen_w = w;
                f->frozen_h = h;
                f->frozen_valid.store(true, std::memory_order_release);
                f->capture_next.store(false, std::memory_order_release);
            }
        }
    }

    gs_texture_t *tex = f->frozen_render ? gs_texrender_get_texture(f->frozen_render) : nullptr;
    if (!f->frozen_valid.load(std::memory_order_acquire) || !tex) {
        obs_source_skip_video_filter(f->context);
        return;
    }

    gs_effect_t *draw_effect = effect ? effect : obs_get_base_effect(OBS_EFFECT_DEFAULT);
    gs_eparam_t *image = gs_effect_get_param_by_name(draw_effect, "image");
    gs_effect_set_texture(image, tex);
    while (gs_effect_loop(draw_effect, "Draw")) {
        gs_draw_sprite(tex, 0, f->frozen_w, f->frozen_h);
    }
}

} // namespace

void android_freeze_filter_register() {
    obs_source_info info{};
    info.id = "android_freeze_filter";
    info.type = OBS_SOURCE_TYPE_FILTER;
    info.output_flags = OBS_SOURCE_VIDEO;
    info.get_name = freeze_name;
    info.create = freeze_create;
    info.destroy = freeze_destroy;
    info.update = freeze_update;
    info.get_defaults = freeze_defaults;
    info.get_properties = freeze_properties;
    info.video_tick = freeze_tick;
    info.video_render = freeze_render;
    obs_register_source(&info);
}
