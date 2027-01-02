// SPDX-License-Identifier: GPL-2.0-or-later
#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::*;

const USB_DT_INTERFACE: u8 = 0x04;
const USB_DT_ENDPOINT: u8 = 0x05;
const USB_DT_CS_INTERFACE: u8 = 0x24;
const USB_DT_SS_ENDPOINT_COMP: u8 = 0x30;
const USB_DT_SSP_ISOC_ENDPOINT_COMP: u8 = 0x31;

const USB_CLASS_VIDEO: u8 = 0x0E;
const UVC_SUBCLASS_VC: u8 = 0x01;
const UVC_SUBCLASS_VS: u8 = 0x02;
const VC_HEADER: u8 = 0x01;
const VC_INPUT_TERMINAL: u8 = 0x02;
const VC_PROCESSING_UNIT: u8 = 0x05;
const ITT_CAMERA: u16 = 0x0201;

const VS_FORMAT_UNCOMPRESSED: u8 = 0x04;
const VS_FRAME_UNCOMPRESSED: u8 = 0x05;
const VS_FORMAT_MJPEG: u8 = 0x06;
const VS_FRAME_MJPEG: u8 = 0x07;
const VS_FORMAT_FRAME_BASED: u8 = 0x10;
const VS_FRAME_FRAME_BASED: u8 = 0x11;
const VS_FORMAT_H264: u8 = 0x13;
const VS_FRAME_H264: u8 = 0x14;

const PIX_MJPEG: u8 = 0;
const PIX_YUY2: u8 = 1;
const PIX_UYVY: u8 = 2;
const PIX_NV12: u8 = 3;
const PIX_I420: u8 = 4;
const PIX_H264: u8 = 5;
const PIX_HEVC: u8 = 6;

