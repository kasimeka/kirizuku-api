use core::ffi::CStr;
use core::fmt::{self, Display, Write};

/// One record, mirror state and NUL included, fits one logcat entry: 4068 bytes of payload less the priority and
/// the `kirizuku` tag.
pub const RECORD_MAX: usize = 4000;

/// How many cut fields `truncated` can name: more than any event has fields of its own.
const MAX_TRUNCATED: usize = 24;

/// The longest field name; asserted for every field so `truncated`'s reserve holds.
const MAX_NAME: usize = 32;

/// The longest mirror state, which the spool line adds after the body.
const MIRROR_TAIL_MAX: usize = br#","logcat":"pending"}"#.len();

/// What [`Fields`] keeps free for `truncated` (each name quoted, with a comma), the mirror state and the NUL.
const RESERVED: usize = br#","truncated":[]"#.len() + MAX_TRUNCATED * (MAX_NAME + 3) + MIRROR_TAIL_MAX + 1;

/// The bytes the fields themselves may take.
const BUDGET: usize = RECORD_MAX - RESERVED;

/// Whether logcat is known to have a record; a spool line carries it so kirizuku mirrors the rest when it collects.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mirror {
    Pending,
    Done,
}

impl Mirror {
    const fn tail(self) -> &'static [u8] {
        match self {
            Self::Pending => br#","logcat":"pending"}"#,
            Self::Done => br#","logcat":"done"}"#,
        }
    }
}

/// A record's JSON object, built field by field into a fixed buffer.
///
/// A field that does not fit is cut, or left out when nothing of it fits, and named in `truncated`; the fields
/// written before it are never touched.
pub struct Fields {
    buf: [u8; RECORD_MAX],
    len: usize,
    truncated: [&'static str; MAX_TRUNCATED],
    cut: usize,
}

impl Fields {
    pub(crate) const fn new() -> Self {
        let mut buf = [0; RECORD_MAX];
        buf[0] = b'{';
        Self { buf, len: 1, truncated: [""; MAX_TRUNCATED], cut: 0 }
    }

    pub fn number(&mut self, name: &'static str, value: impl Into<Option<u64>>) {
        if let Some(value) = value.into() {
            let digits = Digits::unsigned(value);
            self.whole(name, digits.as_bytes());
        }
    }

    pub fn signed(&mut self, name: &'static str, value: impl Into<Option<i64>>) {
        if let Some(value) = value.into() {
            let digits = Digits::signed(value);
            self.whole(name, digits.as_bytes());
        }
    }

    pub fn flag(&mut self, name: &'static str, value: impl Into<Option<bool>>) {
        if let Some(value) = value.into() {
            self.whole(name, if value { b"true" } else { b"false" });
        }
    }

