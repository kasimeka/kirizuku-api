//! `TerminalNative`, the client's half: the local terminal's raw mode and window size.

use core::ffi::c_void;

use jni_sys::{jboolean, jclass, jint, jlong};

use crate::failure::{Call, Failure};
use crate::record::{KishEvent, Unreported, report};
use crate::sys::{self, Env, Locked, Native, Natives, Settings};
use crate::window::Window;

#[expect(unsafe_code, reason = "the slice's own registration table, where each function meets its JNI signature")]
pub const NATIVES: Natives = Natives {
    class: c"kirizuku/kish/TerminalNative",
    // SAFETY: each function below takes and returns what its signature names, after the env and the class.
    methods: unsafe {
        &[
            Native::new(c"makeRaw", c"(I)Z", make_raw as *const c_void),
            Native::new(c"restore", c"(I)V", restore as *const c_void),
            Native::new(c"windowSize", c"(I)J", window_size as *const c_void),
            Native::new(c"watchWindowChanges", c"()V", watch_window_changes as *const c_void),
            Native::new(c"awaitWindowChange", c"()V", await_window_change as *const c_void),
        ]
    },
};

/// The terminal's settings before `makeRaw`, for `restore`; the process has one terminal, kish's.
static SAVED: Locked<Option<Settings>> = Locked::new(None);

extern "system" fn make_raw(_env: Env, _class: jclass, fd: jint) -> jboolean {
    let Ok(settings) = Settings::of(fd) else { return false };
    SAVED.with(|saved| *saved = Some(settings));
    settings.raw().apply(fd).is_ok()
}

extern "system" fn restore(_env: Env, _class: jclass, fd: jint) {
    if let Some(settings) = SAVED.with(|saved| *saved)
        && let Err(errno) = settings.apply(fd)
    {
        report(&KishEvent::Failed(Unreported::TerminalNotRestored, errno));
    }
}

extern "system" fn window_size(_env: Env, _class: jclass, fd: jint) -> jlong {
    sys::window(fd)
        .unwrap_or_else(|errno| {
            report(&KishEvent::Failed(Unreported::WindowSizeNotRead, errno));
            Window::default()
        })
        .packed()
}

extern "system" fn watch_window_changes(env: Env, _class: jclass) {
    if let Err(errno) = sys::watch_window_changes() {
        env.throw(Failure::Failed(Call::WatchWindowChanges, errno));
    }
}

extern "system" fn await_window_change(env: Env, _class: jclass) {
    if let Err(errno) = sys::await_window_change() {
        env.throw(Failure::Failed(Call::ReadWindowChanges, errno));
    }
}
