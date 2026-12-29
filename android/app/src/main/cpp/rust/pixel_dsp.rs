// SPDX-License-Identifier: GPL-2.0-or-later
//! ARM64 NEON + safe scalar video & audio DSP kernels (`#![no_std]`):
//! - `obs_rust_rgba_copy_flip`: cache-friendly RGBA row copy with vertical flip & optional BGRA swizzle
//! - `obs_rust_yuy2_to_nv12`: packed YUY2 / UYVY 4:2:2 -> semi-planar NV12 4:2:0 (NEON accelerated)
//! - `obs_rust_nv12_crop_copy`: bounds-checked NV12 stride/crop unpack (for MediaCodec HW decoders)
//! - `obs_rust_audio_planar_limit`: stereo planar float copy + smooth soft limiter (for NDI / AAudio)

use core::ptr;
use core::slice;

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::*;

/// Copies an RGBA/BGRA image row-by-row with optional vertical flip and optional
/// R↔B channel swizzle (NEON `vqtbl1q_u8` on ARM64, safe scalar fallback on host).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_rgba_copy_flip(
    dst: *mut u8,
    dst_stride: u32,
    src: *const u8,
    src_stride: u32,
    width: u32,
    height: u32,
    flip_v: bool,
    swap_rb: bool,
) {
    if dst.is_null() || src.is_null() || width == 0 || height == 0 {
        return;
    }
    let row_bytes = (width as usize).saturating_mul(4);
    if (dst_stride as usize) < row_bytes || (src_stride as usize) < row_bytes {
        return;
    }

    #[cfg(target_arch = "aarch64")]
    let swizzle_idx = if swap_rb {
        let idx: [u8; 16] = [2, 1, 0, 3, 6, 5, 4, 7, 10, 9, 8, 11, 14, 13, 12, 15];
        Some(vld1q_u8(idx.as_ptr()))
    } else {
        None
    };

    for y in 0..height as usize {
        let sy = if flip_v { (height as usize - 1) - y } else { y };
        let srow = src.add(sy * src_stride as usize);
        let drow = dst.add(y * dst_stride as usize);
        if !swap_rb {
            ptr::copy_nonoverlapping(srow, drow, row_bytes);
        } else {
            let mut x = 0usize;
            #[cfg(target_arch = "aarch64")]
            if let Some(tbl) = swizzle_idx {
                while x + 16 <= row_bytes {
                    let v = vld1q_u8(srow.add(x));
                    vst1q_u8(drow.add(x), vqtbl1q_u8(v, tbl));
                    x += 16;
                }
            }
            while x + 4 <= row_bytes {
                let r = *srow.add(x);
                let g = *srow.add(x + 1);
                let b = *srow.add(x + 2);
                let a = *srow.add(x + 3);
                *drow.add(x) = b;
                *drow.add(x + 1) = g;
                *drow.add(x + 2) = r;
                *drow.add(x + 3) = a;
                x += 4;
            }
        }
    }
}

