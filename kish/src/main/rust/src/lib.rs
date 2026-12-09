//! kish's natives, `libkish.so`: the server's half starts the client's shell on a pseudo-terminal or pipes
//! (`HostNative`), and the client's half puts its terminal in raw mode and follows its window size
//! (`TerminalNative`). `JNI_OnLoad` registers both classes' natives from [`NATIVES`].
#![cfg_attr(not(test), no_std)]
#![cfg_attr(
    not(target_os = "android"),
    allow(dead_code, reason = "the host builds only the core, for its tests, without the natives that use it")
)]

mod command;
mod exit;
mod failure;
#[cfg(target_os = "android")]
mod host;
mod record;
mod streams;
#[cfg(target_os = "android")]
mod sys;
#[cfg(target_os = "android")]
mod terminal;
mod window;

/// The one registration list: every class whose natives this library provides.
#[cfg(target_os = "android")]
const NATIVES: [sys::Natives; 2] = [host::NATIVES, terminal::NATIVES];

#[cfg(all(target_os = "android", not(test)))]
#[panic_handler]
fn panic(info: &core::panic::PanicInfo<'_>) -> ! {
    use core::sync::atomic::{AtomicBool, Ordering};
    static PANICKING: AtomicBool = AtomicBool::new(false);
    if !PANICKING.swap(true, Ordering::Relaxed) && !sys::in_child() {
        let at = info.location().map(|at| record::PanicAt { file: at.file(), line: at.line() });
        record::report(&record::KishEvent::Panicked(at));
    }
    sys::abort()
}
