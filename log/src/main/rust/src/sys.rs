//! The log's system calls: properties, clocks, randomness, logcat and the spool's file.
#![allow(unsafe_code, reason = "this module is the crate's only boundary with bionic and liblog")]

use core::ffi::{CStr, c_char, c_int};

use crate::record::{ElapsedMs, Errno, Level, PROP_VALUE_MAX, Prop, WallMs};

#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

/// liblog's priorities (`android/log.h`).
const ANDROID_LOG_INFO: c_int = 4;
const ANDROID_LOG_ERROR: c_int = 6;

fn errno() -> Errno {
    // SAFETY: bionic's errno location is valid for the calling thread for its whole life.
    Errno(unsafe { *libc::__errno() })
}

pub fn prop(name: &CStr) -> Option<Prop> {
    let mut value = [0_u8; PROP_VALUE_MAX];
    // SAFETY: bionic writes at most PROP_VALUE_MAX bytes, NUL included, which is `value`'s size.
    let len = unsafe { libc::__system_property_get(name.as_ptr(), value.as_mut_ptr().cast()) };
    let len = usize::try_from(len).ok()?;
    Prop::new(&value[..len.min(PROP_VALUE_MAX - 1)])
}

fn clock_ms(clock: libc::clockid_t) -> u64 {
    let mut now = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: `now` is a timespec the call may write; both clocks used here exist on every Android kernel.
    let result = unsafe { libc::clock_gettime(clock, &raw mut now) };
    assert_eq!(result, 0, "clock_gettime");
    let seconds = u64::try_from(now.tv_sec).unwrap_or(0);
    let nanos = u64::try_from(now.tv_nsec).unwrap_or(0);
    seconds * 1000 + nanos / 1_000_000
}

pub fn wall() -> WallMs {
    WallMs(clock_ms(libc::CLOCK_REALTIME))
}

pub fn elapsed() -> ElapsedMs {
    ElapsedMs(clock_ms(libc::CLOCK_BOOTTIME))
}

pub fn random() -> u64 {
    let mut bytes = [0_u8; 8];
    // arc4random_buf rather than getrandom, which bionic has only from API 28: kish runs on API 24.
    // SAFETY: the call writes exactly `bytes.len()` bytes into `bytes`.
    unsafe { libc::arc4random_buf(bytes.as_mut_ptr().cast(), bytes.len()) };
    u64::from_ne_bytes(bytes)
}

pub fn pid() -> u32 {
    // SAFETY: getpid has no preconditions.
    let pid = unsafe { libc::getpid() };
    u32::try_from(pid).expect("a pid is positive")
}

/// Whether logcat took the line.
pub fn logcat(level: Level, text: &CStr) -> bool {
    let priority = match level {
        Level::Info => ANDROID_LOG_INFO,
        Level::Error => ANDROID_LOG_ERROR,
    };
    // SAFETY: the tag and the text are C strings that outlive the call.
    unsafe { __android_log_write(priority, c"kirizuku".as_ptr(), text.as_ptr()) > 0 }
}

/// An open file, closed when dropped.
pub struct Fd(c_int);

impl Drop for Fd {
    fn drop(&mut self) {
        // SAFETY: this value owns the descriptor, so nothing else closes or uses it.
        unsafe { libc::close(self.0) };
    }
}

fn open(path: &CStr, flags: c_int) -> Result<Fd, Errno> {
    // Every process of the shell's can put a pipe there, which would be waited for without O_NONBLOCK.
    let flags = flags | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK;
    // SAFETY: `path` is a C string; the mode is read only with O_CREAT and is the owner's alone.
    let fd = unsafe { libc::open(path.as_ptr(), flags, 0o600) };
    if fd < 0 { Err(errno()) } else { Ok(Fd(fd)) }
}

pub fn open_read(path: &CStr) -> Result<Fd, Errno> {
    open(path, libc::O_RDONLY)
}

pub fn open_append(path: &CStr) -> Result<Fd, Errno> {
    open(path, libc::O_WRONLY | libc::O_CREAT | libc::O_APPEND)
}

pub fn create(path: &CStr) -> Result<Fd, Errno> {
    open(path, libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC)
}

pub fn rename(from: &CStr, to: &CStr) -> Result<(), Errno> {
    // SAFETY: both are C strings.
    if unsafe { libc::rename(from.as_ptr(), to.as_ptr()) } == 0 { Ok(()) } else { Err(errno()) }
}

impl Fd {
    /// The file's last `buf.len()` bytes at most, and whether that left out its start.
    pub fn read_tail<'a>(&self, buf: &'a mut [u8]) -> Result<(&'a [u8], bool), Errno> {
        // SAFETY: an all-zero stat is a valid value for fstat to overwrite.
        let mut stat: libc::stat = unsafe { core::mem::zeroed() };
        // SAFETY: `stat` is a stat the call may write, and the descriptor is open.
        if unsafe { libc::fstat(self.0, &raw mut stat) } != 0 {
            return Err(errno());
        }
        let size = usize::try_from(stat.st_size).unwrap_or(0);
        let skip = size.saturating_sub(buf.len());
        let mut filled = 0;
        while filled < buf.len() {
            let at = libc::off64_t::try_from(skip + filled).expect("a spool's offset fits off64_t");
            // SAFETY: the call writes at most `buf.len() - filled` bytes, all inside `buf`.
            let read = unsafe { libc::pread64(self.0, buf[filled..].as_mut_ptr().cast(), buf.len() - filled, at) };
            match read {
                0 => break,
                n if n < 0 => return Err(errno()),
                n => filled += n.unsigned_abs(),
            }
        }
        Ok((&buf[..filled], skip > 0))
    }

    /// Writes every part, in order; one `writev` when it takes them all, so an append lands whole.
    pub fn write_all(&self, parts: &[&[u8]]) -> Result<(), Errno> {
        const MAX_PARTS: usize = 4;
        assert!(parts.len() <= MAX_PARTS);
        let mut iov = [libc::iovec { iov_base: core::ptr::null_mut(), iov_len: 0 }; MAX_PARTS];
        for (slot, part) in iov.iter_mut().zip(parts) {
            *slot = libc::iovec { iov_base: part.as_ptr().cast_mut().cast(), iov_len: part.len() };
        }
        let count = c_int::try_from(parts.len()).expect("at most MAX_PARTS");
        // SAFETY: each iovec points into a part borrowed for the call; writev only reads them.
        let written = unsafe { libc::writev(self.0, iov.as_ptr(), count) };
        let mut skip = usize::try_from(written).map_err(|_| errno())?;
        for part in parts {
            let rest = part.get(skip..).unwrap_or_default();
            skip = skip.saturating_sub(part.len());
            self.write_rest(rest)?;
        }
        Ok(())
    }

    fn write_rest(&self, mut bytes: &[u8]) -> Result<(), Errno> {
        while !bytes.is_empty() {
            // SAFETY: the call reads at most `bytes.len()` bytes from `bytes`.
            let written = unsafe { libc::write(self.0, bytes.as_ptr().cast(), bytes.len()) };
            let written = usize::try_from(written).map_err(|_| errno())?;
            bytes = &bytes[written..];
        }
        Ok(())
    }
}
