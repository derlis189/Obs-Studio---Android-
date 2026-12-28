// SPDX-License-Identifier: GPL-2.0-or-later
//! Adaptive `#![no_std]` Bitrate Controller (AIMD + Thermal + Hysteresis)
//! for mobile cellular/Wi-Fi streaming (RTMP, RTMPS, SRT, RIST, WHIP).

/// Thermal + network cap target (exact drop-in for `android_video_bitrate_target`).
#[no_mangle]
pub extern "C" fn obs_rust_video_bitrate_target(
    base: i32,
    network: i32,
    thermal_tier: i32,
    allow_thermal: bool,
) -> i32 {
    let tier = if allow_thermal { thermal_tier } else { 0 };
    let percent = if tier >= 3 {
        65
    } else if tier == 2 {
        80
    } else {
        100
    };
    let mut thermal = ((base as i64 * percent as i64) + 50) / 100;
    if thermal < 600 {
        thermal = 600;
    }
    if thermal > base as i64 {
        thermal = base as i64;
    }
    let thermal_i32 = thermal as i32;
    if network > 0 && network < thermal_i32 {
        network
    } else {
        thermal_i32
    }
}

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustBitrateCtrl {
    pub base_kbps: i32,
    pub min_kbps: i32,
    pub current_kbps: i32,
    pub rtt_baseline_ms: f32,
    pub rtt_ewma_ms: f32,
    pub stable_ticks: u32,
    pub congested_ticks: u32,
    pub last_dropped: i32,
    pub last_total: i32,
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_bitrate_ctrl_init(
    ctrl: *mut ObsRustBitrateCtrl,
    base_kbps: i32,
    min_kbps: i32,
) {
    if ctrl.is_null() {
        return;
    }
    let base = base_kbps.clamp(600, 50_000);
    let min_b = min_kbps.clamp(400, base);
    *ctrl = ObsRustBitrateCtrl {
        base_kbps: base,
        min_kbps: min_b,
        current_kbps: base,
        rtt_baseline_ms: 0.0,
        rtt_ewma_ms: 0.0,
        stable_ticks: 0,
        congested_ticks: 0,
        last_dropped: 0,
        last_total: 0,
    };
}

/// Runs one periodic (typically 1 Hz) AIMD + congestion + thermal control step
/// and returns the recommended target bitrate in kbps.
///
/// - `dropped_frames` / `total_frames`: cumulative counters from `obs_output_t`.
/// - `rtt_ms`: optional measured RTT in milliseconds (`<= 0.0` if unavailable).
/// - `congestion`: `obs_output_get_congestion()` send-queue pressure (`0.0..=1.0`).
/// - `thermal_tier`: Android thermal tier (`0..=3`).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_bitrate_ctrl_step(
    ctrl: *mut ObsRustBitrateCtrl,
    dropped_frames: i32,
    total_frames: i32,
    rtt_ms: f32,
    congestion: f32,
    thermal_tier: i32,
    allow_thermal: bool,
) -> i32 {
    if ctrl.is_null() {
        return 0;
    }
    let c = &mut *ctrl;
    if c.base_kbps <= 0 {
        c.base_kbps = 2500;
    }
    if c.min_kbps <= 0 || c.min_kbps > c.base_kbps {
        c.min_kbps = 600.min(c.base_kbps);
    }
    if c.current_kbps <= 0 {
        c.current_kbps = c.base_kbps;
    }

    let thermal_cap = obs_rust_video_bitrate_target(c.base_kbps, 0, thermal_tier, allow_thermal);
    let ceiling = thermal_cap.max(c.min_kbps);

    let d_drop = if dropped_frames >= c.last_dropped {
        dropped_frames - c.last_dropped
    } else {
        dropped_frames.max(0)
    };
    let d_total = if total_frames >= c.last_total {
        total_frames - c.last_total
    } else {
        total_frames.max(0)
    };
    c.last_dropped = dropped_frames.max(0);
    c.last_total = total_frames.max(0);

    let drop_ratio: f32 = if d_total > 0 {
        (d_drop as f32) / (d_total as f32)
    } else if d_drop > 0 {
        1.0
    } else {
        0.0
    };

    let cong = if congestion.is_finite() {
        congestion.clamp(0.0, 1.0)
    } else {
        0.0
    };
    let cong_severe = cong >= 0.65;
    let cong_mild = cong >= 0.30;

    let mut rtt_severe = false;
    let mut rtt_mild = false;
    if rtt_ms > 0.0 && rtt_ms.is_finite() {
        if c.rtt_baseline_ms <= 0.0 {
            c.rtt_baseline_ms = rtt_ms;
            c.rtt_ewma_ms = rtt_ms;
        } else {
            // Fast EWMA for spike detection + slow drifting minimum baseline.
            c.rtt_ewma_ms = c.rtt_ewma_ms * 0.70 + rtt_ms * 0.30;
            if rtt_ms < c.rtt_baseline_ms {
                c.rtt_baseline_ms = c.rtt_baseline_ms * 0.85 + rtt_ms * 0.15;
            } else {
                c.rtt_baseline_ms = c.rtt_baseline_ms * 0.995 + rtt_ms * 0.005;
            }
            let base_rtt = c.rtt_baseline_ms.max(15.0);
            if c.rtt_ewma_ms > base_rtt * 2.2 && (c.rtt_ewma_ms - base_rtt) > 60.0 {
                rtt_severe = true;
            } else if c.rtt_ewma_ms > base_rtt * 1.5 && (c.rtt_ewma_ms - base_rtt) > 25.0 {
                rtt_mild = true;
            }
        }
    }

    if drop_ratio >= 0.03 || rtt_severe || cong_severe {
        // Multiplicative decrease: cut 20%..30% based on congestion severity.
        c.stable_ticks = 0;
        c.congested_ticks = c.congested_ticks.saturating_add(1);
        let factor_pct: i64 = if drop_ratio >= 0.15 || cong >= 0.85 || c.congested_ticks >= 3 {
            70
        } else {
            80
        };
        let next = ((c.current_kbps as i64 * factor_pct) / 100) as i32;
        c.current_kbps = next.clamp(c.min_kbps, ceiling);
    } else if drop_ratio >= 0.005 || rtt_mild || cong_mild {
        // Hysteresis hold: network is borderline — hold steady instead of oscillating.
        c.stable_ticks = 0;
        c.congested_ticks = 0;
        if c.current_kbps > ceiling {
            c.current_kbps = ceiling;
        }
    } else {
        // Clean tick: after 4 consecutive clean seconds, smoothly ramp up (+5%, min +150 kbps).
        c.congested_ticks = 0;
        c.stable_ticks = c.stable_ticks.saturating_add(1);
        if c.current_kbps > ceiling {
            c.current_kbps = ceiling;
        } else if c.current_kbps < ceiling && c.stable_ticks >= 4 {
            let step = ((c.base_kbps as i64 * 5) / 100).max(150) as i32;
            c.current_kbps = (c.current_kbps.saturating_add(step)).min(ceiling);
            c.stable_ticks = 2; // Keep ramping smoothly every 2 clean seconds once recovery starts.
        }
    }

    c.current_kbps
}

/// Computes unified broadcast stream health traffic-light code:
/// - `0` = Optimal (green)
/// - `1` = Caution (amber: mild congestion, thermal tier 2, or minor frame drops)
/// - `2` = Critical (red: reconnecting, heavy congestion >= 0.65, >= 3% drops, or thermal tier >= 3)
#[no_mangle]
pub extern "C" fn obs_rust_stream_health_level(
    drop_ratio: f32,
    congestion: f32,
    thermal_tier: i32,
    reconnecting: bool,
) -> i32 {
    if reconnecting {
        return 2;
    }
    let dr = if drop_ratio.is_finite() { drop_ratio.max(0.0) } else { 0.0 };
    let cg = if congestion.is_finite() { congestion.clamp(0.0, 1.0) } else { 0.0 };
    if dr >= 0.03 || cg >= 0.65 || thermal_tier >= 3 {
        return 2;
    }
    if dr >= 0.005 || cg >= 0.30 || thermal_tier >= 2 {
        return 1;
    }
    0
}
