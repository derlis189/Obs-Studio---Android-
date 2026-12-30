// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-audio-monitor.h"
#include "android-native-i18n.h"
#include "audio-buffer-policy.h"
#include "android-audio-simd.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs-module.h>
#include <util/platform.h>
#include <aaudio/AAudio.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>
#include <cstdio>
#include <jni.h>
#include <string>

namespace {
std::mutex devices_lock;
std::vector<std::pair<int, std::string>> devices;
std::atomic<uint64_t> monitor_callbacks{0}, monitor_starved_frames{0}, monitor_dropped_frames{0}, monitor_reopens{0};
std::atomic<uint64_t> monitor_peak_callback_ns{0};
std::atomic<int> monitor_driver_xruns{0};

constexpr uint32_t kRingFrames = monitor_ring_frames; // power of 2 (~170ms at 48kHz)
constexpr uint64_t kIdleNs = 250000000ULL;


struct AudioMonitorFilter {
    obs_source_t *context{nullptr};
    AAudioStream *stream{nullptr};
    int32_t stream_rate{48000};
    int32_t hw_rate{48000};
    std::atomic<int> requested_device{0};
    int open_device{0};
    std::atomic<uint64_t> last_audio{0};
    std::atomic<uint64_t> retry_at{0};
    std::atomic<bool> enabled{true};
    std::atomic<float> gain{1.0f};
    std::atomic<bool> stream_open{false};
    std::atomic<int32_t> open_rate{0};
    std::atomic<int32_t> desired_rate{48000};
    std::atomic<bool> disconnected{false};
    std::atomic<bool> stop_worker{false};
    std::atomic<bool> worker_kick_pending{false};
    std::mutex ctrl_mutex;
    std::condition_variable ctrl_cv;
    std::thread worker;
#ifdef OBS_RUST_CORE
    ObsRustAudioBufPolicy buffer_policy{};
    ObsRustResamplerState resampler{};
#else
    AudioBufferPolicy buffer_policy;
#endif
    uint64_t last_health_ns{};
    int applied_buffer_frames{};

    // SPSC lock-free ring buffer (interleaved stereo float32)
    // Invariant: write_pos is strictly owned by OBS audio thread (monitor_filter_audio);
    // read_pos is owned by AAudio callback while stream is running, and synced to write_pos
    // by worker_loop only while stream is stopped.
    float ring[kRingFrames * 2]{};
    std::atomic<uint32_t> write_pos{0};
    std::atomic<uint32_t> read_pos{0};

    void start_worker() {
        stop_worker.store(false, std::memory_order_release);
        worker = std::thread([this]() { worker_loop(); });
    }

    void stop_and_join_worker() {
        stop_worker.store(true, std::memory_order_release);
        {
            std::lock_guard<std::mutex> lock(ctrl_mutex);
            worker_kick_pending.store(true, std::memory_order_release);
        }
        ctrl_cv.notify_all();
        if (worker.joinable()) worker.join();
    }

    void kick_worker() {
        if (!worker_kick_pending.exchange(true, std::memory_order_acq_rel)) {
            ctrl_cv.notify_one();
        }
    }

