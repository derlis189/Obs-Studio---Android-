// SPDX-License-Identifier: GPL-2.0-or-later
//! Critically damped 2nd-order PI UVC arrival-timestamp smoother (no_std, zero-alloc).
//!
//! Absorbs USB URB burst/completion jitter (Kp = 1/16, Ki = 1/1024 -> zeta = 1.0),
//! self-calibrates 32-bit wrap-safe UVC device PTS clocks across batches when
//! `dwClockFrequency == 0`, enforces lead-ahead budgets without fabricating +1ns
//! compressed bursts, and monitors endpoint stalls.

const MIN_PERIOD_NS: u64 = 4_000_000; // 250 fps
const MAX_PERIOD_NS: u64 = 200_000_000; // 5 fps
const JITTER_GUARD_MIN_NS: u64 = 10_000_000; // 10 ms
const JITTER_EMA_MAX_NS: u64 = 20_000_000; // 20 ms
const ADAPT_MIN_NUM: u64 = 92; // -8%
const ADAPT_MAX_NUM: u64 = 108; // +8%
const SUSTAINED_LIMIT: u32 = 8;
const MAX_BATCH_FRAMES: u32 = 8;
const MIN_LEAD_BUDGET_NS: u64 = 17_000_000; // 17 ms
const MAX_LEAD_BUDGET_NS: u64 = 100_000_000; // 100 ms

#[repr(C)]
pub struct ObsRustUvcSmoother {
    pub period_ns: u64,
    pub active_period_ns: u64,
    pub max_lead_ns: u64,
    pub smoothed_ns: u64,
    pub last_raw_ns: u64,
    pub last_out_ns: u64,
    pub jitter_ema_ns: u64,
    pub frame_seq: u64,
    pub last_frame_seq: u64,

    // Cross-batch PTS clock frequency estimator (Hz) when dwClockFrequency == 0
    pub pts_clock_hz_ema: u64,
    pub pts_cal_raw_ns: u64,
    pub pts_cal_seq: u64,
    pub pts_cal_pts: u32,
    pub pts_orig_pts: u32,
    pub pts_orig_raw_ns: u64,
    pub pts_orig_seq: u64,
    pub pts_stable_count: u32,
    pub last_pts: u32,
    pub batch_frames: u32,
    pub pending_gap_count: u32,
    pub sustained_count: u32,
    pub pending_gap_sign: i32,
    pub sustained_sign: i32,
    pub pts_cal_valid: u8,
    pub last_has_pts: u8,
    pub valid: u8,
    pub discontinuity_pending: u8,
    pub pending_gap_abs_err_ns: i64,

    // Diagnostic telemetry
    pub total_frames: u64,
    pub smoothed_frames: u64,
    pub realign_discontinuity: u64,
    pub realign_gap: u64,
    pub realign_drift: u64,
    pub monotonic_clamps: u64,
    pub pts_disambiguated: u64,
    pub lead_budget_drops: u64,
    pub max_abs_err_ns: i64,
}

#[inline]
fn default_max_lead_ns(period_ns: u64) -> u64 {
    if !(MIN_PERIOD_NS..=MAX_PERIOD_NS).contains(&period_ns) {
        return 33_333_333;
    }
    let mut budget = period_ns.saturating_mul(2);
    if budget < MIN_LEAD_BUDGET_NS {
        budget = MIN_LEAD_BUDGET_NS;
    }
    if budget > MAX_LEAD_BUDGET_NS {
        budget = MAX_LEAD_BUDGET_NS;
    }
    budget
}

#[inline]
fn clamp_period(nominal_ns: u64, candidate_ns: i64) -> u64 {
    let mut lo = (nominal_ns.saturating_mul(ADAPT_MIN_NUM)) / 100;
    let mut hi = (nominal_ns.saturating_mul(ADAPT_MAX_NUM)) / 100;
    if lo < MIN_PERIOD_NS {
        lo = MIN_PERIOD_NS;
    }
    if hi > MAX_PERIOD_NS {
        hi = MAX_PERIOD_NS;
    }
    if candidate_ns < lo as i64 {
        lo
    } else if candidate_ns > hi as i64 {
        hi
    } else {
        candidate_ns as u64
    }
}