const PREF_FMT_AUTO: i32 = 0;
const PREF_FMT_MJPEG: i32 = 1;
const PREF_FMT_YUY2: i32 = 2;
const PREF_FMT_NV12: i32 = 3;
const PREF_FMT_H264: i32 = 4;
const PREF_FMT_AUTO_SHARED_HUB: i32 = 10;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ObsRustUvcFrame {
    pub format_index: u8,
    pub frame_index: u8,
    pub pix_fmt: u8,
    pub _pad: u8,
    pub width: u16,
    pub height: u16,
    pub frame_interval: u32,
    pub max_frame_bytes: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ObsRustUvcAlt {
    pub alt_setting: u8,
    pub endpoint: u8,
    pub is_iso: u8,
    pub is_superspeed: u8,
    pub max_packet_size: u32,
    pub raw_packet_size: u32,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct ObsRustUvcParseResult {
    pub valid: i32,
    pub vc_interface: i32,
    pub vs_interface: i32,
    pub bcd_uvc: u16,
    pub pu_unit_id: u8,
    pub ct_unit_id: u8,
    pub pu_controls: u32,
    pub ct_controls: u32,
    pub clock_frequency: u32,
    pub frame_count: u32,
    pub alt_count: u32,
    pub chosen_frame_idx: u32,
}

#[inline(always)]
fn rd16(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([b[off], b[off + 1]])
}

#[inline(always)]
fn rd32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

#[inline(always)]
fn rd_mask_le(b: &[u8], off: usize, count: usize) -> u32 {
    let mut mask = 0u32;
    let n = count.min(4);
    let mut i = 0usize;
    while i < n && off + i < b.len() {
        mask |= (b[off + i] as u32) << (i * 8);
        i += 1;
    }
    mask
}

fn parse_guid_pix_fmt(g: &[u8]) -> Option<u8> {
    if g.len() < 16 {
        return None;
    }
    const BASE: [u8; 12] = [0x00, 0x00, 0x10, 0x00, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71];
    let fourcc = [g[0], g[1], g[2], g[3]];
    if fourcc == *b"YUY2" || fourcc == *b"YUYV" {
        return Some(PIX_YUY2);
    }
    if fourcc == *b"UYVY" || fourcc == *b"HDYC" {
        return Some(PIX_UYVY);
    }
    if fourcc == *b"NV12" {
        return Some(PIX_NV12);
    }
    if fourcc == *b"I420" || fourcc == *b"IYUV" || fourcc == *b"YV12" {
        return Some(PIX_I420);
    }
    if fourcc == *b"H264" || fourcc == *b"h264" || fourcc == *b"AVC1" || fourcc == *b"avc1" {
        return Some(PIX_H264);
    }
    if fourcc == *b"HEVC" || fourcc == *b"hevc" || fourcc == *b"H265" || fourcc == *b"h265" || fourcc == *b"HVC1" || fourcc == *b"hvc1" {
        return Some(PIX_HEVC);
    }
    if fourcc == *b"MJPG" || fourcc == *b"mjpg" {
        return Some(PIX_MJPEG);
    }
    if g[4..16] == BASE && g[0] == 0x59 && g[1] == 0x55 && g[2] == 0x59 && g[3] == 0x32 {
        return Some(PIX_YUY2);
    }
    None
}

// Mirrors android-uvc-frame-rate.h select_frame_interval & low_frame_rate_penalty
fn select_frame_interval(desc: &[u8], frame_based: bool, fallback: u32, target_fps: i32) -> u32 {
    let target: u32 = if target_fps >= 50 { 166_666 } else { 333_333 };
    let fluid_limit: u32 = if target_fps >= 50 { 220_000 } else { 420_000 };
    const MAX_INTERVAL: u32 = 10_000_000;
    const MIN_INTERVAL: u32 = 83_333; // 120 fps

    let interval_type_off = if frame_based { 21usize } else { 25usize };
    if desc.len() <= interval_type_off {
        return fallback;
    }
    let interval_type = desc[interval_type_off];
    let list_off = interval_type_off + 1;
    if interval_type == 0 {
        // Continuous: min, max, step (3 * u32)
        if desc.len() < list_off + 12 {
            return fallback;
        }
        let min_i = rd32(desc, list_off);
        let max_i = rd32(desc, list_off + 4);
        let step = rd32(desc, list_off + 8).max(1);
        if min_i == 0 || max_i < min_i {
            return fallback;
        }
        let clamped = target.clamp(min_i, max_i) as u64;
        let min64 = min_i as u64;
        let max64 = max_i as u64;
        let step64 = step as u64;
        let steps = (clamped - min64 + step64 / 2) / step64;
        let cand = min64.saturating_add(steps.saturating_mul(step64)).clamp(min64, max64) as u32;
        return cand.clamp(MIN_INTERVAL, MAX_INTERVAL);
    }

    let count = interval_type as usize;
    let mut best = 0u32;
    let mut best_dist = u32::MAX;
    for k in 0..count {
        let off = list_off + k * 4;
        if off + 4 > desc.len() {
            break;
        }
        let v = rd32(desc, off);
        if v < MIN_INTERVAL || v > MAX_INTERVAL {
            continue;
        }
        let dist = v.abs_diff(target);
        let better = if best == 0 {
            true
        } else {
            let v_fluid = v <= fluid_limit;
            let b_fluid = best <= fluid_limit;
            if v_fluid != b_fluid {
                v_fluid
            } else {
                dist < best_dist
            }
        };
        if better {
            best = v;
            best_dist = dist;
        }
    }
    if best != 0 { best } else { fallback }
}

fn low_frame_rate_penalty(interval: u32, target_fps: i32) -> i64 {
    if interval == 0 {
        return 0;
    }
    let fps_x10 = 100_000_000u64 / (interval as u64);
    if target_fps >= 50 {
        if fps_x10 >= 480 {
            0
        } else if fps_x10 >= 240 {
            300_000
        } else if fps_x10 >= 150 {
            2_000_000
        } else {
            10_000_000
        }
    } else if fps_x10 >= 240 {
        0
    } else if fps_x10 >= 150 {
        500_000
    } else {
        5_000_000
    }
}

fn expected_uncompressed_bytes(f: &ObsRustUvcFrame) -> u64 {
    let px = (f.width as u64) * (f.height as u64);
    match f.pix_fmt {
        PIX_YUY2 | PIX_UYVY => px * 2,
        PIX_NV12 | PIX_I420 => (px * 3) / 2,
        _ => 0,
    }
}

/// Safe bounds-checked UVC 1.0/1.1/1.5 USB descriptor parser.
/// Extracts VideoControl PU/CT unit IDs & control bitmasks, picks the highest-capability
/// RGB VideoStreaming interface (avoiding IR secondary interfaces), and selects the best
/// mode for `(target_height, target_fps, prefer_fmt)` up to 4K UHD & 60 fps.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_parse_descriptors(
    desc: *const u8,
    len: usize,
    target_height: i32,
    target_fps: i32,
    prefer_fmt: i32,
    out_frames: *mut ObsRustUvcFrame,
    max_frames: u32,
    out_alts: *mut ObsRustUvcAlt,
    max_alts: u32,
) -> ObsRustUvcParseResult {
    let mut res = ObsRustUvcParseResult {
        valid: 0,
        vc_interface: -1,
        vs_interface: -1,
        bcd_uvc: 0,
        pu_unit_id: 0,
        ct_unit_id: 0,
        pu_controls: 0,
        ct_controls: 0,
        clock_frequency: 0,
        frame_count: 0,
        alt_count: 0,
        chosen_frame_idx: 0,
    };
    if desc.is_null() || out_frames.is_null() || out_alts.is_null() || len < 4 || max_frames == 0 || max_alts == 0 {
        return res;
    }
    let buf = core::slice::from_raw_parts(desc, len);
    let frames_out = core::slice::from_raw_parts_mut(out_frames, max_frames as usize);
    let alts_out = core::slice::from_raw_parts_mut(out_alts, max_alts as usize);

    // Track up to 4 candidate VS interfaces without heap allocation
    const MAX_VS: usize = 4;
    let mut vs_if_nums = [-1i32; MAX_VS];
    let mut vs_frame_counts = [0u32; MAX_VS];
    let mut vs_max_pixels = [0u64; MAX_VS];
    let mut vs_has_alts = [false; MAX_VS];
    let mut vs_count = 0usize;

    // Pass 1: find best RGB VS interface + read VC header / PU / CT control units
    let mut cur_vs_slot: Option<usize> = None;
    let mut in_vc = false;
    let mut cur_fmt_idx = 0u8;
    let mut pos = 0usize;
    while pos + 2 <= len {
        let blen = buf[pos] as usize;
        let btype = buf[pos + 1];
        if blen < 2 || pos + blen > len {
            break;
        }
        let d = &buf[pos..pos + blen];
        if btype == USB_DT_INTERFACE && blen >= 9 {
            let if_num = d[2] as i32;
            let cls = d[5];
            let sub = d[6];
            in_vc = cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VC;
            if in_vc && res.vc_interface < 0 {
                res.vc_interface = if_num;
            }
            if cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VS {
                let mut found_slot = None;
                for s in 0..vs_count {
                    if vs_if_nums[s] == if_num {
                        found_slot = Some(s);
                        break;
                    }
                }
                if found_slot.is_none() && vs_count < MAX_VS {
                    vs_if_nums[vs_count] = if_num;
                    found_slot = Some(vs_count);
                    vs_count += 1;
                }
                if cur_vs_slot != found_slot {
                    cur_fmt_idx = 0;
                }
                cur_vs_slot = found_slot;
            } else {
                cur_vs_slot = None;
            }
        } else if in_vc && btype == USB_DT_CS_INTERFACE && blen >= 5 {
            let st = d[2];
            if st == VC_HEADER {
                res.bcd_uvc = rd16(d, 3);
                if blen >= 12 {
                    res.clock_frequency = rd32(d, 7);
                }
            } else if st == VC_INPUT_TERMINAL && blen >= 15 && res.ct_unit_id == 0 {
                let term_type = rd16(d, 4);
                if term_type == ITT_CAMERA {
                    res.ct_unit_id = d[3];
                    let ctrl_sz = d[14] as usize;
                    res.ct_controls = rd_mask_le(d, 15, ctrl_sz);
                }
            } else if st == VC_PROCESSING_UNIT && blen >= 8 && res.pu_unit_id == 0 {
                res.pu_unit_id = d[3];
                let ctrl_sz = d[7] as usize;
                res.pu_controls = rd_mask_le(d, 8, ctrl_sz);
            }
        } else if let Some(slot) = cur_vs_slot {
            if btype == USB_DT_CS_INTERFACE && blen >= 4 {
                let st = d[2];
                if (st == VS_FORMAT_MJPEG || st == VS_FORMAT_H264) && blen >= 6 {
                    cur_fmt_idx = d[3];
                } else if (st == VS_FORMAT_UNCOMPRESSED || st == VS_FORMAT_FRAME_BASED) && blen >= 21 {
                    cur_fmt_idx = if parse_guid_pix_fmt(&d[5..21]).is_some() { d[3] } else { 0 };
                } else if matches!(st, VS_FRAME_MJPEG | VS_FRAME_UNCOMPRESSED | VS_FRAME_FRAME_BASED | VS_FRAME_H264)
                    && blen >= 26
                    && cur_fmt_idx > 0
                {
                    let w = rd16(d, 5);
                    let h = rd16(d, 7);
                    if w >= 320 && h >= 240 && w <= 3840 && h <= 2160 {
                        vs_frame_counts[slot] = vs_frame_counts[slot].saturating_add(1);
                        let px = (w as u64) * (h as u64);
                        if px > vs_max_pixels[slot] {
                            vs_max_pixels[slot] = px;
                        }
                    }
                }
            } else if btype == USB_DT_ENDPOINT && blen >= 7 {
                let ep = d[2];
                let attr = d[3] & 0x03;
                let raw_mps = rd16(d, 4) as u32;
                let mps = if attr == 1 {
                    (raw_mps & 0x07FF) * (1 + ((raw_mps >> 11) & 0x03))
                } else {
                    raw_mps & 0x07FF
                };
                if (ep & 0x80) != 0 && (attr == 1 || attr == 2) && mps > 0 {
                    vs_has_alts[slot] = true;
                }
            }
        }
        pos += blen;
    }

    let mut chosen_if = -1i32;
    let mut best_vs_px = 0u64;
    let mut best_vs_cnt = 0u32;
    for s in 0..vs_count {
        if vs_frame_counts[s] > 0 && vs_has_alts[s] {
            if chosen_if < 0
                || vs_max_pixels[s] > best_vs_px
                || (vs_max_pixels[s] == best_vs_px && vs_frame_counts[s] > best_vs_cnt)
            {
                chosen_if = vs_if_nums[s];
                best_vs_px = vs_max_pixels[s];
                best_vs_cnt = vs_frame_counts[s];
            }
        }
    }
    if chosen_if < 0 {
        return res;
    }
    res.vs_interface = chosen_if;

    // Pass 2: collect frames and alt-settings for chosen_if
    let mut in_chosen = false;
    let mut cur_alt = 0u8;
    let mut cur_pix_fmt = PIX_MJPEG;
    cur_fmt_idx = 0;
    let mut fcount = 0usize;
    let mut acount = 0usize;
    pos = 0;
    while pos + 2 <= len {
        let blen = buf[pos] as usize;
        let btype = buf[pos + 1];
        if blen < 2 || pos + blen > len {
            break;
        }
        let d = &buf[pos..pos + blen];
        if btype == USB_DT_INTERFACE && blen >= 9 {
            let if_num = d[2] as i32;
            let cls = d[5];
            let sub = d[6];
            if cls == USB_CLASS_VIDEO && sub == UVC_SUBCLASS_VS && if_num == chosen_if {
                in_chosen = true;
                cur_alt = d[3];
            } else {
                in_chosen = false;
            }
        } else if in_chosen && btype == USB_DT_CS_INTERFACE && blen >= 4 {
            let st = d[2];
            if st == VS_FORMAT_MJPEG && blen >= 6 {
                cur_fmt_idx = d[3];
                cur_pix_fmt = PIX_MJPEG;
            } else if st == VS_FORMAT_H264 && blen >= 6 {
                cur_fmt_idx = d[3];
                cur_pix_fmt = PIX_H264;
            } else if (st == VS_FORMAT_UNCOMPRESSED || st == VS_FORMAT_FRAME_BASED) && blen >= 21 {
                if let Some(pf) = parse_guid_pix_fmt(&d[5..21]) {
                    cur_fmt_idx = d[3];
                    cur_pix_fmt = pf;
                } else {
                    cur_fmt_idx = 0;
                }
            } else if matches!(st, VS_FRAME_MJPEG | VS_FRAME_UNCOMPRESSED | VS_FRAME_FRAME_BASED | VS_FRAME_H264)
                && blen >= 26
                && cur_fmt_idx > 0
                && fcount < frames_out.len()
            {
                let w = rd16(d, 5);
                let h = rd16(d, 7);
                if w >= 320 && h >= 240 && w <= 3840 && h <= 2160 {
                    let frame_based = st == VS_FRAME_FRAME_BASED;
                    let pix_fmt = if st == VS_FRAME_MJPEG {
                        PIX_MJPEG
                    } else if st == VS_FRAME_H264 {
                        PIX_H264
                    } else {
                        cur_pix_fmt
                    };
                    let max_fb = if frame_based || st == VS_FRAME_H264 { 0 } else { rd32(d, 17) };
                    let mut fi = if st == VS_FRAME_H264 && blen >= 20 {
                        rd32(d, 15)
                    } else if frame_based {
                        rd32(d, 17)
                    } else {
                        rd32(d, 21)
                    };
                    if fi == 0 {
                        fi = if target_fps >= 50 { 166_666 } else { 333_333 };
                    }
                    if st != VS_FRAME_H264 {
                        fi = select_frame_interval(d, frame_based, fi, target_fps);
                    }
                    frames_out[fcount] = ObsRustUvcFrame {
                        format_index: cur_fmt_idx,
                        frame_index: d[3],
                        pix_fmt,
                        _pad: 0,
                        width: w,
                        height: h,
                        frame_interval: fi,
                        max_frame_bytes: max_fb,
                    };
                    fcount += 1;
                }
            }
        } else if in_chosen && btype == USB_DT_ENDPOINT && blen >= 7 && acount < alts_out.len() {
            let ep = d[2];
            let attr = d[3] & 0x03;
            let raw_mps = rd16(d, 4) as u32;
            let mps = if attr == 1 {
                (raw_mps & 0x07FF) * (1 + ((raw_mps >> 11) & 0x03))
            } else {
                raw_mps & 0x07FF
            };
            if (ep & 0x80) != 0 && (attr == 1 || attr == 2) && mps > 0 {
                alts_out[acount] = ObsRustUvcAlt {
                    alt_setting: cur_alt,
                    endpoint: ep,
                    is_iso: if attr == 1 { 1 } else { 0 },
                    is_superspeed: 0,
                    max_packet_size: mps,
                    raw_packet_size: raw_mps & 0x07FF,
                };
                acount += 1;
            }
        } else if in_chosen && btype == USB_DT_SS_ENDPOINT_COMP && blen >= 6 && acount > 0 {
            let ep = &mut alts_out[acount - 1];
            ep.is_superspeed = 1;
            let bpi = rd16(d, 4) as u32;
            if ep.is_iso != 0 && bpi > 0 {
                ep.max_packet_size = bpi;
            }
        } else if in_chosen && btype == USB_DT_SSP_ISOC_ENDPOINT_COMP && blen >= 8 && acount > 0 {
            let ep = &mut alts_out[acount - 1];
            ep.is_superspeed = 1;
            let bpi = rd32(d, 4);
            if ep.is_iso != 0 && bpi > 0 {
                ep.max_packet_size = bpi;
            }
        }
        pos += blen;
    }

    if fcount == 0 || acount == 0 {
        return res;
    }

    // Sort alt-settings: ISO ascending by packet size, BULK after ISO
    for i in 1..acount {
        let key = alts_out[i];
        let mut j = i;
        while j > 0 {
            let prev = alts_out[j - 1];
            let prev_after = if prev.is_iso != key.is_iso {
                key.is_iso != 0
            } else {
                key.max_packet_size < prev.max_packet_size
            };
            if prev_after {
                alts_out[j] = prev;
                j -= 1;
            } else {
                break;
            }
        }
        alts_out[j] = key;
    }

    let tgt_h: i64 = if (240..=2160).contains(&target_height) { target_height as i64 } else { 720 };
    let tgt_w: i64 = match tgt_h {
        480 => 640,
        720 => 1280,
        1080 => 1920,
        1440 => 2560,
        2160 => 3840,
        _ => (tgt_h * 16) / 9,
    };
    let mut capacity: u64 = 0;
    for alt in &alts_out[..acount] {
        let cap = if alt.is_iso != 0 {
            (alt.max_packet_size as u64) * (if alt.max_packet_size >= 1024 { 8000 } else { 1000 })
        } else if alt.is_superspeed != 0 || alt.raw_packet_size >= 1024 {
            400_000_000
        } else {
            28_000_000
        };
        if cap > capacity {
            capacity = cap;
        }
    }

    let mut best_idx = 0usize;
    let mut best_score = i64::MAX;
    for (idx, f) in frames_out[..fcount].iter().enumerate() {
        let diff = ((f.width as i64) * (f.height as i64) - tgt_w * tgt_h).abs();
        let aspect = if tgt_h >= 720 {
            ((f.width as i64) * 9 - (f.height as i64) * 16).abs() * 400
        } else {
            ((f.width as i64) * 3 - (f.height as i64) * 4).abs() * 100
        };
        let over_cap: i64 = if tgt_h <= 1080 && (f.width > 1920 || f.height > 1080) {
            50_000_000_000
        } else if tgt_h <= 1440 && (f.width > 2560 || f.height > 1440) {
            50_000_000_000
        } else {
            0
        };
        let mut fmt_bonus: i64 = match prefer_fmt {
            PREF_FMT_MJPEG => if f.pix_fmt == PIX_MJPEG { 0 } else { 50_000_000 },
            PREF_FMT_YUY2 => match f.pix_fmt {
                PIX_YUY2 => 0,
                PIX_UYVY => 5_000,
                PIX_NV12 => 10_000,
                PIX_I420 => 15_000,
                _ => 50_000_000,
            },
            PREF_FMT_NV12 => match f.pix_fmt {
                PIX_NV12 => 0,
                PIX_I420 => 10_000,
                PIX_YUY2 => 20_000,
                _ => 50_000_000,
            },
            PREF_FMT_H264 => match f.pix_fmt {
                PIX_H264 | PIX_HEVC => 0,
                PIX_MJPEG => 20_000_000,
                _ => 50_000_000,
            },
            PREF_FMT_AUTO_SHARED_HUB => match f.pix_fmt {
                PIX_MJPEG => 0,
                PIX_HEVC => 5_000,
                PIX_H264 => 10_000,
                PIX_NV12 => 100_000_000,
                PIX_I420 => 100_020_000,
                PIX_YUY2 => 100_030_000,
                PIX_UYVY => 100_035_000,
                _ => 50_000_000,
            },
            _ => match f.pix_fmt {
                PIX_NV12 => 0,
                PIX_I420 => 20_000,
                PIX_YUY2 => 30_000,
                PIX_UYVY => 35_000,
                PIX_HEVC => 45_000,
                PIX_H264 => 48_000,
                _ => 60_000,
            },
        };
        let compressed = matches!(f.pix_fmt, PIX_MJPEG | PIX_H264 | PIX_HEVC);
        if !compressed {
            let bpf = expected_uncompressed_bytes(f);
            let req = bpf.saturating_mul(10_000_000) / (f.frame_interval.max(1) as u64);
            if req > (capacity * 9) / 10 {
                fmt_bonus += 1_000_000_000_000;
            }
        }
        let score = diff + aspect + over_cap + fmt_bonus + low_frame_rate_penalty(f.frame_interval, target_fps);
        if score < best_score {
            best_score = score;
            best_idx = idx;
        }
    }

    res.valid = 1;
    res.frame_count = fcount as u32;
    res.alt_count = acount as u32;
    res.chosen_frame_idx = best_idx as u32;
    res
}

/// Lightweight UVC interface prober so Android claims ONLY the VideoControl interface
/// and the chosen RGB VideoStreaming interface (skipping secondary IR cameras).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_probe_interfaces(
    desc: *const u8,
    len: usize,
    out_vc_if: *mut i32,
    out_vs_if: *mut i32,
) -> i32 {
    if !out_vc_if.is_null() {
        *out_vc_if = -1;
    }
    if !out_vs_if.is_null() {
        *out_vs_if = -1;
    }
    if desc.is_null() || len < 4 {
        return 0;
    }
    let mut frames = [ObsRustUvcFrame {
        format_index: 0,
        frame_index: 0,
        pix_fmt: 0,
        _pad: 0,
        width: 0,
        height: 0,
        frame_interval: 0,
        max_frame_bytes: 0,
    }; 128];
    let mut alts = [ObsRustUvcAlt {
        alt_setting: 0,
        endpoint: 0,
        is_iso: 0,
        is_superspeed: 0,
        max_packet_size: 0,
        raw_packet_size: 0,
    }; 32];
    let r = obs_rust_uvc_parse_descriptors(
        desc,
        len,
        720,
        30,
        PREF_FMT_AUTO,
        frames.as_mut_ptr(),
        frames.len() as u32,
        alts.as_mut_ptr(),
        alts.len() as u32,
    );
    if r.valid == 0 {
        return 0;
    }
    if !out_vc_if.is_null() {
        *out_vc_if = r.vc_interface;
    }
    if !out_vs_if.is_null() {
        *out_vs_if = r.vs_interface;
    }
    1
}