/// Converts packed 4:2:2 `YUY2` (`Y0 U Y1 V`) or `UYVY` (`U Y0 V Y1`) to
/// semi-planar 4:2:0 `NV12` (`Y` plane + interleaved `UV` plane).
/// Requires even `width` and `height`.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_yuy2_to_nv12(
    src: *const u8,
    src_stride: u32,
    dst_y: *mut u8,
    dst_y_stride: u32,
    dst_uv: *mut u8,
    dst_uv_stride: u32,
    width: u32,
    height: u32,
    is_uyvy: bool,
) -> bool {
    if src.is_null() || dst_y.is_null() || dst_uv.is_null() || width < 2 || height < 2 {
        return false;
    }
    let w = (width & !1) as usize;
    let h = (height & !1) as usize;
    if (src_stride as usize) < w * 2
        || (dst_y_stride as usize) < w
        || (dst_uv_stride as usize) < w
    {
        return false;
    }

    for y in (0..h).step_by(2) {
        let s0 = src.add(y * src_stride as usize);
        let s1 = src.add((y + 1) * src_stride as usize);
        let dy0 = dst_y.add(y * dst_y_stride as usize);
        let dy1 = dst_y.add((y + 1) * dst_y_stride as usize);
        let duv = dst_uv.add((y / 2) * dst_uv_stride as usize);

        let mut x = 0usize;

        #[cfg(target_arch = "aarch64")]
        {
            // Process 16 pixels (32 bytes of YUY2/UYVY) per NEON iteration.
            while x + 16 <= w {
                let p0 = vld2q_u8(s0.add(x * 2));
                let p1 = vld2q_u8(s1.add(x * 2));
                if is_uyvy {
                    // p.0 = U0 V0 U1 V1..., p.1 = Y0 Y1 Y2...
                    vst1q_u8(dy0.add(x), p0.1);
                    vst1q_u8(dy1.add(x), p1.1);
                    vst1q_u8(duv.add(x), vrhaddq_u8(p0.0, p1.0));
                } else {
                    // p.0 = Y0 Y1 Y2..., p.1 = U0 V0 U1 V1...
                    vst1q_u8(dy0.add(x), p0.0);
                    vst1q_u8(dy1.add(x), p1.0);
                    vst1q_u8(duv.add(x), vrhaddq_u8(p0.1, p1.1));
                }
                x += 16;
            }
        }

        while x + 2 <= w {
            let i = x * 2;
            if is_uyvy {
                *dy0.add(x) = *s0.add(i + 1);
                *dy0.add(x + 1) = *s0.add(i + 3);
                *dy1.add(x) = *s1.add(i + 1);
                *dy1.add(x + 1) = *s1.add(i + 3);
                let u = ((*s0.add(i) as u16) + (*s1.add(i) as u16) + 1) >> 1;
                let v = ((*s0.add(i + 2) as u16) + (*s1.add(i + 2) as u16) + 1) >> 1;
                *duv.add(x) = u as u8;
                *duv.add(x + 1) = v as u8;
            } else {
                *dy0.add(x) = *s0.add(i);
                *dy0.add(x + 1) = *s0.add(i + 2);
                *dy1.add(x) = *s1.add(i);
                *dy1.add(x + 1) = *s1.add(i + 2);
                let u = ((*s0.add(i + 1) as u16) + (*s1.add(i + 1) as u16) + 1) >> 1;
                let v = ((*s0.add(i + 3) as u16) + (*s1.add(i + 3) as u16) + 1) >> 1;
                *duv.add(x) = u as u8;
                *duv.add(x + 1) = v as u8;
            }
            x += 2;
        }
    }
    true
}

/// Bounds-checked NV12 crop + stride unpack for hardware MediaCodec buffers.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_nv12_crop_copy(
    src_base: *const u8,
    src_avail: usize,
    src_stride: u32,
    src_slice_height: u32,
    crop_x: u32,
    crop_y: u32,
    width: u32,
    height: u32,
    dst_y: *mut u8,
    dst_y_stride: u32,
    dst_uv: *mut u8,
    dst_uv_stride: u32,
) -> bool {
    if src_base.is_null() || dst_y.is_null() || dst_uv.is_null() || width < 2 || height < 2 {
        return false;
    }
    let stride = src_stride as usize;
    let slice_h = src_slice_height as usize;
    let cx = (crop_x & !1) as usize;
    let cy = (crop_y & !1) as usize;
    let w = (width & !1) as usize;
    let h = (height & !1) as usize;
    if stride < cx.saturating_add(w)
        || slice_h < cy.saturating_add(h)
        || (dst_y_stride as usize) < w
        || (dst_uv_stride as usize) < w
    {
        return false;
    }
    let uv_base_off = match stride.checked_mul(slice_h) {
        Some(v) => v,
        None => return false,
    };
    let uv_end = match uv_base_off
        .checked_add(((cy / 2) + (h / 2) - 1).saturating_mul(stride))
        .and_then(|v| v.checked_add(cx + w))
    {
        Some(v) if v <= src_avail => v,
        _ => return false,
    };
    let _ = uv_end;

    for row in 0..h {
        let s = src_base.add((cy + row) * stride + cx);
        let d = dst_y.add(row * dst_y_stride as usize);
        ptr::copy_nonoverlapping(s, d, w);
    }
    for row in 0..(h / 2) {
        let s = src_base.add(uv_base_off + ((cy / 2) + row) * stride + cx);
        let d = dst_uv.add(row * dst_uv_stride as usize);
        ptr::copy_nonoverlapping(s, d, w);
    }
    true
}

#[inline]
fn soft_limit(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    let a = if x < 0.0 { -x } else { x };
    if a <= 0.95 {
        return x;
    }
    // Smooth knee from 0.95 -> 1.0 without harsh digital clipping.
    let excess = a - 0.95;
    let shaped = 0.95 + (0.05 * excess) / (0.05 + excess);
    let clamped = if shaped > 1.0 { 1.0 } else { shaped };
    if x < 0.0 { -clamped } else { clamped }
}

