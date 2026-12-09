//! Where each of the shell's standard streams goes: the pseudo-terminal, or a pipe of its own.

/// stdin, stdout and stderr, in their file descriptors' order.
pub const STREAMS: usize = 3;

/// The tty mask's bit for each stream (KishProtocol.kt's `Ttys`).
const TTY_BITS: [u8; STREAMS] = [1, 1 << 1, 1 << 2];

const STDIN: usize = 0;
const STDERR: usize = 2;

/// One stream's ends: the shell's, and the server's.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Plan {
    /// On the terminal, with the server keeping a copy of its controller.
    Terminal,
    /// stderr on the terminal reaches the client through stdout's copy, so the server keeps nothing of it.
    TerminalShared,
    /// A pipe the shell reads: stdin.
    PipeIn,
    /// A pipe the shell writes.
    PipeOut,
}

/// Each stream's plan, from the client's tty mask; bits past the three streams are ignored.
pub fn plans(mask: u8) -> [Plan; STREAMS] {
    core::array::from_fn(|stream| match (mask & TTY_BITS[stream] != 0, stream) {
        (true, STDERR) => Plan::TerminalShared,
        (true, _) => Plan::Terminal,
        (false, STDIN) => Plan::PipeIn,
        (false, _) => Plan::PipeOut,
    })
}

/// Whether the shell needs a pseudo-terminal at all.
pub fn any_terminal(plans: [Plan; STREAMS]) -> bool {
    plans.iter().any(|plan| matches!(plan, Plan::Terminal | Plan::TerminalShared))
}

#[cfg(test)]
mod tests {
    use super::Plan::{PipeIn, PipeOut, Terminal, TerminalShared};
    use super::*;

    #[test]
    fn every_mask() {
        let cases = [
            (0, [PipeIn, PipeOut, PipeOut]),
            (1, [Terminal, PipeOut, PipeOut]),
            (2, [PipeIn, Terminal, PipeOut]),
            (4, [PipeIn, PipeOut, TerminalShared]),
            (5, [Terminal, PipeOut, TerminalShared]),
            (7, [Terminal, Terminal, TerminalShared]),
            (0xf8, [PipeIn, PipeOut, PipeOut]),
        ];
        for (mask, expected) in cases {
            assert_eq!(plans(mask), expected, "mask {mask}");
            assert_eq!(any_terminal(plans(mask)), mask & 7 != 0, "mask {mask}");
        }
    }
}
