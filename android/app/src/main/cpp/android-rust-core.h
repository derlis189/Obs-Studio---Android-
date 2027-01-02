// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <cstddef>
#include <cstdint>

extern "C" {

// ---------------------------------------------------------------------------
// 1. Voice Modulator DSP (ARM64 NEON, zero-alloc, complex phasor oscillator)
// ---------------------------------------------------------------------------
struct ObsRustVoiceState {
    uint32_t write_idx;
    float pitch_phase;
    float pitch_re;
    float pitch_im;
    float robot_re;
    float robot_im;
};

void obs_rust_voice_mod_process(
    float *const *rings,
    uint32_t ring_mask,
    ObsRustVoiceState *state,
    float *const *audio_planes,
    uint32_t channels,
    uint32_t frames,
    int32_t mode,          // 0 = Pitch, 1 = Robot
    float mix,
    float semitones,
    float delay_min,
    float delay_depth,
    float pitch_phase_inc,
    float pitch_step_re,
    float pitch_step_im,
    float robot_step_re,
    float robot_step_im);

// ---------------------------------------------------------------------------
// 2. Unified O(1) Contiguous GOP-Aligned Packet Ring Buffer + Annex-B Splitter
// ---------------------------------------------------------------------------
struct ObsRustRing;

struct ObsRustRingStats {
    size_t packet_count;
    size_t total_bytes;
    int64_t duration_us;
    int64_t latest_video_pts_us;
    uint32_t gop_count;
};

struct ObsRustSnapPacket {
    size_t offset;
    uint32_t size;
    uint32_t flags; // bit 0 = is_audio, bit 1 = keyframe
    int64_t pts_us;
    int64_t dts_us;
    int32_t tb_num;
    int32_t tb_den;
    int32_t track;
};

struct ObsRustSnapshot {
    uint8_t *payload;
    size_t payload_bytes;
    ObsRustSnapPacket *packets;
    size_t packet_count;
};

ObsRustRing *obs_rust_ring_create(size_t max_bytes, size_t max_packets, int64_t max_duration_us);
void obs_rust_ring_destroy(ObsRustRing *ring);
void obs_rust_ring_clear(ObsRustRing *ring);
void obs_rust_ring_set_limits(ObsRustRing *ring, size_t max_bytes, int64_t max_duration_us);
bool obs_rust_ring_push(
    ObsRustRing *ring,
    const uint8_t *data,
    size_t len,
    int64_t pts_us,
    int64_t dts_us,
    int32_t tb_num,
    int32_t tb_den,
    int32_t track,
    bool is_audio,
    bool keyframe);
ObsRustRingStats obs_rust_ring_stats(const ObsRustRing *ring);
bool obs_rust_ring_snapshot(const ObsRustRing *ring, int64_t clip_duration_us, ObsRustSnapshot *out);
void obs_rust_snapshot_free(ObsRustSnapshot *snap);

struct ObsRustAnnexBSplit {
    size_t sps_off;
    size_t sps_len;
    size_t pps_off;
    size_t pps_len;
};
ObsRustAnnexBSplit obs_rust_split_annexb_csd(const uint8_t *csd, size_t len);

// ---------------------------------------------------------------------------
// 3. WebSocket RFC 6455 Masking (NEON) + Base64 + JSON Image Extractor + OSC
// ---------------------------------------------------------------------------
void obs_rust_ws_mask_inplace(uint8_t *data, size_t len, uint32_t mask_le);
intptr_t obs_rust_base64_decode(const uint8_t *src, size_t src_len, uint8_t *dst, size_t dst_cap);
intptr_t obs_rust_extract_json_image_b64(const uint8_t *json, size_t json_len, uint8_t *dst, size_t dst_cap);

// ---------------------------------------------------------------------------
// 4. Safe USB UVC Descriptor & PTP Container / JPEG SOI Parser
// ---------------------------------------------------------------------------
struct ObsRustUvcFrame {
    uint8_t format_index;
    uint8_t frame_index;
    uint8_t pix_fmt; // 0=MJPEG, 1=YUY2, 2=UYVY, 3=NV12, 4=I420, 5=H264, 6=HEVC
    uint8_t _pad;
    uint16_t width;
    uint16_t height;
    uint32_t frame_interval;
    uint32_t max_frame_bytes;
};

struct ObsRustUvcAlt {
    uint8_t alt_setting;
    uint8_t endpoint;
    uint8_t is_iso;
    uint8_t is_superspeed;
    uint32_t max_packet_size;
    uint32_t raw_packet_size;
};

struct ObsRustUvcParseResult {
    int32_t valid;
    int32_t vc_interface;
    int32_t vs_interface;
    uint16_t bcd_uvc;
    uint8_t pu_unit_id;
    uint8_t ct_unit_id;
    uint32_t pu_controls;
    uint32_t ct_controls;
    uint32_t clock_frequency;
    uint32_t frame_count;
    uint32_t alt_count;
    uint32_t chosen_frame_idx;
};

ObsRustUvcParseResult obs_rust_uvc_parse_descriptors(
    const uint8_t *desc,
    size_t len,
    int32_t target_height,
    int32_t target_fps,
    int32_t prefer_fmt,
    ObsRustUvcFrame *out_frames,
    uint32_t max_frames,
    ObsRustUvcAlt *out_alts,
    uint32_t max_alts);

int32_t obs_rust_uvc_probe_interfaces(
    const uint8_t *desc,
    size_t len,
    int32_t *out_vc_if,
    int32_t *out_vs_if);

intptr_t obs_rust_ptp_find_jpeg_soi(const uint8_t *data, size_t len, size_t max_scan);
bool obs_rust_ptp_decode_header(
    const uint8_t *buf,
    size_t len,
    uint32_t *out_total,
    uint16_t *out_type,
    uint16_t *out_code);
size_t obs_rust_ptp_encode_cmd(
    uint8_t *dst,
    size_t cap,
    uint16_t opcode,
    uint32_t tx_id,
    const uint32_t *params,
    size_t param_count);

// ---------------------------------------------------------------------------
// 5. Native Rust SRTLA v2 Bonding Router (zero-GC poll + android_setsocknetwork)
// ---------------------------------------------------------------------------
struct ObsRustSrtla;

ObsRustSrtla *obs_rust_srtla_create();
int32_t obs_rust_srtla_port(const ObsRustSrtla *s);
int32_t obs_rust_srtla_active_paths(const ObsRustSrtla *s);
bool obs_rust_srtla_set_route(
    ObsRustSrtla *s,
    int32_t index,
    int64_t net_handle,
    const uint8_t *ip_bytes,
    size_t ip_len, // 4 = IPv4, 16 = IPv6, 0 = clear route
    uint16_t port);
void obs_rust_srtla_destroy(ObsRustSrtla *s);

// ---------------------------------------------------------------------------
// 6. H.264 / HEVC Annex-B Bitstream Inspector (zero-alloc, slice-safe)
// ---------------------------------------------------------------------------
bool obs_rust_is_annexb_start(const uint8_t *data, size_t len);
bool obs_rust_annexb_has_config_nal(const uint8_t *data, size_t len, bool is_hevc);
bool obs_rust_annexb_is_keyframe(const uint8_t *data, size_t len, bool is_hevc);
size_t obs_rust_find_next_start_code(const uint8_t *data, size_t len, size_t from, size_t *out_sc_len);

// ---------------------------------------------------------------------------
// 7. UVC ISO/Bulk Payload Header Parser & MJPEG SOI/EOI Bounds Scanner
// ---------------------------------------------------------------------------
struct ObsRustUvcPayloadHdr {
    uint8_t valid;
    uint8_t fid;
    uint8_t eof;
    uint8_t err;
    uint8_t has_pts;
    uint8_t hdr_len;
    uint16_t _pad;
    uint32_t pts;
    size_t payload_off;
    size_t payload_len;
};

ObsRustUvcPayloadHdr obs_rust_uvc_parse_payload_hdr(const uint8_t *pkt, size_t len, size_t max_hdr_len);
bool obs_rust_uvc_is_strict_header(const uint8_t *pkt, size_t len);

struct ObsRustJpegBounds {
    uint8_t valid;
    uint8_t needs_eoi;
    uint16_t _pad;
    size_t offset;
    size_t len;
};

ObsRustJpegBounds obs_rust_uvc_find_jpeg_bounds(const uint8_t *data, size_t len, size_t max_scan);
size_t obs_rust_uvc_find_jpeg_eoi(const uint8_t *data, size_t len);

// ---------------------------------------------------------------------------
// 8. Audio & Pixel DSP (LocalVocal 16 kHz Downsampler/VAD + NEON HTML Alpha)
// ---------------------------------------------------------------------------
struct ObsRustLocalVocalState {
    uint32_t pos;
    uint32_t phase;
    uint32_t count;
    float sum;
    float energy;
};

uint32_t obs_rust_localvocal_downsample(
    const float *a,
    const float *b,
    uint32_t frames,
    uint32_t rate,
    ObsRustLocalVocalState *state,
    float *out_buf,
    uint32_t window,
    bool *out_ready,
    bool *out_silent);

void obs_rust_apply_alpha(uint8_t *pixels, uint32_t width, uint32_t height, uint32_t stride, bool paired);

// ---------------------------------------------------------------------------
// 9. VMC/OSC UDP Parser, Constant-Time Auth, RFC 6455 WS Header, PTZ Binary
// ---------------------------------------------------------------------------
struct ObsRustVmcEvent {
    uint8_t kind;        // 1 = BlendVal, 2 = BonePos, 3 = Head BonePos (+ Euler deg)
    uint8_t blend_slot;  // 1..=11 fast slot ID, 0 = custom blendshape only
    uint16_t _pad;
    uint32_t name_off;
    uint32_t name_len;
    float v0;
    float v1;
    float v2;
    float v3;
    float v4;
    float v5;
    float v6;
};

size_t obs_rust_parse_vmc_osc(const uint8_t *data, size_t len, ObsRustVmcEvent *out_events, size_t max_events);
bool obs_rust_const_time_eq(const uint8_t *a, size_t a_len, const uint8_t *b, size_t b_len);

struct ObsRustWsHeader {
    int32_t status; // 1 = valid, 0 = need more bytes, -1 = protocol error
    uint8_t opcode;
    uint8_t fin;
    uint8_t masked;
    uint8_t hdr_len;
    uint32_t mask_le;
    uint64_t payload_len;
};

ObsRustWsHeader obs_rust_ws_parse_hdr(const uint8_t *buf, size_t len, uint64_t max_payload, bool require_masked);

size_t obs_rust_ptz_pelco_d(int32_t addr, uint8_t cmd1, uint8_t cmd2, uint8_t d1, uint8_t d2, uint8_t *dst, size_t cap);
size_t obs_rust_ptz_pelco_d_move(int32_t addr, float pan, float tilt, float zoom, uint8_t *dst, size_t cap);
size_t obs_rust_ptz_visca_wrap_udp(uint32_t seq, const uint8_t *payload, size_t payload_len, uint8_t *dst, size_t cap);

// ---------------------------------------------------------------------------
// 10. Memory-Safe ELF64 AArch64 Plugin Inspector + Streaming SHA-256
// ---------------------------------------------------------------------------
struct ObsRustElfDep {
    uint32_t off;
    uint32_t len;
};

struct ObsRustElfResult {
    int32_t valid;
    int32_t has_wx_segment;
    int32_t has_forbidden_dep;
    uint32_t dep_count;
};

ObsRustElfResult obs_rust_elf64_inspect(
    const uint8_t *bytes,
    size_t len,
    ObsRustElfDep *out_deps,
    uint32_t max_deps);

struct ObsRustSha256Ctx {
    uint32_t state[8];
    uint64_t total_len;
    uint8_t buf[64];
    uint32_t buf_len;
};

void obs_rust_sha256_init(ObsRustSha256Ctx *ctx);
void obs_rust_sha256_update(ObsRustSha256Ctx *ctx, const uint8_t *data, size_t len);
bool obs_rust_sha256_final_hex(ObsRustSha256Ctx *ctx, uint8_t *out_hex, size_t cap);

// ---------------------------------------------------------------------------
// 11. Fuzz-Safe URL Decoder, SRT URI Parser, Stream Normalizer & Validator
// ---------------------------------------------------------------------------
size_t obs_rust_url_decode(const uint8_t *src, size_t len, uint8_t *dst, size_t cap);

struct ObsRustSrtParsed {
    uint8_t mode;      // 0 = caller, 1 = listener
    uint8_t pbkeylen;  // 16, 24, 32
    uint16_t port;
    int32_t latency_ms;
    uint32_t host_off;
    uint32_t host_len;
    uint16_t streamid_len;
    uint16_t passphrase_len;
    uint8_t streamid[256];
    uint8_t passphrase[128];
};

ObsRustSrtParsed obs_rust_parse_srt_url(
    const uint8_t *raw_url,
    size_t raw_len,
    bool fallback_listener,
    int32_t fallback_port,
    int32_t fallback_latency_ms);

size_t obs_rust_normalize_stream_server(const uint8_t *src, size_t len, uint8_t *dst, size_t cap);
int32_t obs_rust_validate_stream_endpoint(
    const uint8_t *server,
    size_t server_len,
    const uint8_t *key,
    size_t key_len,
    const uint8_t *platform,
    size_t platform_len,
    bool allow_srt_and_whip);

// ---------------------------------------------------------------------------
// 12. Adaptive Bitrate Controller (AIMD + Thermal + Hysteresis)
// ---------------------------------------------------------------------------
int32_t obs_rust_video_bitrate_target(int32_t base, int32_t network, int32_t thermal_tier, bool allow_thermal);

struct ObsRustBitrateCtrl {
    int32_t base_kbps;
    int32_t min_kbps;
    int32_t current_kbps;
    float rtt_baseline_ms;
    float rtt_ewma_ms;
    uint32_t stable_ticks;
    uint32_t congested_ticks;
    int32_t last_dropped;
    int32_t last_total;
};

void obs_rust_bitrate_ctrl_init(ObsRustBitrateCtrl *ctrl, int32_t base_kbps, int32_t min_kbps);
int32_t obs_rust_bitrate_ctrl_step(
    ObsRustBitrateCtrl *ctrl,
    int32_t dropped_frames,
    int32_t total_frames,
    float rtt_ms,
    float congestion,
    int32_t thermal_tier,
    bool allow_thermal);

int32_t obs_rust_stream_health_level(
    float drop_ratio,
    float congestion,
    int32_t thermal_tier,
    bool reconnecting);

// ---------------------------------------------------------------------------
// 13. ARM64 NEON Video & Audio DSP (RGBA Copy/Flip/BGRA, YUY2->NV12, Planar Limit)
// ---------------------------------------------------------------------------
void obs_rust_rgba_copy_flip(
    uint8_t *dst,
    uint32_t dst_stride,
    const uint8_t *src,
    uint32_t src_stride,
    uint32_t width,
    uint32_t height,
    bool flip_v,
    bool swap_rb);

bool obs_rust_yuy2_to_nv12(
    const uint8_t *src,
    uint32_t src_stride,
    uint8_t *dst_y,
    uint32_t dst_y_stride,
    uint8_t *dst_uv,
    uint32_t dst_uv_stride,
    uint32_t width,
    uint32_t height,
    bool is_uyvy);

bool obs_rust_nv12_crop_copy(
    const uint8_t *src_base,
    size_t src_avail,
    uint32_t src_stride,
    uint32_t src_slice_height,
    uint32_t crop_x,
    uint32_t crop_y,
    uint32_t width,
    uint32_t height,
    uint8_t *dst_y,
    uint32_t dst_y_stride,
    uint8_t *dst_uv,
    uint32_t dst_uv_stride);

void obs_rust_audio_planar_limit(
    const float *left_in,
    const float *right_in,
    float *planar_out,
    uint32_t frames,
    float gain);

void obs_rust_f32_mask_to_u8(
    const float *src,
    uint8_t *dst,
    size_t count);

// ---------------------------------------------------------------------------
// 14. Zero-GC Live Chat Protocol Parser (Twitch IRCv3 + Hex Color)
// ---------------------------------------------------------------------------
struct ObsRustTwitchMsg {
    uint8_t valid;
    uint8_t badge_kind;
    uint8_t has_color;
    uint8_t _pad;
    uint32_t color_argb;
    uint32_t author_off;
    uint32_t author_len;
    uint32_t text_off;
    uint32_t text_len;
    uint32_t id_off;
    uint32_t id_len;
    uint32_t emotes_off;
    uint32_t emotes_len;
};

ObsRustTwitchMsg obs_rust_parse_twitch_irc(const uint8_t *line, size_t len);
uint32_t obs_rust_parse_hex_color(const uint8_t *src, size_t len, uint32_t fallback_argb);

// ---------------------------------------------------------------------------
// 15. AAudio Monitor Buffer Policy + Stereo Linear Resampler (44.1k <-> 48k)
// ---------------------------------------------------------------------------
struct ObsRustAudioBufPolicy {
    int32_t burst;
    int32_t capacity;
    int32_t target;
    int32_t previous_xruns;
    uint64_t stable_since;
};

void obs_rust_audio_buf_reset(
    ObsRustAudioBufPolicy *p,
    int32_t frames_per_burst,
    int32_t capacity_frames,
    int32_t xruns,
    uint64_t now_ns);
int32_t obs_rust_audio_buf_update(ObsRustAudioBufPolicy *p, int32_t xruns, uint64_t now_ns);

struct ObsRustResamplerState {
    uint32_t frac_q16;
    float prev_l;
    float prev_r;
    uint8_t initialized;
};

uint32_t obs_rust_resample_stereo_linear(
    const float *in_ptr,
    uint32_t in_frames,
    uint32_t in_rate,
    float *out_ptr,
    uint32_t max_out_frames,
    uint32_t out_rate,
    ObsRustResamplerState *state,
    float gain,
    uint32_t *out_consumed);

// ---------------------------------------------------------------------------
// 16. Move Transition Deterministic Math (Easing + 2D Affine Decompose/Compose)
// ---------------------------------------------------------------------------
struct ObsRustMoveEntry {
    float scale;
    float offset_x;
    float offset_y;
};

struct ObsRustMoveBasis {
    float xx;
    float xy;
    float yx;
    float yy;
};

struct ObsRustMoveScaleShear {
    float x;
    float y;
    float shear;
};

float obs_rust_move_easing(int32_t mode, float time);
ObsRustMoveScaleShear obs_rust_move_decompose(ObsRustMoveBasis basis, float cos_a, float sin_a);
ObsRustMoveBasis obs_rust_move_compose(ObsRustMoveScaleShear scale, float cos_a, float sin_a);
ObsRustMoveEntry obs_rust_move_unmatched(int32_t style, bool incoming, float progress, float width, float height);

// ---------------------------------------------------------------------------
// 17. Broadcast Vocal Chain DSP (80 Hz HPF + Noise Gate + Soft Compressor/Limiter)
// ---------------------------------------------------------------------------
struct ObsRustVocalChainState {
    float sample_rate;
    float hpf_alpha;
    float hpf_x1_l;
    float hpf_y1_l;
    float hpf_x1_r;
    float hpf_y1_r;
    float gate_env;
    float gate_gain;
    float comp_env;
    float last_gr_db;
};

void obs_rust_vocal_chain_init(ObsRustVocalChainState *state, uint32_t sample_rate);
void obs_rust_vocal_chain_process(
    ObsRustVocalChainState *state,
    float *left,
    float *right,
    uint32_t frames,
    bool enable_hpf,
    float gate_thresh_db,
    float comp_thresh_db,
    float comp_ratio,
    float makeup_gain_db);

// ---------------------------------------------------------------------------
// 18. Critically Damped 2nd-Order PI UVC Timestamp Smoother + Stall Watchdog
// ---------------------------------------------------------------------------
struct ObsRustUvcSmoother {
    uint64_t period_ns;
    uint64_t active_period_ns;
    uint64_t max_lead_ns;
    uint64_t smoothed_ns;
    uint64_t last_raw_ns;
    uint64_t last_out_ns;
    uint64_t jitter_ema_ns;
    uint64_t frame_seq;
    uint64_t last_frame_seq;

    uint64_t pts_clock_hz_ema;
    uint64_t pts_cal_raw_ns;
    uint64_t pts_cal_seq;
    uint32_t pts_cal_pts;
    uint32_t pts_orig_pts;
    uint64_t pts_orig_raw_ns;
    uint64_t pts_orig_seq;
    uint32_t pts_stable_count;
    uint32_t last_pts;
    uint32_t batch_frames;
    uint32_t pending_gap_count;
    uint32_t sustained_count;
    int32_t pending_gap_sign;
    int32_t sustained_sign;
    uint8_t pts_cal_valid;
    uint8_t last_has_pts;
    uint8_t valid;
    uint8_t discontinuity_pending;
    int64_t pending_gap_abs_err_ns;

    uint64_t total_frames;
    uint64_t smoothed_frames;
    uint64_t realign_discontinuity;
    uint64_t realign_gap;
    uint64_t realign_drift;
    uint64_t monotonic_clamps;
    uint64_t pts_disambiguated;
    uint64_t lead_budget_drops;
    int64_t max_abs_err_ns;
};

void obs_rust_uvc_smoother_configure(ObsRustUvcSmoother *sm, uint32_t frame_interval_100ns);
void obs_rust_uvc_smoother_reset(ObsRustUvcSmoother *sm);
void obs_rust_uvc_smoother_mark_discontinuity(ObsRustUvcSmoother *sm);
bool obs_rust_uvc_smoother_check_stall(const ObsRustUvcSmoother *sm, uint64_t now_ns, uint64_t timeout_ns);
uint64_t obs_rust_uvc_smoother_step(
    ObsRustUvcSmoother *sm,
    uint64_t raw_ts,
    bool has_pts,
    uint32_t pts,
    uint32_t clock_freq,
    bool same_batch_hint,
    bool enabled,
    bool *out_drop);

} // extern "C"
