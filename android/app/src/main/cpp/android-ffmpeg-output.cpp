// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-ffmpeg-output.h"
#include <obs-module.h>
#include <util/platform.h>
#include <util/platform-android.h>
extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/codec_desc.h>
#include <libavutil/channel_layout.h>
}
#include <unistd.h>
#include <sys/stat.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace {
constexpr size_t maxQueue = 128 * 1024 * 1024;
struct Packet {
    std::vector<uint8_t> bytes;
    int64_t pts{}, dts{};
    int den{}, track{};
    bool video{}, key{};
    int64_t usec() const { return av_rescale_q(dts, {1, den}, AV_TIME_BASE_Q); }
};
using PacketRef = std::shared_ptr<Packet>;

struct MuxFile {
    AVFormatContext *format{};
    AVIOContext *custom{};
    int fd{-1};
    std::array<int, 6> audioIndex{{-1, -1, -1, -1, -1, -1}};
    int64_t origin{};
    bool header{};
    static int writeFd(void *opaque, const uint8_t *bytes, int count) {
        auto *self = static_cast<MuxFile *>(opaque); int done = 0;
        while (done < count) { ssize_t written = ::write(self->fd, bytes + done, count - done);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) return AVERROR(errno ? errno : EIO); done += int(written); }
        return count;
    }
    static int64_t seekFd(void *opaque, int64_t offset, int whence) {
        auto *self = static_cast<MuxFile *>(opaque);
        if (whence & AVSEEK_SIZE) { struct stat info{}; return fstat(self->fd, &info) == 0 ? info.st_size : AVERROR(errno); }
        auto result = lseek(self->fd, offset, whence & ~AVSEEK_FORCE); return result < 0 ? AVERROR(errno) : result;
    }
    bool stream(obs_encoder_t *encoder, bool video, int slot) {
        auto *descriptor = avcodec_descriptor_get_by_name(obs_encoder_get_codec(encoder));
        if (!descriptor) return false;
        auto *target = avformat_new_stream(format, nullptr); if (!target) return false;
        target->codecpar->codec_id = descriptor->id;
        target->codecpar->codec_type = video ? AVMEDIA_TYPE_VIDEO : AVMEDIA_TYPE_AUDIO;
        if (video) {
            target->codecpar->width = int(obs_encoder_get_width(encoder)); target->codecpar->height = int(obs_encoder_get_height(encoder));
            video_t *output = obs_encoder_video(encoder);
            auto *info = video_output_get_info(output);
            target->time_base = {1, int(info->fps_num)}; target->avg_frame_rate = {int(info->fps_num), int(info->fps_den)};
        } else {
            target->codecpar->sample_rate = int(obs_encoder_get_sample_rate(encoder));
            auto *info = audio_output_get_info(obs_encoder_audio(encoder));
            av_channel_layout_default(&target->codecpar->ch_layout, int(get_audio_channels(info->speakers)));
            target->time_base = {1, target->codecpar->sample_rate}; audioIndex[slot] = target->index;
        }
        uint8_t *data = nullptr; size_t size = 0;
        if (!obs_encoder_get_extra_data(encoder, &data, &size) || !size || size > 16 * 1024 * 1024) return false;
        target->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE));
        if (!target->codecpar->extradata) return false;
        memcpy(target->codecpar->extradata, data, size); target->codecpar->extradata_size = int(size);
        return true;
    }
    bool open(obs_output_t *output, const std::string &path, int64_t start) {
        origin = start;
        if (avformat_alloc_output_context2(&format, nullptr, nullptr, path.c_str()) < 0 || !format) return false;
        const std::string name = format->oformat->name;
        if (name != "matroska" && name != "mpegts" && name != "mp4" && name != "mov" && name != "hls" && name != "flv") return false;
        if (!stream(obs_output_get_video_encoder(output), true, 0)) return false;
        for (int i = 0; i < 6; ++i) if (auto *encoder = obs_output_get_audio_encoder(output, i))
            if (!stream(encoder, false, i)) return false;
        if (!(format->oformat->flags & AVFMT_NOFILE)) {
            fd = obs_android_open_recording_fd(path.c_str());
            if (fd >= 0) {
                auto *buffer = static_cast<uint8_t *>(av_malloc(65536));
                if (!buffer) return false;
                custom = avio_alloc_context(buffer, 65536, 1, this, nullptr, writeFd, seekFd);
                if (!custom) { av_free(buffer); return false; }
                format->pb = custom; format->flags |= AVFMT_FLAG_CUSTOM_IO;
            } else if (avio_open(&format->pb, path.c_str(), AVIO_FLAG_WRITE) < 0) return false;
        }
        AVDictionary *options = nullptr;
        if (name == "hls") { av_dict_set(&options, "hls_time", "2", 0); av_dict_set(&options, "hls_list_size", "0", 0); }
        int result = avformat_write_header(format, &options); av_dict_free(&options);
        header = result >= 0; return header;
    }
    bool write(const Packet &packet) {
        int index = packet.video ? 0 : packet.track >= 0 && packet.track < 6 ? audioIndex[packet.track] : -1;
        if (index < 0 || packet.usec() < origin) return true;
        auto *data = av_packet_alloc(); if (!data) return false;
        if (av_new_packet(data, int(packet.bytes.size())) < 0) { av_packet_free(&data); return false; }
        memcpy(data->data, packet.bytes.data(), packet.bytes.size()); data->stream_index = index;
        auto timebase = format->streams[index]->time_base;
        const int64_t originTicks = av_rescale_q(origin, AV_TIME_BASE_Q, timebase);
        data->pts = av_rescale_q(packet.pts, {1, packet.den}, timebase) - originTicks;
        data->dts = av_rescale_q(packet.dts, {1, packet.den}, timebase) - originTicks;
        if (packet.key) data->flags |= AV_PKT_FLAG_KEY;
        int result = av_interleaved_write_frame(format, data); av_packet_free(&data); return result >= 0;
    }
    bool close() {
        bool ok = !header || av_write_trailer(format) >= 0; header = false;
        if (custom) { avio_flush(custom); if (custom->error < 0) ok = false; av_freep(&custom->buffer); avio_context_free(&custom); }
        else if (format && format->pb) { if (avio_closep(&format->pb) < 0) ok = false; }
        if (fd >= 0) { if (fsync(fd) != 0) ok = false; ::close(fd); fd = -1; }
        if (format) { avformat_free_context(format); format = nullptr; } return ok;
    }
    ~MuxFile() { close(); }
};