fn reset_state(sm: &mut ObsRustUvcSmoother) {
    sm.active_period_ns = sm.period_ns;
    sm.jitter_ema_ns = 0;
    sm.frame_seq = 0;
    sm.last_frame_seq = 0;
    sm.pts_clock_hz_ema = 0;
    sm.pts_cal_raw_ns = 0;
    sm.pts_cal_seq = 0;
    sm.pts_cal_pts = 0;
    sm.pts_orig_raw_ns = 0;
    sm.pts_orig_seq = 0;
    sm.pts_orig_pts = 0;
    sm.pts_stable_count = 0;
    sm.pts_cal_valid = 0;
    sm.last_pts = 0;
    sm.last_has_pts = 0;
    sm.batch_frames = 0;
    sm.valid = 0;
    sm.discontinuity_pending = 0;
    sm.pending_gap_sign = 0;
    sm.pending_gap_abs_err_ns = 0;
    sm.pending_gap_count = 0;
    sm.sustained_sign = 0;
    sm.sustained_count = 0;
}

fn reset_window(sm: &mut ObsRustUvcSmoother) {
    sm.total_frames = 0;
    sm.smoothed_frames = 0;
    sm.realign_discontinuity = 0;
    sm.realign_gap = 0;
    sm.realign_drift = 0;
    sm.monotonic_clamps = 0;
    sm.pts_disambiguated = 0;
    sm.lead_budget_drops = 0;
    sm.max_abs_err_ns = 0;
}

