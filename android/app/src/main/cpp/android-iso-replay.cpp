// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-iso-replay.h"
#include "android-ffmpeg-output.h"
#include "android-session-gate.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs.h>
#include <util/platform.h>
#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <nlohmann/json.hpp>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" void obs_android_on_recording_finished(const char *file_path);
#ifdef OBS_ANDROID_EGM_TEST
void obs_android_egm_iso_barrier();
#endif

namespace {

// Includes resources moved out of the global vectors by detached stop/export jobs.
// Separate from the producer gate: module unload must drain these jobs too.
// Process-lifetime immortal gate so static destruction order cannot race detached workers.
AndroidSessionGate &iso_operations()
{
    static auto *gate = new AndroidSessionGate;
    return *gate;
}

bool is_safe_iso_dir(const std::string &dir)
{
    if (dir.empty() || dir[0] != '/') return false;
    if (dir.find("..") != std::string::npos) return false;
    return dir.rfind("/storage/", 0) == 0 || dir.rfind("/data/", 0) == 0;
}

std::string sanitize_filename(const std::string &in)
{
    std::string out;
    out.reserve(in.size());
    for (unsigned char ch : in) {
        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
            (ch >= '0' && ch <= '9') || ch == '-' || ch == '_') {
            out.push_back(char(ch));
        } else if (ch == ' ') {
            out.push_back('_');
        }
    }
    if (out.empty()) out = "source";
    if (out.size() > 40) out.resize(40);
    return out;
}

void ensure_dir_recursive(const std::string &dir)
{
    if (dir.empty()) return;
    std::string cur;
    for (size_t i = 0; i < dir.size(); ++i) {
        cur.push_back(dir[i]);
        if (dir[i] == '/' && cur.size() > 1) {
            mkdir(cur.c_str(), 0755);
        }
    }
    mkdir(dir.c_str(), 0755);
}

std::string timestamp_str()
{
    std::time_t now = std::time(nullptr);
    std::tm tm_val{};
    localtime_r(&now, &tm_val);
    char buf[32] = {};
    std::strftime(buf, sizeof(buf), "%Y-%m-%d_%H-%M-%S", &tm_val);
    return buf;
}

// =========================================================================
// 1. ISO Multi-Source Recording Engine
// =========================================================================
struct IsoTrack {
    std::string source_name;
    std::string file_path;
    obs_view_t *view{};
    video_t *video{};
    obs_scene_t *scene{};
    obs_sceneitem_t *item{};
    std::vector<obs_sceneitem_t *> extra_items;
    obs_encoder_t *v_enc{};
    obs_encoder_t *a_enc{};
    obs_output_t *output{};
    bool active{false};
};

std::mutex g_iso_mutex;
std::vector<IsoTrack> g_iso_tracks;
obs_encoder_t *g_iso_shared_aenc = nullptr;
int64_t g_iso_start_ms = 0;
std::atomic<bool> g_iso_stopping{false};

void release_iso_track_cleanup(IsoTrack &tr, std::vector<std::string> *finished_out)
{
    if (tr.output) {
        obs_output_release(tr.output);
        tr.output = nullptr;
        if (tr.active && !tr.file_path.empty() && finished_out) {
            finished_out->push_back(tr.file_path);
        }
    }
    if (tr.v_enc) { obs_encoder_release(tr.v_enc); tr.v_enc = nullptr; }
    if (tr.a_enc) { obs_encoder_release(tr.a_enc); tr.a_enc = nullptr; }
    if (tr.item) { obs_sceneitem_release(tr.item); tr.item = nullptr; }
    for (auto *ei : tr.extra_items) {
        if (ei) obs_sceneitem_release(ei);
    }
    tr.extra_items.clear();
    if (tr.view) {
        obs_view_set_source(tr.view, 0, nullptr);
        obs_view_remove(tr.view);
        obs_view_destroy(tr.view);
        tr.view = nullptr;
        tr.video = nullptr;
    }
    if (tr.scene) { obs_scene_release(tr.scene); tr.scene = nullptr; }
    tr.active = false;
}

void release_iso_tracks_parallel(std::vector<IsoTrack> &tracks, std::vector<std::string> &finished_out)
{
    // Stop all active outputs in parallel first so we don't sleep sequentially (4 x 1.5s = 6s ANR)
    for (auto &tr : tracks) {
        if (tr.output && obs_output_active(tr.output)) {
            obs_output_stop(tr.output);
        }
    }
    for (int i = 0; i < 30; ++i) {
        bool any = false;
        for (const auto &tr : tracks) {
            if (tr.output && obs_output_active(tr.output)) { any = true; break; }
        }
        if (!any) break;
        os_sleep_ms(40);
    }
    for (auto &tr : tracks) {
        if (tr.output && obs_output_active(tr.output)) {
            obs_output_force_stop(tr.output);
        }
        release_iso_track_cleanup(tr, &finished_out);
    }
    tracks.clear();
}

void release_iso_track(IsoTrack &tr)
{
    if (tr.output && obs_output_active(tr.output)) {
        obs_output_stop(tr.output);
        for (int i = 0; i < 20 && obs_output_active(tr.output); ++i) os_sleep_ms(40);
        if (obs_output_active(tr.output)) obs_output_force_stop(tr.output);
    }
    release_iso_track_cleanup(tr, nullptr);
}