struct Output {
    obs_output_t *output{};
    bool replay{};
    std::mutex mutex;
    std::condition_variable ready;
    std::deque<PacketRef> packets;
    std::vector<PacketRef> saveJob;
    std::thread worker;
    std::string path, lastReplay;
    std::atomic<uint64_t> bytes{};
    size_t buffered{}, memoryLimit{maxQueue};
    int64_t duration{20 * AV_TIME_BASE};
    bool accepting{}, stopping{}, failed{}, saving{};

    void run() {
        bool ok = true;
        if (replay) {
            for (;;) {
                std::vector<PacketRef> job; std::string destination;
                { std::unique_lock<std::mutex> lock(mutex); ready.wait(lock, [&] { return stopping || !saveJob.empty(); });
                  if (saveJob.empty() && stopping) break; job.swap(saveJob); destination = path; }
                MuxFile file;
                bool saved = !job.empty() && file.open(output, destination, job.front()->usec());
                for (auto &packet : job) if (saved) saved = file.write(*packet);
                saved = file.close() && saved;
                { std::lock_guard<std::mutex> lock(mutex); if (saved) lastReplay = destination; saving = false; }
                if (saved) { calldata_t event; calldata_init(&event); signal_handler_signal(obs_output_get_signal_handler(output), "saved", &event); calldata_free(&event); }
                else obs_output_set_last_error(output, "No se pudo guardar el replay");
            }
        } else {
            MuxFile file; bool opened = false;
            for (;;) {
                PacketRef packet;
                { std::unique_lock<std::mutex> lock(mutex); ready.wait(lock, [&] { return stopping || !packets.empty(); });
                  if (packets.empty() && stopping) break;
                  packet = std::move(packets.front()); packets.pop_front(); buffered -= packet->bytes.size(); }
                if (!opened) {
                    if (!packet->video || !packet->key) continue;
                    opened = file.open(output, path, packet->usec()); if (!opened) { ok = false; break; }
                }
                if (!file.write(*packet)) { ok = false; break; }
                bytes += packet->bytes.size();
            }
            ok = file.close() && opened && ok;
        }
        { std::lock_guard<std::mutex> lock(mutex); accepting = false; ok = ok && !failed; packets.clear(); buffered = 0; }
        if (!ok) obs_output_set_last_error(output, "Error de escritura o límite de memoria del muxer Android");
        obs_output_signal_stop(output, ok ? OBS_OUTPUT_SUCCESS : OBS_OUTPUT_ERROR);
    }
    void join() { if (worker.joinable()) { if (worker.get_id() == std::this_thread::get_id()) worker.detach(); else worker.join(); } }
};
void stop(void *data, uint64_t) {
    auto *self = static_cast<Output *>(data);
    obs_output_end_data_capture(self->output);
    { std::lock_guard<std::mutex> lock(self->mutex); self->accepting = false; self->stopping = true; }
    self->ready.notify_all();
}
void save(void *data, calldata_t *) {
    auto *self = static_cast<Output *>(data);
    std::lock_guard<std::mutex> lock(self->mutex);
    if (!self->accepting || self->saving || self->packets.empty()) return;
    auto first = std::find_if(self->packets.begin(), self->packets.end(), [](auto &p) { return p->video && p->key; });
    if (first == self->packets.end()) return;
    auto *settings = obs_output_get_settings(self->output);
    std::string directory = obs_data_get_string(settings, "directory");
    std::string extension = obs_data_get_string(settings, "extension");
    if (extension.empty()) extension = "mkv";
    if (extension != "mp4" && extension != "mkv" && extension != "mov" && extension != "ts") { obs_data_release(settings); return; }
    if (directory.empty()) directory = std::string(obs_android_files_path()) + "/recordings";
    os_mkdirs(directory.c_str());
    self->path = directory + "/Replay_" + std::to_string(os_gettime_ns()) + "." + extension;
    obs_data_release(settings);
    self->saveJob.assign(first, self->packets.end()); self->saving = true; self->ready.notify_one();
}
}
void android_ffmpeg_outputs_register() {
    obs_output_info info{};
    info.id = "ffmpeg_muxer";
    info.flags = OBS_OUTPUT_AV | OBS_OUTPUT_ENCODED | OBS_OUTPUT_MULTI_TRACK_AUDIO;
    info.encoded_video_codecs = "h264;hevc;av1"; info.encoded_audio_codecs = "aac";
    info.get_name = [](void *) { return "FFmpeg Android (sin subprocesos)"; };
    info.create = [](obs_data_t *, obs_output_t *output) -> void * {
        auto *self = new Output; self->output = output; self->replay = strcmp(obs_output_get_id(output), "replay_buffer") == 0;
        if (self->replay) {
            signal_handler_add(obs_output_get_signal_handler(output), "void saved()");
            proc_handler_add(obs_output_get_proc_handler(output), "void save()", save, self);
            proc_handler_add(obs_output_get_proc_handler(output), "void get_last_replay(out string path)", [](void *data, calldata_t *cd) {
                auto *self = static_cast<Output *>(data); std::lock_guard<std::mutex> lock(self->mutex); calldata_set_string(cd, "path", self->lastReplay.c_str());
            }, self);
        }
        return self;
    };
    info.destroy = [](void *data) { auto *self = static_cast<Output *>(data); { std::lock_guard<std::mutex> lock(self->mutex); self->stopping = true; } self->ready.notify_all(); self->join(); delete self; };
    info.start = [](void *data) {
        auto *self = static_cast<Output *>(data); self->join();
        if (!obs_output_can_begin_data_capture(self->output, 0) || !obs_output_initialize_encoders(self->output, 0)) return false;
        auto *settings = obs_output_get_settings(self->output);
        self->path = obs_data_get_string(settings, "path");
        self->duration = std::clamp<int64_t>(obs_data_get_int(settings, "max_time_sec"), 1, 300) * AV_TIME_BASE;
        self->memoryLimit = size_t(std::clamp<int64_t>(obs_data_get_int(settings, "max_size_mb"), 16, 128)) * 1024 * 1024;
        obs_data_release(settings);
        if (!self->replay && self->path.empty()) return false;
        { std::lock_guard<std::mutex> lock(self->mutex); self->packets.clear(); self->buffered = 0; self->failed = self->stopping = false; self->accepting = true; self->bytes = 0; }
        if (!obs_output_begin_data_capture(self->output, 0)) { std::lock_guard<std::mutex> lock(self->mutex); self->accepting = false; return false; }
        self->worker = std::thread([self] { self->run(); }); return true;
    };
    info.stop = stop;
    info.encoded_packet = [](void *data, encoder_packet *packet) {
        auto *self = static_cast<Output *>(data);
        if (!packet) { std::lock_guard<std::mutex> lock(self->mutex); self->failed = self->stopping = true; self->ready.notify_one(); return; }
        if (!packet->data || !packet->size || packet->timebase_den <= 0) return;
        auto copy = std::make_shared<Packet>(); copy->bytes.assign(packet->data, packet->data + packet->size);
        copy->pts = packet->pts; copy->dts = packet->dts; copy->den = packet->timebase_den; copy->track = int(packet->track_idx);
        copy->video = packet->type == OBS_ENCODER_VIDEO; copy->key = packet->keyframe;
        { std::lock_guard<std::mutex> lock(self->mutex); if (!self->accepting) return;
          self->buffered += copy->bytes.size(); self->packets.push_back(copy);
          if (self->replay) {
              while (!self->packets.empty() && (self->buffered > self->memoryLimit || copy->usec() - self->packets.front()->usec() > self->duration)) {
                  self->buffered -= self->packets.front()->bytes.size(); self->packets.pop_front();
              }
          } else if (self->buffered > maxQueue) { self->failed = self->stopping = true; self->accepting = false; }
        }
        self->ready.notify_one();
    };
    info.get_total_bytes = [](void *data) { return static_cast<Output *>(data)->bytes.load(); };
    info.get_defaults = [](obs_data_t *data) { obs_data_set_default_int(data, "max_time_sec", 20); obs_data_set_default_int(data, "max_size_mb", 64); obs_data_set_default_string(data, "extension", "mkv"); };
    obs_register_output(&info);
    info.id = "replay_buffer"; obs_register_output(&info);
}
