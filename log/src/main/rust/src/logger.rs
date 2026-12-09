use core::ffi::CStr;

use crate::json::{Mirror, Record};
use crate::record::{AppVersion, ElapsedMs, Environment, Errno, Event, Process, RecordId, Stamp, WallMs, render};
use crate::spool::{Bounds, Plan, plan, whole_lines};
use crate::sys;

/// The most a spool may hold, which bounds the buffer it is read into.
const SPOOL_READ_MAX: usize = 64 * 1024;

/// A process's spool file and its bounds. `next` is the temporary file a rewrite renames over it.
pub struct Spool {
    pub path: &'static CStr,
    pub next: &'static CStr,
    pub bounds: Bounds,
}

/// A process's one logger: it reads the shared fields once and fills them into every record.
pub struct Logger {
    environment: Environment,
    spool: Option<Spool>,
}

/// A unit of work that has begun; [`Logger::write`] ends it, once.
pub struct Unit {
    id: RecordId,
    begun: ElapsedMs,
}

impl Logger {
    /// A logger that spools every record and mirrors it to logcat.
    #[must_use]
    pub fn new(process: Process, app: Option<AppVersion>, spool: Spool) -> Self {
        assert!(spool.bounds.max_bytes <= SPOOL_READ_MAX, "a spool fits its read buffer");
        Self::with(process, app, Some(spool))
    }

    /// A logger for a library loaded into a process whose spool, if it has one, is not its own: it only mirrors.
    #[must_use]
    pub fn logcat_only(process: Process, app: Option<AppVersion>) -> Self {
        Self::with(process, app, None)
    }

    fn with(process: Process, app: Option<AppVersion>, spool: Option<Spool>) -> Self {
        let environment = Environment {
            process,
            pid: sys::pid(),
            app,
            api_level: sys::prop(c"ro.build.version.sdk").and_then(|level| level.number()),
            abi: sys::prop(c"ro.product.cpu.abi"),
            device: sys::prop(c"ro.product.model"),
            build_fingerprint: sys::prop(c"ro.build.fingerprint"),
        };
        Self { environment, spool }
    }

    #[must_use]
    pub const fn environment(&self) -> &Environment {
        &self.environment
    }

    #[must_use]
    pub fn begin() -> Unit {
        Unit { id: RecordId::from_random(sys::random()), begun: sys::elapsed() }
    }

    /// Writes the unit's record: to logcat, and to the spool, if there is one, with whether logcat has it for good.
    /// Nothing is told when the spool cannot be written, since telling would be another record.
    #[expect(clippy::needless_pass_by_value, reason = "ending a unit takes it, so its record is written once")]
    pub fn write<E: Event>(&self, unit: Unit, event: &E) {
        let Unit { id, begun } = unit;
        let uptime = sys::elapsed();
        let unlocked = user_unlocked();
        let stamp = Stamp {
            id,
            parent: None,
            time: sys::wall(),
            uptime,
            duration_ms: Some(uptime.0.saturating_sub(begun.0)),
            user_unlocked: unlocked,
        };
        let record = render(&self.environment, &stamp, event);
        // Before the unlock logcat takes the line but may not keep it, so kirizuku mirrors it again when it collects.
        let logged = sys::logcat(event.level(), record.as_cstr());
        if let Some(spool) = &self.spool {
            let mirror = if logged && unlocked == Some(true) { Mirror::Done } else { Mirror::Pending };
            let _ = append(spool, &record, mirror, stamp.time);
        }
    }
}

fn append(spool: &Spool, record: &Record, mirror: Mirror, now: WallMs) -> Result<(), Errno> {
    #[expect(clippy::large_stack_arrays, reason = "no heap; a short-lived process's stack holds it with room")]
    let mut buf = [0_u8; SPOOL_READ_MAX];
    let existing = match sys::open_read(spool.path) {
        Ok(file) => {
            let (tail, partial) = file.read_tail(&mut buf[..spool.bounds.max_bytes])?;
            if partial { whole_lines(tail) } else { tail }
        }
        Err(Errno(libc::ENOENT)) => &[],
        Err(error) => return Err(error),
    };
    let line = record.spool_line(mirror);
    match plan(existing, record.spool_len(mirror), now, spool.bounds) {
        Plan::Append => sys::open_append(spool.path)?.write_all(&line),
        Plan::Rewrite(kept) => {
            let next = sys::create(spool.next)?;
            for old in kept {
                next.write_all(&[old])?;
            }
            next.write_all(&line)?;
            drop(next);
            sys::rename(spool.next, spool.path)
        }
    }
}

/// Whether user 0's credential-encrypted storage is unlocked; unknown when the property cannot be read.
fn user_unlocked() -> Option<bool> {
    sys::prop(c"sys.user.0.ce_available").map(|value| value.as_bytes() == b"true")
}