bool create_source_view(const char *source_name, int width, int height,
                        obs_view_t *&out_view, video_t *&out_video,
                        obs_scene_t *&out_scene, obs_sceneitem_t *&out_item,
                        const char *tag)
{
    obs_source_t *src = obs_get_source_by_name(source_name);
    if (!src) {
        blog(LOG_WARNING, "[%s] Source not found: '%s'", tag, source_name);
        return false;
    }

    obs_video_info main_ovi{};
    if (!obs_get_video_info(&main_ovi)) {
        obs_source_release(src);
        return false;
    }

    int w = std::clamp(width, 320, 1920) & ~1;
    int h = std::clamp(height, 180, 1080) & ~1;

    obs_video_info ovi = main_ovi;
    ovi.base_width = uint32_t(w);
    ovi.base_height = uint32_t(h);
    ovi.output_width = uint32_t(w);
    ovi.output_height = uint32_t(h);
    ovi.output_format = VIDEO_FORMAT_NV12;
    ovi.colorspace = VIDEO_CS_709;
    ovi.range = VIDEO_RANGE_PARTIAL;

    obs_view_t *view = obs_view_create();
    if (!view) {
        obs_source_release(src);
        return false;
    }
    video_t *vid = obs_view_add2(view, &ovi);
    if (!vid) {
        obs_view_destroy(view);
        obs_source_release(src);
        return false;
    }

    std::string scene_id = std::string("OBS_Android_View_") + tag + "_" + sanitize_filename(source_name);
    obs_scene_t *scene = obs_scene_create_private(scene_id.c_str());
    if (!scene) {
        obs_view_remove(view);
        obs_view_destroy(view);
        obs_source_release(src);
        return false;
    }
    obs_sceneitem_t *item = obs_scene_add(scene, src);
    obs_source_release(src);
    if (!item) {
        obs_view_remove(view);
        obs_view_destroy(view);
        obs_scene_release(scene);
        return false;
    }
    obs_sceneitem_addref(item);

    vec2 pos{0.0f, 0.0f};
    vec2 bounds{float(w), float(h)};
    obs_sceneitem_set_alignment(item, OBS_ALIGN_TOP | OBS_ALIGN_LEFT);
    obs_sceneitem_set_pos(item, &pos);
    obs_sceneitem_set_rot(item, 0.0f);
    obs_sceneitem_set_bounds_type(item, OBS_BOUNDS_SCALE_INNER);
    obs_sceneitem_set_bounds_alignment(item, OBS_ALIGN_CENTER);
    obs_sceneitem_set_bounds(item, &bounds);
    obs_view_set_source(view, 0, obs_scene_get_source(scene));

    out_view = view;
    out_video = vid;
    out_scene = scene;
    out_item = item;
    return true;
}

// =========================================================================
// 2. Instant Replay Ring Buffer Engine (Program or Single Camera/Source)
// =========================================================================
struct ReplayPacket {
    std::shared_ptr<const std::vector<uint8_t>> data;
    int64_t pts_us{};
    bool keyframe{};
    bool is_audio{};
};

struct ReplayBufferState {
    std::mutex mutex;
    obs_output_t *output{};
    int max_seconds{30};
    int width{1280};
    int height{720};
    int sample_rate{48000};
    std::vector<uint8_t> video_csd;
    std::vector<uint8_t> audio_csd;
#ifdef OBS_RUST_CORE
    ObsRustRing *rust_ring{};
    ~ReplayBufferState() {
        if (rust_ring) { obs_rust_ring_destroy(rust_ring); rust_ring = nullptr; }
    }
#else
    std::deque<ReplayPacket> packets;
    size_t total_bytes{0};
#endif
};

static std::atomic<size_t> g_max_replay_bytes{96u * 1024u * 1024u};

struct ReplayHolder {
    std::shared_ptr<ReplayBufferState> state;
};

std::mutex g_active_replay_mutex;
std::shared_ptr<ReplayBufferState> g_active_replay_state;

void replay_prune_locked(ReplayBufferState &st)
{
#ifdef OBS_RUST_CORE
    if (!st.rust_ring) return;
    const size_t max_bytes = g_max_replay_bytes.load(std::memory_order_relaxed);
    const int64_t window_us = int64_t(std::clamp(st.max_seconds, 5, 65)) * 1000000LL;
    obs_rust_ring_set_limits(st.rust_ring, max_bytes, window_us);
#else
    if (st.packets.empty()) return;
    int64_t latest_v_us = -1;
    for (auto it = st.packets.rbegin(); it != st.packets.rend(); ++it) {
        if (!it->is_audio) {
            latest_v_us = it->pts_us;
            break;
        }
    }
    if (latest_v_us < 0) return;
    const int64_t window_us = int64_t(std::clamp(st.max_seconds, 5, 65)) * 1000000LL;
    const int64_t cutoff_us = latest_v_us - window_us;

    size_t keep_from = 0;
    for (size_t i = 0; i < st.packets.size(); ++i) {
        const auto &p = st.packets[i];
        if (!p.is_audio && p.keyframe && p.pts_us <= cutoff_us) {
            keep_from = i;
        }
    }
    if (keep_from > 0) {
        for (size_t i = 0; i < keep_from; ++i) {
            if (st.packets[i].data) {
                const size_t sz = st.packets[i].data->size();
                st.total_bytes = (st.total_bytes >= sz) ? (st.total_bytes - sz) : 0;
            }
        }
        st.packets.erase(st.packets.begin(), st.packets.begin() + keep_from);
    }
    // Dynamic RAM-scaled safety caps on both packet count and total payload bytes (32..256 MiB)
    const size_t max_bytes = g_max_replay_bytes.load(std::memory_order_relaxed);
    while (st.packets.size() > 36000 || (st.total_bytes > max_bytes && st.packets.size() > 1)) {
        if (st.packets.front().data) {
            const size_t sz = st.packets.front().data->size();
            st.total_bytes = (st.total_bytes >= sz) ? (st.total_bytes - sz) : 0;
        }
        st.packets.pop_front();
    }
#endif
}

