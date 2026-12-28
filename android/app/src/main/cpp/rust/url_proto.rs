// SPDX-License-Identifier: GPL-2.0-or-later
//! Fuzz-safe `#![no_std]` streaming URL decoder, SRT/RIST parser, and
//! RTMP/RTMPS/SRT/RIST/WHIP server normalizer + endpoint validator.

use core::slice;

#[inline]
fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[inline]
fn is_ascii_ws(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\r' | b'\n')
}

#[inline]
fn trim_bytes(mut s: &[u8]) -> &[u8] {
    while let Some(&first) = s.first() {
        if is_ascii_ws(first) {
            s = &s[1..];
        } else {
            break;
        }
    }
    while let Some(&last) = s.last() {
        if is_ascii_ws(last) {
            s = &s[..s.len() - 1];
        } else {
            break;
        }
    }
    s
}

#[inline]
fn starts_with_ci(hay: &[u8], prefix_lower: &[u8]) -> bool {
    if hay.len() < prefix_lower.len() {
        return false;
    }
    for i in 0..prefix_lower.len() {
        if hay[i].to_ascii_lowercase() != prefix_lower[i] {
            return false;
        }
    }
    true
}

#[inline]
fn eq_ci(a: &[u8], b_lower: &[u8]) -> bool {
    if a.len() != b_lower.len() {
        return false;
    }
    for i in 0..a.len() {
        if a[i].to_ascii_lowercase() != b_lower[i] {
            return false;
        }
    }
    true
}

fn parse_i32_ascii(s: &[u8]) -> Option<i32> {
    if s.is_empty() {
        return None;
    }
    let mut neg = false;
    let mut idx = 0usize;
    if s[0] == b'-' {
        neg = true;
        idx = 1;
    } else if s[0] == b'+' {
        idx = 1;
    }
    if idx >= s.len() {
        return None;
    }
    let mut val: i64 = 0;
    let mut digits = 0usize;
    while idx < s.len() {
        let b = s[idx];
        if !b.is_ascii_digit() {
            break;
        }
        val = val.saturating_mul(10).saturating_add((b - b'0') as i64);
        digits += 1;
        idx += 1;
    }
    if digits == 0 {
        return None;
    }
    if neg {
        val = -val;
    }
    Some(val.clamp(i32::MIN as i64, i32::MAX as i64) as i32)
}

