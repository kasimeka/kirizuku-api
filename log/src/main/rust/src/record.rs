use core::fmt::{self, Display};

use crate::json::{Fields, Record};

/// The version of the shared schema (kirizuku's docs/log-schema.json) these records follow.
pub const SCHEMA_VERSION: u64 = 1;

/// One kind of record. A unit of work builds one value of its event as it goes and writes it once when it ends.
pub trait Event {
    /// The record's `event`, as the schema names it.
    const NAME: &'static str;

    fn level(&self) -> Level;

    /// The event's own fields, after the shared ones. Long text goes last, so a cut never costs a short field.
    fn fields(&self, out: &mut Fields);
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Level {
    Info,
    Error,
}

impl Level {
    const fn name(self) -> &'static str {
        match self {
            Self::Info => "info",
            Self::Error => "error",
        }
    }
}

/// Which part of kirizuku wrote a record.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Process {
    App,
    Starter,
    Kish,
}

impl Process {
    const fn name(self) -> &'static str {
        match self {
            Self::App => "app",
            Self::Starter => "starter",
            Self::Kish => "kish",
        }
    }
}

/// A record's id: random, and below 2^63 so kirizuku reads it as a positive `Long`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RecordId(u64);

impl RecordId {
    #[must_use]
    pub const fn from_random(bits: u64) -> Self {
        Self(bits & (i64::MAX as u64))
    }

    #[must_use]
    pub const fn value(self) -> u64 {
        self.0
    }
}

/// Wall-clock milliseconds since the epoch.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct WallMs(pub u64);

/// Milliseconds since boot, sleep included, as Android's `elapsedRealtime`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct ElapsedMs(pub u64);

/// The longest value a system property can have, its NUL included (bionic's `PROP_VALUE_MAX`).
pub const PROP_VALUE_MAX: usize = 92;

/// A system property's value: never empty, at most [`PROP_VALUE_MAX`] - 1 bytes.
#[derive(Clone, Copy)]
pub struct Prop {
    bytes: [u8; PROP_VALUE_MAX],
    len: usize,
}

impl Prop {
    #[must_use]
    pub fn new(value: &[u8]) -> Option<Self> {
        if value.is_empty() || value.len() >= PROP_VALUE_MAX {
            return None;
        }
        let mut bytes = [0; PROP_VALUE_MAX];
        bytes[..value.len()].copy_from_slice(value);
        Some(Self { bytes, len: value.len() })
    }

    #[must_use]
    pub fn as_bytes(&self) -> &[u8] {
        &self.bytes[..self.len]
    }

    /// A numeric property, such as the API level.
    #[must_use]
    pub fn number(&self) -> Option<u32> {
        core::str::from_utf8(self.as_bytes()).ok()?.trim().parse().ok()
    }
}

/// The installed kirizuku's version, which built this code.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AppVersion {
    pub name: &'static str,
    pub code: u64,
}

/// What a process knows about itself, read once.
pub struct Environment {
    pub process: Process,
    pub pid: u32,
    pub app: Option<AppVersion>,
    pub api_level: Option<u32>,
    pub abi: Option<Prop>,
    pub device: Option<Prop>,
    pub build_fingerprint: Option<Prop>,
}

/// A record's moment and links, as the logger saw them when it wrote it.
pub struct Stamp {
    pub id: RecordId,
    pub parent: Option<RecordId>,
    pub time: WallMs,
    pub uptime: ElapsedMs,
    pub duration_ms: Option<u64>,
    pub user_unlocked: Option<bool>,
}

/// A record as one JSON line: `event`, the shared fields in the schema's order, then the event's own.
pub fn render<E: Event>(environment: &Environment, stamp: &Stamp, event: &E) -> Record {
    let mut out = Fields::new();
    out.word("event", E::NAME);
    out.number("schema", SCHEMA_VERSION);
    out.number("id", stamp.id.value());
    out.number("parent_id", stamp.parent.map(RecordId::value));
    out.word("level", event.level().name());
    out.number("time_ms", stamp.time.0);
    out.number("uptime_ms", stamp.uptime.0);
    out.number("duration_ms", stamp.duration_ms);
    out.word("process", environment.process.name());
    out.number("pid", u64::from(environment.pid));
    out.text("app_version_name", environment.app.map(|app| app.name.as_bytes()));
    out.number("app_version_code", environment.app.map(|app| app.code));
    out.number("api_level", environment.api_level.map(u64::from));
    out.text("abi", environment.abi.as_ref().map(Prop::as_bytes));
    out.text("device", environment.device.as_ref().map(Prop::as_bytes));
    out.text("build_fingerprint", environment.build_fingerprint.as_ref().map(Prop::as_bytes));
    out.flag("user_unlocked", stamp.user_unlocked);
    assert!(!out.was_cut(), "the shared fields always fit");
    event.fields(&mut out);
    out.finish()
}

