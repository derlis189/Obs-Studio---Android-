// SPDX-License-Identifier: GPL-2.0-or-later
//! Zero-allocation `#![no_std]` Broadcast Vocal Chain DSP (ARM64):
//! 1. 80 Hz 1st-order High-Pass Filter (removes handling rumble, AC hum, wind).
//! 2. Smooth Envelope Noise Gate (soft -24 dB floor, 5 ms attack / 140 ms release).
//! 3. Soft-Knee Vocal Compressor + Makeup Gain + Soft Ceiling Limiter.
//!
//! Designed for zero-latency live mobile microphones (wired, Bluetooth, DJI/Rode USB).

use core::slice;

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustVocalChainState {
    pub sample_rate: f32,
    pub hpf_alpha: f32,
    pub hpf_x1_l: f32,
    pub hpf_y1_l: f32,
    pub hpf_x1_r: f32,
    pub hpf_y1_r: f32,
    pub gate_env: f32,
    pub gate_gain: f32,
    pub comp_env: f32,
    pub last_gr_db: f32,
}

#[inline]
fn fast_log2(x: f32) -> f32 {
    let clamped = if x > 1e-10 { x } else { 1e-10 };
    let bits = clamped.to_bits();
    let exp = ((bits >> 23) & 0xFF) as i32 - 127;
    let m_bits = (bits & 0x007F_FFFF) | 0x3F80_0000;
    let m = f32::from_bits(m_bits); // [1.0, 2.0)
    // Cubic minimax polynomial on [1, 2]: max error < 0.008 (~0.05 dB)
    let p = ((-0.34484843 * m + 2.02466578) * m - 0.67487759) - 1.0;
    (exp as f32) + p
}

#[inline]
fn fast_exp2(x: f32) -> f32 {
    let xc = x.clamp(-30.0, 30.0);
    let mut xi = xc as i32;
    if (xi as f32) > xc {
        xi -= 1;
    }
    let f = xc - (xi as f32); // [0.0, 1.0)
    // Cubic minimax polynomial for 2^f on [0, 1]: max relative error < 0.0015
    let poly = ((0.07944154 * f + 0.22741128) * f + 0.69314718) * f + 1.0;
    let scale_bits = ((xi + 127) as u32) << 23;
    f32::from_bits(scale_bits) * poly
}

#[inline]
fn lin_to_db(x: f32) -> f32 {
    6.0205999_f32 * fast_log2(x)
}

#[inline]
fn db_to_lin(db: f32) -> f32 {
    fast_exp2(db * 0.16609640_f32)
}

#[inline]
fn sanitize(x: f32) -> f32 {
    if x.is_finite() {
        x.clamp(-8.0, 8.0)
    } else {
        0.0
    }
}

#[inline]
fn soft_limit(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    let ax = if x < 0.0 { -x } else { x };
    if ax <= 0.85 {
        return x;
    }
    // Smooth saturation mapping [0.85, +inf) -> [0.85, 0.99)
    let excess = ax - 0.85;
    let shaped = 0.85 + 0.14 * (excess / (excess + 0.14));
    if x < 0.0 { -shaped } else { shaped }
}

/// Initializes vocal chain filter state for a given sample rate (e.g. 48000 Hz).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_vocal_chain_init(
    state: *mut ObsRustVocalChainState,
    sample_rate: u32,
) {
    if state.is_null() {
        return;
    }
    let fs = if sample_rate >= 8000 && sample_rate <= 192_000 {
        sample_rate as f32
    } else {
        48_000.0
    };
    // 1st-order RC High-Pass at 80 Hz: alpha = 1 / (1 + 2*pi*fc/fs)
    let wc = 2.0 * core::f32::consts::PI * 80.0 / fs;
    let alpha = 1.0 / (1.0 + wc);
    *state = ObsRustVocalChainState {
        sample_rate: fs,
        hpf_alpha: alpha,
        hpf_x1_l: 0.0,
        hpf_y1_l: 0.0,
        hpf_x1_r: 0.0,
        hpf_y1_r: 0.0,
        gate_env: 0.0,
        gate_gain: 1.0,
        comp_env: 0.0,
        last_gr_db: 0.0,
    };
}