    static aaudio_data_callback_result_t on_audio_data(
        AAudioStream *, void *user_data, void *audio_data, int32_t num_frames) {
        auto *self = static_cast<AudioMonitorFilter *>(user_data);
        auto *out = static_cast<float *>(audio_data);
        if (!self || !out || num_frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
        const uint64_t started = os_gettime_ns();

        const uint32_t w = self->write_pos.load(std::memory_order_acquire);
        uint32_t r = self->read_pos.load(std::memory_order_relaxed);
        const uint32_t avail = w - r;
        const uint32_t want = uint32_t(num_frames);
        const float g = self->enabled.load(std::memory_order_relaxed)
                            ? self->gain.load(std::memory_order_relaxed)
                            : 0.0f;

        uint32_t consumed = 0;
        uint32_t produced = 0;
#ifdef OBS_RUST_CORE
        if (self->hw_rate > 0 && self->stream_rate > 0 && self->hw_rate != self->stream_rate) {
            constexpr uint32_t kScratchFrames = 512;
            float scratch[kScratchFrames * 2];
            uint32_t remaining_out = want;
            uint32_t cur_r = r;
            uint32_t rem_avail = avail;
            while (remaining_out > 0 && rem_avail > 0) {
                // Estimate needed input frames (+2 headroom for interpolation)
                uint32_t est_in = uint32_t((uint64_t(remaining_out) * uint64_t(self->stream_rate)) /
                                           uint64_t(self->hw_rate)) + 2u;
                uint32_t chunk_in = std::min(rem_avail, std::min(est_in, kScratchFrames));
                if (chunk_in == 0) break;
                android_monitor_read(self->ring, scratch, cur_r, chunk_in, 1.0f);
                uint32_t in_consumed = 0;
                const uint32_t wrote = obs_rust_resample_stereo_linear(
                    scratch, chunk_in, uint32_t(self->stream_rate),
                    out + produced * 2, remaining_out, uint32_t(self->hw_rate),
                    &self->resampler, g, &in_consumed);
                cur_r += in_consumed;
                consumed += in_consumed;
                rem_avail -= in_consumed;
                produced += wrote;
                remaining_out -= wrote;
                if (wrote == 0 && in_consumed == 0) break;
            }
        } else {
            const uint32_t to_read = std::min(avail, want);
            android_monitor_read(self->ring, out, r, to_read, g);
            consumed = to_read;
            produced = to_read;
        }
#else
        const uint32_t to_read = std::min(avail, want);
        android_monitor_read(self->ring, out, r, to_read, g);
        consumed = to_read;
        produced = to_read;
#endif
        if (produced < want) {
            std::memset(out + produced * 2, 0, size_t(want - produced) * 2 * sizeof(float));
            monitor_starved_frames.fetch_add(want - produced, std::memory_order_relaxed);
            // The source stopped providing PCM. Wake the owner once to close
            // its stream, never stop or close AAudio on the callback thread.
            if (started > self->last_audio.load(std::memory_order_relaxed) + kIdleNs &&
                self->stream_open.load(std::memory_order_acquire)) self->kick_worker();
        }
        self->read_pos.store(r + consumed, std::memory_order_release);
        monitor_callbacks.fetch_add(1, std::memory_order_relaxed);
        uint64_t duration = os_gettime_ns() - started;
        uint64_t peak = monitor_peak_callback_ns.load(std::memory_order_relaxed);
        while (duration > peak && !monitor_peak_callback_ns.compare_exchange_weak(peak, duration, std::memory_order_relaxed)) { }
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void on_error(AAudioStream *, void *data, aaudio_result_t) {
        auto *self = static_cast<AudioMonitorFilter *>(data);
        if (!self) return;
        self->disconnected.store(true, std::memory_order_release);
        self->kick_worker();
    }

    void update_health_on_worker() {
        if (!stream) return;
        const uint64_t now = os_gettime_ns();
        if (now - last_health_ns < 1000000000ULL) return;
        last_health_ns = now;
        const int xruns = AAudioStream_getXRunCount(stream);
        if (xruns >= 0 && xruns > buffer_policy.previous_xruns)
            monitor_driver_xruns.fetch_add(xruns - buffer_policy.previous_xruns, std::memory_order_relaxed);
#ifdef OBS_RUST_CORE
        const int desired = obs_rust_audio_buf_update(&buffer_policy, xruns, now);
#else
        const int desired = buffer_policy.update(xruns, now);
#endif
        if (desired != applied_buffer_frames) {
            const int applied = AAudioStream_setBufferSizeInFrames(stream, desired);
            if (applied >= 0) applied_buffer_frames = applied;
        }
    }

    void close_stream_on_worker() {
        stream_open.store(false, std::memory_order_release);
        open_rate.store(0, std::memory_order_relaxed);
        if (stream) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
            stream = nullptr;
        }
        // Catch up read_pos while AAudio callback is stopped so reopen starts fresh without touching write_pos.
        read_pos.store(write_pos.load(std::memory_order_acquire), std::memory_order_release);
    }

    bool open_stream_on_worker(int32_t sample_rate, int device) {
        close_stream_on_worker();
        AAudioStreamBuilder *builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return false;
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        if (device) AAudioStreamBuilder_setDeviceId(builder, device);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(builder, 2);
        AAudioStreamBuilder_setSampleRate(builder, sample_rate);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setAllowedCapturePolicy(builder, AAUDIO_ALLOW_CAPTURE_BY_NONE);
        AAudioStreamBuilder_setDataCallback(builder, on_audio_data, this);
        AAudioStreamBuilder_setErrorCallback(builder, on_error, this);

        AAudioStream *s = nullptr;
        aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &s);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK || !s) {
            blog(LOG_WARNING, "[android-audio-monitor] AAudio openStream failed: %d", int(res));
            return false;
        }
        const int32_t actual_rate = AAudioStream_getSampleRate(s);
        if (actual_rate <= 0 || (device && AAudioStream_getDeviceId(s) != device)) {
            AAudioStream_close(s);
            return false;
        }
#ifndef OBS_RUST_CORE
        if (actual_rate != sample_rate) {
            AAudioStream_close(s);
            return false;
        }
#endif
        read_pos.store(write_pos.load(std::memory_order_acquire), std::memory_order_release);
        disconnected.store(false, std::memory_order_release);
        stream_rate = sample_rate;
#ifdef OBS_RUST_CORE
        resampler = {};
        hw_rate = actual_rate;
        obs_rust_audio_buf_reset(&buffer_policy, AAudioStream_getFramesPerBurst(s),
                                 AAudioStream_getBufferCapacityInFrames(s),
                                 AAudioStream_getXRunCount(s), os_gettime_ns());
#else
        hw_rate = sample_rate;
        buffer_policy.reset(AAudioStream_getFramesPerBurst(s), AAudioStream_getBufferCapacityInFrames(s),
                            AAudioStream_getXRunCount(s), os_gettime_ns());
#endif
        applied_buffer_frames = AAudioStream_setBufferSizeInFrames(s, buffer_policy.target);
        last_health_ns = os_gettime_ns();
        res = AAudioStream_requestStart(s);
        if (res != AAUDIO_OK) {
            blog(LOG_WARNING, "[android-audio-monitor] AAudio requestStart failed: %d", int(res));
            stream_rate = 0;
            hw_rate = 0;
            AAudioStream_close(s);
            return false;
        }
        stream = s;
        open_device = device;
        open_rate.store(sample_rate, std::memory_order_relaxed);
        stream_open.store(true, std::memory_order_release);
        monitor_reopens.fetch_add(1, std::memory_order_relaxed);
        blog(LOG_INFO, "[android-audio-monitor] AAudio in=%d Hz hw=%d Hz, performance=%d, burst=%d, buffer=%d, capacity=%d",
             sample_rate, hw_rate, int(AAudioStream_getPerformanceMode(s)), buffer_policy.burst,
             applied_buffer_frames, buffer_policy.capacity);
        return true;
    }