void replay_encoded_packet(void *data, struct encoder_packet *pkt)
{
    auto *holder = static_cast<ReplayHolder *>(data);
    if (!holder || !holder->state || !pkt || !pkt->data || !pkt->size) return;
    ReplayBufferState *st = holder->state.get();

    const bool is_audio = (pkt->type == OBS_ENCODER_AUDIO);
    int64_t pts_us = 0;
    if (pkt->timebase_den > 0) {
        pts_us = int64_t((double(pkt->pts) * double(pkt->timebase_num) / double(pkt->timebase_den)) * 1000000.0);
    } else {
        pts_us = pkt->dts_usec;
    }

#ifndef OBS_RUST_CORE
    auto payload = std::make_shared<std::vector<uint8_t>>(pkt->data, pkt->data + pkt->size);
#endif

    std::lock_guard<std::mutex> lock(st->mutex);
    if (!is_audio && st->video_csd.empty()) {
        obs_encoder_t *ve = obs_output_get_video_encoder(st->output);
        uint8_t *ex = nullptr;
        size_t ex_sz = 0;
        if (ve && obs_encoder_get_extra_data(ve, &ex, &ex_sz) && ex && ex_sz > 0) {
            st->video_csd.assign(ex, ex + ex_sz);
            st->width = int(obs_encoder_get_width(ve));
            st->height = int(obs_encoder_get_height(ve));
        }
    }
    if (is_audio && st->audio_csd.empty()) {
        obs_encoder_t *ae = obs_output_get_audio_encoder(st->output, 0);
        uint8_t *ex = nullptr;
        size_t ex_sz = 0;
        if (ae && obs_encoder_get_extra_data(ae, &ex, &ex_sz) && ex && ex_sz > 0) {
            st->audio_csd.assign(ex, ex + ex_sz);
            uint32_t sr = obs_encoder_get_sample_rate(ae);
            if (sr > 0) st->sample_rate = int(sr);
        }
    }

#ifdef OBS_RUST_CORE
    if (!st->rust_ring) {
        const size_t max_bytes = g_max_replay_bytes.load(std::memory_order_relaxed);
        const int64_t window_us = int64_t(std::clamp(st->max_seconds, 5, 65)) * 1000000LL;
        st->rust_ring = obs_rust_ring_create(max_bytes, 36000, window_us);
    }
    if (st->rust_ring) {
        obs_rust_ring_push(st->rust_ring, pkt->data, pkt->size,
                           pts_us, pts_us, 1, 1000000, 0, is_audio, !is_audio && pkt->keyframe);
    }
#else
    ReplayPacket rp;
    const size_t payload_sz = payload ? payload->size() : 0;
    rp.data = std::move(payload);
    rp.pts_us = pts_us;
    rp.keyframe = !is_audio && pkt->keyframe;
    rp.is_audio = is_audio;
    st->total_bytes += payload_sz;
    st->packets.push_back(std::move(rp));
    replay_prune_locked(*st);
#endif
}

#ifdef OBS_RUST_CORE
bool write_replay_snapshot_mp4(const char *path,
                               int width, int height, int sample_rate,
                               const std::vector<uint8_t> &video_csd,
                               const std::vector<uint8_t> &audio_csd,
                               const ObsRustSnapshot &snap)
{
    if (!path || !*path || video_csd.empty() || !snap.packets || !snap.payload || snap.packet_count == 0)
        return false;
    std::vector<AndroidReplayPacketView> views;
    views.reserve(snap.packet_count);
    for (size_t i = 0; i < snap.packet_count; ++i) {
        const auto &p = snap.packets[i];
        if (!p.size || p.offset + p.size > snap.payload_bytes) continue;
        views.push_back({snap.payload + p.offset, p.size, p.pts_us, (p.flags & 1u) != 0, (p.flags & 2u) != 0});
    }
    return android_ffmpeg_write_replay_mp4(
        path, "h264", width, height, sample_rate,
        video_csd.data(), video_csd.size(),
        audio_csd.empty() ? nullptr : audio_csd.data(), audio_csd.size(),
        views.data(), views.size());
}
#endif

bool write_replay_mp4(const char *path,
                      int width, int height, int sample_rate,
                      const std::vector<uint8_t> &video_csd,
                      const std::vector<uint8_t> &audio_csd,
                      const std::vector<ReplayPacket> &pkts)
{
    if (!path || !*path || video_csd.empty() || pkts.empty()) return false;
    std::vector<AndroidReplayPacketView> views;
    views.reserve(pkts.size());
    for (const auto &p : pkts) {
        if (!p.data || p.data->empty()) continue;
        views.push_back({p.data->data(), p.data->size(), p.pts_us, p.is_audio, p.keyframe});
    }
    return android_ffmpeg_write_replay_mp4(
        path, "h264", width, height, sample_rate,
        video_csd.data(), video_csd.size(),
        audio_csd.empty() ? nullptr : audio_csd.data(), audio_csd.size(),
        views.data(), views.size());
}