fn url_decode_into(src: &[u8], dst: &mut [u8]) -> usize {
    let mut i = 0usize;
    let mut o = 0usize;
    while i < src.len() && o < dst.len() {
        if src[i] == b'%' && i + 2 < src.len() {
            if let (Some(hi), Some(lo)) = (hex_nibble(src[i + 1]), hex_nibble(src[i + 2])) {
                dst[o] = (hi << 4) | lo;
                o += 1;
                i += 3;
                continue;
            }
        } else if src[i] == b'+' {
            dst[o] = b' ';
            o += 1;
            i += 1;
            continue;
        }
        dst[o] = src[i];
        o += 1;
        i += 1;
    }
    o
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_url_decode(
    src: *const u8,
    len: usize,
    dst: *mut u8,
    cap: usize,
) -> usize {
    if src.is_null() || dst.is_null() || len == 0 || cap == 0 {
        return 0;
    }
    let s = slice::from_raw_parts(src, len);
    let d = slice::from_raw_parts_mut(dst, cap);
    url_decode_into(s, d)
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ObsRustSrtParsed {
    /// 0 = caller, 1 = listener
    pub mode: u8,
    pub pbkeylen: u8,
    pub port: u16,
    pub latency_ms: i32,
    pub host_off: u32,
    pub host_len: u32,
    pub streamid_len: u16,
    pub passphrase_len: u16,
    pub streamid: [u8; 256],
    pub passphrase: [u8; 128],
}

impl Default for ObsRustSrtParsed {
    fn default() -> Self {
        Self {
            mode: 0,
            pbkeylen: 16,
            port: 9999,
            latency_ms: 250,
            host_off: 0,
            host_len: 0,
            streamid_len: 0,
            passphrase_len: 0,
            streamid: [0u8; 256],
            passphrase: [0u8; 128],
        }
    }
}

/// Parses an SRT URI (`srt://host:port?mode=caller&latency=250&streamid=...&passphrase=...&pbkeylen=16`).
/// All slices are bounds-checked; microseconds (`> 10000`) are converted to ms automatically.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_parse_srt_url(
    raw_url: *const u8,
    raw_len: usize,
    fallback_listener: bool,
    fallback_port: i32,
    fallback_latency_ms: i32,
) -> ObsRustSrtParsed {
    let mut out = ObsRustSrtParsed::default();
    out.mode = if fallback_listener { 1 } else { 0 };
    let port_clamped = if fallback_port > 0 { fallback_port } else { 9999 }.clamp(1024, 65535);
    out.port = port_clamped as u16;
    let lat_clamped = if fallback_latency_ms > 0 { fallback_latency_ms } else { 250 }.clamp(20, 4000);
    out.latency_ms = lat_clamped;

    if raw_url.is_null() || raw_len == 0 {
        return out;
    }
    let full = slice::from_raw_parts(raw_url, raw_len);

    // Track start offset inside `full` so `host_off` points directly into caller's buffer.
    let mut start = 0usize;
    let mut end = full.len();
    while start < end && is_ascii_ws(full[start]) {
        start += 1;
    }
    while end > start && is_ascii_ws(full[end - 1]) {
        end -= 1;
    }
    if start >= end {
        return out;
    }

    if starts_with_ci(&full[start..end], b"srt://") {
        start += 6;
    }

    let body = &full[start..end];
    let (host_part_end, query_slice) = match body.iter().position(|&b| b == b'?') {
        Some(qpos) => (qpos, &body[qpos + 1..]),
        None => (body.len(), &[][..]),
    };

    let host_and_port = match body[..host_part_end].iter().position(|&b| b == b'/') {
        Some(spos) => &body[..spos],
        None => &body[..host_part_end],
    };

    if !host_and_port.is_empty() {
        let mut h_off = start;
        let mut h_len = host_and_port.len();
        if host_and_port[0] == b'[' {
            if let Some(close) = host_and_port.iter().position(|&b| b == b']') {
                h_off = start + 1;
                h_len = close.saturating_sub(1);
                if close + 2 <= host_and_port.len() && host_and_port[close + 1] == b':' {
                    if let Some(p) = parse_i32_ascii(&host_and_port[close + 2..]) {
                        if (1..=65535).contains(&p) {
                            out.port = p as u16;
                        }
                    }
                }
            }
        } else if let Some(colon) = host_and_port.iter().rposition(|&b| b == b':') {
            if colon + 1 < host_and_port.len() {
                if let Some(p) = parse_i32_ascii(&host_and_port[colon + 1..]) {
                    if (1..=65535).contains(&p) {
                        out.port = p as u16;
                        h_len = colon;
                    }
                }
            }
        }
        out.host_off = h_off as u32;
        out.host_len = h_len as u32;
    }

    // Parse query parameters without heap allocations.
    let mut qpos = 0usize;
    let mut val_buf = [0u8; 256];
    while qpos < query_slice.len() {
        let amp = query_slice[qpos..]
            .iter()
            .position(|&b| b == b'&')
            .map(|rel| qpos + rel)
            .unwrap_or(query_slice.len());
        let kv = &query_slice[qpos..amp];
        qpos = if amp < query_slice.len() { amp + 1 } else { query_slice.len() };

        let eq = match kv.iter().position(|&b| b == b'=') {
            Some(p) => p,
            None => continue,
        };
        let k = &kv[..eq];
        let v_raw = &kv[eq + 1..];
        let v_len = url_decode_into(v_raw, &mut val_buf);
        let v = &val_buf[..v_len];

        if eq_ci(k, b"mode") {
            if eq_ci(v, b"listener") {
                out.mode = 1;
            } else if eq_ci(v, b"caller") {
                out.mode = 0;
            }
        } else if eq_ci(k, b"latency") || eq_ci(k, b"rcvlatency") {
            if let Some(mut lv) = parse_i32_ascii(v) {
                if lv > 10000 {
                    lv /= 1000;
                }
                if lv >= 20 {
                    out.latency_ms = lv.clamp(20, 4000);
                }
            }
        } else if eq_ci(k, b"streamid") && !v.is_empty() {
            let n = v.len().min(out.streamid.len());
            out.streamid[..n].copy_from_slice(&v[..n]);
            out.streamid_len = n as u16;
        } else if eq_ci(k, b"passphrase") && !v.is_empty() {
            let n = v.len().min(out.passphrase.len());
            out.passphrase[..n].copy_from_slice(&v[..n]);
            out.passphrase_len = n as u16;
        } else if eq_ci(k, b"pbkeylen") {
            if let Some(kl) = parse_i32_ascii(v) {
                if kl == 16 || kl == 24 || kl == 32 {
                    out.pbkeylen = kl as u8;
                }
            }
        }
    }

    out
}

/// Normalizes RTMP/RTMPS/SRT/RIST/WHIP URLs (trims whitespace, fixes known
/// legacy YouTube/Twitch/Kick RTMPS portless/hostname mismatches).
/// Returns bytes written (not including NUL), or 0 if empty/insufficient buffer.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_normalize_stream_server(
    src: *const u8,
    len: usize,
    dst: *mut u8,
    cap: usize,
) -> usize {
    if src.is_null() || dst.is_null() || len == 0 || cap == 0 {
        return 0;
    }
    let s = trim_bytes(slice::from_raw_parts(src, len));
    if s.is_empty() {
        return 0;
    }
    let out = slice::from_raw_parts_mut(dst, cap);
    let write_slice = |out: &mut [u8], val: &[u8]| -> usize {
        if val.len() > out.len() {
            return 0;
        }
        out[..val.len()].copy_from_slice(val);
        val.len()
    };

    if eq_ci(s, b"rtmps://a.rtmp.youtube.com/live2")
        || eq_ci(s, b"rtmps://a.rtmp.youtube.com/live2/")
        || eq_ci(s, b"rtmps://a.rtmp.youtube.com:443/live2")
        || eq_ci(s, b"rtmps://a.rtmp.youtube.com:443/live2/")
        || eq_ci(s, b"rtmps://a.rtmps.youtube.com/live2")
    {
        return write_slice(out, b"rtmps://a.rtmps.youtube.com:443/live2");
    }
    const YT_BACKUP: &[u8] = b"rtmps://b.rtmp.youtube.com/";
    if starts_with_ci(s, YT_BACKUP) {
        const PREFIX: &[u8] = b"rtmps://b.rtmps.youtube.com:443/";
        let suffix = &s[YT_BACKUP.len()..];
        let total = PREFIX.len() + suffix.len();
        if total > out.len() {
            return 0;
        }
        out[..PREFIX.len()].copy_from_slice(PREFIX);
        out[PREFIX.len()..total].copy_from_slice(suffix);
        return total;
    }
    if eq_ci(s, b"rtmps://live.twitch.tv/app") || eq_ci(s, b"rtmps://live.twitch.tv/app/") {
        return write_slice(out, b"rtmps://live.twitch.tv:443/app");
    }
    if eq_ci(s, b"rtmps://fa723fc1b171.global-contribute.live-video.net/app")
        || eq_ci(s, b"rtmps://fa723fc1b171.global-contribute.live-video.net/app/")
    {
        return write_slice(
            out,
            b"rtmps://fa723fc1b171.global-contribute.live-video.net:443/app",
        );
    }

    write_slice(out, s)
}

