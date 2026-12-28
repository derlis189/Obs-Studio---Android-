// SPDX-License-Identifier: GPL-2.0-or-later
#![no_std]
#![allow(clippy::missing_safety_doc)]

mod audio_dsp;
mod audio_monitor_dsp;
mod bitrate_ctrl;
mod bitstream;
mod chat_proto;
mod elf_verify;
mod move_math;
mod net_proto;
mod pixel_dsp;
mod ringbuf;
mod srtla_native;
mod url_proto;
mod usb_proto;
mod uvc_ts_smoother;
mod vocal_dsp;
mod voice_modulator;
mod ws_codec;

#[panic_handler]
fn obs_rust_panic(_info: &core::panic::PanicInfo) -> ! {
    extern "C" {
        fn abort() -> !;
    }
    unsafe { abort() }
}

#[no_mangle]
pub extern "C" fn rust_eh_personality() {}
