// SPDX-License-Identifier: GPL-2.0-or-later
//! Host unit test suite for all `#![no_std]` Rust core modules.
//! Compile & run on host:
//!   rustc --test android/native-tests/rust-core-test.rs -o out/rust-core-test.exe && ./out/rust-core-test.exe

#[path = "../app/src/main/cpp/rust/audio_dsp.rs"]
mod audio_dsp;
#[path = "../app/src/main/cpp/rust/audio_monitor_dsp.rs"]
mod audio_monitor_dsp;
#[path = "../app/src/main/cpp/rust/bitrate_ctrl.rs"]
mod bitrate_ctrl;
#[path = "../app/src/main/cpp/rust/bitstream.rs"]
mod bitstream;
#[path = "../app/src/main/cpp/rust/chat_proto.rs"]
mod chat_proto;
#[path = "../app/src/main/cpp/rust/elf_verify.rs"]
mod elf_verify;
#[path = "../app/src/main/cpp/rust/move_math.rs"]
mod move_math;
#[path = "../app/src/main/cpp/rust/net_proto.rs"]
mod net_proto;
#[path = "../app/src/main/cpp/rust/pixel_dsp.rs"]
mod pixel_dsp;
#[path = "../app/src/main/cpp/rust/url_proto.rs"]
mod url_proto;
#[path = "../app/src/main/cpp/rust/usb_proto.rs"]
mod usb_proto;
#[path = "../app/src/main/cpp/rust/vocal_dsp.rs"]
mod vocal_dsp;
#[path = "../app/src/main/cpp/rust/ws_codec.rs"]
mod ws_codec;

use audio_dsp::*;
use audio_monitor_dsp::*;
use bitrate_ctrl::*;
use bitstream::*;
use chat_proto::*;
use elf_verify::*;
use move_math::*;
use net_proto::*;
use pixel_dsp::*;
use url_proto::*;
use usb_proto::*;
use vocal_dsp::*;
use ws_codec::*;

fn push_osc_str(buf: &mut Vec<u8>, s: &[u8]) {
    buf.extend_from_slice(s);
    buf.push(0);
    while buf.len() % 4 != 0 {
        buf.push(0);
    }
}

#[test]
fn test_bitstream_h264_and_hevc() {
    unsafe {
        // 4-byte Annex-B start code + AUD (9) + SPS (7) + IDR (5)
        let h264_with_sps = [
            0, 0, 0, 1, 0x09, 0x10,
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E,
            0, 0, 1, 0x65, 0x88, 0x84,
        ];
        assert!(obs_rust_is_annexb_start(h264_with_sps.as_ptr(), h264_with_sps.len()));
        assert!(obs_rust_annexb_has_config_nal(h264_with_sps.as_ptr(), h264_with_sps.len(), false));
        assert!(obs_rust_annexb_is_keyframe(h264_with_sps.as_ptr(), h264_with_sps.len(), false));

        // H.264 IDR without SPS -> must report has_config = false, is_keyframe = true
        let h264_idr_only = [0, 0, 0, 1, 0x65, 0x88, 0x84, 0x00];
        assert!(!obs_rust_annexb_has_config_nal(h264_idr_only.as_ptr(), h264_idr_only.len(), false));
        assert!(obs_rust_annexb_is_keyframe(h264_idr_only.as_ptr(), h264_idr_only.len(), false));

        // H.264 P-frame (NAL type 1)
        let h264_p = [0, 0, 1, 0x41, 0x9A, 0x22];
        assert!(!obs_rust_annexb_has_config_nal(h264_p.as_ptr(), h264_p.len(), false));
        assert!(!obs_rust_annexb_is_keyframe(h264_p.as_ptr(), h264_p.len(), false));

        // HEVC VPS (32 << 1 = 0x40) + IDR_W_RADL (19 << 1 = 0x26)
        let hevc_key = [
            0, 0, 0, 1, 0x40, 0x01, 0x0C,
            0, 0, 0, 1, 0x26, 0x01, 0xAF,
        ];
        assert!(obs_rust_annexb_has_config_nal(hevc_key.as_ptr(), hevc_key.len(), true));
        assert!(obs_rust_annexb_is_keyframe(hevc_key.as_ptr(), hevc_key.len(), true));

        // HEVC CRA (21 << 1 = 0x2A) without VPS/SPS
        let hevc_cra_only = [0, 0, 0, 1, 0x2A, 0x01, 0xAA, 0xBB];
        assert!(!obs_rust_annexb_has_config_nal(hevc_cra_only.as_ptr(), hevc_cra_only.len(), true));
        assert!(obs_rust_annexb_is_keyframe(hevc_cra_only.as_ptr(), hevc_cra_only.len(), true));

        // Non-Annex-B AVCC length prefix
        let avcc = [0, 0, 0, 12, 0x65, 0x88];
        assert!(!obs_rust_is_annexb_start(avcc.as_ptr(), avcc.len()));
        assert!(!obs_rust_is_annexb_start(core::ptr::null(), 10));
    }
}

#[test]
fn test_uvc_payload_and_jpeg_bounds() {
    unsafe {
        // 12-byte UVC header with FID=1, EOF=1, PTS=0x11223344, + 4 bytes payload
        let pkt = [
            12, 0x01 | 0x02 | 0x04,
            0x44, 0x33, 0x22, 0x11,
            0, 0, 0, 0, 0, 0,
            0xFF, 0xD8, 0xFF, 0xE0,
        ];
        let h = obs_rust_uvc_parse_payload_hdr(pkt.as_ptr(), pkt.len(), 32);
        assert_eq!(h.valid, 1);
        assert_eq!(h.fid, 1);
        assert_eq!(h.eof, 1);
        assert_eq!(h.err, 0);
        assert_eq!(h.has_pts, 1);
        assert_eq!(h.pts, 0x1122_3344);
        assert_eq!(h.payload_off, 12);
        assert_eq!(h.payload_len, 4);

        // Error bit set
        let err_pkt = [2, 0x40, 0xAA];
        let h_err = obs_rust_uvc_parse_payload_hdr(err_pkt.as_ptr(), err_pkt.len(), 32);
        assert_eq!(h_err.valid, 1);
        assert_eq!(h_err.err, 1);

        // Out-of-bounds header length rejected
        let bad_pkt = [64, 0x01, 0x00, 0x00];
        assert_eq!(obs_rust_uvc_parse_payload_hdr(bad_pkt.as_ptr(), bad_pkt.len(), 32).valid, 0);

        // MJPEG bounds with leading junk + missing EOI
        let mut jpg = vec![0x00; 10];
        jpg.extend_from_slice(&[0xFF, 0xD8, 0xFF, 0xE0]);
        jpg.extend_from_slice(&[0x55; 80]);
        let jb = obs_rust_uvc_find_jpeg_bounds(jpg.as_ptr(), jpg.len(), 512);
        assert_eq!(jb.valid, 1);
        assert_eq!(jb.offset, 10);
        assert_eq!(jb.len, 84);
        assert_eq!(jb.needs_eoi, 1);

        // Append EOI -> needs_eoi == 0
        jpg.extend_from_slice(&[0xFF, 0xD9]);
        let jb2 = obs_rust_uvc_find_jpeg_bounds(jpg.as_ptr(), jpg.len(), 512);
        assert_eq!(jb2.valid, 1);
        assert_eq!(jb2.needs_eoi, 0);
    }
}

