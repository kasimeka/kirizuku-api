//! kish's boundary with the JVM and bionic: JNI, `JNI_OnLoad`, and every system call the natives make.
#![allow(unsafe_code, reason = "this module is the crate's only boundary with the JVM and bionic")]

use core::cell::UnsafeCell;
use core::ffi::{CStr, c_char, c_int, c_void};
use core::sync::atomic::{AtomicBool, AtomicI32, Ordering};

use jni_sys::{JNI_ERR, JNI_OK, JNI_VERSION_1_6, JNIEnv, JNINativeMethod, JavaVM, jbyteArray, jint, jintArray};
use log::Errno;

use crate::command::{MAX_BLOCK_BYTES, MAX_STRINGS, Strings, block_len};
use crate::exit::Ended;
use crate::failure::{Failure, Message, Refusal};
use crate::window::Window;

/// Longer than any `/dev/pts/<n>`.
const PTY_PATH_MAX: usize = 64;

/// Room for any errno's description from bionic, its NUL included.
const DESCRIPTION_MAX: usize = 128;

/// Window changes read at once; any number of them is one change, since the size is read afresh after.
const CHANGES_BATCH: usize = 64;

/// The most natives one class registers.
const MAX_METHODS: usize = 8;

fn errno() -> Errno {
    // SAFETY: bionic's errno location is valid for the calling thread for its whole life.
    Errno(unsafe { *libc::__errno() })
}

fn check(result: c_int) -> Result<(), Errno> {
    if result == 0 { Ok(()) } else { Err(errno()) }
}

/// The calling thread's JNI environment, as the JVM passes it to a native.
///
/// Only the JVM makes one, as a native's or `JNI_OnLoad`'s argument, so it is valid for the call on this thread.
#[repr(transparent)]
pub struct Env(*mut JNIEnv);

impl Env {
    /// Throws `java.lang.IllegalStateException` for `failure`, with errno's description when it has one.
    pub fn throw(&self, failure: Failure) {
        let mut description = [0_u8; DESCRIPTION_MAX];
        let description = failure.errno().map(|errno| {
            // SAFETY: the call writes at most `description.len()` bytes, its NUL included, into `description`.
            let result = unsafe { libc::strerror_r(errno.0, description.as_mut_ptr().cast(), description.len()) };
            if result == 0 { CStr::from_bytes_until_nul(&description).map_or(&[][..], CStr::to_bytes) } else { &[] }
        });
        let message = Message::new(failure.what(), description);
        // SAFETY: the env is valid for this call (see the type), and both strings are C strings.
        unsafe {
            let functions = &(**self.0).v1_1;
            let class = (functions.FindClass)(self.0, c"java/lang/IllegalStateException".as_ptr());
            if !class.is_null() {
                (functions.ThrowNew)(self.0, class, message.as_cstr().as_ptr());
            }
        }
    }

    /// Copies a Java byte array into `into`, once its length is checked.
    pub fn copy_block<'a>(&self, array: jbyteArray, into: &'a mut [u8; MAX_BLOCK_BYTES]) -> Result<&'a [u8], Refusal> {
        // SAFETY: the env is valid for this call, and `array` is a byte array the JVM passed to the native.
        let len = unsafe { ((**self.0).v1_1.GetArrayLength)(self.0, array) };
        let size = block_len(len)?;
        // SAFETY: as above; the call writes `len` bytes, which `block_len` bounded by `into`'s size.
        unsafe { ((**self.0).v1_1.GetByteArrayRegion)(self.0, array, 0, len, into.as_mut_ptr().cast()) };
        Ok(&into[..size])
    }

    /// A new Java int array of `values`; none, with an `OutOfMemoryError` pending, when the JVM has no room.
    pub fn int_array(&self, values: &[jint]) -> Option<jintArray> {
        let len = jint::try_from(values.len()).expect("a handful of values");
        // SAFETY: the env is valid for this call.
        let array = unsafe { ((**self.0).v1_1.NewIntArray)(self.0, len) };
        if array.is_null() {
            return None;
        }
        // SAFETY: as above; `array` has room for exactly `values.len()` ints, which the call reads from `values`.
        unsafe { ((**self.0).v1_1.SetIntArrayRegion)(self.0, array, 0, len, values.as_ptr()) };
        Some(array)
    }

    fn register(&self, natives: &Natives) -> bool {
        assert!(natives.methods.len() <= MAX_METHODS);
        let empty = JNINativeMethod {
            name: core::ptr::null_mut(),
            signature: core::ptr::null_mut(),
            fnPtr: core::ptr::null_mut(),
        };
        let mut table = [empty; MAX_METHODS];
        for (slot, native) in table.iter_mut().zip(natives.methods) {
            *slot = JNINativeMethod {
                name: native.name.as_ptr().cast_mut(),
                signature: native.signature.as_ptr().cast_mut(),
                fnPtr: native.function.cast_mut(),
            };
        }
        let count = jint::try_from(natives.methods.len()).expect("at most MAX_METHODS");
        // SAFETY: the env is valid for this call; the table's strings are static C strings, which RegisterNatives
        // only reads, and each function matches its signature (`Native::new`'s contract).
        unsafe {
            let functions = &(**self.0).v1_1;
            let class = (functions.FindClass)(self.0, natives.class.as_ptr());
            !class.is_null() && (functions.RegisterNatives)(self.0, class, table.as_ptr(), count) == JNI_OK
        }
    }
}