struct ReplayEngine {
    std::string source_name; // empty or "__PROGRAM__" = Program output
    int max_seconds{30};
    obs_view_t *view{};
    video_t *video{};
    obs_scene_t *scene{};
    obs_sceneitem_t *item{};
    obs_encoder_t *v_enc{};
    obs_encoder_t *a_enc{};
    obs_output_t *output{};
};

std::mutex g_replay_mutex;
ReplayEngine g_replay;

void stop_replay_locked()
{
    if (g_replay.output) {
        if (obs_output_active(g_replay.output)) {
            obs_output_force_stop(g_replay.output);
            for (int i = 0; i < 20 && obs_output_active(g_replay.output); ++i) os_sleep_ms(20);
        }
        obs_output_release(g_replay.output);
        g_replay.output = nullptr;
    }
    if (g_replay.v_enc) { obs_encoder_release(g_replay.v_enc); g_replay.v_enc = nullptr; }
    if (g_replay.a_enc) { obs_encoder_release(g_replay.a_enc); g_replay.a_enc = nullptr; }
    if (g_replay.item) { obs_sceneitem_release(g_replay.item); g_replay.item = nullptr; }
    if (g_replay.view) {
        obs_view_set_source(g_replay.view, 0, nullptr);
        obs_view_remove(g_replay.view);
        obs_view_destroy(g_replay.view);
        g_replay.view = nullptr;
        g_replay.video = nullptr;
    }
    if (g_replay.scene) { obs_scene_release(g_replay.scene); g_replay.scene = nullptr; }
    g_replay.source_name.clear();
}

} // namespace

void android_iso_replay_register()
{
    iso_operations().reopen();
    obs_output_info rp{};
    rp.id = "android_instant_replay_buffer";
    rp.flags = OBS_OUTPUT_AV | OBS_OUTPUT_ENCODED;
    rp.encoded_video_codecs = "h264";
    rp.encoded_audio_codecs = "aac";
    rp.get_name = [](void *) { return "Instant Replay Ring Buffer"; };
    rp.create = [](obs_data_t *settings, obs_output_t *output) -> void * {
        auto st = std::make_shared<ReplayBufferState>();
        st->output = output;
        st->max_seconds = std::clamp(int(obs_data_get_int(settings, "seconds")), 5, 65);
        {
            std::lock_guard<std::mutex> lock(g_active_replay_mutex);
            g_active_replay_state = st;
        }
        return new ReplayHolder{std::move(st)};
    };
    rp.destroy = [](void *data) {
        auto *holder = static_cast<ReplayHolder *>(data);
        if (!holder) return;
        std::shared_ptr<ReplayBufferState> keep = holder->state;
        delete holder;
        if (keep) {
            std::lock_guard<std::mutex> lock(g_active_replay_mutex);
            if (g_active_replay_state == keep) g_active_replay_state.reset();
        }
    };
    rp.start = [](void *data) -> bool {
        auto *holder = static_cast<ReplayHolder *>(data);
        if (!holder || !holder->state) return false;
        auto *st = holder->state.get();
        if (!obs_output_can_begin_data_capture(st->output, 0)) return false;
        if (!obs_output_initialize_encoders(st->output, 0)) return false;
        return obs_output_begin_data_capture(st->output, 0);
    };
    rp.stop = [](void *data, uint64_t) {
        auto *holder = static_cast<ReplayHolder *>(data);
        if (!holder || !holder->state) return;
        obs_output_end_data_capture(holder->state->output);
    };
    rp.encoded_packet = replay_encoded_packet;
    obs_register_output(&rp);
}

void android_iso_replay_shutdown()
{
    iso_operations().close();
    std::vector<std::string> finished;
    {
        std::lock_guard<std::mutex> lock(g_iso_mutex);
        release_iso_tracks_parallel(g_iso_tracks, finished);
        if (g_iso_shared_aenc) { obs_encoder_release(g_iso_shared_aenc); g_iso_shared_aenc = nullptr; }
        g_iso_start_ms = 0;
    }
    for (const auto &p : finished) obs_android_on_recording_finished(p.c_str());
    {
        std::lock_guard<std::mutex> lock(g_replay_mutex);
        stop_replay_locked();
    }
}

bool android_iso_replay_busy()
{
    // A stopped output may already live only on a worker's stack.
    std::unique_lock<std::shared_mutex> idle(iso_operations().mutex, std::try_to_lock);
    return !idle.owns_lock();
}

bool android_iso_replay_quiesce()
{
    return iso_operations().try_close();
}

void android_iso_replay_resume()
{
    iso_operations().reopen();
}

