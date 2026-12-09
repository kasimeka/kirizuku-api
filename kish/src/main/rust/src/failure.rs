//! Why a native failed, and the `IllegalStateException` message Java gets for it.

use core::ffi::CStr;

use log::Errno;

/// Why `spawn` refused the client's command, with no system call to blame.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    TooManyBytes,
    MalformedArguments,
    MalformedEnvironment,
    MalformedDirectory,
}

/// A system call that failed where Java is told, by what the exception names.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Call {
    OpenPseudoTerminal,
    CopyTerminal,
    MakePipe,
    Fork,
    Waitid,
    WatchWindowChanges,
    ReadWindowChanges,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure {
    Refused(Refusal),
    Failed(Call, Errno),
}

impl From<Refusal> for Failure {
    fn from(refusal: Refusal) -> Self {
        Self::Refused(refusal)
    }
}

impl Failure {
    /// The message's start, worded as Java has always read it.
    pub const fn what(self) -> &'static str {
        match self {
            Self::Refused(Refusal::TooManyBytes) => "too many bytes of arguments or environment",
            Self::Refused(Refusal::MalformedArguments) => "malformed arguments",
            Self::Refused(Refusal::MalformedEnvironment) => "malformed environment",
            Self::Refused(Refusal::MalformedDirectory) => "malformed directory",
            Self::Failed(Call::OpenPseudoTerminal, _) => "unable to open a pseudo-terminal",
            Self::Failed(Call::CopyTerminal, _) => "unable to copy the terminal",
            Self::Failed(Call::MakePipe, _) => "unable to make a pipe",
            Self::Failed(Call::Fork, _) => "unable to fork",
            Self::Failed(Call::Waitid, _) => "waitid",
            Self::Failed(Call::WatchWindowChanges, _) => "unable to watch the window size",
            Self::Failed(Call::ReadWindowChanges, _) => "reading window changes",
        }
    }

    /// The errno whose description follows the message's start; none for a refusal, or an errno of 0.
    pub const fn errno(self) -> Option<Errno> {
        match self {
            Self::Refused(_) | Self::Failed(_, Errno(0)) => None,
            Self::Failed(_, errno) => Some(errno),
        }
    }
}

/// The longest message, its NUL included; a longer one is cut short.
pub const MESSAGE_MAX: usize = 256;

/// An exception's message: a C string in a fixed buffer.
pub struct Message {
    buf: [u8; MESSAGE_MAX],
    len: usize,
}

impl Message {
    /// `what`, then `": "` and errno's `description` when there is one, cut at [`MESSAGE_MAX`] - 1 bytes.
    pub fn new(what: &str, description: Option<&[u8]>) -> Self {
        let mut message = Self { buf: [0; MESSAGE_MAX], len: 0 };
        message.append(what.as_bytes());
        if let Some(description) = description {
            message.append(b": ");
            message.append(description);
        }
        message
    }

    fn append(&mut self, part: &[u8]) {
        let part = part.split(|&byte| byte == 0).next().unwrap_or_default();
        let room = MESSAGE_MAX - 1 - self.len;
        let taken = part.len().min(room);
        self.buf[self.len..self.len + taken].copy_from_slice(&part[..taken]);
        self.len += taken;
    }

    pub fn as_cstr(&self) -> &CStr {
        // append lets no NUL in and stops one byte short of the end, which stays NUL.
        CStr::from_bytes_with_nul(&self.buf[..=self.len]).expect("one NUL, at the end")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn message(failure: Failure, description: &[u8]) -> String {
        let description = failure.errno().map(|_| description);
        Message::new(failure.what(), description).as_cstr().to_str().expect("ASCII").to_owned()
    }

    #[test]
    fn refusals_have_no_errno() {
        assert_eq!(message(Refusal::TooManyBytes.into(), b"x"), "too many bytes of arguments or environment");
        assert_eq!(message(Refusal::MalformedArguments.into(), b"x"), "malformed arguments");
        assert_eq!(message(Refusal::MalformedEnvironment.into(), b"x"), "malformed environment");
        assert_eq!(message(Refusal::MalformedDirectory.into(), b"x"), "malformed directory");
    }

    #[test]
    fn failed_calls_end_with_errnos_description() {
        let cases = [
            (Call::OpenPseudoTerminal, "unable to open a pseudo-terminal"),
            (Call::CopyTerminal, "unable to copy the terminal"),
            (Call::MakePipe, "unable to make a pipe"),
            (Call::Fork, "unable to fork"),
            (Call::Waitid, "waitid"),
            (Call::WatchWindowChanges, "unable to watch the window size"),
            (Call::ReadWindowChanges, "reading window changes"),
        ];
        for (call, what) in cases {
            let failure = Failure::Failed(call, Errno(24));
            assert_eq!(message(failure, b"Too many open files"), format!("{what}: Too many open files"));
        }
    }

    #[test]
    fn an_errno_of_zero_adds_nothing() {
        assert_eq!(message(Failure::Failed(Call::Fork, Errno(0)), b"Success"), "unable to fork");
    }

    #[test]
    fn a_long_message_is_cut_to_fit_its_nul() {
        let long = [b'x'; MESSAGE_MAX * 2];
        let text = message(Failure::Failed(Call::Waitid, Errno(4)), &long);
        assert_eq!(text.len(), MESSAGE_MAX - 1);
        assert!(text.starts_with("waitid: xxx"));
    }

    #[test]
    fn a_nul_ends_a_part() {
        assert_eq!(Message::new("waitid", Some(b"Interrupted\0junk")).as_cstr(), c"waitid: Interrupted");
    }
}