/// One native method: its Java name and signature, and the function, whose parameters must match the signature.
pub struct Native {
    name: &'static CStr,
    signature: &'static CStr,
    function: *const c_void,
}

impl Native {
    /// # Safety
    ///
    /// `function` is an `extern "system"` function taking an [`Env`], the class, then the parameters `signature`
    /// names, and returning what it names.
    pub const unsafe fn new(name: &'static CStr, signature: &'static CStr, function: *const c_void) -> Self {
        Self { name, signature, function }
    }
}

/// A class's natives, registered by `JNI_OnLoad`.
pub struct Natives {
    pub class: &'static CStr,
    pub methods: &'static [Native],
}

#[unsafe(no_mangle)]
#[allow(non_snake_case, reason = "the name the JVM looks up")]
pub extern "system" fn JNI_OnLoad(vm: *mut JavaVM, _reserved: *mut c_void) -> jint {
    let mut env: *mut c_void = core::ptr::null_mut();
    // SAFETY: the JVM passes itself, valid for the call; GetEnv writes the calling thread's env.
    if unsafe { ((**vm).v1_2.GetEnv)(vm, &raw mut env, JNI_VERSION_1_6) } != JNI_OK {
        return JNI_ERR;
    }
    let env = Env(env.cast());
    if crate::NATIVES.iter().all(|natives| env.register(natives)) { JNI_VERSION_1_6 } else { JNI_ERR }
}

/// A value shared between threads, one at a time, under a pthread mutex; usable in a `static`.
pub struct Locked<T> {
    mutex: UnsafeCell<libc::pthread_mutex_t>,
    value: UnsafeCell<T>,
}

// SAFETY: the value is reached only through `with`, which holds the mutex for the whole access.
unsafe impl<T: Send> Sync for Locked<T> {}

impl<T> Locked<T> {
    pub const fn new(value: T) -> Self {
        Self { mutex: UnsafeCell::new(libc::PTHREAD_MUTEX_INITIALIZER), value: UnsafeCell::new(value) }
    }

    pub fn with<R>(&'static self, f: impl FnOnce(&mut T) -> R) -> R {
        // SAFETY: the mutex is initialised and never moved, since `self` is a static.
        assert_eq!(unsafe { libc::pthread_mutex_lock(self.mutex.get()) }, 0, "pthread_mutex_lock");
        // SAFETY: the mutex is held, so this is the only reference to the value until it is unlocked.
        let result = f(unsafe { &mut *self.value.get() });
        // SAFETY: this thread holds the mutex.
        unsafe { libc::pthread_mutex_unlock(self.mutex.get()) };
        result
    }
}

/// An open file, closed when dropped.
pub struct Fd(c_int);

impl Drop for Fd {
    fn drop(&mut self) {
        // SAFETY: this value owns the descriptor, so nothing else closes or uses it.
        unsafe { libc::close(self.0) };
    }
}

impl Fd {
    pub const fn raw(&self) -> c_int {
        self.0
    }

    /// Hands the descriptor to whoever closes it next, such as Java.
    pub const fn into_raw(self) -> c_int {
        let fd = self.0;
        core::mem::forget(self);
        fd
    }