    void worker_loop() {
        while (!stop_worker.load(std::memory_order_acquire)) {
            worker_kick_pending.store(false, std::memory_order_release);
            const uint64_t now = os_gettime_ns();
            const auto recent = last_audio.load();
            const bool want_open = enabled.load() && recent && now < recent + kIdleNs;
            const int device = requested_device.load();
            const int32_t rate = desired_rate.load(std::memory_order_relaxed);
            const bool is_disc = disconnected.load(std::memory_order_acquire);

            int wait_ms = 500;
            if (!want_open) {
                if (stream) close_stream_on_worker();
                wait_ms = 0;
            } else if (!stream || stream_rate != rate || is_disc || open_device != device) {
                if (is_disc) {
                    close_stream_on_worker();
                    std::unique_lock<std::mutex> lock(ctrl_mutex);
                    ctrl_cv.wait_for(lock, std::chrono::milliseconds(60), [&]() {
                        return stop_worker.load(std::memory_order_acquire) || !enabled.load(std::memory_order_acquire);
                    });
                    if (stop_worker.load(std::memory_order_acquire) || !enabled.load(std::memory_order_acquire))
                        continue;
                }
                if (!open_stream_on_worker(rate, device)) {
                    retry_at.store(os_gettime_ns() + 3000000000ULL);
                    wait_ms = 0;
                } else {
                    wait_ms = 1000;
                }
            } else {
                update_health_on_worker();
                wait_ms = 1000;
            }

            std::unique_lock<std::mutex> lock(ctrl_mutex);
            auto awake = [&]() {
                return stop_worker.load(std::memory_order_acquire) ||
                       worker_kick_pending.load(std::memory_order_acquire);
            };
            if (wait_ms) ctrl_cv.wait_for(lock, std::chrono::milliseconds(wait_ms), awake);
            else ctrl_cv.wait(lock, awake);
        }
        close_stream_on_worker();
    }
};