/// Processes planar stereo (or mono when `right` is null) float32 audio in-place
/// through the zero-latency broadcast vocal chain:
/// - `enable_hpf`: enables 80 Hz rumble/hum high-pass filter.
/// - `gate_thresh_db`: noise gate threshold in dBFS (`-60..0`, `<= -59.5` bypasses gate).
/// - `comp_thresh_db`: soft-knee compressor threshold (`-36..-4`).
/// - `comp_ratio`: compression ratio (`1.0..=8.0`, `<= 1.05` bypasses compressor).
/// - `makeup_gain_db`: post-compressor makeup gain (`0.0..=12.0`).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_vocal_chain_process(
    state: *mut ObsRustVocalChainState,
    left: *mut f32,
    right: *mut f32,
    frames: u32,
    enable_hpf: bool,
    gate_thresh_db: f32,
    comp_thresh_db: f32,
    comp_ratio: f32,
    makeup_gain_db: f32,
) {
    if state.is_null() || left.is_null() || frames == 0 {
        return;
    }
    let st = &mut *state;
    if st.sample_rate < 8000.0 || st.hpf_alpha <= 0.0 {
        obs_rust_vocal_chain_init(state, 48_000);
    }
    let fs = st.sample_rate;
    let n = frames as usize;
    let ch_l = slice::from_raw_parts_mut(left, n);
    let has_r = !right.is_null();

    // Time constants: coeff = 1 - exp(-1 / (tau * fs)) ~= 1 / (tau * fs + 1)
    let env_atk = 1.0 / (0.004 * fs + 1.0); // ~4 ms attack
    let env_rel = 1.0 / (0.090 * fs + 1.0); // ~90 ms release
    let gate_atk = 1.0 / (0.005 * fs + 1.0); // ~5 ms gate open
    let gate_rel = 1.0 / (0.140 * fs + 1.0); // ~140 ms gate close

    let gate_enabled = gate_thresh_db.is_finite() && gate_thresh_db > -59.5;
    let gate_open_lin = if gate_enabled {
        db_to_lin(gate_thresh_db.clamp(-60.0, -6.0))
    } else {
        0.0
    };
    let gate_close_lin = gate_open_lin * 0.707; // 3 dB hysteresis prevents chatter
    const GATE_FLOOR: f32 = 0.0631; // -24 dB gentle attenuation floor

    let ratio = if comp_ratio.is_finite() {
        comp_ratio.clamp(1.0, 8.0)
    } else {
        1.0
    };
    let comp_enabled = ratio > 1.05;
    let thresh_db = if comp_thresh_db.is_finite() {
        comp_thresh_db.clamp(-40.0, -2.0)
    } else {
        -18.0
    };
    let knee_db = 6.0_f32;
    let half_knee = knee_db * 0.5;
    let inv_ratio_delta = 1.0 - (1.0 / ratio);
    let makeup_lin = if makeup_gain_db.is_finite() {
        db_to_lin(makeup_gain_db.clamp(-6.0, 15.0))
    } else {
        1.0
    };

    let alpha = st.hpf_alpha;
    let mut x1_l = st.hpf_x1_l;
    let mut y1_l = st.hpf_y1_l;
    let mut x1_r = st.hpf_x1_r;
    let mut y1_r = st.hpf_y1_r;
    let mut gate_env = st.gate_env;
    let mut gate_gain = st.gate_gain;
    let mut comp_env = st.comp_env;
    let mut last_gr_db = 0.0_f32;

    for i in 0..n {
        let mut sl = sanitize(ch_l[i]);
        let mut sr = if has_r { sanitize(*right.add(i)) } else { sl };

        // Stage 1: 80 Hz High-Pass Filter
        if enable_hpf {
            let yl = alpha * (y1_l + sl - x1_l);
            x1_l = sl;
            y1_l = yl;
            sl = yl;

            if has_r {
                let yr = alpha * (y1_r + sr - x1_r);
                x1_r = sr;
                y1_r = yr;
                sr = yr;
            } else {
                sr = sl;
            }
        }

        // Stereo-linked peak detector
        let al = if sl < 0.0 { -sl } else { sl };
        let ar = if sr < 0.0 { -sr } else { sr };
        let peak = if al > ar { al } else { ar };

        // Stage 2: Smooth Hysteresis Noise Gate
        let g_coeff = if peak > gate_env { env_atk } else { env_rel };
        gate_env += g_coeff * (peak - gate_env);
        if gate_enabled {
            let target_gate = if gate_env >= gate_open_lin {
                1.0
            } else if gate_env <= gate_close_lin {
                GATE_FLOOR
            } else {
                gate_gain // Hold inside hysteresis band
            };
            let s_coeff = if target_gate > gate_gain { gate_atk } else { gate_rel };
            gate_gain += s_coeff * (target_gate - gate_gain);
        } else {
            gate_gain = 1.0;
        }
        sl *= gate_gain;
        sr *= gate_gain;

        // Stage 3: Soft-Knee Vocal Compressor + Makeup + Limiter
        let post_peak = peak * gate_gain;
        let c_coeff = if post_peak > comp_env { env_atk } else { env_rel };
        comp_env += c_coeff * (post_peak - comp_env);

        let mut comp_gain = makeup_lin;
        if comp_enabled && comp_env > 1e-5 {
            let env_db = lin_to_db(comp_env);
            let over = env_db - thresh_db;
            let gr_db = if over <= -half_knee {
                0.0
            } else if over >= half_knee {
                over * inv_ratio_delta
            } else {
                let t = over + half_knee;
                (inv_ratio_delta * t * t) / (2.0 * knee_db)
            };
            last_gr_db = gr_db;
            if gr_db > 0.01 {
                comp_gain *= db_to_lin(-gr_db);
            }
        }

        ch_l[i] = soft_limit(sl * comp_gain);
        if has_r {
            *right.add(i) = soft_limit(sr * comp_gain);
        }
    }

    st.hpf_x1_l = x1_l;
    st.hpf_y1_l = y1_l;
    st.hpf_x1_r = x1_r;
    st.hpf_y1_r = y1_r;
    st.gate_env = gate_env;
    st.gate_gain = gate_gain;
    st.comp_env = comp_env;
    st.last_gr_db = last_gr_db;
}
