// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-vocal-filter.h"
#include "android-native-i18n.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif

#include <obs.h>
#include <algorithm>
#include <atomic>

namespace {

struct VocalChainFilter {
    obs_source_t *context = nullptr;
    std::atomic<bool> enable_hpf{true};
    std::atomic<float> gate_db{-42.0f};
    std::atomic<float> comp_thresh_db{-18.0f};
    std::atomic<float> comp_ratio{3.0f};
    std::atomic<float> makeup_db{3.0f};
    uint32_t sample_rate = 48000;
#ifdef OBS_RUST_CORE
    ObsRustVocalChainState state{};
#endif
};

const char *vocal_name(void *) {
    return NTR("Voz Pro (Rust NEON)", "Voz Pro (Rust NEON)", "Pro Voice (Rust NEON)");
}

void vocal_defaults(obs_data_t *settings) {
    obs_data_set_default_bool(settings, "enable_hpf", true);
    obs_data_set_default_double(settings, "gate_db", -42.0);
    obs_data_set_default_double(settings, "comp_thresh_db", -18.0);
    obs_data_set_default_double(settings, "comp_ratio", 3.0);
    obs_data_set_default_double(settings, "makeup_db", 3.0);
}

void vocal_update(void *data, obs_data_t *settings) {
    auto *f = static_cast<VocalChainFilter *>(data);
    if (!f) return;
    f->enable_hpf.store(obs_data_get_bool(settings, "enable_hpf"), std::memory_order_relaxed);
    f->gate_db.store(std::clamp(float(obs_data_get_double(settings, "gate_db")), -60.0f, -6.0f),
                     std::memory_order_relaxed);
    f->comp_thresh_db.store(
        std::clamp(float(obs_data_get_double(settings, "comp_thresh_db")), -40.0f, -2.0f),
        std::memory_order_relaxed);
    f->comp_ratio.store(std::clamp(float(obs_data_get_double(settings, "comp_ratio")), 1.0f, 8.0f),
                        std::memory_order_relaxed);
    f->makeup_db.store(std::clamp(float(obs_data_get_double(settings, "makeup_db")), -6.0f, 12.0f),
                       std::memory_order_relaxed);
}

void *vocal_create(obs_data_t *settings, obs_source_t *context) {
    auto *f = new VocalChainFilter();
    f->context = context;
    audio_t *aud = obs_get_audio();
    f->sample_rate = aud ? audio_output_get_sample_rate(aud) : 48000u;
#ifdef OBS_RUST_CORE
    obs_rust_vocal_chain_init(&f->state, f->sample_rate);
#endif
    vocal_update(f, settings);
    return f;
}

void vocal_destroy(void *data) {
    delete static_cast<VocalChainFilter *>(data);
}

obs_properties_t *vocal_properties(void *) {
    obs_properties_t *p = obs_properties_create();
    obs_properties_add_bool(p, "enable_hpf", "Filtro pasa-altos 80 Hz (quita vibración/viento)");
    obs_property_t *g = obs_properties_add_float_slider(
        p, "gate_db", "Puerta de ruido (umbral)", -60.0, -10.0, 1.0);
    obs_property_float_set_suffix(g, " dB");
    obs_property_t *ct = obs_properties_add_float_slider(
        p, "comp_thresh_db", "Compresor vocal (umbral)", -36.0, -4.0, 1.0);
    obs_property_float_set_suffix(ct, " dB");
    obs_property_t *cr = obs_properties_add_float_slider(
        p, "comp_ratio", "Compresión (ratio)", 1.0, 8.0, 0.25);
    obs_property_float_set_suffix(cr, ":1");
    obs_property_t *mk = obs_properties_add_float_slider(
        p, "makeup_db", "Ganancia vocal (makeup)", 0.0, 12.0, 0.5);
    obs_property_float_set_suffix(mk, " dB");
    return p;
}

struct obs_audio_data *vocal_filter_audio(void *data, struct obs_audio_data *audio) {
    auto *f = static_cast<VocalChainFilter *>(data);
    if (!f || !audio || !audio->frames || !audio->data[0]) return audio;
#ifdef OBS_RUST_CORE
    auto *left = reinterpret_cast<float *>(audio->data[0]);
    auto *right = audio->data[1] ? reinterpret_cast<float *>(audio->data[1]) : nullptr;
    obs_rust_vocal_chain_process(
        &f->state,
        left,
        right,
        audio->frames,
        f->enable_hpf.load(std::memory_order_relaxed),
        f->gate_db.load(std::memory_order_relaxed),
        f->comp_thresh_db.load(std::memory_order_relaxed),
        f->comp_ratio.load(std::memory_order_relaxed),
        f->makeup_db.load(std::memory_order_relaxed));
#endif
    return audio;
}

} // namespace

void android_vocal_filter_register() {
    obs_source_info info{};
    info.id = "android_vocal_chain";
    info.type = OBS_SOURCE_TYPE_FILTER;
    info.output_flags = OBS_SOURCE_AUDIO;
    info.get_name = vocal_name;
    info.create = vocal_create;
    info.destroy = vocal_destroy;
    info.update = vocal_update;
    info.get_defaults = vocal_defaults;
    info.get_properties = vocal_properties;
    info.filter_audio = vocal_filter_audio;
    obs_register_source(&info);
}