#[test]
fn test_uvc_sony_a6700_strict_header_and_exif_jpeg_eoi() {
    unsafe {
        // Sony a6700 Bulk start packet: 02 83 FF D8 (bHeaderLength=2, EOH=1, EOF=1, FID=1)
        let sony_start = [0x02u8, 0x83, 0xFF, 0xD8, 0xFF, 0xE1];
        assert!(obs_rust_uvc_is_strict_header(sony_start.as_ptr(), sony_start.len()));

        // Standard 12-byte header (PTS + SCR + EOH)
        let std12 = [12u8, 0x8C, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 0xFF, 0xD8];
        assert!(obs_rust_uvc_is_strict_header(std12.as_ptr(), std12.len()));

        // 6-byte PTS-only header & 8-byte SCR-only header
        let pts6 = [6u8, 0x84, 1, 2, 3, 4];
        assert!(obs_rust_uvc_is_strict_header(pts6.as_ptr(), pts6.len()));
        let scr8 = [8u8, 0x88, 1, 2, 3, 4, 5, 6];
        assert!(obs_rust_uvc_is_strict_header(scr8.as_ptr(), scr8.len()));

        // Reject non-UVC / random JPEG scan bytes
        assert!(!obs_rust_uvc_is_strict_header([0x02u8, 0x03, 0xAA, 0xBB].as_ptr(), 4)); // EOH=0
        assert!(!obs_rust_uvc_is_strict_header([0x02u8, 0xA3, 0xAA, 0xBB].as_ptr(), 4)); // STI=1
        assert!(!obs_rust_uvc_is_strict_header([0x02u8, 0x93, 0xAA, 0xBB].as_ptr(), 4)); // RES=1
        assert!(!obs_rust_uvc_is_strict_header([12u8, 0x83, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0].as_ptr(), 12)); // len mismatch
        assert!(!obs_rust_uvc_is_strict_header([12u8, 0x8C, 1, 2, 3].as_ptr(), 5)); // truncated

        // Build a synthetic Sony a6700 JPEG containing an EXIF APP1 embedded thumbnail
        // with its own FF D8 ... FF D9 pair, plus stuffed FF 00 and RST0 inside scan data.
        let mut frame = Vec::new();
        frame.extend_from_slice(&[0xFF, 0xD8]); // Main SOI
        // APP1 EXIF segment containing a nested JPEG thumbnail ending in FF D9!
        let mut exif_payload = b"Exif\0\0".to_vec();
        exif_payload.extend_from_slice(&[0xFF, 0xD8, 0x11, 0x22, 0x33, 0xFF, 0xD9]);
        let app1_len = (exif_payload.len() + 2) as u16;
        frame.extend_from_slice(&[0xFF, 0xE1]);
        frame.extend_from_slice(&app1_len.to_be_bytes());
        frame.extend_from_slice(&exif_payload);

        // Before SOS arrives, embedded EXIF FF D9 MUST NOT trigger EOI!
        assert_eq!(obs_rust_uvc_find_jpeg_eoi(frame.as_ptr(), frame.len()), 0);

        // DQT + SOF0 + SOS segments
        frame.extend_from_slice(&[0xFF, 0xDB, 0x00, 0x04, 0x00, 0x10]);
        frame.extend_from_slice(&[0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x04, 0x38, 0x07, 0x80, 0x01, 0x01, 0x11, 0x00]);
        frame.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00]);

        // Entropy-coded scan chunk 1 (16 KB simulated URB with stuffed FF 00 & RST0 FF D0)
        frame.extend_from_slice(&[0xAB; 16_000]);
        frame.extend_from_slice(&[0xFF, 0x00, 0x55, 0xFF, 0xD0, 0x77]);
        assert_eq!(obs_rust_uvc_find_jpeg_eoi(frame.as_ptr(), frame.len()), 0);

        // Final continuation chunk with real post-SOS EOI + trailing zero padding
        frame.extend_from_slice(&[0xCD; 4_000]);
        frame.extend_from_slice(&[0xFF, 0xFF, 0xD9]);
        let exact_jpeg_len = frame.len();
        frame.extend_from_slice(&[0x00; 128]); // Bulk zero padding after EOI

        assert_eq!(obs_rust_uvc_find_jpeg_eoi(frame.as_ptr(), frame.len()), exact_jpeg_len);
    }
}