const char *monitor_name(void *) {
    return NTR("Monitor de Audio (Auriculares AAudio)", "Monitor de Áudio (Fones AAudio)", "Audio Monitor (AAudio Headphones)");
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
    {
        std::lock_guard<std::mutex> lock(f->ctrl_mutex);
        f->enabled.store(en, std::memory_order_release);
        f->requested_device.store(int(obs_data_get_int(settings, "monitor_device")));
        f->retry_at.store(0);
        f->worker_kick_pending.store(true, std::memory_order_release);
    }
    f->ctrl_cv.notify_one();
}

obs_properties_t *monitor_properties(void *) {
    obs_properties_t *props = obs_properties_create();
    obs_properties_add_bool(props, "monitor_enabled", "Activar monitorización (AAudio)");
    auto *outputs = obs_properties_add_list(props, "monitor_device", "Salida de esta fuente",
                                           OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
    obs_property_list_add_int(outputs, "Predeterminada del sistema", 0);
    {
        std::lock_guard<std::mutex> lock(devices_lock);
        for (const auto &d : devices) obs_property_list_add_int(outputs,d.second.c_str(),d.first);
    }
    obs_property_t *vol = obs_properties_add_float_slider(
        props, "monitor_volume", "Volumen de monitorización", 0.0, 200.0, 1.0);
    obs_property_float_set_suffix(vol, " %");
    return props;
}

void *monitor_create(obs_data_t *settings, obs_source_t *source) {
    auto *f = new AudioMonitorFilter();
    f->context = source;
    f->start_worker();
    monitor_update(f, settings);
    return f;
}

void monitor_destroy(void *data) {
    auto *f = static_cast<AudioMonitorFilter *>(data);
    if (!f) return;
    f->stop_and_join_worker();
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
    f->desired_rate.store(rate, std::memory_order_relaxed);
    auto now = os_gettime_ns();
    f->last_audio.store(now);
    if (!f->stream_open.load(std::memory_order_acquire) ||
        f->open_rate.load(std::memory_order_relaxed) != rate ||
        f->disconnected.load(std::memory_order_acquire)) {
        if (now >= f->retry_at.load()) f->kick_worker();
        return audio;
    }

    uint32_t w = f->write_pos.load(std::memory_order_relaxed);
    const uint32_t r = f->read_pos.load(std::memory_order_acquire);
    const uint32_t free_frames = kRingFrames - (w - r);
    const uint32_t to_write = std::min<uint32_t>(audio->frames, free_frames);
    monitor_dropped_frames.fetch_add(audio->frames - to_write, std::memory_order_relaxed);
    android_monitor_write(f->ring, ch0, ch1, w, to_write);
    f->write_pos.store(w + to_write, std::memory_order_release);
    return audio;
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_monitorDevices(JNIEnv *env, jclass, jintArray ids, jobjectArray labels) {
    std::vector<std::pair<int, std::string>> next;
    for (int i=0; i<env->GetArrayLength(ids); ++i) {
        jint id;
        env->GetIntArrayRegion(ids,i,1,&id);
        auto label = (jstring)env->GetObjectArrayElement(labels,i);
        auto chars = env->GetStringUTFChars(label,nullptr);
        next.emplace_back(id,chars);
        env->ReleaseStringUTFChars(label,chars);
        env->DeleteLocalRef(label);
    }
    std::lock_guard<std::mutex> lock(devices_lock);
    devices.swap(next);
}

extern "C" __attribute__((visibility("default"))) bool obs_android_audio_monitor_stats(char *out, size_t cap) {
    if (!out || !cap) return false;
    const int count = std::snprintf(out, cap,
        "{\"callbacks\":%llu,\"starved_frames\":%llu,\"dropped_frames\":%llu,\"driver_xruns\":%d,\"stream_opens\":%llu,\"peak_callback_ns\":%llu}",
        (unsigned long long)monitor_callbacks.load(), (unsigned long long)monitor_starved_frames.load(),
        (unsigned long long)monitor_dropped_frames.load(), monitor_driver_xruns.load(),
        (unsigned long long)monitor_reopens.load(), (unsigned long long)monitor_peak_callback_ns.load());
    return count >= 0 && size_t(count) < cap;
}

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
