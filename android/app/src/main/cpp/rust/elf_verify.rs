// SPDX-License-Identifier: GPL-2.0-or-later
//! Memory-safe `#![no_std]` ELF64 AArch64 plugin inspector + streaming SHA-256.
//!
//! Replaces manual `memcpy`/offset ELF64 parsing in `android-plugin-loader.cpp`
//! so untrusted `.so` binaries are validated with checked slice bounds before
//! `dlopen()` is ever invoked.

use core::slice;

const EI_CLASS: usize = 4;
const EI_DATA: usize = 5;
const ELFCLASS64: u8 = 2;
const ELFDATA2LSB: u8 = 1;
const ET_DYN: u16 = 3;
const EM_AARCH64: u16 = 183;
const PT_LOAD: u32 = 1;
const PT_DYNAMIC: u32 = 2;
const PF_X: u32 = 1;
const PF_W: u32 = 2;
const DT_NULL: i64 = 0;
const DT_NEEDED: i64 = 1;
const DT_STRTAB: i64 = 5;
const DT_STRSZ: i64 = 10;

const ELF64_EHDR_SIZE: usize = 64;
const ELF64_PHDR_SIZE: usize = 56;
const ELF64_DYN_SIZE: usize = 16;

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustElfDep {
    pub off: u32,
    pub len: u32,
}

#[repr(C)]
#[derive(Copy, Clone, Default)]
pub struct ObsRustElfResult {
    /// 1 if ELF64 AArch64 ET_DYN is well-formed, W^X clean, and has no forbidden deps.
    pub valid: i32,
    pub has_wx_segment: i32,
    pub has_forbidden_dep: i32,
    pub dep_count: u32,
}

#[inline]
fn rd_u16(b: &[u8], off: usize) -> Option<u16> {
    let s = b.get(off..off.checked_add(2)?)?;
    Some(u16::from_le_bytes([s[0], s[1]]))
}

