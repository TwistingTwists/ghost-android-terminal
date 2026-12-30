use anyhow::{Context, Result, ensure};
use ghost_link::*;
use portable_pty::{ChildKiller, CommandBuilder, MasterPty, PtySize, native_pty_system};
use std::{
    io::{Read, Write},
    path::Path,
    sync::{
        Arc, Condvar, Mutex, MutexGuard,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
    thread,
    time::Duration,
};
use tokio::sync::{Notify, mpsc, watch};

const HISTORY: usize = 2000;
const DATA_CHUNK: usize = 65536;
const OUTPUT_COALESCE_WINDOW: Duration = Duration::from_millis(2);
const RESYNC_PACE_WINDOW: Duration = Duration::from_millis(16);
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
        let bottom = if bottom_param == 0 { rows } else { bottom_param } - 1;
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
    let ptr = unsafe {
        libc::memchr(
            haystack.as_ptr().add(i).cast(),
            0x1b,
            len - i,
        )
    };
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
    fn scan(
        &mut self,
        bytes: &[u8],
        mut on_split_sgr: impl FnMut(usize, &[u8]),
    ) -> ScanSummary {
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

/// Find the byte offset within `a ++ b` immediately after the `target`-th `\n`
/// scanning backwards from the end of `a ++ b`.
fn rfind_nth_lf_end(a: &[u8], b: &[u8], target: usize) -> Option<usize> {
    if target == 0 {
        return Some(a.len() + b.len());
    }
    let mut found = 0usize;
    for (slice_base, slice) in [(a.len(), b), (0, a)] {
        let mut i = slice.len();
        while i > 0 {
            i -= 1;
            if slice[i] == b'\n' {
                found += 1;
                if found == target {
                    return Some(slice_base + i + 1);
                }
            }
        }
    }
    None
}

/// Advance past any partial SGR tail or UTF-8 continuation bytes at the start
/// of an expired journal window so `vt100` begins on a clean character boundary.
fn align_expired_start(a: &[u8], b: &[u8], pending_sgr: bool) -> usize {
    let total = a.len() + b.len();
    let mut start = 0usize;
    if pending_sgr && total > 0 {
        let first = slice_pair_byte(a, b, 0);
        if first != 0x1b
            && (first == b'[' || (0x30..=0x3b).contains(&first) || first == b'm')
        {
            let mut k = usize::from(first == b'[');
            let limit = total.min(MAX_SGR_PARAM_LEN + 2);
            while k < limit && (0x30..=0x3b).contains(&slice_pair_byte(a, b, k)) {
                k += 1;
            }
            if k < limit && slice_pair_byte(a, b, k) == b'm' {
                start = k + 1;
            }
        }
    }
    let utf8_limit = (start + 3).min(total);
    while start < utf8_limit && (slice_pair_byte(a, b, start) & 0xc0) == 0x80 {
        start += 1;
    }
    start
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
fn advance_sgr_across_pair(
    a: &[u8],
    b: &[u8],
    target_rel: usize,
    state: &mut SgrState,
) -> usize {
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

struct Screen {
    parser: vt100::Parser,
    journal: sync::Journal,
    size: PtySize,
    /// Journal byte offset up to which `self.parser` has caught up.
    vt_cursor: u64,
    scanner: EscapeScanner,
    pending_lazy_sgr: bool,
    /// Exact `vt100::Attrs` at journal offset `sgr_cursor` (always `>= journal.oldest()`).
    sgr_state: SgrState,
    sgr_cursor: u64,
    main_scroll: ScrollRegion,
    alt_scroll: ScrollRegion,
}

/// Mutex wrapper preventing the tight PTY reader loop from starving async
/// control-plane and stream-drain callers (`RESIZE`, `REFRESH`, `attach`, and
/// live chunk reads).
///
/// Lock ordering: priority callers may briefly acquire `gate` while holding
/// `screen` (solely to wake the reader when `waiters` drops to 0); the reader
/// only acquires `gate` BEFORE acquiring `screen`, never while holding `screen`.
struct ScreenLock {
    screen: Mutex<Screen>,
    waiters: AtomicUsize,
    gate: Mutex<()>,
    gate_cv: Condvar,
    #[cfg(test)]
    priority_locks: AtomicUsize,
}

struct WaiterToken<'a>(&'a ScreenLock);
impl Drop for WaiterToken<'_> {
    fn drop(&mut self) {
        if self.0.waiters.fetch_sub(1, Ordering::AcqRel) == 1 {
            let _g = self.0.gate.lock().unwrap_or_else(|e| e.into_inner());
            self.0.gate_cv.notify_all();
        }
    }
}

impl ScreenLock {
    fn new(screen: Screen) -> Self {
        Self {
            screen: Mutex::new(screen),
            waiters: AtomicUsize::new(0),
            gate: Mutex::new(()),
            gate_cv: Condvar::new(),
            #[cfg(test)]
            priority_locks: AtomicUsize::new(0),
        }
    }

    fn lock_reader(&self) -> MutexGuard<'_, Screen> {
        if self.waiters.load(Ordering::Acquire) > 0 {
            let mut g = self.gate.lock().unwrap_or_else(|e| e.into_inner());
            while self.waiters.load(Ordering::Acquire) > 0 {
                g = self.gate_cv.wait(g).unwrap_or_else(|e| e.into_inner());
            }
        }
        self.screen.lock().unwrap()
    }

    fn lock_priority(&self) -> MutexGuard<'_, Screen> {
        #[cfg(test)]
        self.priority_locks.fetch_add(1, Ordering::Relaxed);
        self.waiters.fetch_add(1, Ordering::AcqRel);
        let _token = WaiterToken(self);
        self.screen.lock().unwrap()
    }
}

#[derive(Clone, Copy)]
pub enum AttachMode<'a> {
    Legacy,
    Sync(Option<&'a sync::Cursor>, bool),
}