    /// A copy that closes itself on `exec`.
    pub fn duplicate(&self) -> Result<Self, Errno> {
        // SAFETY: fcntl with F_DUPFD_CLOEXEC has no memory preconditions.
        let fd = unsafe { libc::fcntl(self.0, libc::F_DUPFD_CLOEXEC, 0) };
        if fd < 0 { Err(errno()) } else { Ok(Self(fd)) }
    }
}

/// A pseudo-terminal's controller, and the path of its terminal, which the shell opens.
pub struct PseudoTerminal {
    pub controller: Fd,
    path: [u8; PTY_PATH_MAX],
}

impl PseudoTerminal {
    pub fn path(&self) -> &CStr {
        CStr::from_bytes_until_nul(&self.path).expect("ptsname_r ends the path with a NUL")
    }
}

pub fn open_pseudo_terminal() -> Result<PseudoTerminal, Errno> {
    // SAFETY: posix_openpt has no memory preconditions.
    let fd = unsafe { libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) };
    if fd < 0 {
        return Err(errno());
    }
    let mut terminal = PseudoTerminal { controller: Fd(fd), path: [0; PTY_PATH_MAX] };
    // SAFETY: the descriptor is open; ptsname_r writes at most `path.len()` bytes, its NUL included, into `path`.
    unsafe {
        check(libc::grantpt(fd))?;
        check(libc::unlockpt(fd))?;
        check(libc::ptsname_r(fd, terminal.path.as_mut_ptr().cast(), terminal.path.len()))?;
    }
    Ok(terminal)
}

/// A pipe whose ends close themselves on `exec`: the read end, then the write end.
pub fn pipe() -> Result<(Fd, Fd), Errno> {
    let mut fds = [0; 2];
    // SAFETY: `fds` has room for the two descriptors.
    check(unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) })?;
    Ok((Fd(fds[0]), Fd(fds[1])))
}

/// One process: never 0 or negative, which `kill` and `waitpid` read as a whole group of processes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Pid(i32);

impl Pid {
    /// A pid Java passed back; none when it cannot be one process.
    pub const fn of(pid: i32) -> Option<Self> {
        if pid > 0 { Some(Self(pid)) } else { None }
    }

    pub const fn raw(self) -> i32 {
        self.0
    }
}

pub enum Forked {
    Child,
    Parent(Pid),
}

/// Whether this process is a child [`fork`] made, which may not log, even from a panic.
static IN_CHILD: AtomicBool = AtomicBool::new(false);

pub fn in_child() -> bool {
    IN_CHILD.load(Ordering::Relaxed)
}

/// Forks; the child may then make only async-signal-safe calls, since another thread may hold any lock at the fork.
pub fn fork() -> Result<Forked, Errno> {
    // SAFETY: the child calls only the functions below marked for it, which are async-signal-safe, then execs or exits.
    match unsafe { libc::fork() } {
        -1 => Err(errno()),
        0 => {
            IN_CHILD.store(true, Ordering::Relaxed);
            Ok(Forked::Child)
        }
        pid => Ok(Forked::Parent(Pid(pid))),
    }
}

/// In the child: no signal blocked, and SIGPIPE back to its default, as a shell expects.
pub fn reset_signals() {
    // SAFETY: sigset_t and sigaction are plain C structs; all-zero is a valid value of each for the calls to fill.
    unsafe {
        let mut none: libc::sigset_t = core::mem::zeroed();
        libc::sigemptyset(&raw mut none);
        libc::sigprocmask(libc::SIG_SETMASK, &raw const none, core::ptr::null_mut());
        let mut default: libc::sigaction = core::mem::zeroed();
        default.sa_sigaction = libc::SIG_DFL;
        libc::sigaction(libc::SIGPIPE, &raw const default, core::ptr::null_mut());
    }
}

/// In the child, after [`new_session`]: `path` as the session's controlling terminal, open on the returned descriptor.
pub fn take_terminal(path: &CStr) -> Result<Fd, Errno> {
    // SAFETY: `path` is a C string.
    let fd = unsafe { libc::open(path.as_ptr(), libc::O_RDWR) };
    if fd < 0 {
        return Err(errno());
    }
    // SAFETY: `fd` is open; TIOCSCTTY takes an int argument. A terminal that cannot become controlling still works.
    unsafe { libc::ioctl(fd, libc::TIOCSCTTY, 0) };
    Ok(Fd(fd))
}

/// In the child: a session of its own.
pub fn new_session() {
    // SAFETY: setsid has no preconditions.
    unsafe { libc::setsid() };
}