#[inline]
fn rd_u32(b: &[u8], off: usize) -> Option<u32> {
    let s = b.get(off..off.checked_add(4)?)?;
    Some(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

#[inline]
fn rd_u64(b: &[u8], off: usize) -> Option<u64> {
    let s = b.get(off..off.checked_add(8)?)?;
    Some(u64::from_le_bytes([s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]]))
}

#[inline]
fn is_forbidden_dep(name: &[u8]) -> bool {
    if name.is_empty() {
        return true;
    }
    if name.contains(&b'/') {
        return true;
    }
    if name.len() >= 5 && &name[0..5] == b"libQt" {
        return true;
    }
    if name == b"libobs-studio.so" {
        return true;
    }
    false
}

/// Inspects an in-memory ELF64 AArch64 shared library (`ET_DYN`).
///
/// Rejects malformed headers, truncated tables, `PT_LOAD` segments with both
/// `PF_W` and `PF_X` (`W^X`), invalid `DT_STRTAB` mappings, or forbidden
/// dependencies (`libQt*`, `libobs-studio.so`, or path-traversal `'/'`).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_elf64_inspect(
    bytes: *const u8,
    len: usize,
    out_deps: *mut ObsRustElfDep,
    max_deps: u32,
) -> ObsRustElfResult {
    let mut res = ObsRustElfResult::default();
    if bytes.is_null() || len < ELF64_EHDR_SIZE || len > 256 * 1024 * 1024 {
        return res;
    }
    let data = slice::from_raw_parts(bytes, len);

    if &data[0..4] != b"\x7fELF" || data[EI_CLASS] != ELFCLASS64 || data[EI_DATA] != ELFDATA2LSB {
        return res;
    }
    let e_type = match rd_u16(data, 16) {
        Some(v) => v,
        None => return res,
    };
    let e_machine = match rd_u16(data, 18) {
        Some(v) => v,
        None => return res,
    };
    let e_phoff = match rd_u64(data, 32) {
        Some(v) => v as usize,
        None => return res,
    };
    let e_phentsize = match rd_u16(data, 54) {
        Some(v) => v as usize,
        None => return res,
    };
    let e_phnum = match rd_u16(data, 56) {
        Some(v) => v as usize,
        None => return res,
    };

    if e_type != ET_DYN || e_machine != EM_AARCH64 || e_phentsize != ELF64_PHDR_SIZE {
        return res;
    }
    let ph_bytes = match e_phnum.checked_mul(ELF64_PHDR_SIZE) {
        Some(v) => v,
        None => return res,
    };
    let ph_end = match e_phoff.checked_add(ph_bytes) {
        Some(v) if v <= len => v,
        _ => return res,
    };
    let _ = ph_end;

    let mut strtab_vaddr: u64 = 0;
    let mut strtab_size: u64 = 0;
    let mut has_strtab = false;
    let mut has_strsz = false;
    let mut dyn_off: usize = 0;
    let mut dyn_filesz: usize = 0;
    let mut has_dynamic = false;

    for i in 0..e_phnum {
        let off = e_phoff + i * ELF64_PHDR_SIZE;
        let p_type = match rd_u32(data, off) {
            Some(v) => v,
            None => return res,
        };
        let p_flags = match rd_u32(data, off + 4) {
            Some(v) => v,
            None => return res,
        };
        let p_offset = match rd_u64(data, off + 8) {
            Some(v) => v as usize,
            None => return res,
        };
        let p_filesz = match rd_u64(data, off + 32) {
            Some(v) => v as usize,
            None => return res,
        };

        if p_type == PT_LOAD && (p_flags & (PF_W | PF_X)) == (PF_W | PF_X) {
            res.has_wx_segment = 1;
            return res;
        }
        if p_type == PT_DYNAMIC {
            let end = match p_offset.checked_add(p_filesz) {
                Some(v) if v <= len => v,
                _ => return res,
            };
            let _ = end;
            dyn_off = p_offset;
            dyn_filesz = p_filesz;
            has_dynamic = true;
        }
    }

    if !has_dynamic {
        res.valid = 1;
        return res;
    }

    // First pass over PT_DYNAMIC to locate DT_STRTAB, DT_STRSZ, and count DT_NEEDED.
    let mut needed_count: usize = 0;
    let mut dpos = 0usize;
    while dpos + ELF64_DYN_SIZE <= dyn_filesz {
        let tag = match rd_u64(data, dyn_off + dpos) {
            Some(v) => v as i64,
            None => return res,
        };
        let val = match rd_u64(data, dyn_off + dpos + 8) {
            Some(v) => v,
            None => return res,
        };
        if tag == DT_NULL {
            break;
        }
        match tag {
            DT_STRTAB => {
                strtab_vaddr = val;
                has_strtab = true;
            }
            DT_STRSZ => {
                strtab_size = val;
                has_strsz = true;
            }
            DT_NEEDED => {
                needed_count += 1;
            }
            _ => {}
        }
        dpos += ELF64_DYN_SIZE;
    }

    if needed_count == 0 {
        res.valid = 1;
        return res;
    }
    if !has_strtab || !has_strsz || strtab_size == 0 || strtab_size > len as u64 {
        return res;
    }

    // Resolve DT_STRTAB vaddr -> file offset through PT_LOAD segments.
    let mut strtab_file_off: Option<usize> = None;
    for i in 0..e_phnum {
        let off = e_phoff + i * ELF64_PHDR_SIZE;
        let p_type = match rd_u32(data, off) {
            Some(v) => v,
            None => return res,
        };
        if p_type != PT_LOAD {
            continue;
        }
        let p_offset = match rd_u64(data, off + 8) {
            Some(v) => v,
            None => return res,
        };
        let p_vaddr = match rd_u64(data, off + 16) {
            Some(v) => v,
            None => return res,
        };
        let p_filesz = match rd_u64(data, off + 32) {
            Some(v) => v,
            None => return res,
        };
        if strtab_vaddr >= p_vaddr && (strtab_vaddr - p_vaddr) < p_filesz {
            let delta = strtab_vaddr - p_vaddr;
            if let Some(file_off) = p_offset.checked_add(delta) {
                if let Some(end) = file_off.checked_add(strtab_size) {
                    if end <= len as u64 {
                        strtab_file_off = Some(file_off as usize);
                        break;
                    }
                }
            }
        }
    }

    let str_base = match strtab_file_off {
        Some(v) => v,
        None => return res,
    };
    let str_len = strtab_size as usize;
    let strtab = match data.get(str_base..str_base + str_len) {
        Some(s) => s,
        None => return res,
    };

    // Second pass over PT_DYNAMIC to validate and emit every DT_NEEDED entry.
    let out_slice = if !out_deps.is_null() && max_deps > 0 {
        slice::from_raw_parts_mut(out_deps, max_deps as usize)
    } else {
        &mut []
    };
    let mut written: u32 = 0;
    dpos = 0;
    while dpos + ELF64_DYN_SIZE <= dyn_filesz {
        let tag = match rd_u64(data, dyn_off + dpos) {
            Some(v) => v as i64,
            None => return res,
        };
        let val = match rd_u64(data, dyn_off + dpos + 8) {
            Some(v) => v,
            None => return res,
        };
        if tag == DT_NULL {
            break;
        }
        if tag == DT_NEEDED {
            let idx = val as usize;
            if idx >= str_len {
                return res;
            }
            let tail = &strtab[idx..];
            let nul_pos = match tail.iter().position(|&b| b == 0) {
                Some(p) if p > 0 => p,
                _ => return res,
            };
            let dep_name = &tail[..nul_pos];
            if is_forbidden_dep(dep_name) {
                res.has_forbidden_dep = 1;
                return res;
            }
            if (written as usize) < out_slice.len() {
                out_slice[written as usize] = ObsRustElfDep {
                    off: (str_base + idx) as u32,
                    len: nul_pos as u32,
                };
            }
            written = written.saturating_add(1);
        }
        dpos += ELF64_DYN_SIZE;
    }

    res.dep_count = written;
    res.valid = 1;
    res
}

