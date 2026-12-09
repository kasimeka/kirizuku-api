//! A terminal's window size, as the client sends it to the server.

/// `struct winsize`'s four fields in their order in memory; Java carries them as one long of the same eight bytes.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Window {
    pub rows: u16,
    pub columns: u16,
    pub x_pixels: u16,
    pub y_pixels: u16,
}

impl Window {
    pub const fn from_packed(packed: i64) -> Self {
        let b = packed.to_ne_bytes();
        Self {
            rows: u16::from_ne_bytes([b[0], b[1]]),
            columns: u16::from_ne_bytes([b[2], b[3]]),
            x_pixels: u16::from_ne_bytes([b[4], b[5]]),
            y_pixels: u16::from_ne_bytes([b[6], b[7]]),
        }
    }

    pub const fn packed(self) -> i64 {
        let [r0, r1] = self.rows.to_ne_bytes();
        let [c0, c1] = self.columns.to_ne_bytes();
        let [x0, x1] = self.x_pixels.to_ne_bytes();
        let [y0, y1] = self.y_pixels.to_ne_bytes();
        i64::from_ne_bytes([r0, r1, c0, c1, x0, x1, y0, y1])
    }
}

#[cfg(test)]
mod tests {
    use core::mem::{offset_of, size_of};

    use super::Window;

    const SAMPLE: Window = Window { rows: 50, columns: 132, x_pixels: 1080, y_pixels: 2400 };

    #[test]
    fn packing_round_trips() {
        assert_eq!(Window::from_packed(SAMPLE.packed()), SAMPLE);
        assert_eq!(
            Window::from_packed(-1),
            Window { rows: 0xffff, columns: 0xffff, x_pixels: 0xffff, y_pixels: 0xffff }
        );
        assert_eq!(Window::default().packed(), 0);
    }

    /// The packing is `struct winsize` read as a long only when its fields lie in this order with nothing between.
    #[test]
    fn the_order_is_struct_winsizes() {
        assert_eq!(size_of::<libc::winsize>(), size_of::<i64>());
        assert_eq!(offset_of!(libc::winsize, ws_row), 0);
        assert_eq!(offset_of!(libc::winsize, ws_col), 2);
        assert_eq!(offset_of!(libc::winsize, ws_xpixel), 4);
        assert_eq!(offset_of!(libc::winsize, ws_ypixel), 6);
    }

    /// kish's path on the host's own pseudo-terminal: a packed size, unpacked and set on the controller as the server
    /// does, reads back on the terminal side, where the shell sees it, as the same packed long.
    #[test]
    #[expect(unsafe_code, reason = "the host's pseudo-terminal, through libc, only in this test")]
    fn a_pseudo_terminal_round_trip() {
        // SAFETY: posix_openpt has no memory preconditions; the descriptor is checked before use and closed at the end.
        let controller = unsafe { libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY) };
        assert!(controller >= 0, "the host has a pseudo-terminal");
        // SAFETY: `controller` is open and ours; ptsname's static buffer is read before anything else could reuse it.
        let terminal = unsafe {
            assert_eq!(libc::grantpt(controller) + libc::unlockpt(controller), 0);
            let path = libc::ptsname(controller);
            assert!(!path.is_null());
            libc::open(path, libc::O_RDWR | libc::O_NOCTTY)
        };
        assert!(terminal >= 0, "the terminal side opens");
        let unpacked = Window::from_packed(SAMPLE.packed());
        let set = libc::winsize {
            ws_row: unpacked.rows,
            ws_col: unpacked.columns,
            ws_xpixel: unpacked.x_pixels,
            ws_ypixel: unpacked.y_pixels,
        };
        let mut read = libc::winsize { ws_row: 0, ws_col: 0, ws_xpixel: 0, ws_ypixel: 0 };
        // SAFETY: each call reads or writes one winsize that outlives it; both descriptors are open and closed only
        // here.
        let (set_result, get_result) = unsafe {
            let results = (
                libc::ioctl(controller, libc::TIOCSWINSZ, &raw const set),
                libc::ioctl(terminal, libc::TIOCGWINSZ, &raw mut read),
            );
            libc::close(terminal);
            libc::close(controller);
            results
        };
        assert_eq!((set_result, get_result), (0, 0));
        let read =
            Window { rows: read.ws_row, columns: read.ws_col, x_pixels: read.ws_xpixel, y_pixels: read.ws_ypixel };
        assert_eq!(read.packed(), SAMPLE.packed());
    }
}