    /// An enum value's name: lowercase ASCII, so it needs no escaping.
    pub fn word(&mut self, name: &'static str, value: impl Into<Option<&'static str>>) {
        if let Some(value) = value.into() {
            assert!(value.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_'));
            let mut quoted = [0; MAX_NAME + 2];
            assert!(value.len() <= MAX_NAME, "a word is at most {MAX_NAME} bytes");
            quoted[0] = b'"';
            quoted[1..=value.len()].copy_from_slice(value.as_bytes());
            quoted[value.len() + 1] = b'"';
            self.whole(name, &quoted[..value.len() + 2]);
        }
    }

    /// Bytes as a JSON string: valid UTF-8 escaped, anything else as U+FFFD. Cut at a character when it does not fit.
    pub fn text(&mut self, name: &'static str, value: Option<&[u8]>) {
        if let Some(value) = value {
            self.string(name, |out| {
                for chunk in value.utf8_chunks() {
                    out.write_str(chunk.valid())?;
                    if !chunk.invalid().is_empty() {
                        out.write_char(char::REPLACEMENT_CHARACTER)?;
                    }
                }
                Ok(())
            });
        }
    }

    /// A value's `Display` as a JSON string, cut like [`Self::text`].
    pub fn display(&mut self, name: &'static str, value: Option<&dyn Display>) {
        if let Some(value) = value {
            self.string(name, |out| write!(out, "{value}"));
        }
    }

    pub(crate) fn finish(mut self) -> Record {
        if self.cut > 0 {
            let names = self.truncated;
            let cut = self.cut;
            self.put(br#","truncated":["#);
            for (index, name) in names[..cut].iter().enumerate() {
                if index > 0 {
                    self.put(b",");
                }
                self.put(b"\"");
                self.put(name.as_bytes());
                self.put(b"\"");
            }
            self.put(b"]");
        }
        self.put(b"}");
        assert!(self.len + MIRROR_TAIL_MAX < RECORD_MAX, "the reserve holds the tail");
        self.buf[self.len] = 0;
        Record { buf: self.buf, len: self.len }
    }

    pub(crate) const fn was_cut(&self) -> bool {
        self.cut > 0
    }

    const fn room(&self) -> usize {
        BUDGET.saturating_sub(self.len)
    }

    fn put(&mut self, bytes: &[u8]) {
        let end = self.len + bytes.len();
        assert!(end < RECORD_MAX, "a write past the record's end");
        self.buf[self.len..end].copy_from_slice(bytes);
        self.len = end;
    }

    /// `,"name":`, or false with the field named as cut when even that and [`min`] more bytes do not fit.
    fn key(&mut self, name: &'static str, min: usize) -> bool {
        assert!(name.len() <= MAX_NAME, "a field name is at most {MAX_NAME} bytes");
        let comma = usize::from(self.len > 1);
        if comma + name.len() + 3 + min > self.room() {
            self.mark(name);
            return false;
        }
        if comma == 1 {
            self.put(b",");
        }
        self.put(b"\"");
        self.put(name.as_bytes());
        self.put(b"\":");
        true
    }

    fn whole(&mut self, name: &'static str, value: &[u8]) {
        if self.key(name, value.len()) {
            self.put(value);
        }
    }

    fn string(&mut self, name: &'static str, write: impl FnOnce(&mut Escaped<'_>) -> fmt::Result) {
        if !self.key(name, 2) {
            return;
        }
        self.put(b"\"");
        // One byte stays free for the closing quote.
        let limit = self.len + self.room() - 1;
        let mut out = Escaped { fields: self, limit, cut: false };
        let cut = write(&mut out).is_err() || out.cut;
        self.put(b"\"");
        if cut {
            self.mark(name);
        }
    }

    const fn mark(&mut self, name: &'static str) {
        assert!(self.cut < MAX_TRUNCATED, "an event has fewer fields of its own than `truncated` can name");
        self.truncated[self.cut] = name;
        self.cut += 1;
    }
}

/// A `fmt::Write` that escapes into [`Fields`] up to `limit`, and stops at the first character that would pass it.
struct Escaped<'a> {
    fields: &'a mut Fields,
    limit: usize,
    cut: bool,
}

impl Write for Escaped<'_> {
    fn write_str(&mut self, text: &str) -> fmt::Result {
        for c in text.chars() {
            let escaped = escape(c);
            if self.fields.len + escaped.len > self.limit {
                self.cut = true;
                return Err(fmt::Error);
            }
            self.fields.put(escaped.as_bytes());
        }
        Ok(())
    }
}

/// One character as JSON writes it inside a string.
struct EscapedChar {
    bytes: [u8; 6],
    len: usize,
}

impl EscapedChar {
    fn as_bytes(&self) -> &[u8] {
        &self.bytes[..self.len]
    }
}

fn escape(c: char) -> EscapedChar {
    let short = |b: u8| EscapedChar { bytes: [b'\\', b, 0, 0, 0, 0], len: 2 };
    match c {
        '"' => short(b'"'),
        '\\' => short(b'\\'),
        '\n' => short(b'n'),
        '\r' => short(b'r'),
        '\t' => short(b't'),
        c if u32::from(c) < 0x20 => {
            const HEX: &[u8; 16] = b"0123456789abcdef";
            let code = u32::from(c) as usize;
            EscapedChar { bytes: [b'\\', b'u', b'0', b'0', HEX[code >> 4], HEX[code & 0xf]], len: 6 }
        }
        c => {
            let mut bytes = [0; 6];
            let len = c.encode_utf8(&mut bytes).len();
            EscapedChar { bytes, len }
        }
    }
}

/// A number's decimal digits, without the heap.
struct Digits {
    bytes: [u8; 20],
    start: usize,
}

impl Digits {
    const fn unsigned(mut value: u64) -> Self {
        let mut bytes = [0; 20];
        let mut start = bytes.len();
        loop {
            start -= 1;
            let digit = (value % 10) as u8;
            bytes[start] = b'0' + digit;
            value /= 10;
            if value == 0 {
                return Self { bytes, start };
            }
        }
    }