/// Validates a streaming endpoint before connecting.
/// Return codes:
/// - `0`: valid
/// - `1`: empty server URL
/// - `2`: unsupported/invalid scheme
/// - `3`: incomplete host or whitespace in host
/// - `4`: missing RTMP/RTMPS stream key
#[no_mangle]
pub unsafe extern "C" fn obs_rust_validate_stream_endpoint(
    server: *const u8,
    server_len: usize,
    key: *const u8,
    key_len: usize,
    platform: *const u8,
    platform_len: usize,
    allow_srt_and_whip: bool,
) -> i32 {
    let plat = if platform.is_null() || platform_len == 0 {
        &[][..]
    } else {
        trim_bytes(slice::from_raw_parts(platform, platform_len))
    };

    if eq_ci(plat, b"hls_lan") {
        return 0;
    }

    let srv = if server.is_null() || server_len == 0 {
        &[][..]
    } else {
        trim_bytes(slice::from_raw_parts(server, server_len))
    };
    if srv.is_empty() {
        return 1;
    }

    if starts_with_ci(srv, b"hls://") {
        return 0;
    }

    let has_ci_sub = |hay: &[u8], needle: &[u8]| -> bool {
        if needle.is_empty() || hay.len() < needle.len() {
            return false;
        }
        hay.windows(needle.len()).any(|w| eq_ci(w, needle))
    };
    let ends_with_ci = |hay: &[u8], suffix: &[u8]| -> bool {
        hay.len() >= suffix.len() && eq_ci(&hay[hay.len() - suffix.len()..], suffix)
    };

    let is_rtmp = starts_with_ci(srv, b"rtmp://") || starts_with_ci(srv, b"rtmps://");
    let is_rist = starts_with_ci(srv, b"rist://");
    let is_srt = starts_with_ci(srv, b"srt://");
    let is_http = starts_with_ci(srv, b"https://") || starts_with_ci(srv, b"http://");
    let is_remote_hls = is_http && (has_ci_sub(srv, b"http_upload_hls") || ends_with_ci(srv, b".m3u8"));
    let is_whip = starts_with_ci(srv, b"whip://") || is_http;

    let scheme_ok = is_rtmp || is_rist || is_remote_hls || (allow_srt_and_whip && (is_srt || is_whip));
    if !scheme_ok {
        return 2;
    }

    let scheme_pos = match srv.windows(3).position(|w| w == b"://") {
        Some(p) => p,
        None => return 2,
    };
    let rest = &srv[scheme_pos + 3..];
    let slash_pos = rest.iter().position(|&b| b == b'/');
    let host = match slash_pos {
        Some(p) => &rest[..p],
        None => rest,
    };
    if host.is_empty() || host.iter().any(|&b| is_ascii_ws(b)) {
        return 3;
    }

    let ky = if key.is_null() || key_len == 0 {
        &[][..]
    } else {
        trim_bytes(slice::from_raw_parts(key, key_len))
    };

    if is_rtmp && ky.is_empty() {
        let known_plat = eq_ci(plat, b"youtube")
            || eq_ci(plat, b"facebook")
            || eq_ci(plat, b"twitch")
            || eq_ci(plat, b"kick")
            || eq_ci(plat, b"tiktok");

        let mut segments = 0u32;
        if let Some(sp) = slash_pos {
            let mut i = sp + 1;
            while i < rest.len() {
                while i < rest.len() && rest[i] == b'/' {
                    i += 1;
                }
                if i >= rest.len() {
                    break;
                }
                segments += 1;
                while i < rest.len() && rest[i] != b'/' {
                    i += 1;
                }
            }
        }
        let ends_slash = srv.last() == Some(&b'/');
        if known_plat || ends_slash || segments < 2 {
            return 4;
        }
    }

    0
}