/// ARM64 NEON-accelerated JPEG SOI (`FF D8 FF`) scanner for PTP LiveView payloads.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_ptp_find_jpeg_soi(
    data: *const u8,
    len: usize,
    max_scan: usize,
) -> isize {
    if data.is_null() || len < 3 {
        return -1;
    }
    let limit = (len - 2).min(max_scan);
    let mut i = 0usize;
    #[cfg(target_arch = "aarch64")]
    {
        let vff = vdupq_n_u8(0xFF);
        while i + 16 <= limit {
            let chunk = vld1q_u8(data.add(i));
            let eq = vceqq_u8(chunk, vff);
            if vmaxvq_u8(eq) != 0 {
                for k in 0..16 {
                    let idx = i + k;
                    if idx < limit
                        && *data.add(idx) == 0xFF
                        && *data.add(idx + 1) == 0xD8
                        && *data.add(idx + 2) == 0xFF
                    {
                        return idx as isize;
                    }
                }
            }
            i += 16;
        }
    }
    while i < limit {
        if *data.add(i) == 0xFF && *data.add(i + 1) == 0xD8 && *data.add(i + 2) == 0xFF {
            return i as isize;
        }
        i += 1;
    }
    -1
}

/// Safe ISO 15740 PTP container header decoder.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_ptp_decode_header(
    buf: *const u8,
    len: usize,
    out_total: *mut u32,
    out_type: *mut u16,
    out_code: *mut u16,
) -> bool {
    if buf.is_null() || len < 12 || out_total.is_null() || out_type.is_null() || out_code.is_null() {
        return false;
    }
    let s = core::slice::from_raw_parts(buf, len);
    let total = rd32(s, 0);
    if total < 12 || total > 16 * 1024 * 1024 {
        return false;
    }
    *out_total = total;
    *out_type = rd16(s, 4);
    *out_code = rd16(s, 6);
    true
}