/// In the child: `fd` as standard stream `stream`.
pub fn dup_onto(fd: &Fd, stream: usize) -> Result<(), Errno> {
    let target = c_int::try_from(stream).expect("a standard stream");
    // SAFETY: dup2 has no memory preconditions.
    if unsafe { libc::dup2(fd.0, target) } < 0 { Err(errno()) } else { Ok(()) }
}

/// In the child: closes `fd` unless it is one of the standard streams, which the shell keeps.
pub fn close_unless_standard(fd: Fd) {
    if fd.0 > libc::STDERR_FILENO {
        drop(fd);
    } else {
        core::mem::forget(fd);
    }
}

/// In the child: the working directory, when it can be entered; the shell starts where it is otherwise.
pub fn enter(directory: &CStr) {
    // SAFETY: `directory` is a C string.
    unsafe { libc::chdir(directory.as_ptr()) };
}

/// In the child: replaces this process with `shell`, passing `arguments` after its name, with `environment` or this
/// process's own. Returns only when it cannot.
pub fn execve(shell: &CStr, arguments: Strings<'_>, environment: Option<Strings<'_>>) -> Errno {
    unsafe extern "C" {
        // Mutable: setenv replaces it.
        static mut environ: *const *const c_char;
    }
    assert!(arguments.len() <= MAX_STRINGS && environment.is_none_or(|strings| strings.len() <= MAX_STRINGS));
    #[expect(clippy::large_stack_arrays, reason = "the child may not allocate, and execs at once; a stack holds it")]
    let mut argument_list = [core::ptr::null(); MAX_STRINGS + 2];
    argument_list[0] = shell.as_ptr();
    for (slot, argument) in argument_list[1..].iter_mut().zip(arguments.iter()) {
        *slot = argument.as_ptr();
    }
    #[expect(clippy::large_stack_arrays, reason = "the child may not allocate, and execs at once; a stack holds it")]
    let mut variable_list = [core::ptr::null(); MAX_STRINGS + 1];
    // SAFETY: the C runtime's environment, which only this thread of the child reads.
    let own = unsafe { environ };
    let variables = environment.map_or(own, |strings| {
        for (slot, variable) in variable_list.iter_mut().zip(strings.iter()) {
            *slot = variable.as_ptr();
        }
        variable_list.as_ptr()
    });
    // SAFETY: both lists are C strings that outlive the call, each followed by the null that ends it.
    unsafe { libc::execve(shell.as_ptr(), argument_list.as_ptr(), variables) };
    errno()
}

/// In the child: ends it without the parent's exit handlers.
pub fn exit_child(code: i32) -> ! {
    // SAFETY: _exit has no preconditions.
    unsafe { libc::_exit(code) }
}

/// Kills `pid` and waits for it, so its pid is never anyone else's while it is known here.
pub fn kill_and_reap(pid: Pid) {
    // SAFETY: kill has no memory preconditions.
    unsafe { libc::kill(pid.0, libc::SIGKILL) };
    reap(pid);
}

pub fn reap(pid: Pid) {
    // SAFETY: waitpid may be passed a null status.
    while unsafe { libc::waitpid(pid.0, core::ptr::null_mut(), 0) } < 0 && errno() == Errno(libc::EINTR) {}
}

/// Waits for `pid` to exit, without reaping it.
pub fn await_exit(pid: Pid) -> Result<Ended, Errno> {
    // SAFETY: an all-zero siginfo_t is a valid value for waitid to overwrite.
    let mut info: libc::siginfo_t = unsafe { core::mem::zeroed() };
    let id = libc::id_t::try_from(pid.0).map_err(|_| Errno(libc::EINVAL))?;
    loop {
        // SAFETY: `info` is a siginfo_t the call may write.
        if unsafe { libc::waitid(libc::P_PID, id, &raw mut info, libc::WEXITED | libc::WNOWAIT) } == 0 {
            break;
        }
        let error = errno();
        if error != Errno(libc::EINTR) {
            return Err(error);
        }
    }
    // SAFETY: waitid filled `info` for an exited child, so its status field is the one in use.
    let status = unsafe { info.si_status() };
    Ok(if info.si_code == libc::CLD_EXITED { Ended::Exited(status) } else { Ended::Signalled(status) })
}