impl Screen {
    fn new(size: PtySize) -> Self {
        Self {
            parser: vt100::Parser::new(size.rows, size.cols, HISTORY),
            journal: sync::Journal::default(),
            size,
            vt_cursor: 0,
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

    fn process(&mut self, bytes: &[u8]) {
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

        // Preserve exact SGR state for any bytes about to be evicted from `Journal::WINDOW`.
        let post_head = pre_head + bytes.len() as u64;
        let new_oldest = post_head.saturating_sub(sync::WINDOW as u64);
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

    fn catch_up_vt(&mut self, trim_cap: u64, allow_trim: bool) {
        let head = self.journal.head();
        if self.vt_cursor == head {
            return;
        }
        let oldest = self.journal.oldest();
        let expired = self.vt_cursor < oldest;
        let scan_start = self.vt_cursor.max(oldest);
        let trim_end = trim_cap.clamp(scan_start, head);
        let target_lines = if self.parser.screen().alternate_screen() {
            usize::from(self.size.rows) + 2
        } else {
            HISTORY + usize::from(self.size.rows) + 2
        };

        let mut cut_offset = None;
        let mut needs_newline_prefix = false;
        if (allow_trim || expired)
            && let Some((a, b)) = self.journal.slices_range(scan_start, trim_end)
        {
            if let Some(rel) = rfind_nth_crlf_end(a, b, target_lines) {
                let candidate = scan_start + rel as u64;
                if candidate > self.vt_cursor {
                    cut_offset = Some(candidate);
                    needs_newline_prefix = true;
                }
            } else if expired {
                if let Some(rel) = rfind_nth_lf_end(a, b, target_lines) {
                    cut_offset = Some(scan_start + rel as u64);
                    needs_newline_prefix = true;
                } else {
                    let aligned = align_expired_start(a, b, self.pending_lazy_sgr);
                    cut_offset = Some(scan_start + aligned as u64);
                }
            }
        }

        if let Some(mut cut) = cut_offset {
            cut = cut.max(self.sgr_cursor);
            self.advance_sgr_to(cut);
            cut = cut.max(self.sgr_cursor);
            if needs_newline_prefix {
                self.parser.process(b"\x18\r\n");
            } else {
                self.parser.process(b"\x18");
            }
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
        self.sgr_cursor = head;
        self.sgr_state = SgrState::from_vt100(self.parser.screen());
        self.pending_lazy_sgr = false;
    }

    fn resize(&mut self, size: PtySize) {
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

    fn initial(&mut self, generation: &str, mode: AttachMode<'_>) -> (u8, Vec<u8>, u64) {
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
    fn next_frame(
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
pub struct Session {
    pub owner: String,
    activity: ghost_link::files::Activity,
    pub pid: u32,
    pub generation: String,
    pub ended: Arc<AtomicBool>,
    ended_tx: watch::Sender<bool>,
    writer_lock: tokio::sync::Mutex<()>,
    active_phone: Mutex<Option<tokio::sync::oneshot::Sender<()>>>,
    master: Mutex<Box<dyn MasterPty + Send>>,
    writer: mpsc::Sender<Vec<u8>>,
    killer: Mutex<Box<dyn ChildKiller + Send + Sync>>,
    screen: Arc<ScreenLock>,
    journal_head: Arc<AtomicU64>,
    notify: Arc<Notify>,
}
impl Session {
    pub(super) fn recently_interactive(&self, peer: &str) -> bool {
        self.owner == peer && self.activity.recent()
    }

    pub fn open(session_id: &str, owner: String, home_dir: &Path) -> Result<Self> {
        let generation = nonce()?;
        let mut cmd = CommandBuilder::new_default_prog();
        cmd.env("TERM", "xterm-256color");
        if owner == "local" {
            cmd.env_remove("GHOST_LINK_SESSION");
            cmd.env_remove("GHOST_LINK_GENERATION");
        } else {
            cmd.env("GHOST_LINK_SESSION", session_id);
            cmd.env("GHOST_LINK_GENERATION", &generation);
        }
        if !home_dir.as_os_str().is_empty() {
            cmd.env("GHOST_LINK_HOME", home_dir);
        }
        Self::open_command(cmd, owner, generation)
    }

    fn open_command(cmd: CommandBuilder, owner: String, generation: String) -> Result<Self> {
        let size = PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        };
        let pair = native_pty_system().openpty(size)?;
        let mut reader = pair.master.try_clone_reader()?;
        let mut sink = pair.master.take_writer()?;
        let mut child = pair.slave.spawn_command(cmd)?;
        drop(pair.slave);
        let pid = child.process_id().context("no PID")?;
        let killer = Mutex::new(child.clone_killer());
        let ended = Arc::new(AtomicBool::new(false));
        let done = ended.clone();
        let (ended_tx, _ended_rx) = watch::channel(false);
        let ended_tx_reader = ended_tx.clone();
        let screen = Arc::new(ScreenLock::new(Screen::new(size)));
        let journal_head = Arc::new(AtomicU64::new(0));
        let notify = Arc::new(Notify::new());
        let output = screen.clone();
        let head_writer = journal_head.clone();
        let notify_reader = notify.clone();
        thread::spawn(move || {
            let mut buf = [0; 8192];
            while let Ok(n) = reader.read(&mut buf) {
                if n == 0 {
                    break;
                }
                {
                    let mut state = output.lock_reader();
                    state.process(&buf[..n]);
                    head_writer.store(state.journal.head(), Ordering::Release);
                }
                notify_reader.notify_waiters();
            }
            done.store(true, Ordering::Release);
            ended_tx_reader.send_replace(true);
            notify_reader.notify_waiters();
        });
        thread::spawn(move || {
            let _ = child.wait();
        });
        let (writer, mut rx) = mpsc::channel::<Vec<u8>>(16);
        thread::spawn(move || {
            while let Some(bytes) = rx.blocking_recv() {
                if sink.write_all(&bytes).is_err() {
                    break;
                }
            }
        });
        Ok(Self {
            owner,
            pid,
            generation,
            activity: Default::default(),
            ended,
            ended_tx,
            writer_lock: tokio::sync::Mutex::new(()),
            active_phone: Mutex::new(None),
            master: Mutex::new(pair.master),
            writer,
            killer,
            screen,
            journal_head,
            notify,
        })
    }
    pub fn subscribe_ended(&self) -> watch::Receiver<bool> {
        self.ended_tx.subscribe()
    }
    pub fn terminate(&self) -> Result<()> {
        if !self.ended.load(Ordering::Acquire) {
            self.killer.lock().unwrap().kill()?;
        }
        self.ended.store(true, Ordering::Release);
        self.ended_tx.send_replace(true);
        self.notify.notify_waiters();
        Ok(())
    }
    fn resize(&self, b: &[u8]) -> Result<()> {
        ensure!(b.len() == 4, "invalid resize");
        let cols = u16::from_be_bytes([b[0], b[1]]);
        let rows = u16::from_be_bytes([b[2], b[3]]);
        ensure!(
            (2..=300).contains(&cols) && (2..=150).contains(&rows),
            "invalid dimensions"
        );
        let mut state = self.screen.lock_priority();
        let size = PtySize {
            rows,
            cols,
            pixel_width: 0,
            pixel_height: 0,
        };
        self.master.lock().unwrap().resize(size)?;
        state.resize(size);
        Ok(())
    }
    pub async fn attach(
        &self,
        peer: &str,
        input: &mut Reader,
        out: &mut Writer,
        mode: AttachMode<'_>,
    ) -> Result<()> {
        if peer == "local" {
            let Ok(_writer) = self.writer_lock.try_lock() else {
                return write(out, ERROR, b"Session already attached").await;
            };
            return self.interact(input, out, mode).await;
        }
        ensure!(peer == self.owner, "Session unavailable");
        // Only the same authorized phone may supersede its previous connection.
        // Dropping its sender cancels the old task even during a blocked write.
        let (cancel, superseded) = tokio::sync::oneshot::channel();
        *self.active_phone.lock().unwrap() = Some(cancel);
        tokio::select! {
            biased;
            _ = superseded => Ok(()),
            result = async {
                let Ok(_writer) = tokio::time::timeout(Duration::from_secs(2), self.writer_lock.lock()).await else {
                    return write(out, ERROR, b"Session already attached").await;
                };
                self.interact(input, out, mode).await
            } => result,
        }
    }

    async fn handle_control(
        &self,
        out: &mut Writer,
        mode: AttachMode<'_>,
        kind: u8,
        cursor: &mut u64,
    ) -> Result<()> {
        if kind == PING {
            if matches!(mode, AttachMode::Sync(..)) {
                let head = self.journal_head.load(Ordering::Acquire);
                write(out, HEAD, &head.to_be_bytes()).await?;
            }
            write(out, PONG, &[]).await?;
        } else {
            let refresh_mode = match mode {
                AttachMode::Legacy => AttachMode::Legacy,
                AttachMode::Sync(_, images) => AttachMode::Sync(None, images),
            };
            let (kind, snapshot, next) = self
                .screen
                .lock_priority()
                .initial(&self.generation, refresh_mode);
            *cursor = next;
            write(out, kind, &snapshot).await?;
        }
        Ok(())
    }

    async fn interact(
        &self,
        input: &mut Reader,
        out: &mut Writer,
        mode: AttachMode<'_>,
    ) -> Result<()> {
        self.interact_with_windows(input, out, mode, OUTPUT_COALESCE_WINDOW, RESYNC_PACE_WINDOW)
            .await
    }

    #[cfg(test)]
    async fn interact_with_coalesce(
        &self,
        input: &mut Reader,
        out: &mut Writer,
        mode: AttachMode<'_>,
        coalesce_window: Duration,
    ) -> Result<()> {
        self.interact_with_windows(input, out, mode, coalesce_window, RESYNC_PACE_WINDOW)
            .await
    }

    async fn interact_with_windows(
        &self,
        input: &mut Reader,
        out: &mut Writer,
        mode: AttachMode<'_>,
        coalesce_window: Duration,
        resync_pace_window: Duration,
    ) -> Result<()> {
        ensure!(!self.ended.load(Ordering::Acquire), "Session ended");
        let (kind, snapshot, mut cursor) =
            self.screen.lock_priority().initial(&self.generation, mode);
        write(out, OK, self.generation.as_bytes()).await?;
        write(out, kind, &snapshot).await?;
        let (actions, mut events) = mpsc::channel(8);
        let (flush_tx, mut flush_rx) = watch::channel(0u64);
        let mut ended_rx = self.subscribe_ended();
        // Never cancel a partially read length prefix when terminal output arrives.
        let incoming = async {
            loop {
                let (kind, b) =
                    tokio::time::timeout(Duration::from_secs(40), read(input)).await??;
                match kind {
                    DATA => {
                        self.activity.input();
                        self.writer.send(b).await?;
                        flush_tx.send_modify(|n| *n = n.wrapping_add(1));
                    }
                    RESIZE => {
                        self.resize(&b)?;
                        flush_tx.send_modify(|n| *n = n.wrapping_add(1));
                    }
                    REFRESH | PING => actions.send(kind).await?,
                    DETACH => return Ok::<(), anyhow::Error>(()),
                    _ => anyhow::bail!("invalid input"),
                }
            }
        };
        let outgoing = async {
            let mut last_data_send: Option<tokio::time::Instant> = None;
            let mut last_resync: Option<tokio::time::Instant> = None;
            loop {
                // Prioritize pending control replies (PING/REFRESH) even under a continuous flood.
                while let Ok(kind) = events.try_recv() {
                    self.handle_control(out, mode, kind, &mut cursor).await?;
                    if kind == REFRESH {
                        last_data_send = None;
                        last_resync = None;
                    }
                }

                // Interactive input or resize clears any active follow-up batching or resync
                // pacing window so keystroke echoes and post-resize redraws go out immediately.
                if flush_rx.has_changed().unwrap_or(false) {
                    let _ = flush_rx.borrow_and_update();
                    last_data_send = None;
                    last_resync = None;
                }

                // Register before inspecting journal_head/ended so no concurrent
                // write or PTY exit can lose a wakeup.
                let notified = self.notify.notified();
                tokio::pin!(notified);
                notified.as_mut().enable();

                let head = self.journal_head.load(Ordering::Acquire);
                let available = head.saturating_sub(cursor);
                let ended = *ended_rx.borrow_and_update() || self.ended.load(Ordering::Acquire);

                if available > 0 {
                    // Pace consecutive live-overflow resyncs to ~60 Hz during a sustained flood
                    // without holding ScreenLock or waking on every PTY chunk, while keeping
                    // PING, REFRESH, RESIZE, interactive DATA, and PTY EOF immediately responsive.
                    let resync_until = if available > sync::WINDOW as u64
                        && !resync_pace_window.is_zero()
                        && !ended
                    {
                        last_resync
                            .map(|last| last + resync_pace_window)
                            .filter(|&deadline| deadline > tokio::time::Instant::now())
                    } else {
                        None
                    };

                    if let Some(deadline) = resync_until {
                        let sleep = tokio::time::sleep_until(deadline);
                        tokio::pin!(sleep);
                        let mut handled_control = false;
                        loop {
                            tokio::select! {
                                biased;
                                Some(kind) = events.recv() => {
                                    self.handle_control(out, mode, kind, &mut cursor).await?;
                                    if kind == REFRESH {
                                        last_data_send = None;
                                        last_resync = None;
                                    }
                                    handled_control = true;
                                    break;
                                }
                                Ok(()) = flush_rx.changed() => {
                                    let _ = flush_rx.borrow_and_update();
                                    last_data_send = None;
                                    last_resync = None;
                                    break;
                                }
                                Ok(()) = ended_rx.changed() => {
                                    if *ended_rx.borrow_and_update() {
                                        break;
                                    }
                                }
                                _ = &mut sleep => break,
                            }
                        }
                        if handled_control {
                            continue;
                        }
                    }

                    // Send immediately when idle (>= coalesce_window since previous send or
                    // first frame), when a full DATA_CHUNK is already buffered, or on PTY EOF.
                    let coalesce_until = if !coalesce_window.is_zero()
                        && available < DATA_CHUNK as u64
                        && !ended
                    {
                        last_data_send
                            .map(|last| last + coalesce_window)
                            .filter(|&deadline| deadline > tokio::time::Instant::now())
                    } else {
                        None
                    };

                    if let Some(deadline) = coalesce_until {
                        let sleep = tokio::time::sleep_until(deadline);
                        tokio::pin!(sleep);
                        let mut handled_control = false;
                        loop {
                            tokio::select! {
                                biased;
                                Some(kind) = events.recv() => {
                                    self.handle_control(out, mode, kind, &mut cursor).await?;
                                    if kind == REFRESH {
                                        last_data_send = None;
                                        last_resync = None;
                                    }
                                    handled_control = true;
                                    break;
                                }
                                Ok(()) = flush_rx.changed() => {
                                    let _ = flush_rx.borrow_and_update();
                                    last_data_send = None;
                                    last_resync = None;
                                    break;
                                }
                                _ = &mut sleep => break,
                                _ = &mut notified => {
                                    notified.set(self.notify.notified());
                                    notified.as_mut().enable();
                                    let head = self.journal_head.load(Ordering::Acquire);
                                    if head.saturating_sub(cursor) >= DATA_CHUNK as u64
                                        || self.ended.load(Ordering::Acquire)
                                    {
                                        break;
                                    }
                                }
                            }
                        }
                        if handled_control {
                            continue;
                        }
                    }

                    while let Ok(kind) = events.try_recv() {
                        self.handle_control(out, mode, kind, &mut cursor).await?;
                        if kind == REFRESH {
                            last_data_send = None;
                            last_resync = None;
                        }
                    }

                    if cursor != self.journal_head.load(Ordering::Acquire) {
                        let frame = self.screen.lock_priority().next_frame(
                            &self.generation,
                            mode,
                            &mut cursor,
                        );
                        if let Some((kind, payload)) = frame {
                            write(out, kind, &payload).await?;
                            let now = tokio::time::Instant::now();
                            last_data_send = Some(now);
                            if kind != DATA {
                                last_resync = Some(now);
                            }
                            continue;
                        }
                    }
                    continue;
                }

                if ended {
                    // Re-check journal_head after observing ended=true to guarantee
                    // any bytes written immediately prior to EOF are drained first.
                    if cursor != self.journal_head.load(Ordering::Acquire) {
                        continue;
                    }
                    write(out, DETACH, &[]).await?;
                    return Ok::<(), anyhow::Error>(());
                }

                tokio::select! {
                    biased;
                    Some(kind) = events.recv() => {
                        self.handle_control(out, mode, kind, &mut cursor).await?;
                        if kind == REFRESH {
                            last_data_send = None;
                            last_resync = None;
                        }
                    }
                    _ = &mut notified => {}
                }
            }
        };
        tokio::select! {result=incoming=>result,result=outgoing=>result}
    }
}

#[test]
fn idle_alternate_screen_restores_cursor_style_and_wide_cells() {
    let mut screen = Screen::new(PtySize {
        rows: 24,
        cols: 80,
        pixel_width: 0,
        pixel_height: 0,
    });
    screen
        .parser
        .process("\x1b[?1049h\x1b[5;8H\x1b[32m界TUI\x1b[?25l".as_bytes());
    let (bytes, mut cursor) = screen.snapshot();
    let mut next = vt100::Parser::new(24, 80, 0);
    next.process(&bytes[4..]);
    assert!(next.screen().alternate_screen());
    assert!(next.screen().hide_cursor());
    assert_eq!(
        screen.parser.screen().cursor_position(),
        next.screen().cursor_position()
    );
    assert_eq!(screen.parser.screen().contents(), next.screen().contents());
    assert_eq!(screen.parser.screen().fgcolor(), next.screen().fgcolor());
    screen.process(&[1]);
    let (kind, chunk) = screen
        .next_frame("gen", AttachMode::Legacy, &mut cursor)
        .unwrap();
    assert_eq!(kind, DATA);
    assert_eq!(chunk, vec![1]);
}

#[cfg(test)]
mod sync_tests {
    use super::*;

    fn screen() -> Screen {
        Screen::new(PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        })
    }
    fn cursor(generation: &str, offset: u64) -> sync::Cursor {
        sync::Cursor {
            generation: generation.to_owned(),
            offset,
            cols: 80,
            rows: 24,
        }
    }
    fn sh_session(script: &str) -> Result<Arc<Session>> {
        let mut cmd = CommandBuilder::new("/bin/sh");
        cmd.arg("-c");
        cmd.arg(script);
        cmd.env("TERM", "xterm-256color");
        Ok(Arc::new(Session::open_command(
            cmd,
            "phone".into(),
            nonce()?,
        )?))
    }

    #[test]
    fn disconnect_mid_escape_and_unicode_without_duplication() {
        let generation = nonce().unwrap();
        let mut host = screen();
        let mut local = vt100::Parser::new(24, 80, HISTORY);
        let data = "before\r\n\x1b[1;32m界😀\x1b[0mafter\r\n".as_bytes();
        for cut in 0..=data.len() {
            host.process(&data[..cut]);
            local.process(&data[..cut]);
            let start = cursor(&generation, host.journal.head());
            host.process(&data[cut..]);
            let (kind, delta, mut live_cursor) = host.sync(&generation, Some(&start));
            assert_eq!(kind, DELTA);
            assert_eq!(&delta[56..], &data[cut..]);
            local.process(&delta[56..]);
            host.process(b"live");
            let (live_kind, live_bytes) = host
                .next_frame(&generation, AttachMode::Sync(None, true), &mut live_cursor)
                .unwrap();
            assert_eq!(live_kind, DATA);
            local.process(&live_bytes);
            host.ensure_vt_caught_up();
            assert_eq!(local.screen().contents(), host.parser.screen().contents());
        }
    }

    #[test]
    fn ten_thousand_lines_truncation_and_geometry_mismatch() {
        let mut host = screen();
        let generation = nonce().unwrap();
        for i in 0..10000 {
            host.process(format!("line-{i:05}\r\n").as_bytes());
        }
        let (kind, delta, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
        assert_eq!(kind, DELTA);
        assert_eq!(delta.len(), 56 + 120000);
        let (kind, full, _) = host.sync(&generation, None);
        assert_eq!(kind, FULL);
        assert_eq!(full[0], 2);
        let mut restored = vt100::Parser::new(24, 80, HISTORY);
        restored.process(&full[56..]);
        assert_eq!(
            restored.screen().contents(),
            host.parser.screen().contents()
        );
        restored.screen_mut().set_scrollback(HISTORY);
        assert_eq!(restored.screen().scrollback(), HISTORY);
        assert!(restored.screen().contents().starts_with("line-07977"));
        let mut wrong = cursor(&generation, host.journal.head());
        wrong.cols = 81;
        assert_eq!(host.sync(&generation, Some(&wrong)).0, FULL);
        assert_eq!(
            host.sync(&generation, Some(&cursor("other", 0))).1[0] & 1,
            1
        );
        host.process(&vec![b'x'; sync::WINDOW + 1]);
        let (kind, full, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
        assert_eq!(kind, FULL);
        assert_eq!(full[0] & 1, 1);
    }

    #[test]
    fn alternate_screen_uses_fresh_snapshot() {
        let mut host = screen();
        let generation = nonce().unwrap();
        host.process(b"\x1b[?1049h\x1b[2;3Heditor");
        let (kind, full, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
        assert_eq!(kind, FULL);
        let mut restored = vt100::Parser::new(24, 80, 0);
        restored.process(&full[56..]);
        assert!(restored.screen().alternate_screen());
        assert_eq!(
            restored.screen().contents(),
            host.parser.screen().contents()
        );
    }

    #[test]
    fn alt_screen_mid_burst_streams_live_and_resyncs_cleanly_on_overflow() {
        let generation = nonce().unwrap();
        let mut host = screen();
        let mut sync_cursor = host.journal.head();
        let mut legacy_cursor = host.journal.head();

        // 1. Within-window alt-screen transition + interactive keystrokes stream
        // cleanly as DATA without triggering FULL/SNAPSHOT resets on every frame.
        host.process(b"shell$ vim\r\n\x1b[?1049h\x1b[2;4Hhello-alt");
        let (k_sync, d_sync) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
            .unwrap();
        assert_eq!(k_sync, DATA);
        assert!(
            d_sync
                .windows(b"\x1b[?1049h".len())
                .any(|w| w == b"\x1b[?1049h")
        );
        let (k_leg, d_leg) = host
            .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
            .unwrap();
        assert_eq!(k_leg, DATA);
        assert_eq!(d_sync, d_leg);

        host.process(b"\x1b[3;4Hedit");
        let (k_sync2, _) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
            .unwrap();
        assert_eq!(k_sync2, DATA);
        let (k_leg2, _) = host
            .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
            .unwrap();
        assert_eq!(k_leg2, DATA);

        // 2. When a slow consumer falls >1 MiB behind while in alt-screen,
        // Sync gets a seamless FULL (with cursor-lost bit + alt-screen state)
        // and Legacy gets SNAPSHOT (never FULL) restoring the alt-screen.
        let flood = vec![b'a'; 65536];
        for _ in 0..18 {
            host.process(&flood);
        }
        host.process(b"\x1b[2J\x1b[4;2HFINAL-ALT-STATE");

        let (kind, full) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
            .unwrap();
        assert_eq!(kind, FULL);
        assert_eq!(full[0] & 1, 1, "expected cursor-lost gap flag");
        assert_eq!(
            full[0] & (upload::SUPPORTED | upload::RESUMABLE),
            upload::SUPPORTED | upload::RESUMABLE
        );
        let reported_offset = u64::from_be_bytes(full[1..9].try_into().unwrap());
        assert_eq!(reported_offset, host.journal.head());
        assert_eq!(sync_cursor, host.journal.head());
        let mut sync_vt = vt100::Parser::new(24, 80, 0);
        sync_vt.process(&full[56..]);
        assert!(sync_vt.screen().alternate_screen());
        assert!(sync_vt.screen().contents().contains("FINAL-ALT-STATE"));

        let (kind, snap) = host
            .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
            .unwrap();
        assert_eq!(kind, SNAPSHOT);
        assert_eq!(legacy_cursor, host.journal.head());
        let mut legacy_vt = vt100::Parser::new(24, 80, 0);
        legacy_vt.process(&snap[4..]);
        assert!(legacy_vt.screen().alternate_screen());
        assert!(legacy_vt.screen().contents().contains("FINAL-ALT-STATE"));
    }

    #[test]
    fn screen_lock_priority_caller_not_starved_under_tight_reader_loop() {
        let lock = Arc::new(ScreenLock::new(screen()));
        let stop = Arc::new(AtomicBool::new(false));
        let reader_iters = Arc::new(AtomicUsize::new(0));
        let started = Arc::new(std::sync::Barrier::new(2));
        let l_reader = lock.clone();
        let s_reader = stop.clone();
        let iters_reader = reader_iters.clone();
        let started_reader = started.clone();
        // Saturate ScreenLock in a tight loop simulating continuous PTY scrolling + VT work
        // so lock_reader actually holds the lock during contention.
        let chunk = "\x1b[1;1H\n".repeat(512).into_bytes();
        let reader = thread::spawn(move || {
            started_reader.wait();
            while !s_reader.load(Ordering::Relaxed) {
                let mut st = l_reader.lock_reader();
                st.process(&chunk);
                iters_reader.fetch_add(1, Ordering::Release);
            }
        });

        started.wait();
        // Ensure reader is actively spinning before contending.
        while reader_iters.load(Ordering::Acquire) == 0 {
            thread::yield_now();
        }
        for _ in 0..20 {
            let before = reader_iters.load(Ordering::Acquire);
            let guard = lock.lock_priority();
            let after = reader_iters.load(Ordering::Acquire);
            let _ = guard.journal.head();
            drop(guard);
            // Reader may finish at most its in-flight iteration (and at most one
            // edge-raced acquire before observing waiters > 0) before yielding.
            assert!(
                after - before <= 2,
                "priority caller starved across {} reader iterations",
                after - before
            );
            // Let reader advance at least one iteration before the next contention check.
            while reader_iters.load(Ordering::Acquire) == after {
                thread::yield_now();
            }
        }
        stop.store(true, Ordering::Relaxed);
        reader.join().unwrap();
    }

    /// Deterministically pause a test consumer until the PTY has advanced past
    /// `target_head` (or exited), forcing >Journal::WINDOW lag without wall-clock sleeps.
    async fn wait_for_journal_advance(session: &Session, target_head: u64) {
        loop {
            let notified = session.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if session.journal_head.load(Ordering::Acquire) >= target_head
                || session.ended.load(Ordering::Acquire)
            {
                return;
            }
            notified.await;
        }
    }

    #[tokio::test]
    async fn slow_consumer_survives_1mib_and_8mib_bursts_in_sync_and_legacy() -> Result<()> {
        for (size_bytes, label) in [(1024 * 1024usize, "1M"), (8 * 1024 * 1024usize, "8M")] {
            for is_sync in [true, false] {
                let marker = format!("__END_{label}_{is_sync}__");
                // Wait for one client input byte so attach completes before the burst starts.
                let script = format!(
                    "dd bs=1 count=1 >/dev/null 2>&1; head -c {size_bytes} /dev/zero | tr '\\0' 'A'; printf '\\n{marker}\\n'"
                );
                let session = sh_session(&script)?;
                let (client_io, server_io) = tokio::io::duplex(16384);
                let (mut cr, mut cw) = tokio::io::split(client_io);
                let (sr, sw) = tokio::io::split(server_io);
                let s2 = session.clone();
                let server = tokio::spawn(async move {
                    let mut r: Reader = Box::new(sr);
                    let mut w: Writer = Box::new(sw);
                    let mode = if is_sync {
                        AttachMode::Sync(None, true)
                    } else {
                        AttachMode::Legacy
                    };
                    s2.attach("phone", &mut r, &mut w, mode).await
                });

                let (k1, _) = read(&mut cr).await?;
                assert_eq!(k1, OK);
                let (k2, initial) = read(&mut cr).await?;
                assert_eq!(k2, if is_sync { FULL } else { SNAPSHOT });
                write(&mut cw, DATA, b"\n").await?;

                let mut vt = vt100::Parser::new(24, 80, HISTORY);
                vt.process(if is_sync {
                    &initial[56..]
                } else {
                    &initial[4..]
                });

                // On 8 MiB, deterministically stall the consumer until the PTY has pushed
                // >Journal::WINDOW bytes ahead, guaranteeing real mid-stream lag resync.
                if size_bytes > sync::WINDOW {
                    wait_for_journal_advance(&session, (sync::WINDOW + 256 * 1024) as u64).await;
                }

                let mut data_frames = 0usize;
                let mut resyncs = 0usize;
                let mut max_data_frame = 0usize;
                let mut total_bytes = 0usize;
                let got_detach = tokio::time::timeout(Duration::from_secs(20), async {
                    loop {
                        let (kind, payload) = read(&mut cr).await?;
                        match kind {
                            DATA => {
                                data_frames += 1;
                                max_data_frame = max_data_frame.max(payload.len());
                                total_bytes += payload.len();
                                vt.process(&payload);
                            }
                            FULL => {
                                assert!(is_sync, "Legacy client must never receive FULL");
                                assert_eq!(payload[0] & 1, 1, "mid-stream FULL must set gap bit");
                                resyncs += 1;
                                vt = vt100::Parser::new(24, 80, HISTORY);
                                vt.process(&payload[56..]);
                            }
                            SNAPSHOT => {
                                assert!(!is_sync, "Sync client must not receive SNAPSHOT");
                                resyncs += 1;
                                vt = vt100::Parser::new(24, 80, HISTORY);
                                vt.process(&payload[4..]);
                            }
                            DETACH => break Ok::<_, anyhow::Error>(true),
                            ERROR => panic!(
                                "unexpected ERROR during {label} (sync={is_sync}): {}",
                                String::from_utf8_lossy(&payload)
                            ),
                            other => panic!("unexpected frame {other}"),
                        }
                    }
                })
                .await??;
                assert!(got_detach, "expected clean DETACH after {label} burst");
                if size_bytes > sync::WINDOW {
                    assert!(
                        resyncs >= 1,
                        "expected at least one seamless resync on stalled 8 MiB burst (sync={is_sync})"
                    );
                }
                assert!(
                    vt.screen().contents().contains(&marker),
                    "final screen missing {marker} for {label} sync={is_sync} (frames={data_frames} bytes={total_bytes} resyncs={resyncs})"
                );
                assert!(max_data_frame <= DATA_CHUNK);
                tokio::time::timeout(Duration::from_secs(2), server).await???;
                let _ = session.terminate();
            }
        }
        Ok(())
    }

    #[tokio::test]
    async fn burst_before_pty_exit_drains_all_bytes_before_detach() -> Result<()> {
        let marker = "__EXACT_512K_TAIL__";
        // Wait for one client input byte so the attach completes before the 512 KiB burst.
        let script = format!(
            "dd bs=1 count=1 >/dev/null 2>&1; head -c 524288 /dev/zero | tr '\\0' 'Z'; printf '{marker}'"
        );
        let session = sh_session(&script)?;
        let (client_io, server_io) = tokio::io::duplex(65536);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);
        write(&mut cw, DATA, b"\n").await?;

        let mut received = Vec::new();
        let mut frames = 0usize;
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let (kind, payload) = read(&mut cr).await?;
                match kind {
                    DATA => {
                        frames += 1;
                        received.extend_from_slice(&payload);
                    }
                    DETACH => break Ok::<_, anyhow::Error>(()),
                    other => panic!("unexpected frame {other}"),
                }
            }
        })
        .await??;
        let z_count = received.iter().filter(|&&b| b == b'Z').count();
        assert_eq!(z_count, 524288);
        assert!(received.ends_with(marker.as_bytes()));
        assert!(frames > 0);
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        let _ = session.terminate();
        Ok(())
    }

    #[tokio::test]
    async fn ping_resize_refresh_and_attach_stay_responsive_under_continuous_flood() -> Result<()> {
        let session = sh_session("yes '0123456789abcdef0123456789abcdef0123456789abcdef'")?;
        let (client_io, server_io) = tokio::io::duplex(65536);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        let (pong_tx, mut pong_rx) = mpsc::unbounded_channel::<u64>();
        let (full_tx, mut full_rx) = mpsc::unbounded_channel::<u64>();
        let (ready_tx, ready_rx) = tokio::sync::oneshot::channel::<()>();
        let reader = tokio::spawn(async move {
            let mut ready_tx = Some(ready_tx);
            let mut seen_data = 0usize;
            let mut last_head = 0u64;
            while let Ok((kind, payload)) = read(&mut cr).await {
                match kind {
                    DATA => {
                        seen_data += payload.len();
                        if seen_data >= 32768
                            && let Some(tx) = ready_tx.take()
                        {
                            let _ = tx.send(());
                        }
                    }
                    HEAD => {
                        last_head = u64::from_be_bytes(payload.try_into().unwrap());
                    }
                    PONG => {
                        let _ = pong_tx.send(last_head);
                    }
                    FULL => {
                        let offset = u64::from_be_bytes(payload[1..9].try_into().unwrap());
                        let _ = full_tx.send(offset);
                    }
                    DETACH => break,
                    ERROR => panic!("unexpected ERROR: {}", String::from_utf8_lossy(&payload)),
                    _ => {}
                }
            }
        });

        // Wait until flood is confirmed flowing.
        tokio::time::timeout(Duration::from_secs(3), ready_rx).await??;

        // PING must answer with monotonic HEAD + PONG promptly during continuous flood.
        let mut prev_head = 0u64;
        for _ in 0..5 {
            write(&mut cw, PING, &[]).await?;
            let head = tokio::time::timeout(Duration::from_secs(2), pong_rx.recv())
                .await?
                .expect("pong");
            assert!(head >= prev_head && head > 0);
            prev_head = head;
        }

        // RESIZE + PING must complete promptly during continuous flood.
        write(&mut cw, RESIZE, &[0, 100, 0, 30]).await?;
        write(&mut cw, PING, &[]).await?;
        let _ = tokio::time::timeout(Duration::from_secs(2), pong_rx.recv())
            .await?
            .expect("pong after resize");

        // REFRESH must return a FULL frame promptly during continuous flood.
        while full_rx.try_recv().is_ok() {}
        write(&mut cw, REFRESH, &[]).await?;
        let offset = tokio::time::timeout(Duration::from_secs(2), full_rx.recv())
            .await?
            .expect("full after refresh");
        assert!(offset >= prev_head);

        // Superseding attach from same owner must preempt the busy stream cleanly.
        let (c2, s2_io) = tokio::io::duplex(65536);
        let (mut cr2, mut cw2) = tokio::io::split(c2);
        let (sr2, sw2) = tokio::io::split(s2_io);
        let s3 = session.clone();
        let server2 = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr2);
            let mut w: Writer = Box::new(sw2);
            s3.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
                .await??
                .0,
            OK
        );
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
                .await??
                .0,
            FULL
        );

        // First attach must have exited cleanly on supersede.
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        reader.abort();

        // Clean client DETACH on the superseding connection.
        write(&mut cw2, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server2).await???;
        session.terminate()?;
        Ok(())
    }

    #[tokio::test]
    async fn alt_screen_mid_burst_end_to_end_sync_and_legacy() -> Result<()> {
        for is_sync in [true, false] {
            // Wait for one input byte so attach finishes first, burst >1.5 MiB, then enter alt-screen.
            let script = "dd bs=1 count=1 >/dev/null 2>&1; head -c 1600000 /dev/zero | tr '\\0' 'Q'; printf '\\033[?1049h\\033[3;5HALT_E2E_OK'";
            let session = sh_session(script)?;
            let (client_io, server_io) = tokio::io::duplex(8192);
            let (mut cr, mut cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let s2 = session.clone();
            let server = tokio::spawn(async move {
                let mut r: Reader = Box::new(sr);
                let mut w: Writer = Box::new(sw);
                let mode = if is_sync {
                    AttachMode::Sync(None, true)
                } else {
                    AttachMode::Legacy
                };
                s2.attach("phone", &mut r, &mut w, mode).await
            });

            assert_eq!(read(&mut cr).await?.0, OK);
            let (k_init, init) = read(&mut cr).await?;
            assert_eq!(k_init, if is_sync { FULL } else { SNAPSHOT });
            write(&mut cw, DATA, b"\n").await?;
            let mut vt = vt100::Parser::new(24, 80, HISTORY);
            vt.process(if is_sync { &init[56..] } else { &init[4..] });

            // Stall consumer until the PTY has pushed the entire 1.6 MiB + alt-screen past WINDOW.
            wait_for_journal_advance(&session, 1_600_000).await;

            let mut resyncs = 0usize;
            tokio::time::timeout(Duration::from_secs(15), async {
                loop {
                    let (kind, payload) = read(&mut cr).await?;
                    match kind {
                        DATA => vt.process(&payload),
                        FULL => {
                            assert!(is_sync, "Legacy client must never receive FULL");
                            assert_eq!(payload[0] & 1, 1);
                            resyncs += 1;
                            vt = vt100::Parser::new(24, 80, HISTORY);
                            vt.process(&payload[56..]);
                        }
                        SNAPSHOT => {
                            assert!(!is_sync, "Sync client must not receive SNAPSHOT");
                            resyncs += 1;
                            vt = vt100::Parser::new(24, 80, HISTORY);
                            vt.process(&payload[4..]);
                        }
                        DETACH => break Ok::<_, anyhow::Error>(()),
                        ERROR => panic!("unexpected ERROR: {}", String::from_utf8_lossy(&payload)),
                        other => panic!("unexpected frame {other}"),
                    }
                }
            })
            .await??;
            assert!(
                resyncs >= 1,
                "expected mid-stream resync on >1 MiB alt-screen burst (sync={is_sync})"
            );
            assert!(
                vt.screen().alternate_screen(),
                "expected alternate screen restored (sync={is_sync}, resyncs={resyncs})"
            );
            assert!(
                vt.screen().contents().contains("ALT_E2E_OK"),
                "expected alt-screen content (sync={is_sync}, resyncs={resyncs})"
            );
            tokio::time::timeout(Duration::from_secs(2), server).await???;
            let _ = session.terminate();
        }
        Ok(())
    }

    #[tokio::test]
    async fn dropped_transport_mid_backpressured_burst_releases_lock_for_reconnect() -> Result<()> {
        let session = sh_session("yes '0123456789abcdef0123456789abcdef'")?;
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (mut cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server1 = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);
        // Read one DATA frame, then abruptly drop the transport while server is backpressured.
        assert_eq!(read(&mut cr).await?.0, DATA);
        drop(cr);
        drop(cw);

        let res1 = tokio::time::timeout(Duration::from_secs(2), server1).await??;
        assert!(res1.is_err(), "dropped transport must exit with IO error");

        // Reconnect immediately and verify writer_lock and ScreenLock are completely healthy.
        let (c2, s2_io) = tokio::io::duplex(65536);
        let (mut cr2, mut cw2) = tokio::io::split(c2);
        let (sr2, sw2) = tokio::io::split(s2_io);
        let s3 = session.clone();
        let server2 = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr2);
            let mut w: Writer = Box::new(sw2);
            s3.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
                .await??
                .0,
            OK
        );
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
                .await??
                .0,
            FULL
        );
        write(&mut cw2, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server2).await???;
        session.terminate()?;
        Ok(())
    }

