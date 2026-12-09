use crate::record::WallMs;

/// How large a spool may grow and how old its records may get.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Bounds {
    pub max_bytes: usize,
    pub max_age_ms: u64,
}

/// How a new line joins the spool.
#[derive(Debug, PartialEq, Eq)]
pub enum Plan<'a> {
    /// Everything already there stays: append the line.
    Append,
    /// Some lines go: write these, then the new line, to a temporary file and rename it over the spool.
    Rewrite(Kept<'a>),
}

/// Decides what stays when a line of `new_len` bytes (its newline included) is added to `spool`: only whole records
/// no older than the bound stay, less the oldest of them until everything fits.
pub fn plan(spool: &[u8], new_len: usize, now: WallMs, bounds: Bounds) -> Plan<'_> {
    assert!(new_len <= bounds.max_bytes, "a record is smaller than its spool");
    let young = |line: &[u8]| keeps(line, now, bounds);
    let all_kept = lines(spool).all(young);
    let kept_bytes: usize = lines(spool).filter(|line| young(line)).map(<[u8]>::len).sum();
    let mut excess = (kept_bytes + new_len).saturating_sub(bounds.max_bytes);
    if all_kept && excess == 0 {
        return Plan::Append;
    }
    let mut dropped = 0;
    for line in lines(spool).filter(|line| young(line)) {
        if excess == 0 {
            break;
        }
        excess = excess.saturating_sub(line.len());
        dropped += 1;
    }
    Plan::Rewrite(Kept { rest: spool, now, bounds, skip: dropped })
}

/// The lines a [`Plan::Rewrite`] keeps, oldest first, each with its newline.
#[derive(Debug, PartialEq, Eq)]
pub struct Kept<'a> {
    rest: &'a [u8],
    now: WallMs,
    bounds: Bounds,
    skip: usize,
}

impl<'a> Iterator for Kept<'a> {
    type Item = &'a [u8];

    fn next(&mut self) -> Option<&'a [u8]> {
        loop {
            let line = next_line(&mut self.rest)?;
            if keeps(line, self.now, self.bounds) {
                if self.skip == 0 {
                    return Some(line);
                }
                self.skip -= 1;
            }
        }
    }
}

/// Whether a line is a whole record young enough to stay. A line cut short, or with no `time_ms`, is not.
fn keeps(line: &[u8], now: WallMs, bounds: Bounds) -> bool {
    line.ends_with(b"\n")
        && line.starts_with(b"{")
        && line.len() <= bounds.max_bytes
        && time_of(line).is_some_and(|time| now.0.saturating_sub(time) <= bounds.max_age_ms)
}

/// A spooled line's `time_ms`.
#[must_use]
pub fn time_of(line: &[u8]) -> Option<u64> {
    const KEY: &[u8] = br#""time_ms":"#;
    let at = line.windows(KEY.len()).position(|window| window == KEY)? + KEY.len();
    let digits = &line[at..];
    let end = digits.iter().position(|b| !b.is_ascii_digit()).unwrap_or(digits.len());
    core::str::from_utf8(&digits[..end]).ok()?.parse().ok()
}

fn lines(mut spool: &[u8]) -> impl Iterator<Item = &[u8]> {
    core::iter::from_fn(move || next_line(&mut spool))
}

fn next_line<'a>(rest: &mut &'a [u8]) -> Option<&'a [u8]> {
    if rest.is_empty() {
        return None;
    }
    let end = rest.iter().position(|&b| b == b'\n').map_or(rest.len(), |at| at + 1);
    let (line, tail) = rest.split_at(end);
    *rest = tail;
    Some(line)
}

/// Where a spool read that started mid-file becomes whole lines: after the first newline.
#[must_use]
pub fn whole_lines(tail: &[u8]) -> &[u8] {
    tail.iter().position(|&b| b == b'\n').map_or(&[], |at| &tail[at + 1..])
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: WallMs = WallMs(100_000_000);
    const BOUNDS: Bounds = Bounds { max_bytes: 100, max_age_ms: 1_000 };

    fn line(time: u64, pad: usize) -> Vec<u8> {
        let mut line = format!(r#"{{"time_ms":{time},"x":"{}"}}"#, "y".repeat(pad)).into_bytes();
        line.push(b'\n');
        line
    }

    fn kept(spool: &[u8], new_len: usize) -> Vec<Vec<u8>> {
        match plan(spool, new_len, NOW, BOUNDS) {
            Plan::Append => panic!("expected a rewrite"),
            Plan::Rewrite(kept) => kept.map(<[u8]>::to_vec).collect(),
        }
    }

    #[test]
    fn a_line_that_fits_is_appended() {
        let spool = [line(NOW.0 - 10, 0), line(NOW.0 - 5, 0)].concat();
        assert_eq!(plan(&spool, 30, NOW, BOUNDS), Plan::Append);
        assert_eq!(plan(&[], 30, NOW, BOUNDS), Plan::Append);
    }

    #[test]
    fn the_oldest_whole_records_go_first_at_the_cap() {
        let (a, b, c) = (line(NOW.0 - 30, 10), line(NOW.0 - 20, 10), line(NOW.0 - 10, 10));
        assert_eq!(a.len(), 38);
        let spool = [a, b.clone(), c.clone()].concat();
        assert_eq!(kept(&spool, 10), vec![b, c.clone()]);
        assert_eq!(kept(&spool, 60), vec![c]);
    }

    #[test]
    fn old_records_and_broken_lines_go_even_with_room() {
        let fresh = line(NOW.0 - 10, 0);
        let spool =
            [line(NOW.0 - 5_000, 0), b"cut short\n".to_vec(), fresh.clone(), b"{\"time_ms\":1".to_vec()].concat();
        assert_eq!(kept(&spool, 10), vec![fresh]);
    }

    #[test]
    fn time_is_read_from_the_line() {
        assert_eq!(time_of(br#"{"event":"x","time_ms":1800000000000,"pid":1}"#), Some(1_800_000_000_000));
        assert_eq!(time_of(br#"{"event":"x"}"#), None);
    }

    #[test]
    fn a_read_from_mid_file_starts_at_the_next_whole_line() {
        assert_eq!(whole_lines(b"half}\n{\"a\":1}\n"), b"{\"a\":1}\n");
        assert_eq!(whole_lines(b"no newline"), b"");
    }
}
