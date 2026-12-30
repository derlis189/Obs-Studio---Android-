// SPDX-License-Identifier: GPL-2.0-or-later
#include "android-ffmpeg-output.h"
#include "android-native-i18n.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs-module.h>
#include <util/platform.h>
#include <util/platform-android.h>
extern "C" {
#include <libavformat/avformat.h>
#include <libavcodec/bsf.h>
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
constexpr size_t maxQueue = 48 * 1024 * 1024;
struct Packet {
    std::vector<uint8_t> bytes;
    int64_t pts{}, dts{};
    int num{1}, den{}, track{};
    bool video{}, key{};
    int64_t usec() const { return av_rescale_q(dts, {num > 0 ? num : 1, den}, AV_TIME_BASE_Q); }
};
using PacketRef = std::shared_ptr<Packet>;

struct MuxFile {
    AVFormatContext *format{};
    AVIOContext *custom{};
    AVPacket *reusablePkt{};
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
            target->time_base = {int(std::max<uint32_t>(1, info->fps_den)), int(std::max<uint32_t>(1, info->fps_num))};
            target->avg_frame_rate = {int(info->fps_num), int(info->fps_den)};
            target->codecpar->color_range = (info->range == VIDEO_RANGE_FULL) ? AVCOL_RANGE_JPEG : AVCOL_RANGE_MPEG;
            if (info->colorspace == VIDEO_CS_2100_PQ) {
                target->codecpar->color_primaries = AVCOL_PRI_BT2020;
                target->codecpar->color_trc = AVCOL_TRC_SMPTE2084;
                target->codecpar->color_space = AVCOL_SPC_BT2020_NCL;
            } else if (info->colorspace == VIDEO_CS_2100_HLG) {
                target->codecpar->color_primaries = AVCOL_PRI_BT2020;
                target->codecpar->color_trc = AVCOL_TRC_ARIB_STD_B67;
                target->codecpar->color_space = AVCOL_SPC_BT2020_NCL;
            } else if (info->colorspace == VIDEO_CS_601) {
                target->codecpar->color_primaries = AVCOL_PRI_SMPTE170M;
                target->codecpar->color_trc = AVCOL_TRC_SMPTE170M;
                target->codecpar->color_space = AVCOL_SPC_SMPTE170M;
            } else {
                target->codecpar->color_primaries = AVCOL_PRI_BT709;
                target->codecpar->color_trc = AVCOL_TRC_BT709;
                target->codecpar->color_space = AVCOL_SPC_BT709;
            }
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
        const bool isHttpHls = (path.rfind("http://", 0) == 0 || path.rfind("https://", 0) == 0);
        const char *forcedFmt = isHttpHls ? "hls" : nullptr;
        if (avformat_alloc_output_context2(&format, nullptr, forcedFmt, path.c_str()) < 0 || !format) return false;
        const std::string name = format->oformat->name;
        if (name != "matroska" && name != "mpegts" && name != "mp4" && name != "mov" && name != "hls" && name != "flv") return false;
        if (!stream(obs_output_get_video_encoder(output), true, 0)) return false;
        for (int i = 0; i < 6; ++i) if (auto *encoder = obs_output_get_audio_encoder(output, i))
            if (!stream(encoder, false, i)) return false;
        if (!(format->oformat->flags & AVFMT_NOFILE)) {
            fd = isHttpHls ? -1 : obs_android_open_recording_fd(path.c_str());
            if (fd >= 0) {
                auto *buffer = static_cast<uint8_t *>(av_malloc(65536));
                if (!buffer) return false;
                custom = avio_alloc_context(buffer, 65536, 1, this, nullptr, writeFd, seekFd);
                if (!custom) { av_free(buffer); return false; }
                format->pb = custom; format->flags |= AVFMT_FLAG_CUSTOM_IO;
            } else if (avio_open(&format->pb, path.c_str(), AVIO_FLAG_WRITE) < 0) return false;
        }
        AVDictionary *options = nullptr;
        if (name == "hls") {
            obs_data_t *outSettings = obs_output_get_settings(output);
            const bool hlsLive = outSettings && obs_data_get_bool(outSettings, "hls_live");
            if (outSettings) obs_data_release(outSettings);
            if (isHttpHls) {
                av_dict_set(&options, "hls_time", "2", 0);
                av_dict_set(&options, "hls_list_size", "5", 0);
                av_dict_set(&options, "hls_flags", "omit_endlist+independent_segments", 0);
                av_dict_set(&options, "method", "PUT", 0);
                av_dict_set(&options, "http_persistent", "1", 0);
            } else if (hlsLive) {
                av_dict_set(&options, "hls_time", "2", 0);
                av_dict_set(&options, "hls_list_size", "6", 0);
                av_dict_set(&options, "hls_flags", "delete_segments+independent_segments+temp_file", 0);
                av_dict_set(&options, "hls_segment_type", "mpegts", 0);
            } else {
                // Local VOD HLS recording: keep all segments and write ENDLIST on close.
                av_dict_set(&options, "hls_time", "4", 0);
                av_dict_set(&options, "hls_list_size", "0", 0);
                av_dict_set(&options, "hls_playlist_type", "vod", 0);
                av_dict_set(&options, "hls_flags", "independent_segments", 0);
                av_dict_set(&options, "hls_segment_type", "mpegts", 0);
            }
        } else if (name == "mp4" || name == "mov") {
            // Hybrid crash-resilient fragmented MP4/MOV: every keyframe commits a self-contained moof+mdat fragment.
            // Keep AVIO 64 KB buffering active for non-keyframe packets and flush explicitly on keyframes instead of AVFMT_FLAG_FLUSH_PACKETS.
            av_dict_set(&options, "movflags", "+frag_keyframe+empty_moov+default_base_moof+write_colr", 0);
        }
        int result = avformat_write_header(format, &options); av_dict_free(&options);
        if (result >= 0) reusablePkt = av_packet_alloc();
        header = result >= 0 && reusablePkt != nullptr;
        return header;
    }
    bool writeRaw(const uint8_t *bytes, size_t size, int64_t pts, int64_t dts, int num, int den, int track, bool video, bool key) {
        int index = video ? 0 : (track >= 0 && track < 6 ? audioIndex[track] : -1);
        const AVRational srcTb{num > 0 ? num : 1, den > 0 ? den : 1};
        const int64_t usec = av_rescale_q(dts, srcTb, AV_TIME_BASE_Q);
        if (index < 0 || usec < origin || !reusablePkt) return true;
        av_packet_unref(reusablePkt);
        if (av_new_packet(reusablePkt, int(size)) < 0) return false;
        memcpy(reusablePkt->data, bytes, size);
        reusablePkt->stream_index = index;
        auto timebase = format->streams[index]->time_base;
        const int64_t originTicks = av_rescale_q(origin, AV_TIME_BASE_Q, timebase);
        reusablePkt->pts = av_rescale_q(pts, srcTb, timebase) - originTicks;
        reusablePkt->dts = av_rescale_q(dts, srcTb, timebase) - originTicks;
        if (key) reusablePkt->flags |= AV_PKT_FLAG_KEY;
        int result = av_interleaved_write_frame(format, reusablePkt);
        if (result >= 0 && video && key && format->pb) avio_flush(format->pb);
        return result >= 0;
    }
    bool write(const Packet &packet) {
        return writeRaw(packet.bytes.data(), packet.bytes.size(), packet.pts, packet.dts,
                        packet.num, packet.den, packet.track, packet.video, packet.key);
    }
    bool close() {
        bool ok = !header || av_write_trailer(format) >= 0; header = false;
        if (reusablePkt) { av_packet_free(&reusablePkt); reusablePkt = nullptr; }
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
#ifdef OBS_RUST_CORE
    ObsRustRing *rustRing{};
    ObsRustSnapshot rustSaveJob{};
    bool hasRustSaveJob{};
#endif
    std::thread worker;
    std::string path, lastReplay;
    std::atomic<uint64_t> bytes{};
    size_t buffered{}, memoryLimit{maxQueue};
    int64_t duration{20 * AV_TIME_BASE};
    bool accepting{}, stopping{}, failed{}, saving{};

    ~Output() {
#ifdef OBS_RUST_CORE
        if (hasRustSaveJob) { obs_rust_snapshot_free(&rustSaveJob); hasRustSaveJob = false; }
        if (rustRing) { obs_rust_ring_destroy(rustRing); rustRing = nullptr; }
#endif
    }

    void run() {
        bool ok = true;
        if (replay) {
            for (;;) {
#ifdef OBS_RUST_CORE
                ObsRustSnapshot rjob{};
                bool haveJob = false;
                std::string destination;
                {
                    std::unique_lock<std::mutex> lock(mutex);
                    ready.wait(lock, [&] { return stopping || hasRustSaveJob; });
                    if (!hasRustSaveJob && stopping) break;
                    rjob = rustSaveJob;
                    rustSaveJob = {};
                    hasRustSaveJob = false;
                    haveJob = true;
                    destination = path;
                }
                MuxFile file;
                bool saved = false;
                if (haveJob && rjob.packet_count > 0 && rjob.packets && rjob.payload) {
                    const auto &first = rjob.packets[0];
                    const AVRational ftb{first.tb_num > 0 ? first.tb_num : 1, first.tb_den > 0 ? first.tb_den : 1};
                    const int64_t startUsec = av_rescale_q(first.dts_us, ftb, AV_TIME_BASE_Q);
                    saved = file.open(output, destination, startUsec);
                    for (size_t i = 0; i < rjob.packet_count && saved; ++i) {
                        const auto &p = rjob.packets[i];
                        saved = file.writeRaw(rjob.payload + p.offset, p.size, p.pts_us, p.dts_us,
                                              p.tb_num, p.tb_den, p.track, (p.flags & 1u) == 0, (p.flags & 2u) != 0);
                    }
                    saved = file.close() && saved;
                }
                if (haveJob) obs_rust_snapshot_free(&rjob);
#else
                std::vector<PacketRef> job; std::string destination;
                { std::unique_lock<std::mutex> lock(mutex); ready.wait(lock, [&] { return stopping || !saveJob.empty(); });
                  if (saveJob.empty() && stopping) break; job.swap(saveJob); destination = path; }
                MuxFile file;
                bool saved = !job.empty() && file.open(output, destination, job.front()->usec());
                for (auto &packet : job) if (saved) saved = file.write(*packet);
                saved = file.close() && saved;
#endif
                { std::lock_guard<std::mutex> lock(mutex); if (saved) lastReplay = destination; saving = false; }
                if (saved) { calldata_t event; calldata_init(&event); signal_handler_signal(obs_output_get_signal_handler(output), "saved", &event); calldata_free(&event); }
                else obs_output_set_last_error(output, "No se pudo guardar el replay");
            }
        } else {
            MuxFile file; bool opened = false;
            for (;;) {
                PacketRef packet;
                { std::unique_lock<std::mutex> lock(mutex); ready.wait(lock, [&] { return stopping || failed || !packets.empty(); });
                  if (failed) { ok = false; break; }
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
        {
            std::lock_guard<std::mutex> lock(mutex);
            accepting = false; ok = ok && !failed; packets.clear(); buffered = 0;
#ifdef OBS_RUST_CORE
            if (rustRing) obs_rust_ring_clear(rustRing);
#endif
        }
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
    if (!self->accepting || self->saving) return;
#ifdef OBS_RUST_CORE
    if (!self->rustRing || obs_rust_ring_stats(self->rustRing).packet_count == 0) return;
#else
    if (self->packets.empty()) return;
    auto first = std::find_if(self->packets.begin(), self->packets.end(), [](auto &p) { return p->video && p->key; });
    if (first == self->packets.end()) return;
#endif
    auto *settings = obs_output_get_settings(self->output);
    std::string directory = obs_data_get_string(settings, "directory");
    std::string extension = obs_data_get_string(settings, "extension");
    if (extension.empty()) extension = "mkv";
    if (extension != "mp4" && extension != "mkv" && extension != "mov" && extension != "ts") { obs_data_release(settings); return; }
    if (directory.empty()) directory = std::string(obs_android_files_path()) + "/recordings";
    os_mkdirs(directory.c_str());
    self->path = directory + "/Replay_" + std::to_string(os_gettime_ns()) + "." + extension;
    obs_data_release(settings);
#ifdef OBS_RUST_CORE
    ObsRustSnapshot snap{};
    if (!obs_rust_ring_snapshot(self->rustRing, 0, &snap)) return;
    self->rustSaveJob = snap;
    self->hasRustSaveJob = true;
    self->saving = true;
    self->ready.notify_one();
#else
    self->saveJob.assign(first, self->packets.end()); self->saving = true; self->ready.notify_one();
#endif
}
}
void android_ffmpeg_outputs_register() {
    obs_output_info info{};
    info.id = "ffmpeg_muxer";
    info.flags = OBS_OUTPUT_AV | OBS_OUTPUT_ENCODED | OBS_OUTPUT_MULTI_TRACK_AUDIO | OBS_OUTPUT_CAN_PAUSE;
    info.encoded_video_codecs = "h264;hevc;av1"; info.encoded_audio_codecs = "aac";
    info.get_name = [](void *) { return NTR("FFmpeg Android (sin subprocesos)", "FFmpeg Android (sem subprocessos)", "FFmpeg Android (in-process)"); };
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
        {
            std::lock_guard<std::mutex> lock(self->mutex);
            self->packets.clear(); self->buffered = 0; self->failed = self->stopping = false; self->accepting = true; self->bytes = 0;
#ifdef OBS_RUST_CORE
            if (self->replay) {
                if (!self->rustRing) {
                    self->rustRing = obs_rust_ring_create(self->memoryLimit, 65536, self->duration);
                } else {
                    obs_rust_ring_clear(self->rustRing);
                    obs_rust_ring_set_limits(self->rustRing, self->memoryLimit, self->duration);
                }
            }
#endif
        }
        if (!obs_output_begin_data_capture(self->output, 0)) { std::lock_guard<std::mutex> lock(self->mutex); self->accepting = false; return false; }
        self->worker = std::thread([self] { self->run(); }); return true;
    };
    info.stop = stop;
    info.encoded_packet = [](void *data, encoder_packet *packet) {
        auto *self = static_cast<Output *>(data);
        if (!packet) { std::lock_guard<std::mutex> lock(self->mutex); self->failed = self->stopping = true; self->ready.notify_one(); return; }
        if (!packet->data || !packet->size || packet->timebase_den <= 0) return;
        const int num = packet->timebase_num > 0 ? int(packet->timebase_num) : 1;
        const int den = int(packet->timebase_den);
        const bool isAudio = packet->type != OBS_ENCODER_VIDEO;
        const bool key = !isAudio && packet->keyframe;
#ifdef OBS_RUST_CORE
        if (self->replay) {
            std::lock_guard<std::mutex> lock(self->mutex);
            if (!self->accepting || !self->rustRing) return;
            // Store raw pts/dts ticks + tb_num/tb_den; compute usec inside ringbuf via pts_us?
            // Ring time-window pruning compares pts_us in microseconds; store pts/dts in raw ticks
            // only if we pass usec! Wait: writeRaw needs pts & dts in srcTb ticks -> pass pts_us=usec?
            // Use av_rescale_q for time-window pruning? Let's pass pts_us = pts_usec, dts_us = dts_usec
            // with tb_num = 1, tb_den = AV_TIME_BASE so BOTH ringbuf time pruning AND writeRaw are exact!
            const AVRational srcTb{num, den};
            const int64_t ptsUs = av_rescale_q(packet->pts, srcTb, AV_TIME_BASE_Q);
            const int64_t dtsUs = av_rescale_q(packet->dts, srcTb, AV_TIME_BASE_Q);
            obs_rust_ring_push(self->rustRing, packet->data, packet->size,
                               ptsUs, dtsUs, 1, AV_TIME_BASE,
                               int32_t(packet->track_idx), isAudio, key);
            // Fix: DO NOT notify worker here in replay mode (eliminates 107 spurious wakeups/sec!)
            return;
        }
#endif
        auto copy = std::make_shared<Packet>(); copy->bytes.assign(packet->data, packet->data + packet->size);
        copy->pts = packet->pts; copy->dts = packet->dts;
        copy->num = num; copy->den = den; copy->track = int(packet->track_idx);
        copy->video = !isAudio; copy->key = key;
        bool shouldNotify = false;
        { std::lock_guard<std::mutex> lock(self->mutex); if (!self->accepting) return;
          self->buffered += copy->bytes.size(); self->packets.push_back(copy);
          if (self->replay) {
              while (!self->packets.empty() && (self->buffered > self->memoryLimit || copy->usec() - self->packets.front()->usec() > self->duration)) {
                  self->buffered -= self->packets.front()->bytes.size(); self->packets.pop_front();
              }
          } else {
              if (self->buffered > maxQueue) { self->failed = self->stopping = true; self->accepting = false; }
              shouldNotify = true;
          }
        }
        if (shouldNotify) self->ready.notify_one();
    };
    info.get_total_bytes = [](void *data) { return static_cast<Output *>(data)->bytes.load(); };
    info.get_defaults = [](obs_data_t *data) { obs_data_set_default_int(data, "max_time_sec", 20); obs_data_set_default_int(data, "max_size_mb", 64); obs_data_set_default_string(data, "extension", "mkv"); };
    obs_register_output(&info);
    info.id = "replay_buffer";
    info.flags &= ~OBS_OUTPUT_CAN_PAUSE;
    obs_register_output(&info);
}

namespace {
struct FdIo {
    int fd{-1};
};
int remuxReadFd(void *opaque, uint8_t *buf, int bufSize) {
    auto *io = static_cast<FdIo *>(opaque);
    for (;;) {
        ssize_t n = ::read(io->fd, buf, size_t(bufSize));
        if (n < 0 && errno == EINTR) continue;
        if (n == 0) return AVERROR_EOF;
        if (n < 0) return AVERROR(errno ? errno : EIO);
        return int(n);
    }
}
int remuxWriteFd(void *opaque, const uint8_t *buf, int bufSize) {
    auto *io = static_cast<FdIo *>(opaque);
    int done = 0;
    while (done < bufSize) {
        ssize_t n = ::write(io->fd, buf + done, size_t(bufSize - done));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return AVERROR(errno ? errno : EIO);
        done += int(n);
    }
    return bufSize;
}
int64_t remuxSeekFd(void *opaque, int64_t offset, int whence) {
    auto *io = static_cast<FdIo *>(opaque);
    if (whence & AVSEEK_SIZE) {
        struct stat st{};
        return fstat(io->fd, &st) == 0 ? int64_t(st.st_size) : AVERROR(errno);
    }
    off_t r = lseek(io->fd, off_t(offset), whence & ~AVSEEK_FORCE);
    return r < 0 ? AVERROR(errno) : int64_t(r);
}
} // namespace

static bool android_ffmpeg_remux_impl(int in_fd, int out_fd, const char *out_path,
                                      const char *in_ext_hint, std::string &error_out,
                                      int64_t *out_packets, int64_t *out_duration_ms) {
    if (out_packets) *out_packets = 0;
    if (out_duration_ms) *out_duration_ms = 0;
    const bool useRealFile = (out_path && *out_path);
    if (in_fd < 0 || (!useRealFile && out_fd < 0)) {
        error_out = "Descriptores o ruta de salida inválidos para Remux.";
        return false;
    }
    const bool inSeekable = (lseek(in_fd, 0, SEEK_SET) >= 0);
    if (!useRealFile) lseek(out_fd, 0, SEEK_SET);

    FdIo inIo{in_fd};
    FdIo outIo{out_fd};
    AVFormatContext *inCtx = nullptr;
    AVIOContext *inAvio = nullptr;
    AVFormatContext *outCtx = nullptr;
    AVIOContext *outAvio = nullptr;
    AVPacket *pkt = nullptr;
    std::vector<AVBSFContext *> bsfs;
    bool ok = false;

    auto cleanup = [&]() {
        for (AVBSFContext *b : bsfs) {
            if (b) av_bsf_free(&b);
        }
        bsfs.clear();
        if (pkt) av_packet_free(&pkt);
        if (outAvio) {
            avio_flush(outAvio);
            av_freep(&outAvio->buffer);
            avio_context_free(&outAvio);
        }
        if (outCtx) {
            if (useRealFile && outCtx->pb) {
                avio_closep(&outCtx->pb);
            } else {
                outCtx->pb = nullptr;
            }
            avformat_free_context(outCtx);
        }
        if (inCtx) {
            inCtx->pb = nullptr;
            avformat_close_input(&inCtx);
        }
        if (inAvio) {
            av_freep(&inAvio->buffer);
            avio_context_free(&inAvio);
        }
    };

    auto *inBuf = static_cast<uint8_t *>(av_malloc(65536));
    if (!inBuf) { error_out = "Sin memoria para buffer de lectura."; cleanup(); return false; }
    inAvio = avio_alloc_context(inBuf, 65536, 0, &inIo, remuxReadFd, nullptr,
                                inSeekable ? remuxSeekFd : nullptr);
    if (!inAvio) { av_free(inBuf); error_out = "Error creando AVIO de entrada."; cleanup(); return false; }

    inCtx = avformat_alloc_context();
    if (!inCtx) { error_out = "Error creando contexto de entrada."; cleanup(); return false; }
    inCtx->pb = inAvio;
    inCtx->flags |= AVFMT_FLAG_CUSTOM_IO;

    const std::string fakeInName = (in_ext_hint && *in_ext_hint)
        ? (std::string("input.") + in_ext_hint) : std::string("input.mkv");
    if (avformat_open_input(&inCtx, fakeInName.c_str(), nullptr, nullptr) < 0) {
        error_out = "No se pudo abrir el archivo de entrada (formato no soportado o dañado).";
        cleanup();
        return false;
    }
    if (avformat_find_stream_info(inCtx, nullptr) < 0) {
        error_out = "No se encontraron pistas de video/audio válidas.";
        cleanup();
        return false;
    }

    const char *targetUrl = useRealFile ? out_path : "output.mp4";
    if (avformat_alloc_output_context2(&outCtx, nullptr, "mp4", targetUrl) < 0 || !outCtx) {
        error_out = "No se pudo crear el muxer MP4 de salida.";
        cleanup();
        return false;
    }
    if (useRealFile) {
        if (avio_open(&outCtx->pb, out_path, AVIO_FLAG_WRITE) < 0) {
            error_out = "No se pudo abrir el archivo MP4 temporal para escritura.";
            cleanup();
            return false;
        }
    } else {
        auto *outBuf = static_cast<uint8_t *>(av_malloc(65536));
        if (!outBuf) { error_out = "Sin memoria para buffer de salida."; cleanup(); return false; }
        outAvio = avio_alloc_context(outBuf, 65536, 1, &outIo, nullptr, remuxWriteFd, remuxSeekFd);
        if (!outAvio) { av_free(outBuf); error_out = "Error creando AVIO de salida."; cleanup(); return false; }
        outCtx->pb = outAvio;
        outCtx->flags |= AVFMT_FLAG_CUSTOM_IO;
    }

    const bool isMpegTsIn = (inCtx->iformat && inCtx->iformat->name &&
                             std::strstr(inCtx->iformat->name, "mpegts") != nullptr);
    std::vector<int> streamMap(inCtx->nb_streams, -1);
    std::vector<int64_t> lastDts;
    int mappedCount = 0;
    for (unsigned i = 0; i < inCtx->nb_streams; ++i) {
        AVStream *inSt = inCtx->streams[i];
        const auto type = inSt->codecpar->codec_type;
        if (type != AVMEDIA_TYPE_VIDEO && type != AVMEDIA_TYPE_AUDIO) continue;
        if (inSt->codecpar->codec_id == AV_CODEC_ID_NONE) continue;
        AVStream *outSt = avformat_new_stream(outCtx, nullptr);
        if (!outSt) {
            error_out = "No se pudo asignar pista de salida MP4.";
            cleanup();
            return false;
        }
        if (avcodec_parameters_copy(outSt->codecpar, inSt->codecpar) < 0) {
            error_out = "No se pudieron copiar parámetros del códec al contenedor MP4.";
            cleanup();
            return false;
        }
        outSt->codecpar->codec_tag = 0;
        outSt->time_base = inSt->time_base;
        streamMap[i] = outSt->index;
        lastDts.push_back(AV_NOPTS_VALUE);
        AVBSFContext *bsf = nullptr;
        if (isMpegTsIn && type == AVMEDIA_TYPE_AUDIO && inSt->codecpar->codec_id == AV_CODEC_ID_AAC) {
            const AVBitStreamFilter *filter = av_bsf_get_by_name("aac_adtstoasc");
            if (filter && av_bsf_alloc(filter, &bsf) >= 0) {
                if (avcodec_parameters_copy(bsf->par_in, inSt->codecpar) >= 0 &&
                    av_bsf_init(bsf) >= 0) {
                    avcodec_parameters_copy(outSt->codecpar, bsf->par_out);
                    outSt->codecpar->codec_tag = 0;
                } else {
                    av_bsf_free(&bsf);
                    bsf = nullptr;
                }
            }
        }
        bsfs.push_back(bsf);
        ++mappedCount;
    }
    if (mappedCount == 0) {
        error_out = "El archivo no contiene pistas de video ni audio compatibles con MP4.";
        cleanup();
        return false;
    }

    AVDictionary *opts = nullptr;
    // +faststart requires reopening targetUrl on disk (only valid when useRealFile == true).
    av_dict_set(&opts, "movflags", useRealFile ? "+faststart+write_colr" : "+write_colr", 0);
    int hdrRc = avformat_write_header(outCtx, &opts);
    av_dict_free(&opts);
    if (hdrRc < 0) {
        error_out = "No se pudo escribir el encabezado MP4 (códec incompatible con MP4).";
        cleanup();
        return false;
    }

    pkt = av_packet_alloc();
    if (!pkt) { error_out = "Sin memoria para AVPacket."; cleanup(); return false; }

    auto writePacket = [&](AVPacket *p, int outIdx, AVRational srcTb) -> bool {
        AVStream *outSt = outCtx->streams[outIdx];
        p->stream_index = outIdx;
        av_packet_rescale_ts(p, srcTb, outSt->time_base);
        p->pos = -1;
        if (p->dts != AV_NOPTS_VALUE) {
            if (lastDts[outIdx] != AV_NOPTS_VALUE && p->dts <= lastDts[outIdx]) {
                p->dts = lastDts[outIdx] + 1;
                if (p->pts != AV_NOPTS_VALUE && p->pts < p->dts) p->pts = p->dts;
            }
            lastDts[outIdx] = p->dts;
        }
        return av_interleaved_write_frame(outCtx, p) >= 0;
    };

    int64_t pktCount = 0;
    while (av_read_frame(inCtx, pkt) >= 0) {
        const int inIdx = pkt->stream_index;
        if (inIdx < 0 || size_t(inIdx) >= streamMap.size() || streamMap[inIdx] < 0) {
            av_packet_unref(pkt);
            continue;
        }
        const int outIdx = streamMap[inIdx];
        AVStream *inSt = inCtx->streams[inIdx];
        AVBSFContext *bsf = bsfs[outIdx];
        if (bsf) {
            if (av_bsf_send_packet(bsf, pkt) >= 0) {
                while (av_bsf_receive_packet(bsf, pkt) == 0) {
                    if (!writePacket(pkt, outIdx, bsf->time_base_out.den > 0 ? bsf->time_base_out : inSt->time_base)) {
                        av_packet_unref(pkt);
                        error_out = "Error escribiendo paquete AAC remuxeado a MP4.";
                        cleanup();
                        return false;
                    }
                    ++pktCount;
                    av_packet_unref(pkt);
                }
            }
            av_packet_unref(pkt);
        } else {
            if (!writePacket(pkt, outIdx, inSt->time_base)) {
                av_packet_unref(pkt);
                error_out = "Error escribiendo paquete durante el remux MP4.";
                cleanup();
                return false;
            }
            ++pktCount;
            av_packet_unref(pkt);
        }
    }

    if (av_write_trailer(outCtx) < 0) {
        error_out = "Error finalizando el índice MP4.";
        cleanup();
        return false;
    }
    if (useRealFile) {
        if (avio_closep(&outCtx->pb) < 0) {
            error_out = "Error cerrando el archivo MP4 temporal.";
            cleanup();
            return false;
        }
    } else {
        avio_flush(outAvio);
        if (outAvio->error < 0 || fsync(out_fd) != 0) {
            error_out = "Error al volcar el archivo MP4 al almacenamiento.";
            cleanup();
            return false;
        }
    }
    if (out_packets) *out_packets = pktCount;
    if (out_duration_ms && inCtx->duration != AV_NOPTS_VALUE && inCtx->duration > 0) {
        *out_duration_ms = inCtx->duration / 1000;
    }
    ok = true;
    cleanup();
    return ok;
}

bool android_ffmpeg_remux_fd(int in_fd, int out_fd, const char *in_ext_hint,
                             std::string &error_out, int64_t *out_packets,
                             int64_t *out_duration_ms) {
    return android_ffmpeg_remux_impl(in_fd, out_fd, nullptr, in_ext_hint, error_out, out_packets, out_duration_ms);
}

bool android_ffmpeg_remux_to_file(int in_fd, const char *out_path, const char *in_ext_hint,
                                  std::string &error_out, int64_t *out_packets,
                                  int64_t *out_duration_ms) {
    return android_ffmpeg_remux_impl(in_fd, -1, out_path, in_ext_hint, error_out, out_packets, out_duration_ms);
}

bool android_ffmpeg_write_replay_mp4(const char *path,
                                     const char *video_codec,
                                     int width, int height, int sample_rate,
                                     const uint8_t *video_csd, size_t video_csd_size,
                                     const uint8_t *audio_csd, size_t audio_csd_size,
                                     const AndroidReplayPacketView *packets, size_t packet_count) {
    if (!path || !*path || !video_csd || video_csd_size == 0 || !packets || packet_count == 0) {
        return false;
    }
    size_t first_kf = packet_count;
    for (size_t i = 0; i < packet_count; ++i) {
        if (!packets[i].is_audio && packets[i].keyframe && packets[i].data && packets[i].size > 0) {
            first_kf = i;
            break;
        }
    }
    if (first_kf >= packet_count) return false;
    const int64_t base_pts_us = packets[first_kf].pts_us;

    AVFormatContext *outCtx = nullptr;
    AVPacket *avpkt = nullptr;
    bool ok = false;
    auto cleanup = [&]() {
        if (avpkt) av_packet_free(&avpkt);
        if (outCtx) {
            if (outCtx->pb) avio_closep(&outCtx->pb);
            avformat_free_context(outCtx);
        }
        if (!ok) unlink(path);
    };

    if (avformat_alloc_output_context2(&outCtx, nullptr, "mp4", path) < 0 || !outCtx) {
        cleanup();
        return false;
    }

    const AVCodecDescriptor *vdesc = avcodec_descriptor_get_by_name(
        (video_codec && *video_codec) ? video_codec : "h264");
    const AVCodecID vcodecId = vdesc ? vdesc->id : AV_CODEC_ID_H264;

    AVStream *vst = avformat_new_stream(outCtx, nullptr);
    if (!vst) { cleanup(); return false; }
    vst->codecpar->codec_type = AVMEDIA_TYPE_VIDEO;
    vst->codecpar->codec_id = vcodecId;
    vst->codecpar->width = width > 0 ? width : 1280;
    vst->codecpar->height = height > 0 ? height : 720;
    vst->codecpar->color_primaries = AVCOL_PRI_BT709;
    vst->codecpar->color_trc = AVCOL_TRC_BT709;
    vst->codecpar->color_space = AVCOL_SPC_BT709;
    vst->codecpar->color_range = AVCOL_RANGE_MPEG;
    vst->time_base = {1, 1000000};
    vst->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(video_csd_size + AV_INPUT_BUFFER_PADDING_SIZE));
    if (!vst->codecpar->extradata) { cleanup(); return false; }
    std::memcpy(vst->codecpar->extradata, video_csd, video_csd_size);
    vst->codecpar->extradata_size = int(video_csd_size);

    AVStream *ast = nullptr;
    if (audio_csd && audio_csd_size > 0) {
        ast = avformat_new_stream(outCtx, nullptr);
        if (ast) {
            ast->codecpar->codec_type = AVMEDIA_TYPE_AUDIO;
            ast->codecpar->codec_id = AV_CODEC_ID_AAC;
            ast->codecpar->sample_rate = sample_rate > 0 ? sample_rate : 48000;
            av_channel_layout_default(&ast->codecpar->ch_layout, 2);
            ast->time_base = {1, 1000000};
            ast->codecpar->extradata = static_cast<uint8_t *>(av_mallocz(audio_csd_size + AV_INPUT_BUFFER_PADDING_SIZE));
            if (ast->codecpar->extradata) {
                std::memcpy(ast->codecpar->extradata, audio_csd, audio_csd_size);
                ast->codecpar->extradata_size = int(audio_csd_size);
            } else {
                ast = nullptr;
            }
        }
    }

    if (avio_open(&outCtx->pb, path, AVIO_FLAG_WRITE) < 0) {
        cleanup();
        return false;
    }

    AVDictionary *opts = nullptr;
    av_dict_set(&opts, "movflags", "+faststart+write_colr", 0);
    const int hdrRc = avformat_write_header(outCtx, &opts);
    av_dict_free(&opts);
    if (hdrRc < 0) {
        cleanup();
        return false;
    }

    avpkt = av_packet_alloc();
    if (!avpkt) { cleanup(); return false; }

    size_t written_v = 0;
    size_t written_a = 0;
    int64_t last_v_us = -1;
    int64_t last_a_us = -1;
    constexpr AVRational kUsecTb{1, 1000000};

    for (size_t i = first_kf; i < packet_count; ++i) {
        const auto &p = packets[i];
        if (!p.data || p.size == 0) continue;
        if (p.is_audio && !ast) continue;
        int64_t rel_us = p.pts_us - base_pts_us;
        if (rel_us < 0) continue;
        if (!p.is_audio) {
            if (rel_us <= last_v_us) rel_us = last_v_us + 1000;
            last_v_us = rel_us;
        } else {
            if (rel_us <= last_a_us) rel_us = last_a_us + 1000;
            last_a_us = rel_us;
        }
        av_packet_unref(avpkt);
        avpkt->data = const_cast<uint8_t *>(p.data);
        avpkt->size = int(p.size);
        AVStream *st = p.is_audio ? ast : vst;
        avpkt->stream_index = st->index;
        avpkt->pts = av_rescale_q(rel_us, kUsecTb, st->time_base);
        avpkt->dts = avpkt->pts;
        avpkt->flags = (!p.is_audio && p.keyframe) ? AV_PKT_FLAG_KEY : 0;
        if (av_interleaved_write_frame(outCtx, avpkt) >= 0) {
            if (p.is_audio) ++written_a;
            else ++written_v;
        }
        // Clear borrowed pointer before unref/next iteration
        avpkt->data = nullptr;
        avpkt->size = 0;
    }

    if (written_v > 0 && av_write_trailer(outCtx) >= 0) {
        if (avio_closep(&outCtx->pb) >= 0) {
            ok = true;
        }
    }
    blog(LOG_INFO, "[android-ffmpeg-replay] Saved clip '%s' codec=%s ok=%d v=%zu a=%zu",
         path, (video_codec && *video_codec) ? video_codec : "h264", ok, written_v, written_a);
    cleanup();
    return ok;
}