    fn inject_pty_bytes(session: &Session, bytes: &[u8]) {
        {
            let mut state = session.screen.lock_reader();
            state.process(bytes);
            session
                .journal_head
                .store(state.journal.head(), Ordering::Release);
        }
        session.notify.notify_waiters();
    }

    #[tokio::test]
    async fn interactive_single_keystroke_sends_immediately_without_coalesce_delay() -> Result<()> {
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(16384);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        // Use a large coalesce window (500 ms) so any unintended wait is unmistakably visible.
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.interact_with_coalesce(
                &mut r,
                &mut w,
                AttachMode::Sync(None, true),
                Duration::from_millis(500),
            )
            .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        // First output after attach (idle) must send immediately without waiting 500 ms.
        let started = tokio::time::Instant::now();
        inject_pty_bytes(&session, b"a");
        let (kind, payload) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(kind, DATA);
        assert_eq!(payload, b"a");
        assert!(
            started.elapsed() < Duration::from_millis(100),
            "idle interactive keystroke waited {:?}",
            started.elapsed()
        );

        // Sending client input (DATA) also clears any active coalesce window so an immediate
        // keystroke echo does not wait for the 500 ms follow-up window.
        write(&mut cw, DATA, b"b").await?;
        tokio::time::sleep(Duration::from_millis(5)).await;
        let started2 = tokio::time::Instant::now();
        inject_pty_bytes(&session, b"b");
        let (kind2, payload2) =
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(kind2, DATA);
        assert_eq!(payload2, b"b");
        assert!(
            started2.elapsed() < Duration::from_millis(100),
            "post-input keystroke echo waited {:?}",
            started2.elapsed()
        );

        write(&mut cw, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        session.terminate()?;
        Ok(())
    }

    #[tokio::test]
    async fn small_write_burst_coalesces_wire_frames_and_screen_locks() -> Result<()> {
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(262144);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        let locks_before = session.screen.priority_locks.load(Ordering::Relaxed);
        let writes = 2_000usize;
        let chunk_len = 64usize;
        let total_expected = writes * chunk_len;

        // Feed 2,000 x 64 B writes (128 KiB) paced across several coalesce windows while the client drains.
        let producer_session = session.clone();
        let producer = tokio::spawn(async move {
            let payload = vec![b'x'; chunk_len];
            for i in 0..writes {
                inject_pty_bytes(&producer_session, &payload);
                if i % 250 == 249 {
                    tokio::time::sleep(Duration::from_millis(1)).await;
                } else {
                    tokio::task::yield_now().await;
                }
            }
        });

        let mut data_frames = 0usize;
        let mut received = 0usize;
        tokio::time::timeout(Duration::from_secs(5), async {
            while received < total_expected {
                let (kind, payload) = read(&mut cr).await?;
                assert_eq!(kind, DATA);
                data_frames += 1;
                received += payload.len();
            }
            Ok::<_, anyhow::Error>(())
        })
        .await??;
        producer.await?;

        let locks_used = session.screen.priority_locks.load(Ordering::Relaxed) - locks_before;
        assert_eq!(received, total_expected);
        // 2,000 tiny writes should coalesce into dramatically fewer wire frames & locks (>30x reduction).
        assert!(
            data_frames <= 60,
            "expected <= 60 coalesced wire DATA frames for 2,000 x 64 B writes, got {data_frames}"
        );
        assert!(
            locks_used <= 65,
            "expected <= 65 priority ScreenLock acquisitions, got {locks_used}"
        );

        write(&mut cw, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        session.terminate()?;
        Ok(())
    }

    #[tokio::test]
    async fn coalesce_wait_interrupted_immediately_by_control_chunk_and_session_end() -> Result<()> {
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(262144);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        // Large 500 ms window makes any un-interrupted sleep immediately fail the 100 ms timeouts.
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.interact_with_coalesce(
                &mut r,
                &mut w,
                AttachMode::Sync(None, true),
                Duration::from_millis(500),
            )
            .await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        // 1. Prime last_data_send with an immediate idle write, then enqueue a small follow-up
        //    that enters the 500 ms coalesce wait.
        inject_pty_bytes(&session, b"first");
        assert_eq!(read(&mut cr).await?, (DATA, b"first".to_vec()));
        inject_pty_bytes(&session, b"pending-1");
        tokio::task::yield_now().await;

        // 2. PING must interrupt the 500 ms coalesce wait immediately and reply with HEAD + PONG.
        write(&mut cw, PING, &[]).await?;
        let (k_head, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        let (k_pong, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_head, HEAD);
        assert_eq!(k_pong, PONG);

        // 3. REFRESH must interrupt the 500 ms coalesce wait immediately and reply with FULL.
        write(&mut cw, REFRESH, &[]).await?;
        let (k_full, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_full, FULL);

        // 4. Re-enter the 500 ms coalesce wait, then push >= DATA_CHUNK (64 KiB): must flush immediately.
        inject_pty_bytes(&session, b"prime-chunk");
        assert_eq!(read(&mut cr).await?, (DATA, b"prime-chunk".to_vec()));
        inject_pty_bytes(&session, b"small");
        tokio::task::yield_now().await;
        inject_pty_bytes(&session, &vec![b'B'; DATA_CHUNK]);
        let (k_big, big_payload) =
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_big, DATA);
        assert_eq!(big_payload.len(), DATA_CHUNK);

        // 5. Remaining 5 bytes ("B"*5) are now inside the 500 ms coalesce wait; RESIZE must interrupt
        //    and flush immediately.
        write(&mut cw, RESIZE, &[0, 90, 0, 30]).await?;
        let (k_tail, tail_payload) =
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_tail, DATA);
        assert_eq!(tail_payload, b"BBBBB");

        // 6. Re-enter the 500 ms coalesce wait, then terminate the session: must interrupt immediately,
        //    drain the pending tail bytes, and send DETACH.
        inject_pty_bytes(&session, b"prime-end");
        assert_eq!(read(&mut cr).await?, (DATA, b"prime-end".to_vec()));
        inject_pty_bytes(&session, b"final-tail");
        tokio::task::yield_now().await;
        session.terminate()?;

        let mut tail_after_end = Vec::new();
        tokio::time::timeout(Duration::from_millis(150), async {
            loop {
                let (kind, payload) = read(&mut cr).await?;
                match kind {
                    DATA => tail_after_end.extend_from_slice(&payload),
                    DETACH => break Ok::<_, anyhow::Error>(()),
                    other => anyhow::bail!("unexpected frame {other}"),
                }
            }
        })
        .await??;
        assert_eq!(tail_after_end, b"final-tail");
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        Ok(())
    }

    #[tokio::test]
    async fn live_overflow_resync_emits_visible_only_full_while_attach_and_refresh_keep_full_history()
    -> Result<()> {
        let generation = nonce()?;
        let mut host = screen();
        // Populate well past HISTORY (2,000 rows) so scrollback is completely full.
        for i in 0..3000 {
            host.process(
                format!(
                    "\x1b[32mINFO\x1b[0m row-{i:04} 0123456789abcdef0123456789abcdef0123456789abcdef\r\n"
                )
                .as_bytes(),
            );
        }

        // 1. Cold attach (initial()) must deliver full 2,000-row scrollback history.
        let (init_kind, init_full, mut cursor) =
            host.initial(&generation, AttachMode::Sync(None, true));
        assert_eq!(init_kind, FULL);
        assert_eq!(init_full[0] & 1, 0, "cold attach must not set cursor_lost");
        assert_eq!(init_full[0] & 2, 2, "2,000-row cap must set history_truncated");
        assert!(
            init_full.len() > 100_000,
            "expected full 2,000-row scrollback > 100 KiB, got {} B",
            init_full.len()
        );
        let mut init_vt = vt100::Parser::new(24, 80, HISTORY);
        init_vt.process(&init_full[56..]);
        init_vt.screen_mut().set_scrollback(HISTORY);
        assert_eq!(init_vt.screen().scrollback(), HISTORY);

        // 2. Push > Journal::WINDOW so next_frame() hits live-overflow resync().
        let line =
            b"\x1b[33mWARN\x1b[0m overflow-line-0123456789abcdef0123456789abcdef0123456789abcdef\r\n";
        let mut flood = Vec::with_capacity(sync::WINDOW + 65536);
        while flood.len() < sync::WINDOW + 65536 {
            flood.extend_from_slice(line);
        }
        host.process(&flood);
        host.process(b"\x1b[1;36mVISIBLE-TAIL-ONLY\x1b[0m\r\n");

        let (overflow_kind, overflow_full) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut cursor)
            .unwrap();
        assert_eq!(overflow_kind, FULL);
        assert_eq!(overflow_full[0] & 1, 1, "live overflow must set cursor_lost GAP bit");
        assert_eq!(
            overflow_full[0] & (upload::SUPPORTED | upload::RESUMABLE),
            upload::SUPPORTED | upload::RESUMABLE
        );
        let reported_offset = u64::from_be_bytes(overflow_full[1..9].try_into().unwrap());
        assert_eq!(reported_offset, host.journal.head());
        assert_eq!(&overflow_full[9..52], generation.as_bytes());
        assert_eq!(u16::from_be_bytes([overflow_full[52], overflow_full[53]]), 80);
        assert_eq!(u16::from_be_bytes([overflow_full[54], overflow_full[55]]), 24);
        assert!(
            overflow_full.len() * 15 < init_full.len(),
            "expected visible-only overflow FULL ({} B) to be >15x smaller than full history ({} B)",
            overflow_full.len(),
            init_full.len()
        );
        let mut overflow_vt = vt100::Parser::new(24, 80, HISTORY);
        overflow_vt.process(&overflow_full[56..]);
        assert!(!overflow_vt.screen().alternate_screen());
        assert_eq!(
            overflow_vt.screen().contents(),
            host.parser.screen().contents()
        );
        assert!(overflow_vt.screen().contents().contains("VISIBLE-TAIL-ONLY"));
        overflow_vt.screen_mut().set_scrollback(HISTORY);
        assert_eq!(
            overflow_vt.screen().scrollback(),
            0,
            "live overflow FULL must not include scrollback rows"
        );

        // 2b. Alt-screen live overflow emits visible-only FULL whose &snapshot[6..] restores alt-screen.
        host.process(b"\x1b[?1049h");
        host.process(&flood);
        host.process(b"\x1b[2J\x1b[3;6HALT-OVERFLOW-VISIBLE");
        let (alt_kind, alt_full) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut cursor)
            .unwrap();
        assert_eq!(alt_kind, FULL);
        assert_eq!(alt_full[0] & 1, 1);
        assert!(
            alt_full.len() * 15 < init_full.len(),
            "expected alt-screen overflow FULL ({} B) to be visible-only",
            alt_full.len()
        );
        let mut alt_vt = vt100::Parser::new(24, 80, HISTORY);
        alt_vt.process(&alt_full[56..]);
        assert!(alt_vt.screen().alternate_screen());
        assert_eq!(alt_vt.screen().contents(), host.parser.screen().contents());
        assert!(alt_vt.screen().contents().contains("ALT-OVERFLOW-VISIBLE"));
        host.process(b"\x1b[?1049l");

