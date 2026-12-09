//! kish's record, `kish`: one for each failure Java is not told of, and one for a panic. They go to logcat only,
//! since neither process kish runs in has a spool of kish's own.

use core::fmt::{self, Display};

use log::{Errno, Event, Fields, Level};

/// A failure Java is not told of, named after what it left undone.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Unreported {
    WindowSizeNotSet,
    WindowSizeNotRead,
    TerminalNotRestored,
}

impl Unreported {
    /// Its name in the record's `what`, and the call whose failure it is.
    const fn names(self) -> (&'static str, &'static str) {
        match self {
            Self::WindowSizeNotSet => ("window_size_not_set", "TIOCSWINSZ"),
            Self::WindowSizeNotRead => ("window_size_not_read", "TIOCGWINSZ"),
            Self::TerminalNotRestored => ("terminal_not_restored", "tcsetattr"),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct PanicAt<'a> {
    pub file: &'a str,
    pub line: u32,
}

#[derive(Clone, Copy, Debug)]
pub enum KishEvent<'a> {
    Failed(Unreported, Errno),
    /// Where the panic was, when core says.
    Panicked(Option<PanicAt<'a>>),
}

/// The record's `error`: the failing call and its errno's name, or the panic's place.
struct Error<'a>(KishEvent<'a>);

impl Display for Error<'_> {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.0 {
            KishEvent::Failed(what, errno) => write!(f, "{}: {errno}", what.names().1),
            KishEvent::Panicked(Some(PanicAt { file, line })) => write!(f, "panic: {file}:{line}"),
            KishEvent::Panicked(None) => f.write_str("panic"),
        }
    }
}

impl Event for KishEvent<'_> {
    const NAME: &'static str = "kish";

    fn level(&self) -> Level {
        Level::Error
    }

    fn fields(&self, out: &mut Fields) {
        out.word(
            "what",
            match self {
                Self::Failed(what, _) => what.names().0,
                Self::Panicked(_) => "panicked",
            },
        );
        out.display("error", Some(&Error(*self)));
    }
}

/// Writes the record to logcat.
#[cfg(target_os = "android")]
pub fn report(event: &KishEvent<'_>) {
    use log::{Logger, Process};
    Logger::logcat_only(Process::Kish, None).write(Logger::begin(), event);
}

#[cfg(test)]
mod tests {
    use log::{ElapsedMs, Environment, Process, Prop, RecordId, Stamp, WallMs, render};
    use serde_json::{Map, Value};

    use super::*;

    fn environment() -> Environment {
        Environment {
            process: Process::Kish,
            pid: 4242,
            app: None,
            api_level: Some(36),
            abi: Prop::new(b"arm64-v8a"),
            device: Prop::new(b"Test Phone"),
            build_fingerprint: Prop::new(b"test/fp"),
        }
    }

    fn line(id: u64, event: &KishEvent<'_>) -> String {
        let stamp = Stamp {
            id: RecordId::from_random(id),
            parent: None,
            time: WallMs(1_800_000_000_000),
            uptime: ElapsedMs(9_000),
            duration_ms: Some(0),
            user_unlocked: Some(true),
        };
        String::from_utf8(render(&environment(), &stamp, event).body().to_vec()).expect("UTF-8")
    }

    fn fields(event: &KishEvent<'_>) -> Map<String, Value> {
        serde_json::from_str(&line(1, event)).expect("a JSON object")
    }

    #[test]
    fn a_failure_names_what_it_left_undone_and_why() {
        let record = fields(&KishEvent::Failed(Unreported::WindowSizeNotSet, Errno(9)));
        assert_eq!(record["event"], "kish");
        assert_eq!(record["level"], "error");
        assert_eq!(record["process"], "kish");
        assert_eq!(record["what"], "window_size_not_set");
        assert_eq!(record["error"], "TIOCSWINSZ: EBADF");
        assert_eq!(fields(&KishEvent::Failed(Unreported::TerminalNotRestored, Errno(5)))["error"], "tcsetattr: EIO");
    }

    #[test]
    fn a_panic_names_its_place() {
        let at = PanicAt { file: "kish/src/host.rs", line: 7 };
        let record = fields(&KishEvent::Panicked(Some(at)));
        assert_eq!(record["what"], "panicked");
        assert_eq!(record["error"], "panic: kish/src/host.rs:7");
        assert_eq!(fields(&KishEvent::Panicked(None))["error"], "panic");
    }

    /// kirizuku checks these lines against its schema file and reads them back as its `KishEvent`s (its
    /// `KishRecordsTest`). `KIRIZUKU_WRITE_KISH_SAMPLE=1` writes them.
    #[test]
    fn kirizukus_tests_read_what_kish_writes() {
        let sample = concat!(env!("CARGO_MANIFEST_DIR"), "/kish-records.jsonl");
        let text: String = [
            line(51, &KishEvent::Failed(Unreported::WindowSizeNotSet, Errno(9))),
            line(52, &KishEvent::Failed(Unreported::WindowSizeNotRead, Errno(25))),
            line(53, &KishEvent::Failed(Unreported::TerminalNotRestored, Errno(5))),
            line(54, &KishEvent::Panicked(Some(PanicAt { file: "kish/src/host.rs", line: 7 }))),
            line(55, &KishEvent::Panicked(None)),
        ]
        .map(|line| line + "\n")
        .concat();
        if std::env::var("KIRIZUKU_WRITE_KISH_SAMPLE").as_deref() == Ok("1") {
            std::fs::write(sample, &text).expect("the sample written");
        }
        assert_eq!(std::fs::read_to_string(sample).expect("the sample; write it (see above)"), text);
    }
}