#[test]
fn test_uvc_descriptors_ssp_iso_and_shared_hub() {
    unsafe {
        // Construct synthetic USB 3.2 UVC descriptors offering both 1080p30 NV12 and 1080p30 MJPEG
        // on VS interface 1 with a SuperSpeedPlus ISO companion descriptor (0x31, 65536 B/interval).
        let mut d = Vec::new();
        // VC interface (if=0, alt=0, class=0x0E, sub=0x01)
        d.extend_from_slice(&[9, 0x04, 0, 0, 0, 0x0E, 0x01, 0, 0]);
        // VC header (bcdUVC = 0x0150, clock = 48MHz)
        d.extend_from_slice(&[13, 0x24, 0x01, 0x50, 0x01, 13, 0, 0x00, 0x6C, 0xDC, 0x02, 1, 1]);
        // VS interface (if=1, alt=0, class=0x0E, sub=0x02)
        d.extend_from_slice(&[9, 0x04, 1, 0, 0, 0x0E, 0x02, 0, 0]);

        // Format 1: Uncompressed NV12
        let mut fmt_nv12 = vec![27u8, 0x24, 0x04, 1, 1];
        fmt_nv12.extend_from_slice(b"NV12");
        fmt_nv12.extend_from_slice(&[0x00, 0x00, 0x10, 0x00, 0x80, 0x00, 0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71]);
        fmt_nv12.resize(27, 0);
        d.extend_from_slice(&fmt_nv12);
        // Frame 1: 1920x1080 @ 30fps (interval=333333)
        let mut frm_nv12 = vec![0u8; 30];
        frm_nv12[0] = 30; frm_nv12[1] = 0x24; frm_nv12[2] = 0x05; frm_nv12[3] = 1;
        frm_nv12[5..7].copy_from_slice(&1920u16.to_le_bytes());
        frm_nv12[7..9].copy_from_slice(&1080u16.to_le_bytes());
        frm_nv12[21..25].copy_from_slice(&333_333u32.to_le_bytes());
        frm_nv12[25] = 1;
        frm_nv12[26..30].copy_from_slice(&333_333u32.to_le_bytes());
        d.extend_from_slice(&frm_nv12);

        // Format 2: MJPEG
        d.extend_from_slice(&[11, 0x24, 0x06, 2, 1, 0, 1, 0, 0, 0, 0]);
        // Frame 1: 1920x1080 @ 30fps
        let mut frm_mjpg = vec![0u8; 30];
        frm_mjpg[0] = 30; frm_mjpg[1] = 0x24; frm_mjpg[2] = 0x07; frm_mjpg[3] = 1;
        frm_mjpg[5..7].copy_from_slice(&1920u16.to_le_bytes());
        frm_mjpg[7..9].copy_from_slice(&1080u16.to_le_bytes());
        frm_mjpg[21..25].copy_from_slice(&333_333u32.to_le_bytes());
        frm_mjpg[25] = 1;
        frm_mjpg[26..30].copy_from_slice(&333_333u32.to_le_bytes());
        d.extend_from_slice(&frm_mjpg);

        // VS alt=1 ISO endpoint + SS companion (0x30) + SSP ISO companion (0x31, 65536 B/interval)
        d.extend_from_slice(&[9, 0x04, 1, 1, 1, 0x0E, 0x02, 0, 0]);
        d.extend_from_slice(&[7, 0x05, 0x81, 0x05, 0x00, 0x04, 1]); // EP 0x81 ISO, 1024 B
        d.extend_from_slice(&[6, 0x30, 15, 0x80, 0x00, 0x00]); // SS comp (wBytesPerInterval=0 -> see SSP)
        let mut ssp = [8u8, 0x31, 0, 0, 0, 0, 0, 0];
        ssp[4..8].copy_from_slice(&65_536u32.to_le_bytes());
        d.extend_from_slice(&ssp);

        let mut frames = [ObsRustUvcFrame {
            format_index: 0, frame_index: 0, pix_fmt: 0, _pad: 0,
            width: 0, height: 0, frame_interval: 0, max_frame_bytes: 0,
        }; 16];
        let mut alts = [ObsRustUvcAlt {
            alt_setting: 0, endpoint: 0, is_iso: 0, is_superspeed: 0,
            max_packet_size: 0, raw_packet_size: 0,
        }; 8];

        // Single USB 3.2 device (AUTO = 0): SSP ISO parsed (65536 B/interval) -> picks NV12 (pix_fmt=3)
        let r_single = obs_rust_uvc_parse_descriptors(
            d.as_ptr(), d.len(), 1080, 30, 0,
            frames.as_mut_ptr(), frames.len() as u32,
            alts.as_mut_ptr(), alts.len() as u32,
        );
        assert_eq!(r_single.valid, 1);
        assert_eq!(r_single.alt_count, 1);
        assert_eq!(alts[0].is_superspeed, 1);
        assert_eq!(alts[0].max_packet_size, 65_536);
        assert_eq!(frames[r_single.chosen_frame_idx as usize].pix_fmt, 3); // NV12

        // Shared USB hub (PREF_FMT_AUTO_SHARED_HUB = 10): prefers MJPEG (pix_fmt=0) over NV12!
        let r_hub = obs_rust_uvc_parse_descriptors(
            d.as_ptr(), d.len(), 1080, 30, 10,
            frames.as_mut_ptr(), frames.len() as u32,
            alts.as_mut_ptr(), alts.len() as u32,
        );
        assert_eq!(r_hub.valid, 1);
        assert_eq!(frames[r_hub.chosen_frame_idx as usize].pix_fmt, 0); // MJPEG
    }
}

#[test]
fn test_localvocal_downsample_and_vad() {
    unsafe {
        // 48 kHz -> 16 kHz is exact 3:1 decimation.
        // Feed 60 frames (20 output samples) of stereo 0.5 signal into a window of 16 samples.
        let a = vec![0.4_f32; 60];
        let b = vec![0.6_f32; 60];
        let mut out = vec![0.0_f32; 16];
        let mut st = ObsRustLocalVocalState::default();
        let mut ready = false;
        let mut silent = false;

        let consumed = obs_rust_localvocal_downsample(
            a.as_ptr(), b.as_ptr(), 60, 48000, &mut st, out.as_mut_ptr(), 16, &mut ready, &mut silent,
        );
        assert_eq!(consumed, 48); // 16 * 3 exact frames consumed to fill window
        assert!(ready);
        assert!(!silent);
        for &v in &out {
            assert!((v - 0.5).abs() < 1e-5);
        }

        // Consume remaining 12 frames -> 4 output samples queued, not ready yet
        let c2 = obs_rust_localvocal_downsample(
            a[48..].as_ptr(), b[48..].as_ptr(), 12, 48000, &mut st, out.as_mut_ptr(), 16, &mut ready, &mut silent,
        );
        assert_eq!(c2, 12);
        assert!(!ready);
        assert_eq!(st.pos, 4);

        // Silent signal test
        let zero = vec![0.0_f32; 48];
        let mut st_z = ObsRustLocalVocalState::default();
        obs_rust_localvocal_downsample(
            zero.as_ptr(), core::ptr::null(), 48, 48000, &mut st_z, out.as_mut_ptr(), 16, &mut ready, &mut silent,
        );
        assert!(ready);
        assert!(silent);
    }
}