        // 3. End-to-end explicit REFRESH after live overflow must still return full 2,000-row history.
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(512 * 1024);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });
        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        // Inject > Journal::WINDOW with >2,000 lines in one shot so the stream overflows immediately.
        inject_pty_bytes(&session, &flood);
        inject_pty_bytes(&session, &flood);
        let (k_ovf, ovf_payload) = tokio::time::timeout(Duration::from_secs(2), read(&mut cr)).await??;
        assert_eq!(k_ovf, FULL);
        assert_eq!(ovf_payload[0] & 1, 1);
        assert!(
            ovf_payload.len() < 12_000,
            "expected visible-only overflow FULL < 12 KiB, got {} B",
            ovf_payload.len()
        );

        // Request explicit REFRESH and confirm it restores the full 2,000-row scrollback.
        write(&mut cw, REFRESH, &[]).await?;
        let (k_ref, ref_payload) = tokio::time::timeout(Duration::from_secs(2), read(&mut cr)).await??;
        assert_eq!(k_ref, FULL);
        assert_eq!(ref_payload[0] & 1, 0, "explicit REFRESH must not set cursor_lost");
        assert_eq!(ref_payload[0] & 2, 2, "explicit REFRESH must report truncated 2,000-row history");
        assert!(
            ref_payload.len() > 100_000,
            "expected explicit REFRESH FULL > 100 KiB, got {} B",
            ref_payload.len()
        );
        let mut ref_vt = vt100::Parser::new(24, 80, HISTORY);
        ref_vt.process(&ref_payload[56..]);
        ref_vt.screen_mut().set_scrollback(HISTORY);
        assert_eq!(ref_vt.screen().scrollback(), HISTORY);

        write(&mut cw, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        session.terminate()?;
        Ok(())
    }

    #[tokio::test]
    async fn sustained_flood_paces_overflow_resyncs_and_control_events_interrupt_immediately()
    -> Result<()> {
        let mut flood = Vec::with_capacity(sync::WINDOW + 65536);
        let line = b"flood-row-0123456789abcdef0123456789abcdef0123456789abcdef0123456789\r\n";
        while flood.len() < sync::WINDOW + 65536 {
            flood.extend_from_slice(line);
        }

        // Part A: Sustained overflow flood with default 16 ms resync pacing caps consecutive FULL rate.
        {
            let session = sh_session("exec cat >/dev/null")?;
            let (client_io, server_io) = tokio::io::duplex(262144);
            let (mut cr, mut cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let s2 = session.clone();
            let server = tokio::spawn(async move {
                let mut r: Reader = Box::new(sr);
                let mut w: Writer = Box::new(sw);
                s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                    .await
            });
            assert_eq!(read(&mut cr).await?.0, OK);
            assert_eq!(read(&mut cr).await?.0, FULL);

            // Push 10 rapid >1 MiB bursts while consumer drains immediately; default 16 ms pacing
            // must space consecutive non-EOF overflow FULL frames and collapse bursts.
            let p_session = session.clone();
            let p_flood = flood.clone();
            let producer = tokio::spawn(async move {
                for i in 0..10 {
                    inject_pty_bytes(&p_session, &p_flood);
                    inject_pty_bytes(&p_session, format!("BURST-{i}\r\n").as_bytes());
                    tokio::task::yield_now().await;
                }
                inject_pty_bytes(&p_session, b"PACED-FINAL-MARKER\r\n");
                let _ = p_session.terminate();
            });

            let mut full_times = Vec::new();
            let mut last_vt = vt100::Parser::new(24, 80, HISTORY);
            tokio::time::timeout(Duration::from_secs(5), async {
                loop {
                    let (kind, payload) = read(&mut cr).await?;
                    match kind {
                        FULL => {
                            assert_eq!(payload[0] & 1, 1);
                            assert!(payload.len() < 12_000);
                            full_times.push(tokio::time::Instant::now());
                            last_vt = vt100::Parser::new(24, 80, HISTORY);
                            last_vt.process(&payload[56..]);
                        }
                        DATA => last_vt.process(&payload),
                        DETACH => break Ok::<_, anyhow::Error>(()),
                        other => anyhow::bail!("unexpected frame {other}"),
                    }
                }
            })
            .await??;
            producer.await?;
            assert!(
                !full_times.is_empty() && full_times.len() < 10,
                "expected paced FULL frames (< 10 for 10 rapid overflows), got {}",
                full_times.len()
            );
            // All consecutive non-EOF paced FULL frames (excluding the final EOF flush) must
            // observe the 16 ms pacing interval (allowing slight timer jitter down to 13 ms).
            if full_times.len() >= 3 {
                for pair in full_times[..full_times.len() - 1].windows(2) {
                    let gap = pair[1].saturating_duration_since(pair[0]);
                    assert!(
                        gap >= Duration::from_millis(13),
                        "consecutive overflow FULL frames arrived too fast ({gap:?} < 13ms)"
                    );
                }
            }
            assert!(last_vt.screen().contents().contains("PACED-FINAL-MARKER"));
            let _ = write(&mut cw, DETACH, &[]).await;
            tokio::time::timeout(Duration::from_secs(2), server).await???;
        }

        // Part B: Large 400 ms resync pace window proves PING, REFRESH, RESIZE, and terminate()
        // interrupt the overflow pacing wait immediately (<100 ms).
        {
            let session = sh_session("exec cat >/dev/null")?;
            let (client_io, server_io) = tokio::io::duplex(262144);
            let (mut cr, mut cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let s2 = session.clone();
            let server = tokio::spawn(async move {
                let mut r: Reader = Box::new(sr);
                let mut w: Writer = Box::new(sw);
                s2.interact_with_windows(
                    &mut r,
                    &mut w,
                    AttachMode::Sync(None, true),
                    Duration::ZERO,
                    Duration::from_millis(400),
                )
                .await
            });
            assert_eq!(read(&mut cr).await?.0, OK);
            assert_eq!(read(&mut cr).await?.0, FULL);

            // 1. First overflow sends immediately and arms the 400 ms resync pacing window.
            inject_pty_bytes(&session, &flood);
            let (k1, p1) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            assert_eq!(k1, FULL);
            assert_eq!(p1[0] & 1, 1);

            // 2. Second overflow enters the 400 ms pacing wait.
            inject_pty_bytes(&session, &flood);
            tokio::task::yield_now().await;

            // 3. PING must interrupt the 400 ms wait immediately with HEAD + PONG.
            write(&mut cw, PING, &[]).await?;
            let (k_head, _) =
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            let (k_pong, _) =
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            assert_eq!(k_head, HEAD);
            assert_eq!(k_pong, PONG);

            // 4. REFRESH must interrupt the 400 ms wait immediately with a full-history FULL (gap bit 0).
            write(&mut cw, REFRESH, &[]).await?;
            let (k_ref, p_ref) =
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            assert_eq!(k_ref, FULL);
            assert_eq!(p_ref[0] & 1, 0);

            // 5. Re-arm the 400 ms pacing window and verify client DATA keystroke interrupts
            //    the pacing wait immediately (< 100 ms) and flushes the pending overflow FULL.
            inject_pty_bytes(&session, &flood);
            assert_eq!(
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr))
                    .await??
                    .0,
                FULL
            );
            inject_pty_bytes(&session, &flood);
            inject_pty_bytes(&session, b"AFTER-KEYSTROKE-INTERRUPT\r\n");
            tokio::task::yield_now().await;
            write(&mut cw, DATA, b"k").await?;
            let (k_key, p_key) =
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            assert_eq!(k_key, FULL);
            assert_eq!(p_key[0] & 1, 1);
            let mut key_vt = vt100::Parser::new(24, 80, HISTORY);
            key_vt.process(&p_key[56..]);
            assert!(key_vt.screen().contents().contains("AFTER-KEYSTROKE-INTERRUPT"));

            // 6. Re-enter the 400 ms pacing window (last_resync was just armed by k_key),
            //    push another overflow, and verify RESIZE interrupts immediately with updated geometry.
            inject_pty_bytes(&session, &flood);
            tokio::task::yield_now().await;
            write(&mut cw, RESIZE, &[0, 96, 0, 30]).await?;
            let p_rsz = tokio::time::timeout(Duration::from_millis(100), async {
                loop {
                    let (kind, payload) = read(&mut cr).await?;
                    if kind == FULL {
                        return Ok::<_, anyhow::Error>(payload);
                    }
                    assert_eq!(kind, DATA);
                }
            })
            .await??;
            assert_eq!(u16::from_be_bytes([p_rsz[52], p_rsz[53]]), 96);
            assert_eq!(u16::from_be_bytes([p_rsz[54], p_rsz[55]]), 30);

            // 7. Re-enter the 400 ms pacing window (last_resync was just armed by k_rsz),
            //    push another overflow + tail marker, then terminate(): must interrupt immediately,
            //    deliver the final FULL frame, and send DETACH.
            inject_pty_bytes(&session, &flood);
            inject_pty_bytes(&session, b"EOF-INTERRUPT-MARKER\r\n");
            tokio::task::yield_now().await;
            session.terminate()?;

            let mut final_vt = vt100::Parser::new(30, 96, HISTORY);
            tokio::time::timeout(Duration::from_millis(150), async {
                loop {
                    let (kind, payload) = read(&mut cr).await?;
                    match kind {
                        FULL => {
                            final_vt = vt100::Parser::new(30, 96, HISTORY);
                            final_vt.process(&payload[56..]);
                        }
                        DATA => final_vt.process(&payload),
                        DETACH => break Ok::<_, anyhow::Error>(()),
                        other => anyhow::bail!("unexpected frame {other}"),
                    }
                }
            })
            .await??;
            assert!(final_vt.screen().contents().contains("EOF-INTERRUPT-MARKER"));
            tokio::time::timeout(Duration::from_secs(2), server).await???;
        }
        Ok(())
    }

    fn screen_sized(rows: u16, cols: u16) -> Screen {
        Screen::new(PtySize {
            rows,
            cols,
            pixel_width: 0,
            pixel_height: 0,
        })
    }

    fn extract_full_history(parser: &mut vt100::Parser) -> Vec<String> {
        let screen = parser.screen_mut();
        screen.set_scrollback(HISTORY);
        let mut left = screen.scrollback();
        let rows = usize::from(screen.size().0);
        let cols = screen.size().1;
        let mut out = Vec::with_capacity(left);
        while left > 0 {
            let count = left.min(rows);
            for line in screen.rows(0, cols).take(count) {
                out.push(line);
            }
            left -= count;
            screen.set_scrollback(left);
        }
        out
    }

    #[test]
    fn split_chunk_escape_boundaries_detect_alt_screen_and_invalidate_journal() {
        let generation = nonce().unwrap();
        let enter_seq = b"\x1b[?1049h";
        // Split `\x1b[?1049h` at every single byte boundary (including `\x1b` + `[?1049h`
        // and `\x1b[?1049` + `h`) and verify alt-screen detection + journal invalidation.
        for split in 1..enter_seq.len() {
            let mut host = screen();
            host.process(b"shell$ ");
            let pre_cursor = cursor(&generation, host.journal.head());
            assert_eq!(host.vt_cursor, 0, "plain text must remain lazy");

            host.process(&enter_seq[..split]);
            host.process(&enter_seq[split..]);
            assert!(
                host.parser.screen().alternate_screen(),
                "alt-screen must be active immediately after split={split}"
            );
            assert_eq!(
                host.vt_cursor,
                host.journal.head(),
                "alt-screen transition must catch up eagerly (split={split})"
            );
            assert!(
                host.journal.delta(pre_cursor.offset).is_none(),
                "journal.invalidate() must block delta across split={split} alt-screen entry"
            );

            // Plain writes inside alt-screen stay lazy while still invalidating journal.
            let in_alt_before = host.journal.head();
            host.process(b"alt-body-plain");
            assert_eq!(host.vt_cursor, in_alt_before);
            assert!(host.journal.delta(in_alt_before).is_none());

            // Split alt-screen exit `\x1b[?1049l` at the same boundary.
            let exit_seq = b"\x1b[?1049l";
            host.process(&exit_seq[..split]);
            host.process(&exit_seq[split..]);
            assert!(
                !host.parser.screen().alternate_screen(),
                "alt-screen must exit cleanly at split={split}"
            );
            let post_exit = host.journal.head();
            assert!(host.journal.delta(in_alt_before).is_none());
            // Subsequent normal-screen output is delta-capable and lazy again.
            host.process(b"back-to-shell\r\n");
            assert_eq!(host.vt_cursor, post_exit);
            assert_eq!(
                host.journal.delta(post_exit).unwrap(),
                b"back-to-shell\r\n"
            );
        }

        // Split RIS `\x1bc` across chunk boundary (`\x1b` + `c`).
        let mut host = screen();
        host.process(b"\x1b[?1049h\x1b[2;2HALT");
        assert!(host.parser.screen().alternate_screen());
        host.process(b"\x1b");
        host.process(b"cNORMAL");
        assert!(!host.parser.screen().alternate_screen());
        host.ensure_vt_caught_up();
        assert!(host.parser.screen().contents().contains("NORMAL"));
    }

    #[test]
    fn split_chunk_sgr_stays_lazy_while_non_sgr_csi_catches_up() {
        let mut host = screen();
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        // Split pure SGR `\x1b[1;32m` across chunks: must stay completely lazy.
        for chunk in [
            &b"prefix "[..],
            &b"\x1b"[..],
            &b"[1;"[..],
            &b"32m"[..],
            &b"GREEN"[..],
            &b"\x1b[0"[..],
            &b"m\r\n"[..],
        ] {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(
            host.vt_cursor, 0,
            "split pure SGR sequences must not trigger eager vt100 parsing"
        );

        // Split non-SGR CSI `\x1b[2;10r` (DECSTBM scroll region) must catch up eagerly.
        host.process(b"ROW1-HEADER\r\n\x1b[2;10");
        eager.process(b"ROW1-HEADER\r\n\x1b[2;10");
        assert_eq!(
            host.vt_cursor, 0,
            "ambiguous CSI parameter prefix stays lazy until final byte arrives"
        );

        host.process(b"r");
        eager.process(b"r");
        assert_eq!(
            host.vt_cursor,
            host.journal.head(),
            "non-SGR CSI final byte `r` must trigger eager catch-up"
        );

        // Print lines inside the 2..10 scroll region and verify exact parity with eager parser.
        host.process(b"\x1b[2;1H");
        eager.process(b"\x1b[2;1H");
        for i in 0..30 {
            let line = format!("scroll-{i:02}\r\n");
            host.process(line.as_bytes());
            eager.process(line.as_bytes());
        }
        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert_eq!(
            host.parser.screen().cell(0, 7).unwrap().fgcolor(),
            eager.screen().cell(0, 7).unwrap().fgcolor()
        );
    }

    #[test]
    fn resize_during_lazy_backlog_catches_up_before_resizing() {
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        // 95-char lines wrap into 2 rows at 80 cols, but only 1 row at 120 cols.
        for i in 0..40 {
            let line = format!("L{i:02}-{}", "x".repeat(91));
            let bytes = format!("{line}\r\n");
            host.process(bytes.as_bytes());
            eager.process(bytes.as_bytes());
        }
        assert_eq!(
            host.vt_cursor, 0,
            "expected lazy backlog before resize"
        );

        let wide = PtySize {
            rows: 30,
            cols: 120,
            pixel_width: 0,
            pixel_height: 0,
        };
        host.resize(wide);
        eager.screen_mut().set_size(30, 120);
        assert_eq!(
            host.vt_cursor,
            host.journal.head(),
            "resize must catch up vt100 before changing grid dimensions"
        );

        for i in 0..10 {
            let bytes = format!("WIDE-{i:02}-{}\r\n", "y".repeat(100));
            host.process(bytes.as_bytes());
            eager.process(bytes.as_bytes());
        }
        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert_eq!(
            extract_full_history(&mut host.parser),
            extract_full_history(&mut eager)
        );
    }

    #[test]
    fn persistent_modes_osc_bracketed_paste_and_alt_screen_survive_2mib_logs() {
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        // Enable persistent modes, OSC title (split across chunks), and DECSTBM with pinned row 1.
        let setup_chunks: &[&[u8]] = &[
            b"\x1b]2;Ghost Link ",
            b"Build Monitor\x07",
            b"\x1b[?2004h", // bracketed paste
            b"\x1b[?1000h", // mouse tracking
            b"\x1b[?1006h", // SGR mouse encoding
            b"\x1b[?25l",   // hide cursor
            b"\x1b[1;1H=== PINNED STATUS BAR ===",
            b"\x1b[2;24r",  // DECSTBM scroll region rows 2..24
            b"\x1b[2;1H",
        ];
        for chunk in setup_chunks {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(host.vt_cursor, host.journal.head());
        let after_setup = host.vt_cursor;

        // Flood >2 MiB of ANSI-colored logs inside the scroll region.
        let mut burst = Vec::with_capacity(2 * 1024 * 1024 + 8192);
        let mut idx = 0usize;
        while burst.len() < 2 * 1024 * 1024 + 4096 {
            use std::fmt::Write as _;
            let mut line = String::new();
            let _ = write!(
                line,
                "\x1b[32mINFO\x1b[0m log-{idx:06} payload-0123456789abcdef0123456789abcdef\r\n"
            );
            burst.extend_from_slice(line.as_bytes());
            idx += 1;
        }
        for chunk in burst.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(
            host.vt_cursor, after_setup,
            ">2 MiB of ANSI logs must remain completely lazy"
        );

        host.ensure_vt_caught_up();
        assert!(host.parser.screen().bracketed_paste());
        assert!(host.parser.screen().hide_cursor());
        assert_eq!(
            host.parser.screen().mouse_protocol_mode(),
            vt100::MouseProtocolMode::PressRelease
        );
        assert_eq!(
            host.parser.screen().mouse_protocol_encoding(),
            vt100::MouseProtocolEncoding::Sgr
        );
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert!(
            host.parser
                .screen()
                .contents()
                .starts_with("=== PINNED STATUS BAR ==="),
            "DECSTBM row 1 header must survive >2 MiB lazy burst"
        );

        // Now enter alt-screen, flood >2 MiB inside alt-screen, verify alt-screen survives.
        host.process(b"\x1b[?1049h\x1b[1;1HALT-HEADER\x1b[2;24r\x1b[2;1H");
        eager.process(b"\x1b[?1049h\x1b[1;1HALT-HEADER\x1b[2;24r\x1b[2;1H");
        for chunk in burst.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        let (snap, _) = host.snapshot();
        let mut restored = vt100::Parser::new(24, 80, 0);
        restored.process(&snap[4..]);
        assert!(restored.screen().alternate_screen());
        assert!(restored.screen().bracketed_paste());
        assert!(restored.screen().hide_cursor());
        assert_eq!(restored.screen().contents(), eager.screen().contents());
        assert!(restored.screen().contents().starts_with("ALT-HEADER"));
    }

    #[test]
    fn non_sgr_followed_by_many_newlines_in_same_chunk_is_not_trimmed_past_escape() {
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        let mut pre_burst = Vec::with_capacity(2 * 1024 * 1024);
        let mut i = 0usize;
        while pre_burst.len() < 2 * 1024 * 1024 {
            pre_burst.extend_from_slice(format!("pre-{i:06}\r\n").as_bytes());
            i += 1;
        }
        for chunk in pre_burst.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }

        // Single 8 KiB chunk starts with alt-screen entry followed by 3,000 `\r\n` lines (> HISTORY + rows).
        let mut tricky = Vec::with_capacity(6200);
        tricky.extend_from_slice(b"\x1b[?1049h");
        for _ in 0..3000 {
            tricky.extend_from_slice(b"\r\n");
        }
        tricky.extend_from_slice(b"STILL-IN-ALT");
        host.process(&tricky);
        eager.process(&tricky);

        assert!(
            host.parser.screen().alternate_screen(),
            "backward trim must never skip a non-SGR escape inside the triggering chunk"
        );
        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert!(host.parser.screen().contents().contains("STILL-IN-ALT"));
    }

    #[test]
    fn persistent_unreset_sgr_survives_2mib_plain_burst() {
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        // Emit bold green once at byte 0, then >2 MiB of plain text without `\x1b[0m`.
        host.process(b"\x1b[1;32m");
        eager.process(b"\x1b[1;32m");
        let mut burst = Vec::with_capacity(2 * 1024 * 1024 + 4096);
        let mut i = 0usize;
        while burst.len() < 2 * 1024 * 1024 + 4096 {
            burst.extend_from_slice(format!("green-row-{i:06}\r\n").as_bytes());
            i += 1;
        }
        for chunk in burst.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(host.vt_cursor, 0);

        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert_eq!(host.parser.screen().fgcolor(), eager.screen().fgcolor());
        assert_eq!(host.parser.screen().bold(), eager.screen().bold());
        let cell_h = host.parser.screen().cell(0, 0).unwrap();
        let cell_e = eager.screen().cell(0, 0).unwrap();
        assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
        assert_eq!(cell_h.bold(), cell_e.bold());
    }

    #[test]
    fn lazy_vt100_20mib_logs_ansi_and_5mib_yes_parity_and_speedup() {
        // 1. Build 20 MiB plain logs, 20 MiB ANSI-colored logs, and 5 MiB `yes` (160x50).
        let mut plain_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
        let mut i = 0usize;
        while plain_20m.len() < 20 * 1024 * 1024 {
            let _ = write!(
                plain_20m,
                "2026-12-30T19:00:00Z INFO worker=04 req={i:07} status=200 latency_ms=1.42 path=/api/v1/stream\r\n"
            );
            i += 1;
        }

        let mut ansi_build_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
        i = 0;
        while ansi_build_20m.len() < 20 * 1024 * 1024 {
            let _ = write!(
                ansi_build_20m,
                "\x1b[1;32m   Compiling\x1b[0m crate-{i:06} v0.1.0 (/workspace/ghost-link/crates/module-{i:06})\r\n"
            );
            i += 1;
        }

        let mut ansi_dense_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
        i = 0;
        while ansi_dense_20m.len() < 20 * 1024 * 1024 {
            let _ = write!(
                ansi_dense_20m,
                "\x1b[2m2026-12-30T19:00:00Z\x1b[0m \x1b[1;32mINFO\x1b[0m \x1b[36mreq={i:07}\x1b[0m status=200 latency=1.42ms\r\n"
            );
            i += 1;
        }

        let mut yes_5m = Vec::with_capacity(5 * 1024 * 1024 + 16);
        while yes_5m.len() < 5 * 1024 * 1024 {
            yes_5m.extend_from_slice(b"y\r\n");
        }

        let generation = nonce().unwrap();
        for (label, payload, min_pty_speedup, min_total_speedup) in [
            ("20MiB-plain", &plain_20m, 20.0f64, 8.0f64),
            ("20MiB-ansi-build", &ansi_build_20m, 10.0f64, 6.0f64),
            ("20MiB-ansi-dense", &ansi_dense_20m, 6.0f64, 4.0f64),
            ("5MiB-yes", &yes_5m, 40.0f64, 20.0f64),
        ] {
            // Reference eager path (exact pre-g8ae behavior: vt100::Parser::process + Journal::append on every 8 KiB chunk).
            let eager_t0 = std::time::Instant::now();
            let mut eager_vt = vt100::Parser::new(50, 160, HISTORY);
            let mut eager_journal = sync::Journal::default();
            for chunk in payload.chunks(8192) {
                let was_alt = eager_vt.screen().alternate_screen();
                eager_vt.process(chunk);
                eager_journal.append(chunk);
                if was_alt || eager_vt.screen().alternate_screen() {
                    eager_journal.invalidate();
                }
            }
            let eager_pty = eager_t0.elapsed();
            let _eager_hist = extract_full_history(&mut eager_vt);
            let _eager_snap = eager_vt.screen().state_formatted();
            let eager_total = eager_t0.elapsed();

            // Lazy Screen path (PTY drain + full sync with 2,000-row history).
            let lazy_t0 = std::time::Instant::now();
            let mut lazy = screen_sized(50, 160);
            for chunk in payload.chunks(8192) {
                lazy.process(chunk);
            }
            let lazy_pty = lazy_t0.elapsed();
            assert_eq!(lazy.vt_cursor, 0, "{label} should remain lazy during PTY drain");

            let (kind, full, head) = lazy.sync(&generation, None);
            let lazy_total = lazy_t0.elapsed();
            assert_eq!(kind, FULL);
            assert_eq!(head, payload.len() as u64);
            assert_eq!(lazy.vt_cursor, head);

            // Exact visible screen + 2,000-row scrollback history parity.
            assert_eq!(
                lazy.parser.screen().contents(),
                eager_vt.screen().contents(),
                "{label} visible screen mismatch"
            );
            assert_eq!(
                lazy.parser.screen().cursor_position(),
                eager_vt.screen().cursor_position(),
                "{label} cursor position mismatch"
            );
            assert_eq!(
                lazy.parser.screen().state_formatted(),
                eager_vt.screen().state_formatted(),
                "{label} state_formatted (colors/attrs) mismatch"
            );
            assert_eq!(
                extract_full_history(&mut lazy.parser),
                extract_full_history(&mut eager_vt),
                "{label} 2,000-row scrollback history mismatch"
            );

            // Also verify restored client parser from FULL frame matches visible screen + 2,000-row history.
            let mut client_vt = vt100::Parser::new(50, 160, HISTORY);
            client_vt.process(&full[56..]);
            assert_eq!(
                client_vt.screen().contents(),
                eager_vt.screen().contents(),
                "{label} restored FULL visible screen mismatch"
            );
            client_vt.screen_mut().set_scrollback(HISTORY);
            assert_eq!(client_vt.screen().scrollback(), HISTORY);

            let pty_speedup = eager_pty.as_secs_f64() / lazy_pty.as_secs_f64().max(1e-9);
            let total_speedup = eager_total.as_secs_f64() / lazy_total.as_secs_f64().max(1e-9);
            eprintln!(
                "[10WH g8ae] {label}: eager_pty={eager_pty:?} lazy_pty={lazy_pty:?} ({pty_speedup:.1}x) | eager_total={eager_total:?} lazy_total={lazy_total:?} ({total_speedup:.1}x)"
            );
            #[cfg(not(debug_assertions))]
            {
                assert!(
                    pty_speedup >= min_pty_speedup,
                    "{label} PTY drain speedup {pty_speedup:.1}x < {min_pty_speedup:.1}x"
                );
                assert!(
                    total_speedup >= min_total_speedup,
                    "{label} total CPU speedup {total_speedup:.1}x < {min_total_speedup:.1}x"
                );
            }
            #[cfg(debug_assertions)]
            let _ = (min_pty_speedup, min_total_speedup);
        }

        // Bad-condition: heavy non-SGR TUI cursor-positioning stream (forces eager catch-up on every chunk).
        let mut tui_2m = Vec::with_capacity(2 * 1024 * 1024 + 256);
        let mut row = 1u16;
        let mut frame = 0usize;
        while tui_2m.len() < 2 * 1024 * 1024 {
            let _ = write!(
                tui_2m,
                "\x1b[{row};1H\x1b[2Kframe={frame:06} cpu=42.1% mem=1.2GiB status=ok"
            );
            row = (row % 50) + 1;
            frame += 1;
        }
        let eager_t0 = std::time::Instant::now();
        let mut eager_tui = vt100::Parser::new(50, 160, HISTORY);
        let mut eager_j = sync::Journal::default();
        for chunk in tui_2m.chunks(8192) {
            eager_tui.process(chunk);
            eager_j.append(chunk);
        }
        let eager_tui_dur = eager_t0.elapsed();

        let lazy_t0 = std::time::Instant::now();
        let mut lazy_tui = screen_sized(50, 160);
        for chunk in tui_2m.chunks(8192) {
            lazy_tui.process(chunk);
        }
        let lazy_tui_dur = lazy_t0.elapsed();
        assert_eq!(lazy_tui.vt_cursor, lazy_tui.journal.head());
        assert_eq!(
            lazy_tui.parser.screen().contents(),
            eager_tui.screen().contents()
        );
        assert_eq!(
            lazy_tui.parser.screen().cursor_position(),
            eager_tui.screen().cursor_position()
        );
        let ratio = lazy_tui_dur.as_secs_f64() / eager_tui_dur.as_secs_f64().max(1e-9);
        eprintln!(
            "[10WH g8ae] 2MiB-tui-bad-cond: eager={eager_tui_dur:?} lazy={lazy_tui_dur:?} (ratio={ratio:.2}x)"
        );
    }

    #[test]
    fn truecolor_and_256color_zero_operands_do_not_falsely_reset_sgr_across_trim() {
        let cases: &[(&str, &[u8])] = &[
            ("fg-rgb-zero-gb", b"\x1b[1;4;38;2;255;0;0m"),
            ("bg-rgb-zero-r", b"\x1b[1;3;48;2;0;128;255m"),
            ("fg-256-idx-zero", b"\x1b[1;4;38;5;0m"),
            ("bg-256-idx-zero", b"\x1b[2;7;48;5;0m"),
            ("colon-subparams-rgb", b"\x1b[1;3;4;38:2:255:0:0;48:2:0:64:0m"),
        ];

        for &(label, sgr_prefix) in cases {
            // 1. Within-window trim (>2,500 lines, <1 MiB).
            let mut host = screen_sized(24, 80);
            let mut eager = vt100::Parser::new(24, 80, HISTORY);
            host.process(sgr_prefix);
            eager.process(sgr_prefix);
            let mut short_burst = Vec::with_capacity(64 * 1024);
            for i in 0..2500 {
                let _ = write!(short_burst, "tc-{i:04}\r\n");
            }
            for chunk in short_burst.chunks(8192) {
                host.process(chunk);
                eager.process(chunk);
            }
            assert_eq!(host.vt_cursor, 0, "{label} within-window must stay lazy");
            host.ensure_vt_caught_up();
            assert_eq!(
                host.parser.screen().state_formatted(),
                eager.screen().state_formatted(),
                "{label} within-window state_formatted mismatch"
            );
            assert_eq!(host.parser.screen().fgcolor(), eager.screen().fgcolor());
            assert_eq!(host.parser.screen().bgcolor(), eager.screen().bgcolor());
            assert_eq!(host.parser.screen().bold(), eager.screen().bold());
            assert_eq!(host.parser.screen().dim(), eager.screen().dim());
            assert_eq!(host.parser.screen().italic(), eager.screen().italic());
            assert_eq!(host.parser.screen().underline(), eager.screen().underline());
            assert_eq!(host.parser.screen().inverse(), eager.screen().inverse());

            // 2. Evicted (>1.5 MiB) burst.
            let mut host2 = screen_sized(24, 80);
            let mut eager2 = vt100::Parser::new(24, 80, HISTORY);
            host2.process(sgr_prefix);
            eager2.process(sgr_prefix);
            let mut big_burst = Vec::with_capacity(1600 * 1024);
            let mut i = 0usize;
            while big_burst.len() < 1536 * 1024 {
                let _ = write!(
                    big_burst,
                    "evict-{i:06} 0123456789abcdef0123456789abcdef\r\n"
                );
                i += 1;
            }
            for chunk in big_burst.chunks(8192) {
                host2.process(chunk);
                eager2.process(chunk);
            }
            assert_eq!(host2.vt_cursor, 0, "{label} evicted burst must stay lazy");
            host2.ensure_vt_caught_up();
            assert_eq!(
                host2.parser.screen().state_formatted(),
                eager2.screen().state_formatted(),
                "{label} evicted state_formatted mismatch"
            );
            assert_eq!(
                extract_full_history(&mut host2.parser),
                extract_full_history(&mut eager2)
            );
        }
    }

    #[test]
    fn evicted_sgr_preserved_when_later_non_reset_sgr_appends_attributes() {
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);

        // Emit >200 bytes of cumulative unreset SGRs ending in bold + green + italic + bg RGB
        // (far exceeding the old 128-byte cap), then >1.5 MiB of plain lines, then `\x1b[4m`
        // (underline, non-reset) both before `cut` and on the final visible line.
        let mut setup = Vec::new();
        for n in 0..20 {
            let _ = write!(setup, "\x1b[38;2;{n};10;20m");
        }
        setup.extend_from_slice(b"\x1b[1;3;32;48;2;0;30;60m");
        assert!(setup.len() > 200);
        host.process(&setup);
        eager.process(&setup);

        let mut mid = Vec::with_capacity(1600 * 1024);
        let mut i = 0usize;
        while mid.len() < 1536 * 1024 {
            let _ = write!(mid, "plain-{i:06} 0123456789abcdef0123456789abcdef\r\n");
            i += 1;
        }
        for chunk in mid.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }

        // Now append `\x1b[4m` (non-reset underline) followed by 2,500 lines so `\x1b[4m`
        // sits between `oldest` and `cut` (triggering `expired && !hit_reset && last_sgr > oldest`).
        host.process(b"\x1b[4m");
        eager.process(b"\x1b[4m");
        let mut tail = Vec::with_capacity(64 * 1024);
        for j in 0..2500 {
            let _ = write!(tail, "underlined-{j:04}\r\n");
        }
        for chunk in tail.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        host.process(b"\x1b[7mFINAL-INVERSE");
        eager.process(b"\x1b[7mFINAL-INVERSE");
        assert_eq!(host.vt_cursor, 0);

        host.ensure_vt_caught_up();
        assert_eq!(
            host.parser.screen().state_formatted(),
            eager.screen().state_formatted()
        );
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert!(host.parser.screen().bold());
        assert!(host.parser.screen().italic());
        assert!(host.parser.screen().underline());
        assert!(host.parser.screen().inverse());
        assert_eq!(host.parser.screen().fgcolor(), vt100::Color::Idx(2));
        assert_eq!(
            host.parser.screen().bgcolor(),
            vt100::Color::Rgb(0, 30, 60)
        );
        let cell_h = host.parser.screen().cell(0, 0).unwrap();
        let cell_e = eager.screen().cell(0, 0).unwrap();
        assert_eq!(cell_h.bold(), cell_e.bold());
        assert_eq!(cell_h.underline(), cell_e.underline());
        assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
        assert_eq!(cell_h.bgcolor(), cell_e.bgcolor());
    }

    #[test]
    fn split_chunk_sgr_straddling_vt_cursor_survives_within_window_trim() {
        // Case 1: 2-chunk split (`\x1b[1;32` caught up at `vt_cursor`, then `m` + 2,500 lines).
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);
        host.process(b"header\r\n\x1b[1;32");
        eager.process(b"header\r\n\x1b[1;32");
        // Force `vt_cursor` catch-up right in the middle of `\x1b[1;32m`.
        let _ = host.snapshot();
        assert_eq!(host.vt_cursor, host.journal.head());

        let mut chunk2 = Vec::with_capacity(48 * 1024);
        chunk2.push(b'm');
        for i in 0..2500 {
            let _ = write!(chunk2, "row-{i:04}\r\n");
        }
        for chunk in chunk2.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        host.ensure_vt_caught_up();
        assert_eq!(
            host.parser.screen().state_formatted(),
            eager.screen().state_formatted()
        );
        assert!(host.parser.screen().bold());
        assert_eq!(host.parser.screen().fgcolor(), vt100::Color::Idx(2));
        let cell_h = host.parser.screen().cell(0, 0).unwrap();
        let cell_e = eager.screen().cell(0, 0).unwrap();
        assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
        assert_eq!(cell_h.bold(), cell_e.bold());

        // Case 2: 3-chunk split (`\x1b[3` caught up -> `2` lazy -> `m` + 2,500 lines).
        let mut host3 = screen_sized(24, 80);
        let mut eager3 = vt100::Parser::new(24, 80, HISTORY);
        host3.process(b"\x1b[3");
        eager3.process(b"\x1b[3");
        let _ = host3.snapshot();
        host3.process(b"2");
        eager3.process(b"2");
        for chunk in chunk2.chunks(8192) {
            host3.process(chunk);
            eager3.process(chunk);
        }
        host3.ensure_vt_caught_up();
        assert_eq!(
            host3.parser.screen().state_formatted(),
            eager3.screen().state_formatted()
        );
        assert_eq!(host3.parser.screen().fgcolor(), vt100::Color::Idx(2));
    }

    #[test]
    fn vte_aligned_escape_scanner_handles_high_bytes_and_osc_esc_c0_splits() {
        let generation = nonce().unwrap();

        // 1. `\x1b\x80` followed in next chunk by `[?1049h`: vte stays in State::Escape on 0x80.
        let mut host = screen();
        let mut eager = vt100::Parser::new(24, 80, HISTORY);
        host.process(b"before\r\n");
        eager.process(b"before\r\n");
        let pre = cursor(&generation, host.journal.head());
        host.process(b"\x1b\x80");
        eager.process(b"\x1b\x80");
        host.process(b"[?1049hALT-HIGH-BYTE");
        eager.process(b"[?1049hALT-HIGH-BYTE");
        assert!(eager.screen().alternate_screen());
        assert!(
            host.parser.screen().alternate_screen(),
            "alt-screen must be detected eagerly after `\\x1b\\x80` + `[?1049h`"
        );
        assert!(
            host.journal.delta(pre.offset).is_none(),
            "journal.invalidate() must fire on `\\x1b\\x80` + `[?1049h`"
        );
        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());

        // 2. `\x1b]0;t\x1b\x00` followed in next chunk by `[?1049h`: OSC -> ESC -> C0 stays in ESC.
        let mut host2 = screen();
        let mut eager2 = vt100::Parser::new(24, 80, HISTORY);
        host2.process(b"before\r\n");
        eager2.process(b"before\r\n");
        let pre2 = cursor(&generation, host2.journal.head());
        host2.process(b"\x1b]0;t\x1b\x00");
        eager2.process(b"\x1b]0;t\x1b\x00");
        host2.process(b"[?1049hALT-OSC-ESC-NUL");
        eager2.process(b"[?1049hALT-OSC-ESC-NUL");
        assert!(eager2.screen().alternate_screen());
        assert!(
            host2.parser.screen().alternate_screen(),
            "alt-screen must be detected eagerly after `\\x1b]0;t\\x1b\\x00` + `[?1049h`"
        );
        assert!(
            host2.journal.delta(pre2.offset).is_none(),
            "journal.invalidate() must fire on `\\x1b]0;t\\x1b\\x00` + `[?1049h`"
        );
        host2.ensure_vt_caught_up();
        assert_eq!(host2.parser.screen().contents(), eager2.screen().contents());

        // 3. `\x1b\x80` followed by `[32mGREEN` must also preserve exact SGR parity.
        let mut host3 = screen();
        let mut eager3 = vt100::Parser::new(24, 80, HISTORY);
        host3.process(b"\x1b\x80");
        eager3.process(b"\x1b\x80");
        host3.process(b"[32mGREEN");
        eager3.process(b"[32mGREEN");
        host3.ensure_vt_caught_up();
        assert_eq!(
            host3.parser.screen().state_formatted(),
            eager3.screen().state_formatted()
        );
        assert_eq!(host3.parser.screen().fgcolor(), vt100::Color::Idx(2));
    }

    #[test]
    fn decstbm_pinned_header_and_footer_survive_lazy_bursts_when_cursor_starts_outside_region() {
        // Case 1: DECSTBM + CUP to row 1 in chunk 1, then `PINNED HEADER\r\n` + 2,500 lines
        // (and then >1.5 MiB more logs) in subsequent plain chunks.
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);
        host.process(b"\x1b[2;24r\x1b[1;1H");
        eager.process(b"\x1b[2;24r\x1b[1;1H");

        let mut body = Vec::with_capacity(64 * 1024);
        body.extend_from_slice(b"PINNED HEADER\r\n");
        for i in 0..2500 {
            let _ = write!(body, "scroll-line-{i:04}\r\n");
        }
        host.process(&body);
        eager.process(&body);

        // Once cursor entered rows 2..24, subsequent >1.5 MiB logs run lazily while preserving row 0.
        let after_header = host.vt_cursor;
        let mut big = Vec::with_capacity(1600 * 1024);
        let mut i = 0usize;
        while big.len() < 1536 * 1024 {
            let _ = write!(big, "post-header-{i:06} 0123456789abcdef\r\n");
            i += 1;
        }
        for chunk in big.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(
            host.vt_cursor, after_header,
            "once cursor is inside DECSTBM region, subsequent logs must stay lazy"
        );
        host.ensure_vt_caught_up();
        assert_eq!(host.parser.screen().contents(), eager.screen().contents());
        assert!(
            host.parser
                .screen()
                .contents()
                .starts_with("PINNED HEADER"),
            "row 0 must still contain PINNED HEADER, got:\n{}",
            host.parser.screen().contents()
        );

        // Case 2: Pinned footer below DECSTBM region (`\x1b[1;20r\x1b[22;1H`).
        let mut host_f = screen_sized(24, 80);
        let mut eager_f = vt100::Parser::new(24, 80, HISTORY);
        host_f.process(b"\x1b[1;20r\x1b[22;1H");
        eager_f.process(b"\x1b[1;20r\x1b[22;1H");
        let mut footer_flood = Vec::with_capacity(48 * 1024);
        footer_flood.extend_from_slice(b"FOOTER-ROW-22\r\nFOOTER-ROW-23\r\n");
        for j in 0..2500 {
            let _ = write!(footer_flood, "footer-tail-{j:04}\r\n");
        }
        host_f.process(&footer_flood);
        eager_f.process(&footer_flood);
        host_f.ensure_vt_caught_up();
        assert_eq!(
            host_f.parser.screen().contents(),
            eager_f.screen().contents()
        );
        assert!(host_f.parser.screen().contents().contains("FOOTER-ROW-22"));
        assert!(host_f.parser.screen().contents().contains("FOOTER-ROW-23"));
    }
}