extern "C" __attribute__((visibility("default"))) bool obs_android_iso_start(const char *config_json)
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return false;
    if (g_iso_stopping.load(std::memory_order_acquire)) return false;
    if (!config_json || !*config_json || !obs_initialized()) return false;
    nlohmann::json cfg;
    try {
        cfg = nlohmann::json::parse(config_json);
    } catch (...) {
        return false;
    }
    if (!cfg.contains("sources") || !cfg["sources"].is_array() || cfg["sources"].empty()) return false;

    const std::string default_dir("/storage/emulated/0/Movies/OBS Studio/ISO");
    const std::string requested_dir = cfg.value("dir", default_dir);
    const std::string out_dir = is_safe_iso_dir(requested_dir) ? requested_dir : default_dir;
    const int width = std::clamp(cfg.value("width", 1280), 320, 1920) & ~1;
    const int height = std::clamp(cfg.value("height", 720), 180, 1080) & ~1;
    const int bitrate = std::clamp(cfg.value("bitrate", 4000), 800, 12000);
    const bool include_audio = cfg.value("includeAudio", true);
    const bool mosaic_mode = cfg.value("mosaic", false);
    ensure_dir_recursive(out_dir);

    std::vector<std::string> prev_finished;
    bool ok = false;
    {
        std::lock_guard<std::mutex> lock(g_iso_mutex);
        release_iso_tracks_parallel(g_iso_tracks, prev_finished);
        if (g_iso_shared_aenc) { obs_encoder_release(g_iso_shared_aenc); g_iso_shared_aenc = nullptr; }

        // Share 1 single AAC encoder across all ISO tracks to save CPU/MediaCodec instances
        if (include_audio) {
            obs_data_t *as = obs_data_create();
            obs_data_set_int(as, "bitrate", 128);
            g_iso_shared_aenc = obs_audio_encoder_create("android_mediacodec_aac", "iso_shared_aenc", as, 0, nullptr);
            obs_data_release(as);
            if (g_iso_shared_aenc) obs_encoder_set_audio(g_iso_shared_aenc, obs_get_audio());
        }

        const std::string ts = timestamp_str();
        int started = 0;

        if (mosaic_mode) {
            // Single-encoder 2x2 GPU Mosaic: composites up to 4 sources into 1 H.264 stream (75% less MediaCodec load)
            std::vector<std::pair<std::string, obs_source_t *>> srcs;
            for (const auto &s : cfg["sources"]) {
                if (srcs.size() >= 4) break;
                if (!s.is_string()) continue;
                const std::string src_name = s.get<std::string>();
                if (src_name.empty()) continue;
                obs_source_t *src = obs_get_source_by_name(src_name.c_str());
                if (src) srcs.emplace_back(src_name, src);
            }
            if (!srcs.empty()) {
                obs_video_info main_ovi{};
                if (obs_get_video_info(&main_ovi)) {
                    const int mw = std::clamp(width, 640, 1920) & ~1;
                    const int mh = std::clamp(height, 360, 1080) & ~1;
                    obs_video_info ovi = main_ovi;
                    ovi.base_width = uint32_t(mw);
                    ovi.base_height = uint32_t(mh);
                    ovi.output_width = uint32_t(mw);
                    ovi.output_height = uint32_t(mh);
                    ovi.output_format = VIDEO_FORMAT_NV12;
                    ovi.colorspace = VIDEO_CS_709;
                    ovi.range = VIDEO_RANGE_PARTIAL;

                    IsoTrack tr;
                    tr.source_name = "Mosaico 2x2 (" + std::to_string(srcs.size()) + " fuentes)";
                    tr.file_path = out_dir + "/ISO_Mosaic_" + ts + ".mp4";
                    tr.view = obs_view_create();
                    tr.video = tr.view ? obs_view_add2(tr.view, &ovi) : nullptr;
                    tr.scene = tr.video ? obs_scene_create_private("OBS_Android_View_ISO_Mosaic") : nullptr;
                    if (tr.view && tr.video && tr.scene) {
                        const size_t n = srcs.size();
                        for (size_t i = 0; i < n; ++i) {
                            obs_sceneitem_t *it = obs_scene_add(tr.scene, srcs[i].second);
                            if (!it) continue;
                            obs_sceneitem_addref(it);
                            tr.extra_items.push_back(it);
                            vec2 pos{0.0f, 0.0f}, bounds{float(mw), float(mh)};
                            if (n == 2) {
                                pos = {float(i) * (float(mw) * 0.5f), 0.0f};
                                bounds = {float(mw) * 0.5f, float(mh)};
                            } else if (n >= 3) {
                                pos = {float(i % 2) * (float(mw) * 0.5f), float(i / 2) * (float(mh) * 0.5f)};
                                bounds = {float(mw) * 0.5f, float(mh) * 0.5f};
                            }
                            obs_sceneitem_set_alignment(it, OBS_ALIGN_TOP | OBS_ALIGN_LEFT);
                            obs_sceneitem_set_pos(it, &pos);
                            obs_sceneitem_set_rot(it, 0.0f);
                            obs_sceneitem_set_bounds_type(it, OBS_BOUNDS_SCALE_INNER);
                            obs_sceneitem_set_bounds_alignment(it, OBS_ALIGN_CENTER);
                            obs_sceneitem_set_bounds(it, &bounds);
                        }
                        obs_view_set_source(tr.view, 0, obs_scene_get_source(tr.scene));

                        obs_data_t *vs = obs_data_create();
                        obs_data_set_int(vs, "bitrate", bitrate);
                        obs_data_set_int(vs, "keyint_sec", 2);
                        tr.v_enc = obs_video_encoder_create("android_mediacodec_h264", "iso_mosaic_venc", vs, nullptr);
                        obs_data_release(vs);
                        if (tr.v_enc) {
                            obs_encoder_set_video(tr.v_enc, tr.video);
                            if (g_iso_shared_aenc) tr.a_enc = obs_encoder_get_ref(g_iso_shared_aenc);
                            obs_data_t *os = obs_data_create();
                            obs_data_set_string(os, "path", tr.file_path.c_str());
                            tr.output = obs_output_create("ffmpeg_muxer", "iso_mosaic_mux", os, nullptr);
                            if (!tr.output) tr.output = obs_output_create("mp4_output", "iso_mosaic_mux", os, nullptr);
                            obs_data_release(os);
                            if (tr.output) {
                                obs_output_set_video_encoder(tr.output, tr.v_enc);
                                if (tr.a_enc) obs_output_set_audio_encoder(tr.output, tr.a_enc, 0);
                                if (obs_output_start(tr.output)) {
                                    tr.active = true;
                                    g_iso_tracks.push_back(std::move(tr));
                                    ++started;
                                    blog(LOG_INFO, "[android-iso] Started 2x2 Mosaic ISO (%zu sources) -> '%s' (%dx%d @ %d kbps)",
                                         n, g_iso_tracks.back().file_path.c_str(), mw, mh, bitrate);
                                } else {
                                    release_iso_track(tr);
                                }
                            } else {
                                release_iso_track(tr);
                            }
                        } else {
                            release_iso_track(tr);
                        }
                    } else {
                        release_iso_track(tr);
                    }
                }
                for (auto &p : srcs) obs_source_release(p.second);
            }
        } else {
        int idx = 0;
        for (const auto &s : cfg["sources"]) {
            if (idx >= 4) break;
            if (!s.is_string()) continue;
            const std::string src_name = s.get<std::string>();
            if (src_name.empty()) continue;
            ++idx;

            IsoTrack tr;
            tr.source_name = src_name;
            tr.file_path = out_dir + "/ISO_" + ts + "_T" + std::to_string(idx) + "_" + sanitize_filename(src_name) + ".mp4";

            if (!create_source_view(src_name.c_str(), width, height, tr.view, tr.video, tr.scene, tr.item, "ISO")) {
                continue;
            }

            obs_data_t *vs = obs_data_create();
            obs_data_set_int(vs, "bitrate", bitrate);
            obs_data_set_int(vs, "keyint_sec", 2);
            std::string vname = "iso_venc_" + std::to_string(idx);
            tr.v_enc = obs_video_encoder_create("android_mediacodec_h264", vname.c_str(), vs, nullptr);
            obs_data_release(vs);
            if (!tr.v_enc) {
                release_iso_track(tr);
                continue;
            }
            obs_encoder_set_video(tr.v_enc, tr.video);

            if (g_iso_shared_aenc) {
                tr.a_enc = obs_encoder_get_ref(g_iso_shared_aenc);
            }

            obs_data_t *os = obs_data_create();
            obs_data_set_string(os, "path", tr.file_path.c_str());
            std::string oname = "iso_mux_" + std::to_string(idx);
            tr.output = obs_output_create("ffmpeg_muxer", oname.c_str(), os, nullptr);
            if (!tr.output) tr.output = obs_output_create("mp4_output", oname.c_str(), os, nullptr);
            obs_data_release(os);
            if (!tr.output) {
                release_iso_track(tr);
                continue;
            }

            obs_output_set_video_encoder(tr.output, tr.v_enc);
            if (tr.a_enc) obs_output_set_audio_encoder(tr.output, tr.a_enc, 0);

            if (obs_output_start(tr.output)) {
                tr.active = true;
                g_iso_tracks.push_back(std::move(tr));
                ++started;
                blog(LOG_INFO, "[android-iso] Started ISO track '%s' -> '%s' (%dx%d @ %d kbps)",
                     src_name.c_str(), g_iso_tracks.back().file_path.c_str(), width, height, bitrate);
            } else {
                blog(LOG_WARNING, "[android-iso] Failed to start ISO output for '%s'", src_name.c_str());
                release_iso_track(tr);
            }
        }
        }

        if (started > 0) {
            g_iso_start_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            ok = true;
        } else if (g_iso_shared_aenc) {
            obs_encoder_release(g_iso_shared_aenc);
            g_iso_shared_aenc = nullptr;
        }
    }
    for (const auto &p : prev_finished) obs_android_on_recording_finished(p.c_str());
    return ok;
}