#[test]
fn test_apply_alpha_paired_and_key_odd_width() {
    unsafe {
        // Odd width = 11, height = 2, stride = 48 (4 bytes row padding!)
        let w = 11u32;
        let h = 2u32;
        let stride = 48u32;
        let mut buf = vec![0u8; (stride * h * 2) as usize];
        for y in 0..h as usize {
            for x in 0..w as usize {
                let b_off = y * stride as usize + x * 4;
                let w_off = (y + h as usize) * stride as usize + x * 4;
                if x % 2 == 0 {
                    // Opaque pixel: identical on black and white -> alpha 255
                    buf[b_off..b_off + 4].copy_from_slice(&[100, 150, 200, 255]);
                    buf[w_off..w_off + 4].copy_from_slice(&[100, 150, 200, 255]);
                } else {
                    // Fully transparent pixel: black (0,0,0) on top, white (255,255,255) on bottom -> alpha 0
                    buf[b_off..b_off + 4].copy_from_slice(&[0, 0, 0, 255]);
                    buf[w_off..w_off + 4].copy_from_slice(&[255, 255, 255, 255]);
                }
            }
        }
        obs_rust_apply_alpha(buf.as_mut_ptr(), w, h, stride, true);
        for y in 0..h as usize {
            for x in 0..w as usize {
                let off = y * stride as usize + x * 4;
                let expected = if x % 2 == 0 { 255 } else { 0 };
                assert_eq!(buf[off + 3], expected, "paired alpha mismatch at ({x},{y})");
            }
        }

        // Single-color key mode (0xfffd0201)
        let mut key_buf = vec![0u8; (stride * h) as usize];
        let key_bytes = 0xfffd_0201_u32.to_ne_bytes();
        for x in 0..w as usize {
            let off = x * 4;
            if x % 3 == 0 {
                key_buf[off..off + 4].copy_from_slice(&key_bytes);
            } else {
                key_buf[off..off + 4].copy_from_slice(&[10, 20, 30, 255]);
            }
        }
        obs_rust_apply_alpha(key_buf.as_mut_ptr(), w, h, stride, false);
        for x in 0..w as usize {
            let off = x * 4;
            if x % 3 == 0 {
                assert_eq!(&key_buf[off..off + 4], &[0, 0, 0, 0]);
            } else {
                assert_eq!(&key_buf[off..off + 4], &[10, 20, 30, 255]);
            }
        }
    }
}

#[test]
fn test_vmc_osc_bundle_and_head_euler() {
    unsafe {
        // Build an OSC #bundle containing a Blend/Val (JawOpen = 0.75) + Head bone (identity quat)
        let mut msg1 = Vec::new();
        push_osc_str(&mut msg1, b"/VMC/Ext/Blend/Val");
        push_osc_str(&mut msg1, b",sf");
        push_osc_str(&mut msg1, b"JawOpen");
        msg1.extend_from_slice(&0.75_f32.to_be_bytes());

        let mut msg2 = Vec::new();
        push_osc_str(&mut msg2, b"/VMC/Ext/Bone/Pos");
        push_osc_str(&mut msg2, b",sfffffff");
        push_osc_str(&mut msg2, b"Head");
        for v in [0.0_f32, 1.5, 0.0, 0.0, 0.0, 0.0, 1.0] {
            msg2.extend_from_slice(&v.to_be_bytes());
        }

        // Malicious/invalid identifier should be silently ignored
        let mut msg_bad = Vec::new();
        push_osc_str(&mut msg_bad, b"/VMC/Ext/Blend/Val");
        push_osc_str(&mut msg_bad, b",sf");
        push_osc_str(&mut msg_bad, b"bad\"quote");
        msg_bad.extend_from_slice(&0.5_f32.to_be_bytes());

        let mut bundle = Vec::new();
        push_osc_str(&mut bundle, b"#bundle");
        bundle.extend_from_slice(&[0u8; 8]); // timetag
        for m in [&msg1, &msg_bad, &msg2] {
            bundle.extend_from_slice(&(m.len() as i32).to_be_bytes());
            bundle.extend_from_slice(m);
        }

        let mut evs = [ObsRustVmcEvent::default(); 8];
        let n = obs_rust_parse_vmc_osc(bundle.as_ptr(), bundle.len(), evs.as_mut_ptr(), evs.len());
        assert_eq!(n, 2);
        assert_eq!(evs[0].kind, 1);
        assert_eq!(evs[0].blend_slot, VMC_SLOT_MOUTH_A);
        assert!((evs[0].v0 - 0.75).abs() < 1e-6);
        let name0 = &bundle[evs[0].name_off as usize..(evs[0].name_off + evs[0].name_len) as usize];
        assert_eq!(name0, b"JawOpen");

        assert_eq!(evs[1].kind, 3); // Head with Euler
        assert!((evs[1].v3 - 1.0).abs() < 1e-6); // qw == 1
        assert!(evs[1].v4.abs() < 1e-4 && evs[1].v5.abs() < 1e-4 && evs[1].v6.abs() < 1e-4);
    }
}

