// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-audio-monitor.h"
#include <obs-module.h>
#include <aaudio/AAudio.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <vector>

namespace {

constexpr uint32_t kRingFrames = 8192; // power of 2 (~170ms at 48kHz)
constexpr uint32_t kRingMask = kRingFrames - 1;

struct AudioMonitorFilter {
    obs_source_t *context{nullptr};
    std::mutex stream_mutex;
    AAudioStream *stream{nullptr};
    int32_t stream_rate{48000};
    std::atomic<bool> enabled{true};
    std::atomic<float> gain{1.0f};
    std::atomic<bool> stream_open{false};

    // SPSC lock-free ring buffer (interleaved stereo float32)
    float ring[kRingFrames * 2]{};
    std::atomic<uint32_t> write_pos{0};
    std::atomic<uint32_t> read_pos{0};

    static aaudio_data_callback_result_t on_audio_data(
        AAudioStream *, void *user_data, void *audio_data, int32_t num_frames) {
        auto *self = static_cast<AudioMonitorFilter *>(user_data);
        auto *out = static_cast<float *>(audio_data);
        if (!self || !out || num_frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;

        const uint32_t w = self->write_pos.load(std::memory_order_acquire);
        uint32_t r = self->read_pos.load(std::memory_order_relaxed);
        const uint32_t avail = w - r;
        const uint32_t want = uint32_t(num_frames);
        const uint32_t to_read = std::min(avail, want);
        const float g = self->enabled.load(std::memory_order_relaxed)
                            ? self->gain.load(std::memory_order_relaxed)
                            : 0.0f;

        for (uint32_t i = 0; i < to_read; ++i) {
            const uint32_t idx = ((r + i) & kRingMask) * 2;
            out[i * 2] = std::clamp(self->ring[idx] * g, -1.0f, 1.0f);
            out[i * 2 + 1] = std::clamp(self->ring[idx + 1] * g, -1.0f, 1.0f);
        }
        if (to_read < want) {
            std::memset(out + to_read * 2, 0, size_t(want - to_read) * 2 * sizeof(float));
        }
        self->read_pos.store(r + to_read, std::memory_order_release);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    void close_stream() {
        std::lock_guard<std::mutex> lock(stream_mutex);
        if (stream) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
            stream = nullptr;
        }
        stream_open.store(false, std::memory_order_release);
        write_pos.store(0, std::memory_order_relaxed);
        read_pos.store(0, std::memory_order_relaxed);
    }

    bool ensure_stream(int32_t sample_rate) {
        if (stream_open.load(std::memory_order_acquire) && stream_rate == sample_rate) {
            return true;
        }
        std::lock_guard<std::mutex> lock(stream_mutex);
        if (stream && stream_rate == sample_rate) {
            return true;
        }
        if (stream) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
            stream = nullptr;
            stream_open.store(false, std::memory_order_release);
        }
        AAudioStreamBuilder *builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return false;
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(builder, 2);
        AAudioStreamBuilder_setSampleRate(builder, sample_rate);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setDataCallback(builder, on_audio_data, this);

        AAudioStream *s = nullptr;
        aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &s);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK || !s) {
            blog(LOG_WARNING, "[android-audio-monitor] AAudio openStream failed: %d", int(res));
            return false;
        }
        res = AAudioStream_requestStart(s);
        if (res != AAUDIO_OK) {
            blog(LOG_WARNING, "[android-audio-monitor] AAudio requestStart failed: %d", int(res));
            AAudioStream_close(s);
            return false;
        }
        stream = s;
        stream_rate = sample_rate;
        write_pos.store(0, std::memory_order_relaxed);
        read_pos.store(0, std::memory_order_relaxed);
        stream_open.store(true, std::memory_order_release);
        blog(LOG_INFO, "[android-audio-monitor] AAudio low-latency monitor active (%d Hz stereo)", sample_rate);
        return true;
    }
};

const char *monitor_name(void *) {
    return "Monitor de Audio (Auriculares AAudio)";
}

void monitor_defaults(obs_data_t *settings) {
    obs_data_set_default_bool(settings, "monitor_enabled", true);
    obs_data_set_default_double(settings, "monitor_volume", 100.0);
}

void monitor_update(void *data, obs_data_t *settings) {
    auto *f = static_cast<AudioMonitorFilter *>(data);
    const bool en = obs_data_get_bool(settings, "monitor_enabled");
    const float vol_pct = std::clamp(float(obs_data_get_double(settings, "monitor_volume")), 0.0f, 200.0f);
    f->gain.store(vol_pct / 100.0f, std::memory_order_relaxed);
    f->enabled.store(en, std::memory_order_release);
    if (!en) {
        f->close_stream();
    }
}

obs_properties_t *monitor_properties(void *) {
    obs_properties_t *props = obs_properties_create();
    obs_properties_add_bool(props, "monitor_enabled", "Activar monitorización por auriculares (AAudio)");
    obs_property_t *vol = obs_properties_add_float_slider(
        props, "monitor_volume", "Volumen de monitorización", 0.0, 200.0, 1.0);
    obs_property_float_set_suffix(vol, " %");
    return props;
}

void *monitor_create(obs_data_t *settings, obs_source_t *source) {
    auto *f = new AudioMonitorFilter();
    f->context = source;
    monitor_update(f, settings);
    return f;
}

void monitor_destroy(void *data) {
    auto *f = static_cast<AudioMonitorFilter *>(data);
    if (!f) return;
    f->close_stream();
    delete f;
}

struct obs_audio_data *monitor_filter_audio(void *data, struct obs_audio_data *audio) {
    auto *f = static_cast<AudioMonitorFilter *>(data);
    if (!f || !audio || !audio->frames || !f->enabled.load(std::memory_order_acquire)) {
        return audio;
    }
    const auto *ch0 = reinterpret_cast<const float *>(audio->data[0]);
    if (!ch0) return audio;
    const auto *ch1 = audio->data[1] ? reinterpret_cast<const float *>(audio->data[1]) : ch0;

    int32_t rate = 48000;
    if (const audio_t *ao = obs_get_audio()) {
        const uint32_t sr = audio_output_get_sample_rate(ao);
        if (sr >= 8000 && sr <= 96000) rate = int32_t(sr);
    }
    if (!f->ensure_stream(rate)) return audio;

    uint32_t w = f->write_pos.load(std::memory_order_relaxed);
    const uint32_t r = f->read_pos.load(std::memory_order_acquire);
    const uint32_t free_frames = kRingFrames - (w - r);
    const uint32_t to_write = std::min<uint32_t>(audio->frames, free_frames);
    for (uint32_t i = 0; i < to_write; ++i) {
        const uint32_t idx = ((w + i) & kRingMask) * 2;
        f->ring[idx] = ch0[i];
        f->ring[idx + 1] = ch1[i];
    }
    f->write_pos.store(w + to_write, std::memory_order_release);
    return audio;
}

} // namespace

void android_audio_monitor_register() {
    obs_source_info info{};
    info.id = "android_audio_monitor_filter";
    info.type = OBS_SOURCE_TYPE_FILTER;
    info.output_flags = OBS_SOURCE_AUDIO;
    info.get_name = monitor_name;
    info.create = monitor_create;
    info.destroy = monitor_destroy;
    info.update = monitor_update;
    info.get_defaults = monitor_defaults;
    info.get_properties = monitor_properties;
    info.filter_audio = monitor_filter_audio;
    obs_register_source(&info);
}