extern "C" __attribute__((visibility("default"))) void obs_android_iso_stop()
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return;
    std::vector<IsoTrack> local_tracks;
    obs_encoder_t *local_aenc = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_iso_mutex);
        local_tracks.swap(g_iso_tracks);
        local_aenc = g_iso_shared_aenc;
        g_iso_shared_aenc = nullptr;
        g_iso_start_ms = 0;
        if (!local_tracks.empty() || local_aenc) {
            g_iso_stopping.store(true, std::memory_order_release);
        }
    }
#ifdef OBS_ANDROID_EGM_TEST
    obs_android_egm_iso_barrier();
#endif
    std::vector<std::string> finished;
    if (!local_tracks.empty()) {
        release_iso_tracks_parallel(local_tracks, finished);
    }
    if (local_aenc) {
        obs_encoder_release(local_aenc);
    }
    g_iso_stopping.store(false, std::memory_order_release);
    if (!finished.empty()) {
        blog(LOG_INFO, "[android-iso] Stopped all ISO recording tracks (%zu files)", finished.size());
    }
    for (const auto &p : finished) obs_android_on_recording_finished(p.c_str());
}

extern "C" __attribute__((visibility("default"))) bool obs_android_iso_get_stats(char *out_buf, size_t out_cap)
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return false;
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    if (g_iso_stopping.load(std::memory_order_acquire)) {
        std::snprintf(out_buf, out_cap, "%s", "{\"active\":false,\"stopping\":true,\"elapsedSec\":0,\"tracks\":[]}");
        return true;
    }
    std::lock_guard<std::mutex> lock(g_iso_mutex);
    nlohmann::json j;
    bool any_active = false;
    nlohmann::json arr = nlohmann::json::array();
    for (const auto &tr : g_iso_tracks) {
        bool act = tr.output && obs_output_active(tr.output);
        if (act) any_active = true;
        arr.push_back({
            {"source", tr.source_name},
            {"path", tr.file_path},
            {"active", act},
            {"frames", tr.output ? int64_t(obs_output_get_total_frames(tr.output)) : 0}
        });
    }
    int elapsed = 0;
    if (any_active && g_iso_start_ms > 0) {
        int64_t now = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
        elapsed = int(std::max<int64_t>(0, (now - g_iso_start_ms) / 1000));
    }
    j["active"] = any_active;
    j["elapsedSec"] = elapsed;
    j["tracks"] = arr;
    const std::string dump = j.dump();
    std::snprintf(out_buf, out_cap, "%s", dump.c_str());
    return true;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_replay_start(
    const char *source_name, int max_seconds, int width, int height, int bitrate_kbps)
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return false;
    if (!obs_initialized()) return false;
    std::lock_guard<std::mutex> lock(g_replay_mutex);
    stop_replay_locked();

    const std::string src_str = (source_name && *source_name) ? source_name : "__PROGRAM__";
    const int secs = std::clamp(max_seconds, 5, 60);
    const int br = std::clamp(bitrate_kbps, 1500, 10000);

    video_t *video_feed = nullptr;
    if (src_str == "__PROGRAM__") {
        video_feed = obs_get_video();
    } else {
        if (!create_source_view(src_str.c_str(), width, height,
                                g_replay.view, g_replay.video, g_replay.scene, g_replay.item, "Replay")) {
            return false;
        }
        video_feed = g_replay.video;
    }
    if (!video_feed) {
        stop_replay_locked();
        return false;
    }

    obs_data_t *vs = obs_data_create();
    obs_data_set_int(vs, "bitrate", br);
    obs_data_set_int(vs, "keyint_sec", 1); // 1s GOP for snappy Instant Replay cuts!
    g_replay.v_enc = obs_video_encoder_create("android_mediacodec_h264", "replay_venc", vs, nullptr);
    obs_data_release(vs);
    if (!g_replay.v_enc) {
        stop_replay_locked();
        return false;
    }
    obs_encoder_set_video(g_replay.v_enc, video_feed);

    obs_data_t *as = obs_data_create();
    obs_data_set_int(as, "bitrate", 128);
    g_replay.a_enc = obs_audio_encoder_create("android_mediacodec_aac", "replay_aenc", as, 0, nullptr);
    obs_data_release(as);
    if (g_replay.a_enc) obs_encoder_set_audio(g_replay.a_enc, obs_get_audio());

    obs_data_t *os = obs_data_create();
    obs_data_set_int(os, "seconds", secs + 2);
    g_replay.output = obs_output_create("android_instant_replay_buffer", "replay_out", os, nullptr);
    obs_data_release(os);
    if (!g_replay.output) {
        stop_replay_locked();
        return false;
    }

    obs_output_set_video_encoder(g_replay.output, g_replay.v_enc);
    if (g_replay.a_enc) obs_output_set_audio_encoder(g_replay.output, g_replay.a_enc, 0);

    if (!obs_output_start(g_replay.output)) {
        stop_replay_locked();
        return false;
    }
    g_replay.source_name = src_str;
    g_replay.max_seconds = secs;
    blog(LOG_INFO, "[android-replay] Started buffer on '%s' (%ds, %d kbps)", src_str.c_str(), secs, br);
    return true;
}

