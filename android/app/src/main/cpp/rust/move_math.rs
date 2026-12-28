// SPDX-License-Identifier: GPL-2.0-or-later
//! Deterministic `#![no_std]` Move Transition math: easing curves, 2D affine
//! basis decompose/compose (rotation/scale/shear/mirror), and unmatched motion.

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustMoveEntry {
    pub scale: f32,
    pub offset_x: f32,
    pub offset_y: f32,
}

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustMoveBasis {
    pub xx: f32,
    pub xy: f32,
    pub yx: f32,
    pub yy: f32,
}

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustMoveScaleShear {
    pub x: f32,
    pub y: f32,
    pub shear: f32,
}

#[inline]
fn clamp_unit(t: f32) -> f32 {
    if t < 0.0 {
        0.0
    } else if t > 1.0 {
        1.0
    } else {
        t
    }
}

/// Evaluates easing curves matching `move_motion::easing`:
/// - `0`: Cubic In-Out
/// - `1`: Cubic Out
/// - `2`: Back Out (intentional overshoot > 1.0)
/// - `3`: Quintic In-Out
/// - `_`: Linear
#[no_mangle]
pub extern "C" fn obs_rust_move_easing(mode: i32, time: f32) -> f32 {
    let t = clamp_unit(time);
    let u = 1.0 - t;
    match mode {
        0 => {
            if t < 0.5 {
                4.0 * t * t * t
            } else {
                1.0 - 4.0 * u * u * u
            }
        }
        1 => 1.0 - u * u * u,
        2 => 1.0 - 2.15 * u * u * u + 1.15 * u * u,
        3 => {
            if t < 0.5 {
                16.0 * t * t * t * t * t
            } else {
                1.0 - 16.0 * u * u * u * u * u
            }
        }
        _ => t,
    }
}

#[no_mangle]
pub extern "C" fn obs_rust_move_decompose(
    basis: ObsRustMoveBasis,
    cos_a: f32,
    sin_a: f32,
) -> ObsRustMoveScaleShear {
    ObsRustMoveScaleShear {
        x: basis.xx * cos_a + basis.xy * sin_a,
        y: -basis.yx * sin_a + basis.yy * cos_a,
        shear: basis.yx * cos_a + basis.yy * sin_a,
    }
}

#[no_mangle]
pub extern "C" fn obs_rust_move_compose(
    scale: ObsRustMoveScaleShear,
    cos_a: f32,
    sin_a: f32,
) -> ObsRustMoveBasis {
    ObsRustMoveBasis {
        xx: scale.x * cos_a,
        xy: scale.x * sin_a,
        yx: scale.shear * cos_a - scale.y * sin_a,
        yy: scale.shear * sin_a + scale.y * cos_a,
    }
}

#[no_mangle]
pub extern "C" fn obs_rust_move_unmatched(
    style: i32,
    incoming: bool,
    progress: f32,
    width: f32,
    height: f32,
) -> ObsRustMoveEntry {
    let remaining = if incoming { 1.0 - progress } else { progress };
    let mut out = ObsRustMoveEntry {
        scale: 1.0,
        offset_x: 0.0,
        offset_y: 0.0,
    };
    if style == 1 {
        out.scale = 1.0 - 0.18 * remaining;
    } else if style == 2 {
        out.offset_y = height * 0.14 * remaining;
    } else if style == 3 {
        out.offset_x = width * 0.18 * remaining * if incoming { 1.0 } else { -1.0 };
    }
    out
}