/// Copies stereo planar float audio (`left_in[frames]`, `right_in[frames]`) into
/// contiguous planar output (`planar_out[0..frames]`, `planar_out[frames..2*frames]`)
/// with gain + smooth soft limiting (prevents hard-clipping in NDI/monitoring).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_audio_planar_limit(
    left_in: *const f32,
    right_in: *const f32,
    planar_out: *mut f32,
    frames: u32,
    gain: f32,
) {
    if left_in.is_null() || right_in.is_null() || planar_out.is_null() || frames == 0 {
        return;
    }
    let n = frames as usize;
    let l_src = slice::from_raw_parts(left_in, n);
    let r_src = slice::from_raw_parts(right_in, n);
    let dst = slice::from_raw_parts_mut(planar_out, n * 2);
    let g = if gain.is_finite() && gain >= 0.0 { gain } else { 1.0 };

    let (l_dst, r_dst) = dst.split_at_mut(n);

    // Fast path: when gain == 1.0 and peak <= 0.95, NEON vector copy/clamp is branch-free.
    #[cfg(target_arch = "aarch64")]
    {
        let mut i = 0usize;
        let vg = vdupq_n_f32(g);
        let vthresh = vdupq_n_f32(0.95);
        while i + 4 <= n {
            let vl = vmulq_f32(vld1q_f32(l_src.as_ptr().add(i)), vg);
            let vr = vmulq_f32(vld1q_f32(r_src.as_ptr().add(i)), vg);
            let max_abs = vmaxvq_f32(vmaxq_f32(vabsq_f32(vl), vabsq_f32(vr)));
            if max_abs <= 0.95 {
                vst1q_f32(l_dst.as_mut_ptr().add(i), vl);
                vst1q_f32(r_dst.as_mut_ptr().add(i), vr);
                i += 4;
                continue;
            }
            let _ = vthresh;
            for k in 0..4 {
                l_dst[i + k] = soft_limit(l_src[i + k] * g);
                r_dst[i + k] = soft_limit(r_src[i + k] * g);
            }
            i += 4;
        }
        while i < n {
            l_dst[i] = soft_limit(l_src[i] * g);
            r_dst[i] = soft_limit(r_src[i] * g);
            i += 1;
        }
        return;
    }

    #[cfg(not(target_arch = "aarch64"))]
    for i in 0..n {
        l_dst[i] = soft_limit(l_src[i] * g);
        r_dst[i] = soft_limit(r_src[i] * g);
    }
}

/// Converts normalized float32 confidence mask (`[0.0, 1.0]`) to `uint8_t` (`0..255`)
/// using ARM64 NEON SIMD (8 pixels per iteration) — replaces MediaPipe's 36,864-iter Java loop.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_f32_mask_to_u8(
    src: *const f32,
    dst: *mut u8,
    count: usize,
) {
    if src.is_null() || dst.is_null() || count == 0 {
        return;
    }
    let mut i = 0usize;
    #[cfg(target_arch = "aarch64")]
    {
        let vscale = vdupq_n_f32(255.0);
        let vzero = vdupq_n_f32(0.0);
        let vmax = vdupq_n_f32(255.0);
        while i + 8 <= count {
            let f0 = vminq_f32(vmaxq_f32(vmulq_f32(vld1q_f32(src.add(i)), vscale), vzero), vmax);
            let f1 = vminq_f32(vmaxq_f32(vmulq_f32(vld1q_f32(src.add(i + 4)), vscale), vzero), vmax);
            let u0 = vqmovn_u32(vcvtnq_u32_f32(f0));
            let u1 = vqmovn_u32(vcvtnq_u32_f32(f1));
            let u8x8 = vqmovn_u16(vcombine_u16(u0, u1));
            vst1_u8(dst.add(i), u8x8);
            i += 8;
        }
    }
    while i < count {
        let v = *src.add(i);
        let scaled = if v.is_finite() { v * 255.0 + 0.5 } else { 0.0 };
        let clamped = if scaled <= 0.0 {
            0u8
        } else if scaled >= 255.0 {
            255u8
        } else {
            scaled as u8
        };
        *dst.add(i) = clamped;
        i += 1;
    }
}