/// An `errno` value, named as `<errno.h>` names it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Errno(pub i32);

/// Linux's numbers, which every Android ABI shares; the ones a native call here can plausibly return.
const ERRNO_NAMES: [(i32, &str); 34] = [
    (1, "EPERM"),
    (2, "ENOENT"),
    (3, "ESRCH"),
    (4, "EINTR"),
    (5, "EIO"),
    (6, "ENXIO"),
    (7, "E2BIG"),
    (8, "ENOEXEC"),
    (9, "EBADF"),
    (10, "ECHILD"),
    (11, "EAGAIN"),
    (12, "ENOMEM"),
    (13, "EACCES"),
    (14, "EFAULT"),
    (16, "EBUSY"),
    (17, "EEXIST"),
    (18, "EXDEV"),
    (19, "ENODEV"),
    (20, "ENOTDIR"),
    (21, "EISDIR"),
    (22, "EINVAL"),
    (23, "ENFILE"),
    (24, "EMFILE"),
    (25, "ENOTTY"),
    (26, "ETXTBSY"),
    (27, "EFBIG"),
    (28, "ENOSPC"),
    (29, "ESPIPE"),
    (30, "EROFS"),
    (31, "EMLINK"),
    (32, "EPIPE"),
    (36, "ENAMETOOLONG"),
    (38, "ENOSYS"),
    (40, "ELOOP"),
];

impl Display for Errno {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match ERRNO_NAMES.iter().find(|(number, _)| *number == self.0) {
            Some((_, name)) => f.write_str(name),
            None => write!(f, "errno_{}", self.0),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    struct Sample;

    impl Event for Sample {
        const NAME: &'static str = "sample";

        fn level(&self) -> Level {
            Level::Error
        }

        fn fields(&self, out: &mut Fields) {
            out.word("what", "thing");
        }
    }

    #[test]
    fn shared_fields_come_first_and_absent_ones_are_left_out() {
        let environment = Environment {
            process: Process::Starter,
            pid: 4242,
            app: Some(AppVersion { name: "1.4.6", code: 1234 }),
            api_level: Some(36),
            abi: Prop::new(b"arm64-v8a"),
            device: Prop::new(b"Test Phone"),
            build_fingerprint: None,
        };
        let stamp = Stamp {
            id: RecordId::from_random(u64::MAX),
            parent: None,
            time: WallMs(1_800_000_000_000),
            uptime: ElapsedMs(5_000),
            duration_ms: Some(12),
            user_unlocked: Some(false),
        };
        let record = render(&environment, &stamp, &Sample);
        let text = core::str::from_utf8(record.body()).expect("UTF-8");
        assert!(text.starts_with(r#"{"event":"sample","schema":1,"id":9223372036854775807,"level":"error""#));
        let value: Value = serde_json::from_str(text).expect("valid JSON");
        assert_eq!(value["process"], "starter");
        assert_eq!(value["app_version_code"], 1234);
        assert_eq!(value["user_unlocked"], false);
        assert_eq!(value["what"], "thing");
        assert!(value.get("parent_id").is_none() && value.get("build_fingerprint").is_none());
    }

    #[test]
    fn errno_names() {
        let name = |errno| {
            let mut out = Fields::new();
            out.display("e", Some(&Errno(errno)));
            let record = out.finish();
            let value: Value = serde_json::from_slice(record.body()).expect("valid JSON");
            value["e"].as_str().expect("a string").to_owned()
        };
        assert_eq!(name(2), "ENOENT");
        assert_eq!(name(13), "EACCES");
        assert_eq!(name(36), "ENAMETOOLONG");
        assert_eq!(name(25), "ENOTTY");
        assert_eq!(name(999), "errno_999");
    }

    #[test]
    fn props_are_bounded_and_never_empty() {
        assert!(Prop::new(b"").is_none());
        assert!(Prop::new(&[b'a'; PROP_VALUE_MAX]).is_none());
        assert_eq!(Prop::new(b" 36").and_then(|p| p.number()), Some(36));
    }
}