pub fn set_window(terminal: c_int, window: Window) -> Result<(), Errno> {
    let size = libc::winsize {
        ws_row: window.rows,
        ws_col: window.columns,
        ws_xpixel: window.x_pixels,
        ws_ypixel: window.y_pixels,
    };
    // SAFETY: TIOCSWINSZ reads one winsize, which outlives the call.
    check(unsafe { libc::ioctl(terminal, libc::TIOCSWINSZ, &raw const size) })
}

pub fn window(terminal: c_int) -> Result<Window, Errno> {
    let mut size = libc::winsize { ws_row: 0, ws_col: 0, ws_xpixel: 0, ws_ypixel: 0 };
    // SAFETY: TIOCGWINSZ writes one winsize, which outlives the call.
    check(unsafe { libc::ioctl(terminal, libc::TIOCGWINSZ, &raw mut size) })?;
    Ok(Window { rows: size.ws_row, columns: size.ws_col, x_pixels: size.ws_xpixel, y_pixels: size.ws_ypixel })
}

/// A terminal's settings.
#[derive(Clone, Copy)]
pub struct Settings(libc::termios);

impl Settings {
    pub fn of(terminal: c_int) -> Result<Self, Errno> {
        // SAFETY: an all-zero termios is a valid value for tcgetattr to overwrite.
        let mut settings: libc::termios = unsafe { core::mem::zeroed() };
        // SAFETY: `settings` is a termios the call may write.
        check(unsafe { libc::tcgetattr(terminal, &raw mut settings) })?;
        Ok(Self(settings))
    }

    #[must_use]
    pub fn raw(self) -> Self {
        let mut settings = self.0;
        // SAFETY: `settings` is a termios the call rewrites in place.
        unsafe { libc::cfmakeraw(&raw mut settings) };
        Self(settings)
    }

    pub fn apply(&self, terminal: c_int) -> Result<(), Errno> {
        // SAFETY: the call reads one termios, which outlives it.
        check(unsafe { libc::tcsetattr(terminal, libc::TCSANOW, &raw const self.0) })
    }
}

/// The window changes pipe's ends, for the process's life once set: SIGWINCH's handler writes a byte to the second,
/// and [`await_window_change`] reads the first. Both are set before the handler is installed.
static WINDOW_CHANGES: [AtomicI32; 2] = [AtomicI32::new(-1), AtomicI32::new(-1)];

extern "C" fn on_window_change(_signal: c_int) {
    let saved = errno();
    let byte = 0_u8;
    // SAFETY: write is async-signal-safe; a full pipe already says the size changed, so a failed write loses nothing.
    unsafe {
        libc::write(WINDOW_CHANGES[1].load(Ordering::Relaxed), (&raw const byte).cast(), 1);
        *libc::__errno() = saved.0;
    }
}

/// Starts writing to the window changes pipe on every SIGWINCH.
pub fn watch_window_changes() -> Result<(), Errno> {
    let (read, write) = pipe()?;
    // SAFETY: fcntl with F_SETFL has no memory preconditions.
    check(unsafe { libc::fcntl(write.0, libc::F_SETFL, libc::O_NONBLOCK) })?;
    WINDOW_CHANGES[0].store(read.into_raw(), Ordering::Relaxed);
    WINDOW_CHANGES[1].store(write.into_raw(), Ordering::Relaxed);
    // SAFETY: sigaction is a plain C struct, all-zero a valid value; the handler only makes async-signal-safe calls.
    unsafe {
        let mut action: libc::sigaction = core::mem::zeroed();
        action.sa_sigaction = on_window_change as extern "C" fn(c_int) as libc::sighandler_t;
        action.sa_flags = libc::SA_RESTART;
        libc::sigemptyset(&raw mut action.sa_mask);
        check(libc::sigaction(libc::SIGWINCH, &raw const action, core::ptr::null_mut()))
    }
}

/// Blocks until the window size has changed at least once since the last call.
pub fn await_window_change() -> Result<(), Errno> {
    let mut changes = [0_u8; CHANGES_BATCH];
    loop {
        // SAFETY: the call writes at most `changes.len()` bytes into `changes`.
        let read = unsafe {
            libc::read(WINDOW_CHANGES[0].load(Ordering::Relaxed), changes.as_mut_ptr().cast(), changes.len())
        };
        if read >= 0 {
            return Ok(());
        }
        let error = errno();
        if error != Errno(libc::EINTR) {
            return Err(error);
        }
    }
}

pub fn abort() -> ! {
    // SAFETY: abort has no preconditions.
    unsafe { libc::abort() }
}