#[test]
fn test_ws_header_const_time_and_ptz() {
    unsafe {
        // Constant-time equality
        assert!(obs_rust_const_time_eq(b"secret123".as_ptr(), 9, b"secret123".as_ptr(), 9));
        assert!(!obs_rust_const_time_eq(b"secret123".as_ptr(), 9, b"secret124".as_ptr(), 9));
        assert!(!obs_rust_const_time_eq(b"short".as_ptr(), 5, b"longer".as_ptr(), 6));

        // Valid masked RFC 6455 text frame (len = 5, mask = 0x11223344)
        let hdr = [0x81u8, 0x85, 0x44, 0x33, 0x22, 0x11];
        let r = obs_rust_ws_parse_hdr(hdr.as_ptr(), hdr.len(), 65536, true);
        assert_eq!(r.status, 1);
        assert_eq!(r.opcode, 1);
        assert_eq!(r.fin, 1);
        assert_eq!(r.hdr_len, 6);
        assert_eq!(r.payload_len, 5);
        assert_eq!(r.mask_le, 0x1122_3344);

        // Unmasked client frame rejected
        let unmasked = [0x81u8, 0x05];
        assert_eq!(obs_rust_ws_parse_hdr(unmasked.as_ptr(), unmasked.len(), 65536, true).status, -1);

        // RSV bit set rejected
        let rsv = [0xC1u8, 0x85, 1, 2, 3, 4];
        assert_eq!(obs_rust_ws_parse_hdr(rsv.as_ptr(), rsv.len(), 65536, true).status, -1);

        // Fragmented PING rejected
        let frag_ping = [0x09u8, 0x80, 1, 2, 3, 4];
        assert_eq!(obs_rust_ws_parse_hdr(frag_ping.as_ptr(), frag_ping.len(), 65536, true).status, -1);

        // Masking round-trip
        let mut payload = *b"Hello OBS Android Rust WebSocket Core!";
        let orig = payload;
        obs_rust_ws_mask_inplace(payload.as_mut_ptr(), payload.len(), 0xA55A_1234);
        assert_ne!(payload, orig);
        obs_rust_ws_mask_inplace(payload.as_mut_ptr(), payload.len(), 0xA55A_1234);
        assert_eq!(payload, orig);

        // Pelco-D checksum verification
        let mut pelco = [0u8; 7];
        assert_eq!(obs_rust_ptz_pelco_d_move(1, 1.0, 0.0, 0.0, pelco.as_mut_ptr(), 7), 7);
        assert_eq!(pelco, [0xFF, 0x01, 0x00, 0x02, 0x3F, 0x00, (1 + 2 + 0x3F) as u8]);

        // VISCA UDP 8-byte header wrap
        let visca_cmd = [0x81u8, 0x01, 0x06, 0x04, 0xFF];
        let mut udp = [0u8; 16];
        assert_eq!(obs_rust_ptz_visca_wrap_udp(42, visca_cmd.as_ptr(), visca_cmd.len(), udp.as_mut_ptr(), 16), 13);
        assert_eq!(&udp[0..8], &[0x01, 0x00, 0x00, 0x05, 0x00, 0x00, 0x00, 42]);
        assert_eq!(&udp[8..13], &visca_cmd);
    }
}

fn build_synthetic_elf64(deps: &[&[u8]], wx: bool) -> Vec<u8> {
    let mut strtab = vec![0u8];
    let mut dep_offsets = Vec::new();
    for d in deps {
        dep_offsets.push(strtab.len() as u64);
        strtab.extend_from_slice(d);
        strtab.push(0);
    }
    let ehdr_len = 64usize;
    let phnum = 2usize; // PT_LOAD + PT_DYNAMIC
    let ph_off = ehdr_len;
    let dyn_off = ph_off + phnum * 56;
    let dyn_entries = deps.len() + 3; // DT_STRTAB, DT_STRSZ, DT_NEEDED..., DT_NULL
    let dyn_size = dyn_entries * 16;
    let strtab_off = dyn_off + dyn_size;
    let total_len = strtab_off + strtab.len();
    let mut buf = vec![0u8; total_len];

    buf[0..4].copy_from_slice(b"\x7fELF");
    buf[4] = 2; // ELFCLASS64
    buf[5] = 1; // ELFDATA2LSB
    buf[16..18].copy_from_slice(&3u16.to_le_bytes()); // ET_DYN
    buf[18..20].copy_from_slice(&183u16.to_le_bytes()); // EM_AARCH64
    buf[32..40].copy_from_slice(&(ph_off as u64).to_le_bytes());
    buf[54..56].copy_from_slice(&56u16.to_le_bytes());
    buf[56..58].copy_from_slice(&(phnum as u16).to_le_bytes());

    // PT_LOAD covering entire file at vaddr 0x1000
    let p0 = ph_off;
    buf[p0..p0 + 4].copy_from_slice(&1u32.to_le_bytes());
    let flags: u32 = if wx { 7 } else { 5 }; // PF_R|PF_X or PF_R|PF_W|PF_X
    buf[p0 + 4..p0 + 8].copy_from_slice(&flags.to_le_bytes());
    buf[p0 + 8..p0 + 16].copy_from_slice(&0u64.to_le_bytes()); // p_offset
    buf[p0 + 16..p0 + 24].copy_from_slice(&0x1000u64.to_le_bytes()); // p_vaddr
    buf[p0 + 32..p0 + 40].copy_from_slice(&(total_len as u64).to_le_bytes()); // p_filesz

    // PT_DYNAMIC
    let p1 = ph_off + 56;
    buf[p1..p1 + 4].copy_from_slice(&2u32.to_le_bytes());
    buf[p1 + 4..p1 + 8].copy_from_slice(&6u32.to_le_bytes());
    buf[p1 + 8..p1 + 16].copy_from_slice(&(dyn_off as u64).to_le_bytes());
    buf[p1 + 32..p1 + 40].copy_from_slice(&(dyn_size as u64).to_le_bytes());

    let mut d = dyn_off;
    let mut push_dyn = |tag: i64, val: u64| {
        buf[d..d + 8].copy_from_slice(&(tag as u64).to_le_bytes());
        buf[d + 8..d + 16].copy_from_slice(&val.to_le_bytes());
        d += 16;
    };
    push_dyn(5, 0x1000 + strtab_off as u64); // DT_STRTAB
    push_dyn(10, strtab.len() as u64); // DT_STRSZ
    for &off in &dep_offsets {
        push_dyn(1, off); // DT_NEEDED
    }
    push_dyn(0, 0); // DT_NULL

    buf[strtab_off..].copy_from_slice(&strtab);
    buf
}

