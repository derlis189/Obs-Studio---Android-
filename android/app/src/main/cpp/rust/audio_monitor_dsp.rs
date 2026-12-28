// SPDX-License-Identifier: GPL-2.0-or-later
//! Real-time `#![no_std]` AAudio Buffer Policy state machine + zero-alloc
//! Q16.16 stereo linear resampler (handles 44.1 kHz <-> 48 kHz Bluetooth/USB
//! headphone mismatches without clicks or XRuns) + soft peak limiter.

use core::slice;

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustAudioBufPolicy {
    pub burst: i32,
    pub capacity: i32,
    pub target: i32,
    pub previous_xruns: i32,
    pub stable_since: u64,
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_audio_buf_reset(
    p: *mut ObsRustAudioBufPolicy,
    frames_per_burst: i32,
    capacity_frames: i32,
    xruns: i32,
    now_ns: u64,
) {
    if p.is_null() {
        return;
    }
    let burst = if frames_per_burst > 0 { frames_per_burst } else { 1 };
    let capacity = if capacity_frames > 0 { capacity_frames } else { burst };
    let two_bursts = burst.saturating_mul(2);
    let target = if two_bursts < capacity { two_bursts } else { capacity };
    *p = ObsRustAudioBufPolicy {
        burst,
        capacity,
        target,
        previous_xruns: xruns,
        stable_since: now_ns,
    };
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_audio_buf_update(
    p: *mut ObsRustAudioBufPolicy,
    xruns: i32,
    now_ns: u64,
) -> i32 {
    if p.is_null() {
        return 1;
    }
    let st = &mut *p;
    if xruns < 0 {
        return st.target;
    }
    if xruns > st.previous_xruns {
        let eight_bursts = st.burst.saturating_mul(8);
        let ceiling = if eight_bursts < st.capacity { eight_bursts } else { st.capacity };
        let next = st.target.saturating_add(st.burst);
        st.target = if next < ceiling { next } else { ceiling };
        st.stable_since = now_ns;
    } else if now_ns.saturating_sub(st.stable_since) >= 30_000_000_000u64 {
        let two_bursts = st.burst.saturating_mul(2);
        let floor = if two_bursts < st.capacity { two_bursts } else { st.capacity };
        let next = st.target.saturating_sub(st.burst);
        st.target = if next > floor { next } else { floor };
        st.stable_since = now_ns;
    }
    st.previous_xruns = xruns;
    st.target
}

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustResamplerState {
    /// Fractional input frame position in Q16.16 fixed-point (`0..65536`).
    pub frac_q16: u32,
    pub prev_l: f32,
    pub prev_r: f32,
    pub initialized: u8,
}

#[inline]
fn soft_clip(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    if x > 1.0 {
        1.0
    } else if x < -1.0 {
        -1.0
    } else {
        x
    }
}

/// Resamples interleaved stereo float32 audio from `in_rate` Hz to `out_rate` Hz
/// with linear interpolation, continuous inter-block phase, and gain clamping.
/// Writes the exact number of input frames consumed into `out_consumed` (if non-null)
/// so callers never drop input frames when `max_out_frames` fills before `in_frames`.
/// Returns the number of stereo output frames written (up to `max_out_frames`).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_resample_stereo_linear(
    in_ptr: *const f32,
    in_frames: u32,
    in_rate: u32,
    out_ptr: *mut f32,
    max_out_frames: u32,
    out_rate: u32,
    state: *mut ObsRustResamplerState,
    gain: f32,
    out_consumed: *mut u32,
) -> u32 {
    if !out_consumed.is_null() {
        *out_consumed = 0;
    }
    if in_ptr.is_null()
        || out_ptr.is_null()
        || state.is_null()
        || in_frames == 0
        || max_out_frames == 0
        || in_rate == 0
        || out_rate == 0
    {
        return 0;
    }
    let st = &mut *state;
    let src = slice::from_raw_parts(in_ptr, (in_frames as usize) * 2);
    let dst = slice::from_raw_parts_mut(out_ptr, (max_out_frames as usize) * 2);
    let g = if gain.is_finite() && gain >= 0.0 { gain } else { 1.0 };

    // Exact 1:1 passthrough fast path.
    if in_rate == out_rate {
        let count = in_frames.min(max_out_frames) as usize;
        for i in 0..count {
            dst[i * 2] = soft_clip(src[i * 2] * g);
            dst[i * 2 + 1] = soft_clip(src[i * 2 + 1] * g);
        }
        st.prev_l = src[(count - 1) * 2];
        st.prev_r = src[(count - 1) * 2 + 1];
        st.initialized = 1;
        st.frac_q16 = 0;
        if !out_consumed.is_null() {
            *out_consumed = count as u32;
        }
        return count as u32;
    }

    if st.initialized == 0 {
        st.prev_l = src[0];
        st.prev_r = src[1];
        st.frac_q16 = 0;
        st.initialized = 1;
    }

    // Q16.16 step per output frame: (in_rate << 16) / out_rate.
    let step_q16 = (((in_rate as u64) << 16) / (out_rate as u64)).max(1);
    let total_q16 = (in_frames as u64) << 16;
    let mut pos_q16 = st.frac_q16 as u64;
    let mut out_idx = 0usize;

    while pos_q16 < total_q16 && out_idx < max_out_frames as usize {
        let idx = (pos_q16 >> 16) as usize;
        let frac = ((pos_q16 & 0xFFFF) as f32) * (1.0 / 65536.0);
        let (l0, r0) = if idx == 0 {
            (st.prev_l, st.prev_r)
        } else {
            (src[(idx - 1) * 2], src[(idx - 1) * 2 + 1])
        };
        let l1 = src[idx * 2];
        let r1 = src[idx * 2 + 1];
        dst[out_idx * 2] = soft_clip((l0 + (l1 - l0) * frac) * g);
        dst[out_idx * 2 + 1] = soft_clip((r0 + (r1 - r0) * frac) * g);
        out_idx += 1;
        pos_q16 += step_q16;
    }

    let consumed_in = (pos_q16 >> 16).min(in_frames as u64) as usize;
    if consumed_in > 0 {
        st.prev_l = src[(consumed_in - 1) * 2];
        st.prev_r = src[(consumed_in - 1) * 2 + 1];
    }
    st.frac_q16 = (pos_q16 - ((consumed_in as u64) << 16)) as u32;
    if !out_consumed.is_null() {
        *out_consumed = consumed_in as u32;
    }
    out_idx as u32
}
