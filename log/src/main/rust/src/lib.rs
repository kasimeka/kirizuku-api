//! kirizuku's log for its native code: one record per unit of work, in the schema the app's log uses (kirizuku's
//! docs/log-schema.json), written to a bounded spool and mirrored to logcat, or only mirrored where a process has no
//! spool. No heap: every record is built in a fixed buffer.
#![cfg_attr(not(test), no_std)]
#![cfg_attr(
    not(target_os = "android"),
    allow(dead_code, reason = "the host builds only the core, for its tests, without the logger that uses the spool")
)]

mod json;
#[cfg(target_os = "android")]
mod logger;
mod record;
mod spool;
#[cfg(target_os = "android")]
mod sys;

pub use json::{Fields, Mirror, RECORD_MAX, Record};
#[cfg(target_os = "android")]
pub use logger::{Logger, Spool, Unit};
pub use record::{
    AppVersion, ElapsedMs, Environment, Errno, Event, Level, PROP_VALUE_MAX, Process, Prop, RecordId, SCHEMA_VERSION,
    Stamp, WallMs, render,
};
pub use spool::Bounds;
