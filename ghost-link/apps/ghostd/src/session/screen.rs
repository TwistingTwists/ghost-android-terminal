use ghost_link::*;
use portable_pty::PtySize;
use std::io::Write;

pub const HISTORY: usize = 2000;
pub const DATA_CHUNK: usize = 65536;
const MAX_SGR_PARAM_LEN: usize = 128;

#[derive(Clone, Copy, PartialEq, Eq)]
enum ScanState {
    Ground,
    Esc,
    EscIntermediate,
    CsiSgr,
    CsiOther,
    StringSeq { is_osc: bool },
}

#[derive(Clone, Copy, PartialEq, Eq, Default)]
enum ScrollRegion {
    #[default]
    Full,
    /// Known exact 0-based inclusive `(top, bottom)` matching `vt100::grid::Grid`.
    Custom { top: u16, bottom: u16 },
    /// Conservative fallback when a scroll region and alt-screen transition
    /// interact ambiguously in the same chunk.
    Unknown,
}

impl ScrollRegion {
    fn from_decstbm(top_param: u16, bottom_param: u16, rows: u16) -> Self {
        let top = if top_param == 0 { 1 } else { top_param } - 1;
        let bottom = if bottom_param == 0 {
            rows
        } else {
            bottom_param
        } - 1;
        let bottom = bottom.min(rows.saturating_sub(1));
        if top < bottom && (top != 0 || bottom != rows.saturating_sub(1)) {
            Self::Custom { top, bottom }
        } else {
            Self::Full
        }
    }