extern "C" __attribute__((visibility("default"))) void obs_android_replay_stop()
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return;
    std::lock_guard<std::mutex> lock(g_replay_mutex);
    stop_replay_locked();
}

extern "C" __attribute__((visibility("default"))) bool obs_android_replay_save_clip(int clip_seconds, const char *out_path)
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return false;
    if (!out_path || !*out_path) return false;

    int w = 1280, h = 720, sr = 48000;
    std::vector<uint8_t> vcsd, acsd;
#ifdef OBS_RUST_CORE
    ObsRustSnapshot rsnap{};
#else
    std::vector<ReplayPacket> snap;
#endif
    std::shared_ptr<ReplayBufferState> st_ptr;

    {
        std::lock_guard<std::mutex> rlock(g_replay_mutex);
        if (!g_replay.output || !obs_output_active(g_replay.output)) {
            return false;
        }
        std::lock_guard<std::mutex> alock(g_active_replay_mutex);
        st_ptr = g_active_replay_state;
    }
    if (!st_ptr) return false;
    {
        std::lock_guard<std::mutex> plock(st_ptr->mutex);
        auto &st = *st_ptr;
#ifdef OBS_RUST_CORE
        if (!st.rust_ring || st.video_csd.empty()) return false;
        w = st.width;
        h = st.height;
        sr = st.sample_rate;
        vcsd = st.video_csd;
        acsd = st.audio_csd;
        const int want_sec = std::clamp(clip_seconds, 3, 60);
        if (!obs_rust_ring_snapshot(st.rust_ring, int64_t(want_sec) * 1000000LL, &rsnap)) return false;
#else
        if (st.packets.empty() || st.video_csd.empty()) return false;

        w = st.width;
        h = st.height;
        sr = st.sample_rate;
        vcsd = st.video_csd;
        acsd = st.audio_csd;

        int64_t latest_v_us = -1;
        for (auto it = st.packets.rbegin(); it != st.packets.rend(); ++it) {
            if (!it->is_audio) { latest_v_us = it->pts_us; break; }
        }
        if (latest_v_us < 0) return false;

        const int want_sec = std::clamp(clip_seconds, 3, 60);
        const int64_t cutoff_us = latest_v_us - int64_t(want_sec) * 1000000LL;

        size_t start_idx = 0;
        for (size_t i = 0; i < st.packets.size(); ++i) {
            if (!st.packets[i].is_audio && st.packets[i].keyframe && st.packets[i].pts_us <= cutoff_us) {
                start_idx = i;
            }
        }
        snap.reserve(st.packets.size() - start_idx);
        for (size_t i = start_idx; i < st.packets.size(); ++i) {
            snap.push_back(st.packets[i]);
        }
#endif
    }

    // Ensure parent directory exists
    std::string pstr(out_path);
    auto slash = pstr.find_last_of('/');
    if (slash != std::string::npos) ensure_dir_recursive(pstr.substr(0, slash));