fn pts_calibrate_batch_end(
    sm: &mut ObsRustUvcSmoother,
    end_raw_ns: u64,
    end_pts: u32,
    end_seq: u64,
    period_ns: u64,
) {
    if sm.pts_cal_valid == 0 {
        sm.pts_cal_raw_ns = end_raw_ns;
        sm.pts_cal_pts = end_pts;
        sm.pts_cal_seq = end_seq;
        sm.pts_orig_raw_ns = end_raw_ns;
        sm.pts_orig_pts = end_pts;
        sm.pts_orig_seq = end_seq;
        sm.pts_cal_valid = 1;
        return;
    }

    if end_raw_ns <= sm.pts_cal_raw_ns || end_seq <= sm.pts_cal_seq {
        sm.pts_cal_valid = 0;
        return;
    }

    let dseq_step = end_seq - sm.pts_cal_seq;
    let dt_step = end_raw_ns - sm.pts_cal_raw_ns;
    let dpts_step = end_pts.wrapping_sub(sm.pts_cal_pts);

    if dpts_step == 0 || dpts_step >= 0x8000_0000 {
        sm.pts_stable_count = 0;
        sm.pts_cal_valid = 0;
        return;
    }

    let expected_ns = dseq_step.saturating_mul(period_ns);
    let step_plausible = dseq_step >= 1
        && dseq_step <= MAX_BATCH_FRAMES as u64
        && dt_step >= expected_ns / 2
        && dt_step <= (expected_ns.saturating_mul(3)) / 2;
    if !step_plausible {
        sm.pts_cal_raw_ns = end_raw_ns;
        sm.pts_cal_pts = end_pts;
        sm.pts_cal_seq = end_seq;
        sm.pts_orig_raw_ns = end_raw_ns;
        sm.pts_orig_pts = end_pts;
        sm.pts_orig_seq = end_seq;
        return;
    }

    let mut dt_use = dt_step;
    let mut dpts_use = dpts_step;
    if end_raw_ns > sm.pts_orig_raw_ns && end_seq > sm.pts_orig_seq {
        let dt_orig = end_raw_ns - sm.pts_orig_raw_ns;
        let dpts_orig = end_pts.wrapping_sub(sm.pts_orig_pts);
        if dt_orig >= dt_step
            && dt_orig <= 1_000_000_000
            && dpts_orig > 0
            && dpts_orig < 0x4000_0000
        {
            dt_use = dt_orig;
            dpts_use = dpts_orig;
        }
    }

    let est_hz = (((dpts_use as u128) * 1_000_000_000u128 + (dt_use as u128) / 2)
        / (dt_use as u128)) as u64;
    if (1_000..=2_000_000_000).contains(&est_hz) {
        if sm.pts_clock_hz_ema == 0 {
            sm.pts_clock_hz_ema = est_hz;
            sm.pts_stable_count = 1;
        } else {
            let ema = sm.pts_clock_hz_ema;
            let within_band = est_hz >= (ema * 3) / 4 && est_hz <= (ema * 5) / 4;
            if within_band {
                let w: u128 = if sm.pts_stable_count >= 4 { 7 } else { 3 };
                sm.pts_clock_hz_ema = (((ema as u128) * w + (est_hz as u128)) / (w + 1)) as u64;
                if sm.pts_stable_count < 64 {
                    sm.pts_stable_count += 1;
                }
            } else {
                sm.pts_clock_hz_ema = est_hz;
                sm.pts_stable_count = 1;
                sm.pts_orig_raw_ns = sm.pts_cal_raw_ns;
                sm.pts_orig_pts = sm.pts_cal_pts;
                sm.pts_orig_seq = sm.pts_cal_seq;
            }
        }
    }

    if end_raw_ns > sm.pts_orig_raw_ns && (end_raw_ns - sm.pts_orig_raw_ns) >= 500_000_000 {
        sm.pts_orig_raw_ns = sm.pts_cal_raw_ns;
        sm.pts_orig_pts = sm.pts_cal_pts;
        sm.pts_orig_seq = sm.pts_cal_seq;
    }

    sm.pts_cal_raw_ns = end_raw_ns;
    sm.pts_cal_pts = end_pts;
    sm.pts_cal_seq = end_seq;
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_smoother_configure(
    sm: *mut ObsRustUvcSmoother,
    frame_interval_100ns: u32,
) {
    if sm.is_null() {
        return;
    }
    let s = &mut *sm;
    core::ptr::write_bytes(s as *mut ObsRustUvcSmoother, 0, 1);
    s.period_ns = (frame_interval_100ns as u64).saturating_mul(100);
    s.max_lead_ns = default_max_lead_ns(s.period_ns);
    reset_state(s);
    reset_window(s);
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_smoother_reset(sm: *mut ObsRustUvcSmoother) {
    if !sm.is_null() {
        reset_state(&mut *sm);
    }
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_smoother_mark_discontinuity(sm: *mut ObsRustUvcSmoother) {
    if !sm.is_null() {
        (*sm).discontinuity_pending = 1;
    }
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_smoother_check_stall(
    sm: *const ObsRustUvcSmoother,
    now_ns: u64,
    timeout_ns: u64,
) -> bool {
    if sm.is_null() || timeout_ns == 0 {
        return false;
    }
    let s = &*sm;
    if s.valid == 0 || s.last_raw_ns == 0 || now_ns <= s.last_raw_ns {
        return false;
    }
    (now_ns - s.last_raw_ns) >= timeout_ns
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_smoother_step(
    sm: *mut ObsRustUvcSmoother,
    raw_ts: u64,
    has_pts: bool,
    pts: u32,
    clock_freq: u32,
    same_batch_hint: bool,
    enabled: bool,
    out_drop: *mut bool,
) -> u64 {
    if !out_drop.is_null() {
        *out_drop = false;
    }
    if sm.is_null() {
        return raw_ts;
    }
    let s = &mut *sm;
    s.total_frames = s.total_frames.wrapping_add(1);
    s.frame_seq = s.frame_seq.wrapping_add(1);
    let cur_seq = s.frame_seq;
    let mut out_ts = raw_ts;
    let mut dropped = false;

    if enabled && (MIN_PERIOD_NS..=MAX_PERIOD_NS).contains(&s.period_ns) {
        if !(MIN_PERIOD_NS..=MAX_PERIOD_NS).contains(&s.active_period_ns) {
            s.active_period_ns = s.period_ns;
        }
        let period = s.active_period_ns;
        let lead_budget = if s.max_lead_ns > 0 {
            s.max_lead_ns
        } else {
            default_max_lead_ns(s.period_ns)
        };
        let same_batch_arrival = s.valid != 0
            && s.discontinuity_pending == 0
            && (same_batch_hint
                || raw_ts <= s.last_raw_ns
                || (raw_ts - s.last_raw_ns) < period / 4);

        if s.valid == 0 || s.discontinuity_pending != 0 {
            s.pts_cal_valid = 0;
            s.batch_frames = 1;
        } else if same_batch_arrival {
            s.batch_frames = s.batch_frames.saturating_add(1);
        } else {
            if clock_freq < 1000 {
                if s.last_has_pts != 0 && s.batch_frames <= MAX_BATCH_FRAMES {
                    pts_calibrate_batch_end(s, s.last_raw_ns, s.last_pts, s.last_frame_seq, period);
                } else {
                    s.pts_cal_valid = 0;
                }
            }
            s.batch_frames = 1;
        }

        let mut pts_dt_ns: u64 = 0;
        let eff_clock_hz: u64 = if clock_freq >= 1000 {
            clock_freq as u64
        } else if s.pts_stable_count >= 2 {
            s.pts_clock_hz_ema
        } else {
            0
        };
        if s.valid != 0 && s.discontinuity_pending == 0 && has_pts && s.last_has_pts != 0 {
            let dpts = pts.wrapping_sub(s.last_pts);
            if dpts > 0 && dpts < 0x8000_0000 {
                if eff_clock_hz >= 1000 {
                    let cand = (((dpts as u128) * 1_000_000_000u128 + (eff_clock_hz as u128) / 2)
                        / (eff_clock_hz as u128)) as u64;
                    if cand >= period / 4 && cand <= period.saturating_mul(4) {
                        pts_dt_ns = cand;
                    }
                }
            } else if clock_freq < 1000 {
                s.pts_stable_count = 0;
                s.pts_cal_valid = 0;
            }
        }

        if s.valid == 0 {
            s.smoothed_ns = raw_ts;
            s.valid = 1;
            s.discontinuity_pending = 0;
            s.pending_gap_sign = 0;
            s.pending_gap_count = 0;
            s.sustained_sign = 0;
            s.sustained_count = 0;
        } else if s.discontinuity_pending != 0 {
            s.smoothed_ns = raw_ts;
            s.discontinuity_pending = 0;
            s.pending_gap_sign = 0;
            s.pending_gap_count = 0;
            s.sustained_sign = 0;
            s.sustained_count = 0;
            s.realign_discontinuity = s.realign_discontinuity.wrapping_add(1);
        } else {
            let mut step_ns = period;
            if same_batch_arrival && pts_dt_ns > 0 {
                step_ns = pts_dt_ns;
                s.pts_disambiguated = s.pts_disambiguated.wrapping_add(1);
            }

            let pred = s.smoothed_ns.saturating_add(step_ns);
            let err: i64 = (raw_ts as i128 - pred as i128)
                .clamp(i64::MIN as i128, i64::MAX as i128) as i64;
            let abs_err: i64 = err.saturating_abs();
            let large_backward_clock =
                raw_ts < s.last_raw_ns && (s.last_raw_ns - raw_ts) > period.saturating_mul(2);

            let soft_snap: i64 = ((period.saturating_mul(3)) / 4) as i64;
            let batch_guard_ns = period.saturating_mul((MAX_BATCH_FRAMES - 1) as u64);
            let mut jitter_guard = (s.jitter_ema_ns.saturating_mul(5)) / 2;
            if jitter_guard < JITTER_GUARD_MIN_NS {
                jitter_guard = JITTER_GUARD_MIN_NS;
            }
            let hard_snap_u = if batch_guard_ns > jitter_guard {
                batch_guard_ns
            } else {
                jitter_guard
            };
            let hard_snap = if soft_snap > hard_snap_u as i64 {
                soft_snap
            } else {
                hard_snap_u as i64
            };
            let shrink_margin = (period / 4) as i64;

            if same_batch_arrival && abs_err > soft_snap {
                if s.batch_frames > MAX_BATCH_FRAMES {
                    dropped = true;
                } else if err > 0 {
                    if s.pending_gap_sign == 1
                        && abs_err.saturating_add(shrink_margin) < s.pending_gap_abs_err_ns
                    {
                        s.pending_gap_abs_err_ns = abs_err;
                    }
                    s.smoothed_ns = pred;
                    s.smoothed_frames = s.smoothed_frames.wrapping_add(1);
                    if abs_err > s.max_abs_err_ns {
                        s.max_abs_err_ns = abs_err;
                    }
                } else {
                    let mut pull = (abs_err as u64) / 16;
                    if pull > period / 16 {
                        pull = period / 16;
                    }
                    let cand = pred.saturating_sub(pull);
                    if cand > raw_ts.saturating_add(lead_budget) {
                        dropped = true;
                    } else {
                        s.smoothed_ns = cand;
                        s.smoothed_frames = s.smoothed_frames.wrapping_add(1);
                        if abs_err > s.max_abs_err_ns {
                            s.max_abs_err_ns = abs_err;
                        }
                    }
                }
            } else if large_backward_clock || (err > 0 && abs_err > hard_snap) {
                s.smoothed_ns = raw_ts;
                s.pending_gap_sign = 0;
                s.pending_gap_count = 0;
                s.sustained_sign = 0;
                s.sustained_count = 0;
                s.realign_gap = s.realign_gap.wrapping_add(1);
            } else if abs_err > soft_snap {
                let sign = if err > 0 { 1 } else { -1 };
                let confirm_needed: u32 = if sign < 0 { 3 } else { 2 };
                if sign == s.pending_gap_sign {
                    if abs_err.saturating_add(shrink_margin) >= s.pending_gap_abs_err_ns {
                        s.pending_gap_count = s.pending_gap_count.saturating_add(1);
                    } else {
                        s.pending_gap_abs_err_ns = abs_err;
                    }
                } else {
                    s.pending_gap_sign = sign;
                    s.pending_gap_abs_err_ns = abs_err;
                    s.pending_gap_count = 1;
                }

                if s.pending_gap_count >= confirm_needed {
                    s.smoothed_ns = raw_ts;
                    s.pending_gap_sign = 0;
                    s.pending_gap_abs_err_ns = 0;
                    s.pending_gap_count = 0;
                    s.sustained_sign = 0;
                    s.sustained_count = 0;
                    s.realign_gap = s.realign_gap.wrapping_add(1);
                } else if sign > 0 {
                    s.smoothed_ns = pred;
                    s.smoothed_frames = s.smoothed_frames.wrapping_add(1);
                    if abs_err > s.max_abs_err_ns {
                        s.max_abs_err_ns = abs_err;
                    }
                } else {
                    let mut pull = (abs_err as u64) / 16;
                    if pull > period / 16 {
                        pull = period / 16;
                    }
                    let cand = pred.saturating_sub(pull);
                    if cand > raw_ts.saturating_add(lead_budget) {
                        dropped = true;
                    } else {
                        s.smoothed_ns = cand;
                        s.smoothed_frames = s.smoothed_frames.wrapping_add(1);
                        if abs_err > s.max_abs_err_ns {
                            s.max_abs_err_ns = abs_err;
                        }
                    }
                }
            } else {
                // Normal jitter band: critically damped 2nd-order PI (Kp=1/16, Ki=1/1024)
                s.pending_gap_sign = 0;
                s.pending_gap_count = 0;

                let sample_jit = (abs_err as u64).min(JITTER_EMA_MAX_NS);
                if s.jitter_ema_ns == 0 {
                    s.jitter_ema_ns = sample_jit;
                } else {
                    s.jitter_ema_ns = (s.jitter_ema_ns * 7 + sample_jit) / 8;
                }

                let next_period = clamp_period(s.period_ns, (period as i64).saturating_add(err / 1024));
                let period_clamped = next_period == period && (err / 1024) != 0;
                s.active_period_ns = next_period;

                let drift_thresh = (next_period / 4) as i64;
                if period_clamped && abs_err > drift_thresh {
                    let sign = if err > 0 { 1 } else { -1 };
                    if sign == s.sustained_sign {
                        s.sustained_count = s.sustained_count.saturating_add(1);
                    } else {
                        s.sustained_sign = sign;
                        s.sustained_count = 1;
                    }
                } else {
                    s.sustained_sign = 0;
                    s.sustained_count = 0;
                }

                if s.sustained_count >= SUSTAINED_LIMIT {
                    s.smoothed_ns = raw_ts;
                    s.sustained_sign = 0;
                    s.sustained_count = 0;
                    s.realign_drift = s.realign_drift.wrapping_add(1);
                } else {
                    let adj = (pred as i128) + (err / 16) as i128;
                    s.smoothed_ns = adj.max(0) as u64;
                    s.smoothed_frames = s.smoothed_frames.wrapping_add(1);
                    if abs_err > s.max_abs_err_ns {
                        s.max_abs_err_ns = abs_err;
                    }
                }
            }
        }

        if dropped {
            s.lead_budget_drops = s.lead_budget_drops.wrapping_add(1);
            if !out_drop.is_null() {
                *out_drop = true;
                s.last_raw_ns = raw_ts;
                s.last_frame_seq = cur_seq;
                s.last_has_pts = if has_pts { 1 } else { 0 };
                if has_pts {
                    s.last_pts = pts;
                }
                return 0;
            }
            s.smoothed_ns = raw_ts.saturating_add(lead_budget);
        }
        out_ts = s.smoothed_ns;
    } else {
        reset_state(s);
    }

    s.last_raw_ns = raw_ts;
    s.last_frame_seq = cur_seq;
    s.last_has_pts = if has_pts { 1 } else { 0 };
    if has_pts {
        s.last_pts = pts;
    }
    if out_ts <= s.last_out_ns {
        out_ts = s.last_out_ns.saturating_add(1);
        s.monotonic_clamps = s.monotonic_clamps.wrapping_add(1);
    }
    s.last_out_ns = out_ts;
    out_ts
}