    const fn signed(value: i64) -> Self {
        let mut digits = Self::unsigned(value.unsigned_abs());
        if value < 0 {
            // u64::MAX has 20 digits, but |i64::MIN| has 19, so there is room for the sign.
            digits.start -= 1;
            digits.bytes[digits.start] = b'-';
        }
        digits
    }

    fn as_bytes(&self) -> &[u8] {
        &self.bytes[self.start..]
    }
}

/// A finished record: a JSON object, then a NUL for logcat.
pub struct Record {
    buf: [u8; RECORD_MAX],
    len: usize,
}

impl Record {
    #[must_use]
    pub fn body(&self) -> &[u8] {
        &self.buf[..self.len]
    }

    /// The body for logcat, which takes C strings.
    #[must_use]
    pub fn as_cstr(&self) -> &CStr {
        // The body is JSON with every control character escaped, so its only NUL is the terminator.
        CStr::from_bytes_with_nul(&self.buf[..=self.len]).expect("one NUL, at the end")
    }

    /// The record as a spool line, in two parts: the body without its closing brace, and the mirror state with the
    /// brace and the newline.
    #[must_use]
    pub fn spool_line(&self, mirror: Mirror) -> [&[u8]; 3] {
        [&self.buf[..self.len - 1], mirror.tail(), b"\n"]
    }

    /// The bytes [`Self::spool_line`] takes.
    #[must_use]
    pub const fn spool_len(&self, mirror: Mirror) -> usize {
        self.len - 1 + mirror.tail().len() + 1
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn json(fields: Fields) -> Value {
        let record = fields.finish();
        serde_json::from_slice(record.body()).expect("valid JSON")
    }

    #[test]
    fn numbers_flags_and_words() {
        let mut fields = Fields::new();
        fields.number("big", u64::MAX);
        fields.signed("low", i64::MIN);
        fields.signed("zero", 0);
        fields.flag("yes", true);
        fields.word("kind", "server_watch");
        fields.number("absent", None);
        let value = json(fields);
        assert_eq!(value["big"], u64::MAX);
        assert_eq!(value["low"], i64::MIN);
        assert_eq!(value["zero"], 0);
        assert_eq!(value["yes"], true);
        assert_eq!(value["kind"], "server_watch");
        assert!(value.get("absent").is_none());
    }

    #[test]
    fn quotes_backslashes_and_control_characters_are_escaped() {
        let mut fields = Fields::new();
        fields.text("path", Some(b"/a\"b\\c\nd\te\x01f\x7f"));
        let value = json(fields);
        assert_eq!(value["path"], "/a\"b\\c\nd\te\u{1}f\u{7f}");
    }

    #[test]
    fn bytes_that_are_not_utf8_become_the_replacement_character() {
        let mut fields = Fields::new();
        fields.text("path", Some(b"/data/\xff\xfeapp/\xc3\xa9"));
        assert_eq!(json(fields)["path"], "/data/\u{fffd}\u{fffd}app/\u{e9}");
    }

    #[test]
    fn a_field_that_does_not_fit_is_cut_at_a_character_and_named() {
        let mut fields = Fields::new();
        fields.word("outcome", "failed");
        let long = [b'\\'; RECORD_MAX];
        fields.text("apk_path", Some(&long));
        fields.number("after", 1);
        let record = fields.finish();
        assert!(record.body().len() < RECORD_MAX);
        let value: Value = serde_json::from_slice(record.body()).expect("valid JSON");
        assert_eq!(value["outcome"], "failed");
        let path = value["apk_path"].as_str().expect("a string");
        // Each backslash is escaped to two bytes, and the cut never splits a pair.
        assert!(path.len() > RECORD_MAX / 3 && path.chars().all(|c| c == '\\'));
        assert_eq!(value["truncated"], serde_json::json!(["apk_path", "after"]));
    }

    #[test]
    fn the_spool_line_carries_the_mirror_state() {
        let mut fields = Fields::new();
        fields.number("id", 3);
        let record = fields.finish();
        let line: Vec<u8> = record.spool_line(Mirror::Pending).concat();
        assert_eq!(line, b"{\"id\":3,\"logcat\":\"pending\"}\n");
        assert_eq!(line.len(), record.spool_len(Mirror::Pending));
        assert_eq!(record.as_cstr().to_bytes(), b"{\"id\":3}");
    }
}