#ifdef OBS_RUST_CORE
    bool ok = write_replay_snapshot_mp4(out_path, w, h, sr, vcsd, acsd, rsnap);
    obs_rust_snapshot_free(&rsnap);
#else
    bool ok = write_replay_mp4(out_path, w, h, sr, vcsd, acsd, snap);
#endif
    if (ok) obs_android_on_recording_finished(out_path);
    return ok;
}

extern "C" __attribute__((visibility("default"))) bool obs_android_replay_get_stats(char *out_buf, size_t out_cap)
{
    AndroidCallbackScope operation(iso_operations());
    if (!operation) return false;
    if (!out_buf || out_cap == 0) return false;
    out_buf[0] = '\0';
    bool active = false;
    std::string src_name;
    int max_sec = 30;
    std::shared_ptr<ReplayBufferState> st_ptr;
    {
        std::lock_guard<std::mutex> rlock(g_replay_mutex);
        src_name = g_replay.source_name.empty() ? "__PROGRAM__" : g_replay.source_name;
        max_sec = g_replay.max_seconds;
        if (g_replay.output && obs_output_active(g_replay.output)) {
            std::lock_guard<std::mutex> alock(g_active_replay_mutex);
            st_ptr = g_active_replay_state;
            active = (st_ptr != nullptr);
        }
    }
    double buffered_sec = 0.0;
    size_t pkt_count = 0;
    size_t buffered_bytes = 0;
    if (active && st_ptr) {
        std::lock_guard<std::mutex> plock(st_ptr->mutex);
#ifdef OBS_RUST_CORE
        if (st_ptr->rust_ring) {
            const ObsRustRingStats rs = obs_rust_ring_stats(st_ptr->rust_ring);
            pkt_count = rs.packet_count;
            buffered_bytes = rs.total_bytes;
            buffered_sec = double(rs.duration_us) / 1000000.0;
        }
#else
        const auto &pkts = st_ptr->packets;
        pkt_count = pkts.size();
        buffered_bytes = st_ptr->total_bytes;
        int64_t first_v = -1, last_v = -1;
        for (const auto &p : pkts) {
            if (!p.is_audio) {
                if (first_v < 0) first_v = p.pts_us;
                last_v = p.pts_us;
            }
        }
        if (first_v >= 0 && last_v > first_v) {
            buffered_sec = double(last_v - first_v) / 1000000.0;
        }
#endif
    }
    const size_t budget_mb = g_max_replay_bytes.load(std::memory_order_relaxed) / (1024u * 1024u);
    nlohmann::json j = {
        {"active", active},
        {"source", src_name},
        {"maxSec", max_sec},
        {"bufferedSec", buffered_sec},
        {"packets", int64_t(pkt_count)},
        {"bufferedMb", double(buffered_bytes) / (1024.0 * 1024.0)},
        {"budgetMb", int64_t(budget_mb)}
    };
    const std::string dump = j.dump();
    std::snprintf(out_buf, out_cap, "%s", dump.c_str());
    return true;
}

extern "C" __attribute__((visibility("default"))) void obs_android_replay_set_budget_mb(int mb)
{
    const int clamped = std::clamp(mb, 32, 256);
    g_max_replay_bytes.store(size_t(clamped) * 1024u * 1024u, std::memory_order_relaxed);
    std::shared_ptr<ReplayBufferState> st_ptr;
    {
        std::lock_guard<std::mutex> alock(g_active_replay_mutex);
        st_ptr = g_active_replay_state;
    }
    if (st_ptr) {
        std::lock_guard<std::mutex> plock(st_ptr->mutex);
        replay_prune_locked(*st_ptr);
    }
}
