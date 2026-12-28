// SPDX-License-Identifier: GPL-2.0-or-later
//! Zero-GC `#![no_std]` Live Chat Protocol Parser (Twitch IRCv3 `@tags PRIVMSG`
//! + fast `#RRGGBB` hex color parser). Eliminates per-message `HashMap` and
//! `String.split()` allocations in Java during high-velocity streams.

use core::slice;

pub const CHAT_BADGE_NONE: u8 = 0;
pub const CHAT_BADGE_HOST: u8 = 1;
pub const CHAT_BADGE_MOD: u8 = 2;
pub const CHAT_BADGE_VIP: u8 = 3;
pub const CHAT_BADGE_SUB: u8 = 4;

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustTwitchMsg {
    /// 0 = not a PRIVMSG / invalid, 1 = normal PRIVMSG, 2 = `/me` ACTION
    pub valid: u8,
    pub badge_kind: u8,
    pub has_color: u8,
    pub _pad: u8,
    /// `0xFFRRGGBB` ARGB color when `has_color == 1`
    pub color_argb: u32,
    pub author_off: u32,
    pub author_len: u32,
    pub text_off: u32,
    pub text_len: u32,
    pub id_off: u32,
    pub id_len: u32,
    pub emotes_off: u32,
    pub emotes_len: u32,
}

#[inline]
fn hex_nibble(b: u8) -> Option<u32> {
    match b {
        b'0'..=b'9' => Some((b - b'0') as u32),
        b'a'..=b'f' => Some((b - b'a' + 10) as u32),
        b'A'..=b'F' => Some((b - b'A' + 10) as u32),
        _ => None,
    }
}

#[inline]
fn parse_hex_color_slice(mut s: &[u8]) -> Option<u32> {
    while let Some(&b) = s.first() {
        if b == b' ' || b == b'\t' {
            s = &s[1..];
        } else {
            break;
        }
    }
    while let Some(&b) = s.last() {
        if b == b' ' || b == b'\t' {
            s = &s[..s.len() - 1];
        } else {
            break;
        }
    }
    if s.first() == Some(&b'#') {
        s = &s[1..];
    }
    if s.len() != 6 && s.len() != 8 {
        return None;
    }
    let mut val = 0u32;
    for &b in s {
        val = (val << 4) | hex_nibble(b)?;
    }
    if s.len() == 6 {
        Some(0xFF00_0000 | val)
    } else {
        Some(val)
    }
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_parse_hex_color(
    src: *const u8,
    len: usize,
    fallback_argb: u32,
) -> u32 {
    if src.is_null() || len == 0 {
        return fallback_argb;
    }
    let s = slice::from_raw_parts(src, len);
    parse_hex_color_slice(s).unwrap_or(fallback_argb)
}

#[inline]
fn bytes_contains(hay: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || hay.len() < needle.len() {
        return false;
    }
    hay.windows(needle.len()).any(|w| w == needle)
}

/// Parses a single Twitch IRCv3 line in one zero-allocation pass.
/// Returns byte offsets (`author`, `text`, `id`, `emotes`) inside `line` plus
/// parsed `badge_kind` and `color_argb`.
#[no_mangle]
pub unsafe extern "C" fn obs_rust_parse_twitch_irc(
    line_ptr: *const u8,
    line_len: usize,
) -> ObsRustTwitchMsg {
    let mut out = ObsRustTwitchMsg::default();
    out.badge_kind = CHAT_BADGE_NONE;
    if line_ptr.is_null() || line_len < 12 {
        return out;
    }
    let line = slice::from_raw_parts(line_ptr, line_len);

    let mut pos = 0usize;
    if line[0] == b'@' {
        let sp = match line.iter().position(|&b| b == b' ') {
            Some(p) => p,
            None => return out,
        };
        let mut tpos = 1usize;
        while tpos < sp {
            let semi = line[tpos..sp]
                .iter()
                .position(|&b| b == b';')
                .map(|r| tpos + r)
                .unwrap_or(sp);
            let kv = &line[tpos..semi];
            if let Some(eq) = kv.iter().position(|&b| b == b'=') {
                let k = &kv[..eq];
                let v_off = tpos + eq + 1;
                let v_len = semi - v_off;
                let v = &line[v_off..semi];
                if k == b"display-name" && v_len > 0 {
                    out.author_off = v_off as u32;
                    out.author_len = v_len as u32;
                } else if k == b"color" && v_len > 0 {
                    if let Some(argb) = parse_hex_color_slice(v) {
                        out.has_color = 1;
                        out.color_argb = argb;
                    }
                } else if k == b"badges" && v_len > 0 {
                    if bytes_contains(v, b"broadcaster/") {
                        out.badge_kind = CHAT_BADGE_HOST;
                    } else if bytes_contains(v, b"moderator/") {
                        out.badge_kind = CHAT_BADGE_MOD;
                    } else if bytes_contains(v, b"vip/") {
                        out.badge_kind = CHAT_BADGE_VIP;
                    } else if bytes_contains(v, b"subscriber/") || bytes_contains(v, b"founder/") {
                        out.badge_kind = CHAT_BADGE_SUB;
                    }
                } else if k == b"id" && v_len > 0 {
                    out.id_off = v_off as u32;
                    out.id_len = v_len as u32;
                } else if k == b"emotes" && v_len > 0 {
                    out.emotes_off = v_off as u32;
                    out.emotes_len = v_len as u32;
                }
            }
            tpos = if semi < sp { semi + 1 } else { sp };
        }
        pos = sp + 1;
    }

    const PRIVMSG: &[u8] = b" PRIVMSG ";
    if pos >= line.len() {
        return out;
    }
    let priv_rel = match line[pos..].windows(PRIVMSG.len()).position(|w| w == PRIVMSG) {
        Some(r) => r,
        None => return out,
    };
    let priv_idx = pos + priv_rel;

    // Fallback author from `:nick!user@host` if display-name tag was empty/missing.
    if out.author_len == 0 && pos < priv_idx && line[pos] == b':' {
        if let Some(bang_rel) = line[pos + 1..priv_idx].iter().position(|&b| b == b'!') {
            if bang_rel > 0 {
                out.author_off = (pos + 1) as u32;
                out.author_len = bang_rel as u32;
            }
        }
    }

    let after_priv = priv_idx + PRIVMSG.len();
    if after_priv >= line.len() {
        return out;
    }
    let msg_colon_rel = match line[after_priv..].windows(2).position(|w| w == b" :") {
        Some(r) => r,
        None => return out,
    };
    let mut text_start = after_priv + msg_colon_rel + 2;
    let mut text_end = line.len();
    while text_end > text_start && (line[text_end - 1] == b'\r' || line[text_end - 1] == b'\n') {
        text_end -= 1;
    }

    let mut kind: u8 = 1;
    const ACTION_PREFIX: &[u8] = b"\x01ACTION ";
    if text_end > text_start + ACTION_PREFIX.len()
        && &line[text_start..text_start + ACTION_PREFIX.len()] == ACTION_PREFIX
        && line[text_end - 1] == 0x01
    {
        text_start += ACTION_PREFIX.len();
        text_end -= 1;
        kind = 2;
    }

    out.valid = kind;
    out.text_off = text_start as u32;
    out.text_len = (text_end - text_start) as u32;
    out
}