/// Safe zero-alloc PTP command container encoder.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_ptp_encode_cmd(
    dst: *mut u8,
    cap: usize,
    opcode: u16,
    tx_id: u32,
    params: *const u32,
    param_count: usize,
) -> usize {
    let total = 12usize.saturating_add(param_count.saturating_mul(4));
    if dst.is_null() || total > cap || total > (u32::MAX as usize) {
        return 0;
    }
    let out = core::slice::from_raw_parts_mut(dst, total);
    out[0..4].copy_from_slice(&(total as u32).to_le_bytes());
    out[4..6].copy_from_slice(&1u16.to_le_bytes()); // PTP_CONTAINER_COMMAND
    out[6..8].copy_from_slice(&opcode.to_le_bytes());
    out[8..12].copy_from_slice(&tx_id.to_le_bytes());
    if !params.is_null() {
        for i in 0..param_count {
            let v = *params.add(i);
            let off = 12 + i * 4;
            out[off..off + 4].copy_from_slice(&v.to_le_bytes());
        }
    }
    total
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct ObsRustUvcPayloadHdr {
    pub valid: u8,
    pub fid: u8,
    pub eof: u8,
    pub err: u8,
    pub has_pts: u8,
    pub hdr_len: u8,
    pub _pad: u16,
    pub pts: u32,
    pub payload_off: usize,
    pub payload_len: usize,
}

/// Safe UVC 1.1/1.5 ISO & Bulk payload header parser.
/// Validates `bHeaderLength >= 2`, `<= max_hdr_len` (when non-zero), and `<= len`,
/// extracts `FID` (bit 0), `EOF` (bit 1), `PTS` (bit 2, bytes 2..6), `ERR` (bit 6),
/// and computes bounded payload offset/length.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_parse_payload_hdr(
    pkt: *const u8,
    len: usize,
    max_hdr_len: usize,
) -> ObsRustUvcPayloadHdr {
    let mut out = ObsRustUvcPayloadHdr::default();
    if pkt.is_null() || len < 2 {
        return out;
    }
    let s = core::slice::from_raw_parts(pkt, len);
    let hdr_len = s[0] as usize;
    let bm = s[1];
    let limit = if max_hdr_len >= 2 { max_hdr_len } else { 255 };
    if hdr_len < 2 || hdr_len > limit || hdr_len > len {
        return out;
    }
    out.valid = 1;
    out.hdr_len = hdr_len as u8;
    out.fid = bm & 0x01;
    out.eof = u8::from((bm & 0x02) != 0);
    out.err = u8::from((bm & 0x40) != 0);
    if (bm & 0x04) != 0 && hdr_len >= 6 {
        out.has_pts = 1;
        out.pts = rd32(s, 2);
    }
    out.payload_off = hdr_len;
    out.payload_len = len - hdr_len;
    out
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct ObsRustJpegBounds {
    pub valid: u8,
    pub needs_eoi: u8,
    pub _pad: u16,
    pub offset: usize,
    pub len: usize,
}

/// Safe MJPEG frame bounds scanner: locates SOI (`0xFF 0xD8`) within `max_scan`
/// bytes and reports whether a trailing EOI (`0xFF 0xD9`) needs to be appended.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_find_jpeg_bounds(
    data: *const u8,
    len: usize,
    max_scan: usize,
) -> ObsRustJpegBounds {
    let mut out = ObsRustJpegBounds::default();
    if data.is_null() || len < 64 {
        return out;
    }
    let s = core::slice::from_raw_parts(data, len);
    let search_lim = (len - 1).min(max_scan);
    let mut soi = None;
    let mut i = 0usize;
    while i < search_lim {
        if s[i] == 0xFF && s[i + 1] == 0xD8 {
            soi = Some(i);
            break;
        }
        i += 1;
    }
    let Some(off) = soi else {
        return out;
    };
    let jpg_len = len - off;
    if jpg_len < 64 {
        return out;
    }
    let has_eoi = s[len - 2] == 0xFF && s[len - 1] == 0xD9;
    out.valid = 1;
    out.needs_eoi = u8::from(!has_eoi);
    out.offset = off;
    out.len = jpg_len;
    out
}