#[test]
fn test_elf64_verify_and_sha256() {
    unsafe {
        // Valid headless ARM64 plugin ELF
        let ok_elf = build_synthetic_elf64(&[b"libobs.so", b"libc.so"], false);
        let mut deps = [ObsRustElfDep::default(); 8];
        let r = obs_rust_elf64_inspect(ok_elf.as_ptr(), ok_elf.len(), deps.as_mut_ptr(), 8);
        assert_eq!(r.valid, 1);
        assert_eq!(r.has_wx_segment, 0);
        assert_eq!(r.has_forbidden_dep, 0);
        assert_eq!(r.dep_count, 2);
        assert_eq!(&ok_elf[deps[0].off as usize..(deps[0].off + deps[0].len) as usize], b"libobs.so");
        assert_eq!(&ok_elf[deps[1].off as usize..(deps[1].off + deps[1].len) as usize], b"libc.so");

        // Reject W^X segment
        let wx_elf = build_synthetic_elf64(&[b"libobs.so"], true);
        let r_wx = obs_rust_elf64_inspect(wx_elf.as_ptr(), wx_elf.len(), deps.as_mut_ptr(), 8);
        assert_eq!(r_wx.valid, 0);
        assert_eq!(r_wx.has_wx_segment, 1);

        // Reject Qt6 dependency
        let qt_elf = build_synthetic_elf64(&[b"libQt6Core_arm64-v8a.so"], false);
        let r_qt = obs_rust_elf64_inspect(qt_elf.as_ptr(), qt_elf.len(), deps.as_mut_ptr(), 8);
        assert_eq!(r_qt.valid, 0);
        assert_eq!(r_qt.has_forbidden_dep, 1);

        // Reject path traversal dependency
        let path_elf = build_synthetic_elf64(&[b"../evil.so"], false);
        let r_path = obs_rust_elf64_inspect(path_elf.as_ptr(), path_elf.len(), deps.as_mut_ptr(), 8);
        assert_eq!(r_path.valid, 0);
        assert_eq!(r_path.has_forbidden_dep, 1);

        // SHA-256 FIPS 180-4 test vector ("abc")
        let mut ctx = ObsRustSha256Ctx::default();
        obs_rust_sha256_init(&mut ctx);
        obs_rust_sha256_update(&mut ctx, b"a".as_ptr(), 1);
        obs_rust_sha256_update(&mut ctx, b"bc".as_ptr(), 2);
        let mut hex = [0u8; 65];
        assert!(obs_rust_sha256_final_hex(&mut ctx, hex.as_mut_ptr(), hex.len()));
        assert_eq!(
            &hex[..64],
            b"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }
}

#[test]
fn test_url_proto_srt_and_stream_validation() {
    unsafe {
        // SRT URL parsing with microsecond latency & URL-encoded streamid
        let url = b"  srt://192.168.1.50:9001?mode=listener&latency=180000&streamid=%23!::r=live%2Fobs&passphrase=my+secret+key&pbkeylen=32  ";
        let srt = obs_rust_parse_srt_url(url.as_ptr(), url.len(), false, 9999, 250);
        assert_eq!(srt.mode, 1);
        assert_eq!(srt.port, 9001);
        assert_eq!(srt.latency_ms, 180);
        assert_eq!(srt.pbkeylen, 32);
        assert_eq!(&url[srt.host_off as usize..(srt.host_off + srt.host_len) as usize], b"192.168.1.50");
        assert_eq!(&srt.streamid[..srt.streamid_len as usize], b"#!::r=live/obs");
        assert_eq!(&srt.passphrase[..srt.passphrase_len as usize], b"my secret key");

        // IPv6 bracketed SRT host + port
        let url6 = b"srt://[2001:db8::1]:4200?latency=250";
        let srt6 = obs_rust_parse_srt_url(url6.as_ptr(), url6.len(), false, 9999, 250);
        assert_eq!(srt6.port, 4200);
        assert_eq!(srt6.latency_ms, 250);
        assert_eq!(&url6[srt6.host_off as usize..(srt6.host_off + srt6.host_len) as usize], b"2001:db8::1");

        // Legacy YouTube RTMPS normalization
        let mut out = [0u8; 128];
        let raw_yt = b"  rtmps://a.rtmp.youtube.com/live2  ";
        let n = obs_rust_normalize_stream_server(raw_yt.as_ptr(), raw_yt.len(), out.as_mut_ptr(), out.len());
        assert_eq!(&out[..n], b"rtmps://a.rtmps.youtube.com:443/live2");

        // Endpoint validator
        assert_eq!(obs_rust_validate_stream_endpoint(b"".as_ptr(), 0, b"".as_ptr(), 0, b"youtube".as_ptr(), 7, true), 1);
        assert_eq!(obs_rust_validate_stream_endpoint(b"ftp://host/x".as_ptr(), 12, b"k".as_ptr(), 1, b"custom".as_ptr(), 6, true), 2);
        assert_eq!(obs_rust_validate_stream_endpoint(b"rtmps://".as_ptr(), 8, b"k".as_ptr(), 1, b"youtube".as_ptr(), 7, true), 3);
        assert_eq!(obs_rust_validate_stream_endpoint(b"rtmps://a.rtmps.youtube.com:443/live2".as_ptr(), 37, b"".as_ptr(), 0, b"youtube".as_ptr(), 7, true), 4);
        assert_eq!(obs_rust_validate_stream_endpoint(b"rtmps://a.rtmps.youtube.com:443/live2".as_ptr(), 37, b"abcd-1234".as_ptr(), 9, b"youtube".as_ptr(), 7, true), 0);
    }
}

#[test]
fn test_aimd_bitrate_controller() {
    unsafe {
        // Exact compatibility with thermal policy
        assert_eq!(obs_rust_video_bitrate_target(6000, 0, 0, true), 6000);
        assert_eq!(obs_rust_video_bitrate_target(6000, 0, 2, true), 4800);
        assert_eq!(obs_rust_video_bitrate_target(6000, 0, 3, true), 3900);
        assert_eq!(obs_rust_video_bitrate_target(6000, 3000, 3, true), 3000);

        // AIMD congestion cut & smooth recovery
        let mut ctrl = ObsRustBitrateCtrl::default();
        obs_rust_bitrate_ctrl_init(&mut ctrl, 6000, 800);
        assert_eq!(ctrl.current_kbps, 6000);

        // Clean tick -> holds 6000
        let b1 = obs_rust_bitrate_ctrl_step(&mut ctrl, 0, 30, 30.0, 0.0, 0, true);
        assert_eq!(b1, 6000);

        // 20% dropped frames -> immediate multiplicative cut (70% of 6000 = 4200)
        let b2 = obs_rust_bitrate_ctrl_step(&mut ctrl, 6, 60, 35.0, 0.0, 0, true);
        assert_eq!(b2, 4200);

        // 4 clean ticks -> smooth additive increase (+300 kbps = 4500)
        let mut b = b2;
        for t in 1..=4 {
            b = obs_rust_bitrate_ctrl_step(&mut ctrl, 6, 60 + t * 30, 30.0, 0.0, 0, true);
        }
        assert_eq!(b, 4500);

        // Early congestion (0.75) triggers proactive cut even with 0 dropped frames
        let bc = obs_rust_bitrate_ctrl_step(&mut ctrl, 6, 210, 30.0, 0.75, 0, true);
        assert!(bc < 4500);

        // Thermal tier 3 caps at 3900
        let bt = obs_rust_bitrate_ctrl_step(&mut ctrl, 6, 240, 30.0, 0.0, 3, true);
        assert!(bt <= 3900);

        // Health traffic-light levels
        assert_eq!(obs_rust_stream_health_level(0.0, 0.1, 0, false), 0);
        assert_eq!(obs_rust_stream_health_level(0.0, 0.4, 0, false), 1);
        assert_eq!(obs_rust_stream_health_level(0.0, 0.7, 0, false), 2);
        assert_eq!(obs_rust_stream_health_level(0.0, 0.0, 0, true), 2);
    }
}

#[test]
fn test_pixel_dsp_and_audio_planar_limiter() {
    unsafe {
        // RGBA vertical flip + BGRA swizzle
        let src: [u8; 16] = [
            10, 20, 30, 255, 40, 50, 60, 200, // row 0
            70, 80, 90, 128, 100, 110, 120, 64, // row 1
        ];
        let mut dst = [0u8; 16];
        obs_rust_rgba_copy_flip(dst.as_mut_ptr(), 8, src.as_ptr(), 8, 2, 2, true, true);
        // Row 0 of dst should be swizzled row 1 of src
        assert_eq!(&dst[0..8], &[90, 80, 70, 128, 120, 110, 100, 64]);
        assert_eq!(&dst[8..16], &[30, 20, 10, 255, 60, 50, 40, 200]);

        // YUY2 -> NV12 (4x2 image)
        let yuy2: [u8; 16] = [
            100, 50, 110, 200, 120, 60, 130, 210, // row 0
            140, 54, 150, 204, 160, 64, 170, 214, // row 1
        ];
        let mut y_out = [0u8; 8];
        let mut uv_out = [0u8; 4];
        assert!(obs_rust_yuy2_to_nv12(yuy2.as_ptr(), 8, y_out.as_mut_ptr(), 4, uv_out.as_mut_ptr(), 4, 4, 2, false));
        assert_eq!(y_out, [100, 110, 120, 130, 140, 150, 160, 170]);
        assert_eq!(uv_out, [52, 202, 62, 212]);

        // Audio planar soft limiter
        let l = [0.5_f32, 2.0, -3.0, 0.0];
        let r = [-0.5_f32, 0.95, 1.5, f32::NAN];
        let mut out = [0.0_f32; 8];
        obs_rust_audio_planar_limit(l.as_ptr(), r.as_ptr(), out.as_mut_ptr(), 4, 1.0);
        assert!((out[0] - 0.5).abs() < 1e-6);
        assert!(out[1] > 0.95 && out[1] <= 1.0);
        assert!(out[2] < -0.95 && out[2] >= -1.0);
        assert_eq!(out[7], 0.0); // NaN sanitized
    }
}

#[test]
fn test_chat_proto_twitch_irc() {
    unsafe {
        let line = b"@badges=moderator/1,subscriber/12;color=#38BDF8;display-name=AlexGG;emotes=25:0-4;id=msg-99 :alexgg!alexgg@alexgg.tmi.twitch.tv PRIVMSG #canal :Kappa hola mundo!\r\n";
        let m = obs_rust_parse_twitch_irc(line.as_ptr(), line.len());
        assert_eq!(m.valid, 1);
        assert_eq!(m.badge_kind, CHAT_BADGE_MOD);
        assert_eq!(m.has_color, 1);
        assert_eq!(m.color_argb, 0xFF38_BDF8);
        assert_eq!(&line[m.author_off as usize..(m.author_off + m.author_len) as usize], b"AlexGG");
        assert_eq!(&line[m.text_off as usize..(m.text_off + m.text_len) as usize], b"Kappa hola mundo!");
        assert_eq!(&line[m.id_off as usize..(m.id_off + m.id_len) as usize], b"msg-99");
        assert_eq!(&line[m.emotes_off as usize..(m.emotes_off + m.emotes_len) as usize], b"25:0-4");

        // /me ACTION + fallback nick without display-name
        let act = b":luna!luna@luna.tmi.twitch.tv PRIVMSG #canal :\x01ACTION baila feliz\x01";
        let m2 = obs_rust_parse_twitch_irc(act.as_ptr(), act.len());
        assert_eq!(m2.valid, 2);
        assert_eq!(&act[m2.author_off as usize..(m2.author_off + m2.author_len) as usize], b"luna");
        assert_eq!(&act[m2.text_off as usize..(m2.text_off + m2.text_len) as usize], b"baila feliz");
    }
}

#[test]
fn test_audio_monitor_policy_and_resampler() {
    unsafe {
        let mut p = ObsRustAudioBufPolicy::default();
        obs_rust_audio_buf_reset(&mut p, 192, 4096, 0, 0);
        assert_eq!(p.target, 384);
        assert_eq!(obs_rust_audio_buf_update(&mut p, 1, 1_000_000_000), 576);
        assert_eq!(obs_rust_audio_buf_update(&mut p, 1, 31_000_000_000), 384);

        // Resample 480 frames @ 48 kHz -> 44.1 kHz (~441 frames) with constant 0.5 DC signal
        let inp = vec![0.5_f32; 480 * 2];
        let mut out = vec![0.0_f32; 512 * 2];
        let mut st = ObsRustResamplerState::default();
        let mut consumed = 0u32;
        let got = obs_rust_resample_stereo_linear(
            inp.as_ptr(), 480, 48000, out.as_mut_ptr(), 512, 44100, &mut st, 1.0, &mut consumed,
        );
        assert_eq!(consumed, 480);
        assert!((440..=442).contains(&got), "expected ~441 frames, got {got}");
        for i in 0..(got as usize * 2) {
            assert!((out[i] - 0.5).abs() < 1e-4);
        }
        // Partial output fill must report exact input frames consumed (zero dropped frames)
        let mut st2 = ObsRustResamplerState::default();
        let mut c_partial = 0u32;
        let got2 = obs_rust_resample_stereo_linear(
            inp.as_ptr(), 480, 48000, out.as_mut_ptr(), 100, 44100, &mut st2, 1.0, &mut c_partial,
        );
        assert_eq!(got2, 100);
        assert!((108..=109).contains(&c_partial), "expected ~108 consumed, got {c_partial}");
    }
}

#[test]
fn test_move_math_roundtrip() {
    assert!((obs_rust_move_easing(0, 0.25) - 0.0625).abs() < 1e-5);
    assert!(obs_rust_move_easing(2, 0.8) > 1.0); // Back Out overshoot
    let orig = ObsRustMoveBasis { xx: 1.2, xy: 1.6, yx: -1.9, yy: 3.3 };
    let ss = obs_rust_move_decompose(orig, 0.6, 0.8);
    let restored = obs_rust_move_compose(ss, 0.6, 0.8);
    assert!((restored.xx - orig.xx).abs() < 1e-4);
    assert!((restored.xy - orig.xy).abs() < 1e-4);
    assert!((restored.yx - orig.yx).abs() < 1e-4);
    assert!((restored.yy - orig.yy).abs() < 1e-4);
    let entry = obs_rust_move_unmatched(3, true, obs_rust_move_easing(4, 0.25), 1000.0, 500.0);
    assert!((entry.offset_x - 135.0).abs() < 1e-4);
}

#[test]
fn test_vocal_chain_dsp() {
    unsafe {
        let mut st = ObsRustVocalChainState::default();
        obs_rust_vocal_chain_init(&mut st, 48000);

        // 1. DC / low-frequency rumble removed by 80 Hz HPF
        let mut dc_l = vec![0.4_f32; 4800];
        let mut dc_r = vec![0.4_f32; 4800];
        obs_rust_vocal_chain_process(
            &mut st, dc_l.as_mut_ptr(), dc_r.as_mut_ptr(), 4800,
            true, -60.0, -18.0, 1.0, 0.0,
        );
        assert!(dc_l[4799].abs() < 0.01, "HPF failed to remove DC: {}", dc_l[4799]);

        // 2. Noise gate attenuates quiet background hiss (-50 dB ~ 0.003)
        obs_rust_vocal_chain_init(&mut st, 48000);
        let mut noise_l: Vec<f32> = (0..16000).map(|i| if i % 2 == 0 { 0.002 } else { -0.002 }).collect();
        obs_rust_vocal_chain_process(
            &mut st, noise_l.as_mut_ptr(), core::ptr::null_mut(), 16000,
            false, -36.0, -18.0, 1.0, 0.0,
        );
        assert!(noise_l[15999].abs() < 0.0005, "Noise gate did not attenuate floor");

        // 3. Soft compressor + limiter keeps loud voice + NaN strictly bounded
        obs_rust_vocal_chain_init(&mut st, 48000);
        let mut loud = vec![2.5_f32; 2048];
        loud[100] = f32::NAN;
        loud[101] = f32::INFINITY;
        obs_rust_vocal_chain_process(
            &mut st, loud.as_mut_ptr(), core::ptr::null_mut(), 2048,
            false, -60.0, -18.0, 4.0, 6.0,
        );
        for &s in &loud {
            assert!(s.is_finite() && s.abs() <= 1.0, "Limiter/NaN failed: {s}");
        }
    }
}

#[test]
fn test_ptp_container_and_liveview_jpeg_trimming() {
    unsafe {
        // 1. PTP command container encode + header decode round-trip
        let params = [0x0000_0001u32, 0xFFFF_C002u32];
        let mut cmd = [0u8; 32];
        let n = obs_rust_ptp_encode_cmd(cmd.as_mut_ptr(), cmd.len(), 0x1009, 42, params.as_ptr(), params.len());
        assert_eq!(n, 20);
        let mut total = 0u32;
        let mut ctype = 0u16;
        let mut code = 0u16;
        assert!(obs_rust_ptp_decode_header(cmd.as_ptr(), n, &mut total, &mut ctype, &mut code));
        assert_eq!(total, 20);
        assert_eq!(ctype, 1);
        assert_eq!(code, 0x1009);
        assert_eq!(u32::from_le_bytes([cmd[8], cmd[9], cmd[10], cmd[11]]), 42);
        assert_eq!(u32::from_le_bytes([cmd[12], cmd[13], cmd[14], cmd[15]]), 1);
        assert_eq!(u32::from_le_bytes([cmd[16], cmd[17], cmd[18], cmd[19]]), 0xFFFF_C002);

        // Reject oversized/undersized PTP container lengths
        let bad_short = [8u8, 0, 0, 0, 2, 0, 0x01, 0x20, 1, 0, 0, 0];
        assert!(!obs_rust_ptp_decode_header(bad_short.as_ptr(), bad_short.len(), &mut total, &mut ctype, &mut code));
        let bad_huge = [0xFFu8, 0xFF, 0xFF, 0x7F, 2, 0, 0x01, 0x20, 1, 0, 0, 0];
        assert!(!obs_rust_ptp_decode_header(bad_huge.as_ptr(), bad_huge.len(), &mut total, &mut ctype, &mut code));

        // 2. Nikon-style 384-byte LiveView metadata header + JPEG with EXIF thumbnail + trailing Sony/Nikon padding
        let mut lv = vec![0x11u8; 384];
        let soi_expected = lv.len();
        lv.extend_from_slice(&[0xFF, 0xD8]); // Main SOI
        let mut exif = b"Exif\0\0".to_vec();
        exif.extend_from_slice(&[0xFF, 0xD8, 0xAA, 0xBB, 0xFF, 0xD9]); // Nested thumbnail EOI must be ignored
        let app1_len = (exif.len() + 2) as u16;
        lv.extend_from_slice(&[0xFF, 0xE1]);
        lv.extend_from_slice(&app1_len.to_be_bytes());
        lv.extend_from_slice(&exif);
        lv.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00]); // SOS
        lv.extend_from_slice(&[0x42; 512]);
        lv.extend_from_slice(&[0xFF, 0x00, 0x99, 0xFF, 0xD9]); // Stuffed FF 00 + real EOI
        let jpeg_end = lv.len();
        lv.extend_from_slice(&[0x00; 256]); // Trailing camera padding / focus metadata

        let soi = obs_rust_ptp_find_jpeg_soi(lv.as_ptr(), lv.len(), 2048);
        assert_eq!(soi, soi_expected as isize);

        let jpg_slice = &lv[soi as usize..];
        let trimmed_len = obs_rust_uvc_find_jpeg_eoi(jpg_slice.as_ptr(), jpg_slice.len());
        assert_eq!(trimmed_len, jpeg_end - soi_expected);
    }
}

