//! The client's command as `HostNative.spawn` receives it: its arguments, its environment and its working directory,
//! each a Java byte array of NUL-terminated strings (KishProtocol.kt's `nulTerminated`).

use core::ffi::CStr;

use crate::failure::Refusal;

/// The most bytes each block may have; the kernel's own limit for arguments and environment together is a quarter of
/// the stack limit, 2 MiB by default.
pub const MAX_BLOCK_BYTES: usize = 1 << 20;

/// The most strings the arguments, or the environment, may have.
pub const MAX_STRINGS: usize = 4096;

/// A block's length as Java reports it, checked before anything is copied.
pub fn block_len(len: i32) -> Result<usize, Refusal> {
    usize::try_from(len).ok().filter(|&len| len <= MAX_BLOCK_BYTES).ok_or(Refusal::TooManyBytes)
}

/// The blocks' fixed buffers, into which the JNI edge copies each Java array.
pub struct Blocks {
    pub arguments: [u8; MAX_BLOCK_BYTES],
    pub environment: [u8; MAX_BLOCK_BYTES],
    pub directory: [u8; MAX_BLOCK_BYTES],
}

/// A block of at most [`MAX_STRINGS`] strings, each ended by a NUL; empty ones included.
#[derive(Clone, Copy, Debug)]
pub struct Strings<'a> {
    block: &'a [u8],
    count: usize,
}

impl<'a> Strings<'a> {
    /// None when the block does not end in a NUL or has too many strings.
    pub fn parse(block: &'a [u8]) -> Option<Self> {
        let terminated = block.last().is_none_or(|&last| last == 0);
        let count = block.iter().fold(0, |count, &byte| count + usize::from(byte == 0));
        (terminated && count <= MAX_STRINGS).then_some(Self { block, count })
    }

    pub const fn len(self) -> usize {
        self.count
    }

    pub fn iter(self) -> impl Iterator<Item = &'a CStr> {
        self.block.split_inclusive(|&byte| byte == 0).map(|string| {
            CStr::from_bytes_with_nul(string).expect("parse let in only strings that each end in their one NUL")
        })
    }
}

/// The working directory, from a block that ends in a NUL; anything after its first NUL is ignored, as `chdir` would.
pub fn directory(block: &[u8]) -> Option<&CStr> {
    if block.last() != Some(&0) {
        return None;
    }
    CStr::from_bytes_until_nul(block).ok()
}

/// What the shell runs with. The environment is the server's own when the client sends none.
#[derive(Clone, Copy, Debug)]
pub struct Command<'a> {
    pub arguments: Strings<'a>,
    pub environment: Option<Strings<'a>>,
    pub directory: &'a CStr,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn strings(block: &[u8]) -> Option<Vec<&[u8]>> {
        Strings::parse(block).map(|strings| strings.iter().map(CStr::to_bytes).collect())
    }

    #[test]
    fn block_lengths_are_bounded() {
        assert_eq!(block_len(0), Ok(0));
        assert_eq!(block_len(1 << 20), Ok(MAX_BLOCK_BYTES));
        assert_eq!(block_len((1 << 20) + 1), Err(Refusal::TooManyBytes));
        assert_eq!(block_len(-1), Err(Refusal::TooManyBytes));
    }

    #[test]
    fn strings_split_at_each_nul_and_keep_empty_ones() {
        assert_eq!(strings(b""), Some(vec![]));
        assert_eq!(strings(b"-c\0ls /data\0"), Some(vec![&b"-c"[..], b"ls /data"]));
        assert_eq!(strings(b"\0\0"), Some(vec![&b""[..], b""]));
        assert_eq!(Strings::parse(b"a\0b\0").map(Strings::len), Some(2));
    }

    #[test]
    fn strings_must_end_in_a_nul() {
        assert!(strings(b"a\0b").is_none());
        assert!(strings(b"a").is_none());
    }

    #[test]
    fn strings_are_bounded() {
        let most = vec![0_u8; MAX_STRINGS];
        assert_eq!(Strings::parse(&most).map(Strings::len), Some(MAX_STRINGS));
        let over = vec![0_u8; MAX_STRINGS + 1];
        assert!(Strings::parse(&over).is_none());
    }

    #[test]
    fn the_directory_is_its_first_string() {
        assert_eq!(directory(b"/sdcard\0"), Some(c"/sdcard"));
        assert_eq!(directory(b"/a\0/b\0"), Some(c"/a"));
        assert_eq!(directory(b"\0"), Some(c""));
        assert!(directory(b"").is_none());
        assert!(directory(b"/sdcard").is_none());
    }
}