// ---------------------------------------------------------------------------
// Zero-alloc FIPS 180-4 SHA-256 (streaming API for 256MB plugin verification)
// ---------------------------------------------------------------------------

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

#[repr(C)]
#[derive(Copy, Clone)]
pub struct ObsRustSha256Ctx {
    pub state: [u32; 8],
    pub total_len: u64,
    pub buf: [u8; 64],
    pub buf_len: u32,
}

impl Default for ObsRustSha256Ctx {
    fn default() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
            ],
            total_len: 0,
            buf: [0u8; 64],
            buf_len: 0,
        }
    }
}

#[inline]
fn sha256_compress(state: &mut [u32; 8], block: &[u8; 64]) {
    let mut w = [0u32; 64];
    for i in 0..16 {
        let j = i * 4;
        w[i] = u32::from_be_bytes([block[j], block[j + 1], block[j + 2], block[j + 3]]);
    }
    for i in 16..64 {
        let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
        let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
    }

    let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
    for i in 0..64 {
        let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let ch = (e & f) ^ ((!e) & g);
        let t1 = h
            .wrapping_add(s1)
            .wrapping_add(ch)
            .wrapping_add(SHA256_K[i])
            .wrapping_add(w[i]);
        let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let maj = (a & b) ^ (a & c) ^ (b & c);
        let t2 = s0.wrapping_add(maj);

        h = g;
        g = f;
        f = e;
        e = d.wrapping_add(t1);
        d = c;
        c = b;
        b = a;
        a = t1.wrapping_add(t2);
    }

    state[0] = state[0].wrapping_add(a);
    state[1] = state[1].wrapping_add(b);
    state[2] = state[2].wrapping_add(c);
    state[3] = state[3].wrapping_add(d);
    state[4] = state[4].wrapping_add(e);
    state[5] = state[5].wrapping_add(f);
    state[6] = state[6].wrapping_add(g);
    state[7] = state[7].wrapping_add(h);
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_sha256_init(ctx: *mut ObsRustSha256Ctx) {
    if !ctx.is_null() {
        *ctx = ObsRustSha256Ctx::default();
    }
}

#[no_mangle]
pub unsafe extern "C" fn obs_rust_sha256_update(
    ctx: *mut ObsRustSha256Ctx,
    data: *const u8,
    len: usize,
) {
    if ctx.is_null() || data.is_null() || len == 0 {
        return;
    }
    let c = &mut *ctx;
    let mut src = slice::from_raw_parts(data, len);
    c.total_len = c.total_len.wrapping_add(len as u64);

    if c.buf_len > 0 {
        let bl = (c.buf_len as usize).min(64);
        let need = 64 - bl;
        if src.len() >= need {
            c.buf[bl..64].copy_from_slice(&src[..need]);
            let block = c.buf;
            sha256_compress(&mut c.state, &block);
            c.buf_len = 0;
            src = &src[need..];
        } else {
            c.buf[bl..bl + src.len()].copy_from_slice(src);
            c.buf_len = (bl + src.len()) as u32;
            return;
        }
    }

    while src.len() >= 64 {
        let mut block = [0u8; 64];
        block.copy_from_slice(&src[..64]);
        sha256_compress(&mut c.state, &block);
        src = &src[64..];
    }

    if !src.is_empty() {
        c.buf[..src.len()].copy_from_slice(src);
        c.buf_len = src.len() as u32;
    }
}

/// Finalizes SHA-256 and writes 64 lowercase hex bytes + NUL terminator into `out_hex` (cap >= 65).
#[no_mangle]
pub unsafe extern "C" fn obs_rust_sha256_final_hex(
    ctx: *mut ObsRustSha256Ctx,
    out_hex: *mut u8,
    cap: usize,
) -> bool {
    if ctx.is_null() || out_hex.is_null() || cap < 65 {
        return false;
    }
    let c = &mut *ctx;
    let bit_len = c.total_len.wrapping_mul(8);
    let mut pos = (c.buf_len as usize).min(63);
    c.buf[pos] = 0x80;
    pos += 1;
    if pos > 56 {
        for b in &mut c.buf[pos..64] {
            *b = 0;
        }
        let block = c.buf;
        sha256_compress(&mut c.state, &block);
        c.buf = [0u8; 64];
        pos = 0;
    }
    for b in &mut c.buf[pos..56] {
        *b = 0;
    }
    c.buf[56..64].copy_from_slice(&bit_len.to_be_bytes());
    let final_block = c.buf;
    sha256_compress(&mut c.state, &final_block);

    const HEX: &[u8; 16] = b"0123456789abcdef";
    let dst = slice::from_raw_parts_mut(out_hex, cap);
    let mut o = 0usize;
    for &word in &c.state {
        for byte in word.to_be_bytes() {
            dst[o] = HEX[(byte >> 4) as usize];
            dst[o + 1] = HEX[(byte & 0x0F) as usize];
            o += 2;
        }
    }
    dst[64] = 0;
    true
}
