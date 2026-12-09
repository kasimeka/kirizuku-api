//! How the shell ended, as its exit code.

/// What the forked child exits with when it cannot become the shell, as a shell does for a command it cannot run.
pub const EXEC_FAILED: i32 = 127;

/// A shell killed by a signal exits with this plus the signal, as shells report it.
const SIGNAL_BASE: i32 = 128;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ended {
    Exited(i32),
    Signalled(i32),
}

impl Ended {
    pub const fn code(self) -> i32 {
        match self {
            Self::Exited(code) => code,
            Self::Signalled(signal) => SIGNAL_BASE + signal,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::Ended;

    #[test]
    fn exit_codes() {
        assert_eq!(Ended::Exited(0).code(), 0);
        assert_eq!(Ended::Exited(3).code(), 3);
        assert_eq!(Ended::Signalled(9).code(), 137);
        assert_eq!(Ended::Signalled(2).code(), 130);
    }
}