    fn resize(self, old_rows: u16, new_rows: u16) -> Self {
        match self {
            Self::Full => Self::Full,
            Self::Unknown => Self::Unknown,
            Self::Custom { top, mut bottom } => {
                if bottom == old_rows.saturating_sub(1) {
                    bottom = new_rows.saturating_sub(1);
                }
                if bottom >= new_rows {
                    bottom = new_rows.saturating_sub(1);
                }
                if bottom < top || (top == 0 && bottom == new_rows.saturating_sub(1)) {
                    Self::Full
                } else {
                    Self::Custom { top, bottom }
                }
            }
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ScrollEvent {
    None,
    Ris,
    Decstbm { top: u16, bottom: u16 },
    Ambiguous,
}

/// Exact mirror of `vt100-0.16.2`'s `Attrs` so skipped or evicted SGR
/// sequences (including truecolor/256-color `0` operands and split-chunk SGRs)
/// are preserved without truncation or false resets.
#[derive(Clone, Copy, PartialEq, Eq, Default, Debug)]
struct SgrState {
    fgcolor: vt100::Color,
    bgcolor: vt100::Color,
    /// Bits 0..=1: intensity (0=normal, 1=bold, 2=dim); bit 2: italic;
    /// bit 3: underline; bit 4: inverse.
    mode: u8,
}

impl SgrState {
    const INTENSITY_MASK: u8 = 0b0000_0011;
    const BOLD: u8 = 0b0000_0001;
    const DIM: u8 = 0b0000_0010;
    const ITALIC: u8 = 0b0000_0100;
    const UNDERLINE: u8 = 0b0000_1000;
    const INVERSE: u8 = 0b0001_0000;

    fn from_vt100(screen: &vt100::Screen) -> Self {
        let mut mode = 0u8;
        if screen.bold() {
            mode |= Self::BOLD;
        } else if screen.dim() {
            mode |= Self::DIM;
        }
        if screen.italic() {
            mode |= Self::ITALIC;
        }
        if screen.underline() {
            mode |= Self::UNDERLINE;
        }
        if screen.inverse() {
            mode |= Self::INVERSE;
        }
        Self {
            fgcolor: screen.fgcolor(),
            bgcolor: screen.bgcolor(),
            mode,
        }
    }

    fn apply_params(&mut self, params: &[u8]) {
        if params.is_empty() {
            *self = Self::default();
            return;
        }
        // Mirror `vte::Params` (max 32 total params/subparams) and `vt100::Screen::sgr`.
        let mut groups = params.split(|&b| b == b';');
        let mut budget = 32usize;
        let mut next_group = || -> Option<([u16; 6], usize)> {
            let raw = groups.next()?;
            if budget == 0 {
                return None;
            }
            let mut vals = [0u16; 6];
            let mut count = 0usize;
            for sub in raw.split(|&b| b == b':') {
                if budget == 0 {
                    break;
                }
                budget -= 1;
                let mut acc = 0u16;
                for &d in sub {
                    if d.is_ascii_digit() {
                        acc = acc.saturating_mul(10).saturating_add(u16::from(d - b'0'));
                    }
                }
                if count < vals.len() {
                    vals[count] = acc;
                    count += 1;
                } else {
                    count = 6;
                }
            }
            Some((vals, count))
        };

        macro_rules! to_u8 {
            ($n:expr) => {
                match u8::try_from($n) {
                    Ok(v) => v,
                    Err(_) => return,
                }
            };
        }

        macro_rules! next_single_u8 {
            () => {
                match next_group() {
                    Some((v, 1)) => to_u8!(v[0]),
                    _ => return,
                }
            };
        }

        while let Some((v, len)) = next_group() {
            match &v[..len] {
                [0] => *self = Self::default(),
                [1] => self.mode = (self.mode & !Self::INTENSITY_MASK) | Self::BOLD,
                [2] => self.mode = (self.mode & !Self::INTENSITY_MASK) | Self::DIM,
                [3] => self.mode |= Self::ITALIC,
                [4] => self.mode |= Self::UNDERLINE,
                [7] => self.mode |= Self::INVERSE,
                [22] => self.mode &= !Self::INTENSITY_MASK,
                [23] => self.mode &= !Self::ITALIC,
                [24] => self.mode &= !Self::UNDERLINE,
                [27] => self.mode &= !Self::INVERSE,
                [n] if (30..=37).contains(n) => {
                    self.fgcolor = vt100::Color::Idx(to_u8!(*n) - 30);
                }
                [38, 2, r, g, b] => {
                    self.fgcolor = vt100::Color::Rgb(to_u8!(*r), to_u8!(*g), to_u8!(*b));
                }
                [38, 5, idx] => {
                    self.fgcolor = vt100::Color::Idx(to_u8!(*idx));
                }
                [38] => match next_group() {
                    Some((sub, 1)) if sub[0] == 2 => {
                        let r = next_single_u8!();
                        let g = next_single_u8!();
                        let b = next_single_u8!();
                        self.fgcolor = vt100::Color::Rgb(r, g, b);
                    }
                    Some((sub, 1)) if sub[0] == 5 => {
                        self.fgcolor = vt100::Color::Idx(next_single_u8!());
                    }
                    _ => return,
                },
                [39] => self.fgcolor = vt100::Color::Default,
                [n] if (40..=47).contains(n) => {
                    self.bgcolor = vt100::Color::Idx(to_u8!(*n) - 40);
                }
                [48, 2, r, g, b] => {
                    self.bgcolor = vt100::Color::Rgb(to_u8!(*r), to_u8!(*g), to_u8!(*b));
                }
                [48, 5, idx] => {
                    self.bgcolor = vt100::Color::Idx(to_u8!(*idx));
                }
                [48] => match next_group() {
                    Some((sub, 1)) if sub[0] == 2 => {
                        let r = next_single_u8!();
                        let g = next_single_u8!();
                        let b = next_single_u8!();
                        self.bgcolor = vt100::Color::Rgb(r, g, b);
                    }
                    Some((sub, 1)) if sub[0] == 5 => {
                        self.bgcolor = vt100::Color::Idx(next_single_u8!());
                    }
                    _ => return,
                },
                [49] => self.bgcolor = vt100::Color::Default,
                [n] if (90..=97).contains(n) => {
                    self.fgcolor = vt100::Color::Idx(to_u8!(*n) - 82);
                }
                [n] if (100..=107).contains(n) => {
                    self.bgcolor = vt100::Color::Idx(to_u8!(*n) - 92);
                }
                _ => {}
            }
        }
    }

    fn emit_reset_and_apply(&self, out: &mut Vec<u8>) {
        out.extend_from_slice(b"\x1b[0");
        match self.mode & Self::INTENSITY_MASK {
            Self::BOLD => out.extend_from_slice(b";1"),
            Self::DIM => out.extend_from_slice(b";2"),
            _ => {}
        }
        if self.mode & Self::ITALIC != 0 {
            out.extend_from_slice(b";3");
        }
        if self.mode & Self::UNDERLINE != 0 {
            out.extend_from_slice(b";4");
        }
        if self.mode & Self::INVERSE != 0 {
            out.extend_from_slice(b";7");
        }
        match self.fgcolor {
            vt100::Color::Default => {}
            vt100::Color::Idx(i) => {
                let _ = write!(out, ";38;5;{i}");
            }
            vt100::Color::Rgb(r, g, b) => {
                let _ = write!(out, ";38;2;{r};{g};{b}");
            }
        }
        match self.bgcolor {
            vt100::Color::Default => {}
            vt100::Color::Idx(i) => {
                let _ = write!(out, ";48;5;{i}");
            }
            vt100::Color::Rgb(r, g, b) => {
                let _ = write!(out, ";48;2;{r};{g};{b}");
            }
        }
        out.push(b'm');
    }
}

fn parse_decstbm_params(params: &[u8]) -> (u16, u16) {
    let mut parts = params.split(|&b| b == b';');
    let parse_first_sub = |part: Option<&[u8]>| -> u16 {
        let Some(p) = part else { return 0 };
        let sub = p.split(|&b| b == b':').next().unwrap_or(&[]);
        let mut acc = 0u16;
        for &d in sub {
            if d.is_ascii_digit() {
                acc = acc.saturating_mul(10).saturating_add(u16::from(d - b'0'));
            }
        }
        acc
    };
    (parse_first_sub(parts.next()), parse_first_sub(parts.next()))
}

/// Streaming VT escape scanner that distinguishes pure SGR sequences
/// (`\x1b[[0-9:;]*m`) from any mode-, cursor-, scroll-region-, alt-screen-, or
/// string-bearing escape sequence across arbitrary chunk boundaries, matching
/// `vte-0.15.0`'s state transitions.
struct EscapeScanner {
    state: ScanState,
    /// Bytes accumulated for the current in-progress `\x1b` / `\x1b[...` SGR
    /// candidate (`0` in `Ground` or dirty `Esc`, `1` in clean `Esc`,
    /// `2 + param_len` in `CsiSgr`).
    sgr_buf: [u8; MAX_SGR_PARAM_LEN + 3],
    sgr_len: usize,
}

impl Default for EscapeScanner {
    fn default() -> Self {
        Self {
            state: ScanState::Ground,
            sgr_buf: [0; MAX_SGR_PARAM_LEN + 3],
            sgr_len: 0,
        }
    }
}

/// Fast search for ESC (`0x1b`): checks the first 32 bytes inline with 8-byte
/// SWAR (avoiding libc FFI call overhead when ESC appears every ~15 bytes in
/// ANSI-colored logs), then delegates longer plain-text runs to SIMD `memchr`.
#[inline]
fn find_esc(haystack: &[u8]) -> Option<usize> {
    const ESC_SPLAT: u64 = 0x1b1b_1b1b_1b1b_1b1b;
    const LO_BITS: u64 = 0x0101_0101_0101_0101;
    const HI_BITS: u64 = 0x8080_8080_8080_8080;

    let len = haystack.len();
    let mut i = 0;
    let inline_limit = len.min(32);
    while i + 8 <= inline_limit {
        let word = u64::from_le_bytes(haystack[i..i + 8].try_into().unwrap());
        let xored = word ^ ESC_SPLAT;
        let has_zero = xored.wrapping_sub(LO_BITS) & !xored & HI_BITS;
        if has_zero != 0 {
            return Some(i + (has_zero.trailing_zeros() / 8) as usize);
        }
        i += 8;
    }
    if len <= 32 {
        while i < len {
            if haystack[i] == 0x1b {
                return Some(i);
            }
            i += 1;
        }
        return None;
    }
    // SAFETY: `haystack[i..]` is valid for `len - i` readable bytes.
    let ptr = unsafe { libc::memchr(haystack.as_ptr().add(i).cast(), 0x1b, len - i) };
    if ptr.is_null() {
        None
    } else {
        // SAFETY: `ptr` points within `haystack`.
        Some(unsafe { ptr.cast::<u8>().offset_from(haystack.as_ptr()) as usize })
    }
}

struct ScanSummary {
    non_sgr: bool,
    saw_sgr: bool,
    scroll_event: ScrollEvent,
    /// True if a private-mode CSI (`\x1b[?`) appeared after the last `CSI r`
    /// in this chunk (could swap main/alt grid after DECSTBM).
    private_csi_after_scroll: bool,
}

impl EscapeScanner {
    fn partial_len(&self) -> usize {
        self.sgr_len
    }

    /// Scan `bytes`, returning whether any byte belonged to a non-SGR escape
    /// sequence (requiring eager `vt100` catch-up) plus whether any pure SGR
    /// completed in `bytes`. Complete SGR sequences inside `bytes` are validated
    /// in-place in a tight `Ground` loop without per-sequence buffer copies.
    fn scan(&mut self, bytes: &[u8], mut on_split_sgr: impl FnMut(usize, &[u8])) -> ScanSummary {
        let len = bytes.len();
        let mut i = 0;
        let mut non_sgr = false;
        let mut saw_sgr = false;
        let mut scroll_event = ScrollEvent::None;
        let mut private_csi_after_scroll = false;

        while i < len {
            if self.state == ScanState::Ground {
                // Tight Ground fast path: scan directly across complete pure
                // SGR sequences without re-entering the outer state match.
                while i < len {
                    let Some(rel) = find_esc(&bytes[i..]) else {
                        i = len;
                        break;
                    };
                    let esc = i + rel;
                    if esc + 2 < len && bytes[esc + 1] == b'[' {
                        let mut k = esc + 2;
                        let limit = len.min(esc + 2 + MAX_SGR_PARAM_LEN);
                        while k < limit && bytes[k].wrapping_sub(0x30) <= 0x0b {
                            k += 1;
                        }
                        if k < len && bytes[k] == b'm' {
                            saw_sgr = true;
                            i = k + 1;
                            continue;
                        }
                    }
                    i = esc + 1;
                    self.state = ScanState::Esc;
                    self.sgr_buf[0] = 0x1b;
                    self.sgr_len = 1;
                    break;
                }
                continue;
            }
            let b = bytes[i];
            i += 1;
            match self.state {
                ScanState::Ground => unreachable!(),
                ScanState::Esc => match b {
                    b'[' => {
                        // If `sgr_len == 0`, ignored bytes (e.g. C0 / 0x80..=0xff
                        // or an OSC-terminating ESC) intervened between `\x1b`
                        // and `[`; catch up eagerly so `vt100` parses it directly.
                        if self.sgr_len == 0 {
                            non_sgr = true;
                        }
                        self.state = ScanState::CsiSgr;
                        self.sgr_buf[0] = 0x1b;
                        self.sgr_buf[1] = b'[';
                        self.sgr_len = 2;
                    }
                    b']' => {
                        self.state = ScanState::StringSeq { is_osc: true };
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    b'P' | b'X' | b'^' | b'_' => {
                        self.state = ScanState::StringSeq { is_osc: false };
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    0x20..=0x2f => {
                        self.state = ScanState::EscIntermediate;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    b'c' => {
                        self.state = ScanState::Ground;
                        self.sgr_len = 0;
                        non_sgr = true;
                        scroll_event = ScrollEvent::Ris;
                        private_csi_after_scroll = false;
                    }
                    0x1b => {
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    0x30..=0x7e | 0x18 | 0x1a => {
                        self.state = ScanState::Ground;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    // Matches `vte-0.15.0` State::Escape: C0 controls, 0x7f, and
                    // 0x80..=0xff remain in State::Escape rather than returning to Ground.
                    _ => {
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                },
                ScanState::EscIntermediate => {
                    non_sgr = true;
                    match b {
                        0x1b => {
                            self.state = ScanState::Esc;
                            self.sgr_len = 0;
                        }
                        0x30..=0x7e | 0x18 | 0x1a => {
                            self.state = ScanState::Ground;
                        }
                        // Matches `vte-0.15.0` State::EscapeIntermediate: intermediates,
                        // C0, 0x7f, and 0x80..=0xff remain in EscapeIntermediate.
                        _ => {}
                    }
                }
                ScanState::CsiSgr => match b {
                    0x30..=0x3b => {
                        if self.sgr_len < MAX_SGR_PARAM_LEN + 2 {
                            self.sgr_buf[self.sgr_len] = b;
                            self.sgr_len += 1;
                        } else {
                            self.state = ScanState::CsiOther;
                            self.sgr_len = 0;
                            non_sgr = true;
                        }
                    }
                    b'm' => {
                        let params_end = self.sgr_len;
                        self.sgr_len = 0;
                        self.state = ScanState::Ground;
                        saw_sgr = true;
                        on_split_sgr(i, &self.sgr_buf[2..params_end]);
                    }
                    b'r' => {
                        let (top, bottom) = parse_decstbm_params(&self.sgr_buf[2..self.sgr_len]);
                        self.sgr_len = 0;
                        self.state = ScanState::Ground;
                        non_sgr = true;
                        scroll_event = if scroll_event == ScrollEvent::Ambiguous {
                            ScrollEvent::Ambiguous
                        } else {
                            ScrollEvent::Decstbm { top, bottom }
                        };
                        private_csi_after_scroll = false;
                    }
                    0x20..=0x2f | 0x3c..=0x3f => {
                        if b == b'?' {
                            private_csi_after_scroll = true;
                        }
                        self.state = ScanState::CsiOther;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    0x40..=0x7e | 0x18 | 0x1a => {
                        self.state = ScanState::Ground;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    0x1b => {
                        self.state = ScanState::Esc;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                    _ => {
                        self.state = ScanState::CsiOther;
                        self.sgr_len = 0;
                        non_sgr = true;
                    }
                },
                ScanState::CsiOther => {
                    non_sgr = true;
                    match b {
                        0x40..=0x7e | 0x18 | 0x1a => {
                            self.state = ScanState::Ground;
                        }
                        0x1b => {
                            self.state = ScanState::Esc;
                            self.sgr_len = 0;
                        }
                        _ => {}
                    }
                }
                ScanState::StringSeq { is_osc } => {
                    non_sgr = true;
                    match b {
                        0x07 if is_osc => self.state = ScanState::Ground,
                        0x18 | 0x1a => self.state = ScanState::Ground,
                        // Matches `vte-0.15.0`: ESC inside OSC/DCS/SOS/PM/APC
                        // enters State::Escape directly.
                        0x1b => {
                            self.state = ScanState::Esc;
                            self.sgr_len = 0;
                        }
                        _ => {}
                    }
                }
            }
        }
        ScanSummary {
            non_sgr,
            saw_sgr,
            scroll_event,
            private_csi_after_scroll,
        }
    }
}

#[inline]
fn slice_pair_byte(a: &[u8], b: &[u8], idx: usize) -> u8 {
    if idx < a.len() {
        a[idx]
    } else {
        b[idx - a.len()]
    }
}

/// Find the byte offset within `a ++ b` immediately after the `target`-th
/// `\r\n` scanning backwards from the end of `a ++ b`.
fn rfind_nth_crlf_end(a: &[u8], b: &[u8], target: usize) -> Option<usize> {
    if target == 0 {
        return Some(a.len() + b.len());
    }
    let mut found = 0usize;
    let mut next_is_lf = false;
    for (slice_base, slice) in [(a.len(), b), (0, a)] {
        let mut i = slice.len();
        while i > 0 {
            i -= 1;
            let byte = slice[i];
            if next_is_lf && byte == b'\r' {
                found += 1;
                if found == target {
                    return Some(slice_base + i + 2);
                }
            }
            next_is_lf = byte == b'\n';
        }
    }
    None
}

/// Find the byte offset within `a ++ b` (restricted to `0..limit`) right after
/// the last pure SGR reset (`\x1b[m` or `\x1b[0...0m` with no `;` or `:` operands).
fn rfind_pure_sgr_reset(a: &[u8], b: &[u8], limit: usize) -> Option<usize> {
    let b_limit = limit.saturating_sub(a.len()).min(b.len());
    let a_limit = limit.min(a.len());
    for (slice_base, slice) in [(a.len(), &b[..b_limit]), (0, &a[..a_limit])] {
        let mut j = slice.len();
        while j > 0 {
            let Some(pos) = slice[..j].iter().rposition(|&byte| byte == 0x1b) else {
                break;
            };
            let esc = slice_base + pos;
            j = pos;
            if esc + 2 < limit && slice_pair_byte(a, b, esc + 1) == b'[' {
                let mut k = esc + 2;
                let max_k = limit.min(esc + 2 + MAX_SGR_PARAM_LEN);
                while k < max_k && slice_pair_byte(a, b, k) == b'0' {
                    k += 1;
                }
                if k < limit && slice_pair_byte(a, b, k) == b'm' {
                    return Some(k + 1);
                }
            }
        }
    }
    None
}

/// Find the next `0x1b` byte in `a ++ b` within `[start .. limit)`.
fn find_esc_in_pair(a: &[u8], b: &[u8], start: usize, limit: usize) -> Option<usize> {
    if start >= limit {
        return None;
    }
    if start < a.len() {
        let a_end = limit.min(a.len());
        if let Some(rel) = find_esc(&a[start..a_end]) {
            return Some(start + rel);
        }
        if limit > a.len() {
            let b_end = limit - a.len();
            if let Some(rel) = find_esc(&b[..b_end]) {
                return Some(a.len() + rel);
            }
        }
        None
    } else {
        let b_start = start - a.len();
        let b_end = limit - a.len();
        find_esc(&b[b_start..b_end]).map(|rel| start + rel)
    }
}

/// Advance `state` across all pure SGR sequences starting in `[0 .. target_rel)`
/// of `a ++ b` (using bytes up to `a.len() + b.len()` as lookahead for any SGR
/// straddling `target_rel`). Returns the new relative cursor `>= target_rel`.
fn advance_sgr_across_pair(a: &[u8], b: &[u8], target_rel: usize, state: &mut SgrState) -> usize {
    let total = a.len() + b.len();
    let mut pos = if let Some(reset_end) = rfind_pure_sgr_reset(a, b, target_rel) {
        *state = SgrState::default();
        reset_end
    } else {
        0
    };
    let mut param_buf = [0u8; MAX_SGR_PARAM_LEN];
    while pos < target_rel {
        let Some(esc) = find_esc_in_pair(a, b, pos, target_rel) else {
            break;
        };
        if esc + 2 < total && slice_pair_byte(a, b, esc + 1) == b'[' {
            let mut k = esc + 2;
            let mut plen = 0usize;
            while k < total && plen < MAX_SGR_PARAM_LEN {
                let byte = slice_pair_byte(a, b, k);
                if byte.wrapping_sub(0x30) <= 0x0b {
                    param_buf[plen] = byte;
                    plen += 1;
                    k += 1;
                } else {
                    break;
                }
            }
            if k < total && slice_pair_byte(a, b, k) == b'm' {
                state.apply_params(&param_buf[..plen]);
                pos = k + 1;
                continue;
            }
        }
        pos = esc + 1;
    }
    pos.max(target_rel)
}

pub struct Screen {
    parser: vt100::Parser,
    journal: sync::Journal,
    size: PtySize,
    /// Journal byte offset up to which `self.parser` has caught up.
    vt_cursor: u64,
    /// Latest journal start known to retain a full screen and history of CRLF lines.
    safe_oldest: u64,
    scanner: EscapeScanner,
    pending_lazy_sgr: bool,
    /// Exact `vt100::Attrs` at journal offset `sgr_cursor` (always `>= journal.oldest()`).
    sgr_state: SgrState,
    sgr_cursor: u64,
    main_scroll: ScrollRegion,
    alt_scroll: ScrollRegion,
}

#[derive(Clone, Copy)]
pub enum AttachMode<'a> {
    Legacy,
    Sync(Option<&'a sync::Cursor>, bool),
}

impl Screen {
    pub fn head(&self) -> u64 {
        self.journal.head()
    }

    pub fn new(size: PtySize) -> Self {
        Self {
            parser: vt100::Parser::new(size.rows, size.cols, HISTORY),
            journal: sync::Journal::default(),
            size,
            vt_cursor: 0,
            safe_oldest: 0,
            scanner: EscapeScanner::default(),
            pending_lazy_sgr: false,
            sgr_state: SgrState::default(),
            sgr_cursor: 0,
            main_scroll: ScrollRegion::Full,
            alt_scroll: ScrollRegion::Full,
        }
    }

    fn cursor_outside_scroll_region(&self) -> bool {
        let region = if self.parser.screen().alternate_screen() {
            self.alt_scroll
        } else {
            self.main_scroll
        };
        match region {
            ScrollRegion::Full => false,
            ScrollRegion::Custom { top, bottom } => {
                let row = self.parser.screen().cursor_position().0;
                row < top || row > bottom
            }
            ScrollRegion::Unknown => true,
        }
    }

    fn update_scroll_regions(
        &mut self,
        was_alt: bool,
        is_alt: bool,
        event: ScrollEvent,
        private_csi_after_scroll: bool,
    ) {
        match event {
            ScrollEvent::None => {}
            ScrollEvent::Ris => {
                self.main_scroll = ScrollRegion::Full;
                self.alt_scroll = ScrollRegion::Full;
            }
            ScrollEvent::Ambiguous => {
                self.main_scroll = ScrollRegion::Unknown;
                self.alt_scroll = ScrollRegion::Unknown;
            }
            ScrollEvent::Decstbm { top, bottom } => {
                if private_csi_after_scroll && was_alt != is_alt {
                    self.main_scroll = ScrollRegion::Unknown;
                    self.alt_scroll = ScrollRegion::Unknown;
                } else {
                    let region = ScrollRegion::from_decstbm(top, bottom, self.size.rows);
                    if is_alt {
                        self.alt_scroll = region;
                    } else {
                        self.main_scroll = region;
                    }
                }
            }
        }
    }

    fn advance_sgr_to(&mut self, target: u64) {
        if target <= self.sgr_cursor {
            return;
        }
        if !self.pending_lazy_sgr {
            self.sgr_cursor = target;
            return;
        }
        let head = self.journal.head();
        let target = target.min(head);
        let lookahead_end = (target + (MAX_SGR_PARAM_LEN + 3) as u64).min(head);
        if let Some((a, b)) = self.journal.slices_range(self.sgr_cursor, lookahead_end) {
            let target_rel = (target - self.sgr_cursor) as usize;
            let new_rel = advance_sgr_across_pair(a, b, target_rel, &mut self.sgr_state);
            self.sgr_cursor += new_rel as u64;
        } else {
            self.sgr_cursor = target;
        }
    }

    pub fn process(&mut self, bytes: &[u8]) {
        // Chunk oversized direct calls (e.g. >1 MiB test slices) so no non-SGR
        // escape inside `bytes` can be evicted from `Journal::WINDOW` before
        // eager catch-up processes it. Real 8 KiB PTY reads pass through in one step.
        if bytes.len() <= DATA_CHUNK {
            self.process_chunk(bytes);
        } else {
            for chunk in bytes.chunks(DATA_CHUNK) {
                self.process_chunk(chunk);
            }
        }
    }

    fn process_chunk(&mut self, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        let was_alt = self.parser.screen().alternate_screen();
        let eager_scroll_region = self.cursor_outside_scroll_region();
        let pre_head = self.journal.head();
        let prev_partial = self.scanner.partial_len() as u64;
        let esc_start = pre_head.saturating_sub(prev_partial);

        let post_head = pre_head + bytes.len() as u64;
        let new_oldest = post_head.saturating_sub(sync::WINDOW as u64);
        if new_oldest > self.vt_cursor.max(self.safe_oldest) {
            // Long wrapped lines and CR-only progress updates can still depend on
            // the oldest byte. Parse before losing it unless enough complete lines
            // remain. Reserve scan headroom to avoid rescanning 1 MiB per small read.
            let start = new_oldest + (sync::WINDOW / 8) as u64;
            if !eager_scroll_region && let Some(cut) = self.trim_boundary(start, esc_start) {
                self.safe_oldest = cut - 2; // Keep the CRLF itself for catch_up_vt.
            } else {
                self.ensure_vt_caught_up();
            }
        }

        // Preserve exact SGR state for any bytes about to be evicted.
        if new_oldest > self.sgr_cursor {
            self.advance_sgr_to(new_oldest);
        }

        let sgr_state = &mut self.sgr_state;
        let sgr_cursor = &mut self.sgr_cursor;
        let summary = self.scanner.scan(bytes, |end_rel, params| {
            // If `sgr_cursor` already passed the `\x1b` starting this split SGR
            // (e.g. `ensure_vt_caught_up()` ran mid-SGR on an earlier chunk),
            // apply it here so `[sgr_cursor .. head]` never misses its effect.
            if *sgr_cursor > esc_start {
                sgr_state.apply_params(params);
                *sgr_cursor = pre_head + end_rel as u64;
            }
        });
        if summary.saw_sgr {
            self.pending_lazy_sgr = true;
        }
        self.journal.append(bytes);
        if summary.non_sgr || eager_scroll_region {
            if eager_scroll_region {
                self.catch_up_vt(pre_head, false);
            } else {
                self.catch_up_vt(esc_start, true);
            }
        }
        let is_alt = self.parser.screen().alternate_screen();
        self.update_scroll_regions(
            was_alt,
            is_alt,
            summary.scroll_event,
            summary.private_csi_after_scroll,
        );
        if was_alt || is_alt {
            self.journal.invalidate();
        }
    }

    fn ensure_vt_caught_up(&mut self) {
        let trim_cap = self
            .journal
            .head()
            .saturating_sub(self.scanner.partial_len() as u64);
        let allow_trim = !self.cursor_outside_scroll_region();
        self.catch_up_vt(trim_cap, allow_trim);
    }

    fn trim_boundary(&self, start: u64, end: u64) -> Option<u64> {
        let history = if self.parser.screen().alternate_screen() {
            0
        } else {
            HISTORY
        };
        let (a, b) = self.journal.slices_range(start, end)?;
        let offset = rfind_nth_crlf_end(a, b, history + usize::from(self.size.rows) + 2)?;
        Some(start + offset as u64)
    }

    fn catch_up_vt(&mut self, trim_cap: u64, allow_trim: bool) {
        let head = self.journal.head();
        if self.vt_cursor == head {
            return;
        }
        let oldest = self.journal.oldest();
        let expired = self.vt_cursor < oldest;
        let scan_start = self.vt_cursor.max(oldest);
        let trim_end = trim_cap.clamp(scan_start, head);
        let cut_offset = if allow_trim || expired {
            self.trim_boundary(scan_start, trim_end)
        } else {
            None
        };
        debug_assert!(!expired || cut_offset.is_some());

        if let Some(mut cut) = cut_offset {
            cut = cut.max(self.sgr_cursor);
            self.advance_sgr_to(cut);
            cut = cut.max(self.sgr_cursor);
            self.parser.process(b"\x18\r\n");
            let mut sgr_seq = Vec::with_capacity(32);
            self.sgr_state.emit_reset_and_apply(&mut sgr_seq);
            self.parser.process(&sgr_seq);
            if let Some((a, b)) = self.journal.slices_from(cut) {
                if !a.is_empty() {
                    self.parser.process(a);
                }
                if !b.is_empty() {
                    self.parser.process(b);
                }
            }
        } else if let Some((a, b)) = self.journal.slices_from(self.vt_cursor) {
            if !a.is_empty() {
                self.parser.process(a);
            }
            if !b.is_empty() {
                self.parser.process(b);
            }
        }

        self.vt_cursor = head;
        self.safe_oldest = head;
        self.sgr_cursor = head;
        self.sgr_state = SgrState::from_vt100(self.parser.screen());
        self.pending_lazy_sgr = false;
    }

    pub fn resize(&mut self, size: PtySize) {
        self.ensure_vt_caught_up();
        let old_rows = self.size.rows;
        if size.cols != self.size.cols || size.rows != self.size.rows {
            self.journal.invalidate();
        }
        self.parser.screen_mut().set_size(size.rows, size.cols);
        self.main_scroll = self.main_scroll.resize(old_rows, size.rows);
        self.alt_scroll = self.alt_scroll.resize(old_rows, size.rows);
        self.size = size;
    }

    fn history(&mut self) -> (Vec<u8>, bool) {
        self.ensure_vt_caught_up();
        let screen = self.parser.screen_mut();
        if screen.alternate_screen() {
            return (Vec::new(), false);
        }
        screen.set_scrollback(HISTORY);
        let mut left = screen.scrollback();
        let mut truncated = left == HISTORY;
        let mut lines = std::collections::VecDeque::new();
        let mut bytes = 0;
        while left > 0 {
            let count = left.min(usize::from(self.size.rows));
            // History may contain rows from a wider pre-rotation grid.
            for line in screen.rows(0, 300).take(count) {
                let mut row = line.into_bytes();
                row.extend(b"\r\n");
                bytes += row.len();
                lines.push_back(row);
                while bytes > sync::WINDOW {
                    bytes -= lines.pop_front().unwrap().len();
                    truncated = true;
                }
            }
            left -= count;
            screen.set_scrollback(left);
        }
        let mut text: Vec<u8> = lines.into_iter().flatten().collect();
        if !text.is_empty() {
            for _ in 1..self.size.rows {
                text.extend(b"\r\n");
            }
        }
        (text, truncated)
    }

    // Capture history and cursor under the same mutex as PTY output.
    fn sync(&mut self, generation: &str, cursor: Option<&sync::Cursor>) -> (u8, Vec<u8>, u64) {
        self.ensure_vt_caught_up();
        let mut gap = false;
        let delta = cursor.and_then(|c| {
            gap = c.generation != generation || self.journal.expired(c.offset);
            if gap
                || c.cols != self.size.cols
                || c.rows != self.size.rows
                || self.parser.screen().alternate_screen()
            {
                return None;
            }
            self.journal.delta(c.offset)
        });
        let head = self.journal.head();
        let mut buf = vec![u8::from(gap)];
        buf.extend(head.to_be_bytes());
        buf.extend(generation.as_bytes());
        buf.extend(self.size.cols.to_be_bytes());
        buf.extend(self.size.rows.to_be_bytes());
        let kind = if let Some(bytes) = delta {
            buf.extend(bytes);
            DELTA
        } else {
            let (history, truncated) = self.history();
            if truncated {
                buf[0] |= 2;
            }
            let (snapshot, _) = self.snapshot();
            if buf.len() + history.len() + snapshot.len() <= MAX_FRAME {
                buf.extend(history);
            } else {
                buf[0] |= 2;
            }
            // Android renders into a fresh engine. A second RIS would erase recovered history.
            buf.extend(&snapshot[6..]);
            FULL
        };
        (kind, buf, head)
    }

    pub fn initial(&mut self, generation: &str, mode: AttachMode<'_>) -> (u8, Vec<u8>, u64) {
        self.ensure_vt_caught_up();
        if let AttachMode::Sync(cursor, images) = mode {
            let (kind, mut bytes, head) = self.sync(generation, cursor);
            if images {
                bytes[0] |= upload::SUPPORTED | upload::RESUMABLE;
            }
            return (kind, bytes, head);
        }
        let (frame, head) = self.snapshot();
        (SNAPSHOT, frame, head)
    }

    fn resync(&mut self, generation: &str, mode: AttachMode<'_>) -> (u8, Vec<u8>, u64) {
        self.ensure_vt_caught_up();
        match mode {
            AttachMode::Legacy => {
                let (frame, head) = self.snapshot();
                (SNAPSHOT, frame, head)
            }
            AttachMode::Sync(_, images) => {
                let (snapshot, head) = self.snapshot();
                let mut flags = 1u8;
                if images {
                    flags |= upload::SUPPORTED | upload::RESUMABLE;
                }
                let mut buf = Vec::with_capacity(56 + snapshot.len().saturating_sub(6));
                buf.push(flags);
                buf.extend(head.to_be_bytes());
                buf.extend(generation.as_bytes());
                buf.extend(self.size.cols.to_be_bytes());
                buf.extend(self.size.rows.to_be_bytes());
                // Live-burst overflow emits only the visible screen (skipping 2,000-row
                // scrollback extraction under ScreenLock). Cold attach() and explicit
                // REFRESH still use initial() -> sync() for full scrollback recovery.
                buf.extend(&snapshot[6..]);
                (FULL, buf, head)
            }
        }
    }

    /// Produce the next wire frame for an attached stream at `cursor`, advancing
    /// `cursor` to match the frame payload. Falls back to a seamless resync
    /// (`FULL` for Sync, `SNAPSHOT` for Legacy) if the client fell beyond the
    /// retained `Journal::WINDOW` instead of killing the session.
    pub fn next_frame(
        &mut self,
        generation: &str,
        mode: AttachMode<'_>,
        cursor: &mut u64,
    ) -> Option<(u8, Vec<u8>)> {
        if *cursor == self.journal.head() {
            return None;
        }
        if let Some(chunk) = self.journal.read_capped(*cursor, DATA_CHUNK) {
            *cursor += chunk.len() as u64;
            return Some((DATA, chunk));
        }
        let (kind, frame, head) = self.resync(generation, mode);
        *cursor = head;
        Some((kind, frame))
    }

    // Take the snapshot and cursor offset under the same lock as process().
    fn snapshot(&mut self) -> (Vec<u8>, u64) {
        self.ensure_vt_caught_up();
        let screen = self.parser.screen();
        let mut buf = Vec::new();
        buf.extend(self.size.cols.to_be_bytes());
        buf.extend(self.size.rows.to_be_bytes());
        buf.extend(b"\x1bc");
        if screen.alternate_screen() {
            buf.extend(b"\x1b[?1049h");
        }
        buf.extend(screen.state_formatted());
        (buf, self.journal.head())
    }
}

#[cfg(test)]
mod replay;
#[cfg(test)]
mod screen_tests;

#[cfg(test)]
pub(super) fn overflow_bytes() -> Vec<u8> {
    let line =
        b"\x1b[33mWARN\x1b[0m overflow-line-0123456789abcdef0123456789abcdef0123456789abcdef\r\n";
    let mut flood = Vec::with_capacity(sync::WINDOW + 65536);
    while flood.len() < sync::WINDOW + 65536 {
        flood.extend_from_slice(line);
    }

    flood
}