/// Strict UVC 1.1/1.5 video payload header check for disambiguating Bulk continuation URBs
/// from genuine UVC payload headers (e.g., Sony a6700 `02 83 FF D8` split across 16 KB Android URBs).
/// Requires EOH=1 (bit 7), RES/STI=0 (bits 4..5), and exact bHeaderLength == 2 + PTS(4) + SCR(6).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_is_strict_header(
    pkt: *const u8,
    len: usize,
) -> bool {
    if pkt.is_null() || len < 2 {
        return false;
    }
    let s = core::slice::from_raw_parts(pkt, len);
    let hdr_len = s[0] as usize;
    let bm = s[1];
    if (bm & 0x80) == 0 || (bm & 0x30) != 0 {
        return false;
    }
    let expected = 2usize
        + if (bm & 0x04) != 0 { 4 } else { 0 }
        + if (bm & 0x08) != 0 { 6 } else { 0 };
    hdr_len == expected && hdr_len <= len
}

/// Marker-aware JPEG EOI (`0xFF 0xD9`) locator for Bulk MJPEG reassembly.
/// Walks JPEG segments from SOI (`0xFF 0xD8`), skipping length-prefixed APPn/EXIF thumbnails
/// until SOS (`0xFF 0xDA`), then scans entropy-coded data for post-SOS EOI (`0xFF 0xD9`).
/// Returns the exact byte length ending immediately after `0xFF 0xD9`, or 0 if incomplete.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_uvc_find_jpeg_eoi(
    data: *const u8,
    len: usize,
) -> usize {
    if data.is_null() || len < 4 {
        return 0;
    }
    let s = core::slice::from_raw_parts(data, len);
    if s[0] != 0xFF || s[1] != 0xD8 {
        return 0;
    }

    // Phase 1: walk marker segments before Start Of Scan (SOS = 0xDA)
    let mut pos = 2usize;
    let mut in_scan = false;
    while pos + 1 < len {
        if s[pos] != 0xFF {
            return 0;
        }
        while pos < len && s[pos] == 0xFF {
            pos += 1;
        }
        if pos >= len {
            return 0;
        }
        let marker = s[pos];
        pos += 1;
        if marker == 0x00 || marker == 0x01 || marker == 0xD8 || (0xD0..=0xD7).contains(&marker) {
            continue;
        }
        if marker == 0xD9 {
            // EOI before SOS is not a valid image frame
            return 0;
        }
        if pos + 2 > len {
            return 0;
        }
        let seg_len = ((s[pos] as usize) << 8) | (s[pos + 1] as usize);
        if seg_len < 2 || pos + seg_len > len {
            return 0;
        }
        pos += seg_len;
        if marker == 0xDA {
            in_scan = true;
            break;
        }
    }
    if !in_scan {
        return 0;
    }

    // Phase 2: scan entropy-coded data after SOS for real EOI (0xFF 0xD9)
    while pos + 1 < len {
        if s[pos] != 0xFF {
            pos += 1;
            continue;
        }
        let next = s[pos + 1];
        if next == 0x00 || next == 0x01 || (0xD0..=0xD7).contains(&next) {
            pos += 2;
            continue;
        }
        if next == 0xFF {
            pos += 1;
            continue;
        }
        if next == 0xD9 {
            return pos + 2;
        }
        // Multi-scan / progressive JPEG markers (another SOS, DHT, DQT, DRI, APPn, COM)
        if next == 0xDA || next == 0xC4 || next == 0xDB || next == 0xDD
            || (0xE0..=0xEF).contains(&next) || next == 0xFE
        {
            if pos + 4 > len {
                return 0;
            }
            let seg_len = ((s[pos + 2] as usize) << 8) | (s[pos + 3] as usize);
            if seg_len < 2 || pos + 2 + seg_len > len {
                return 0;
            }
            pos += 2 + seg_len;
            continue;
        }
        pos += 2;
    }
    0
}
