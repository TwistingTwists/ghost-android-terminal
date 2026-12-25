//! Cursor positions count PTY output bytes. Input is never journaled or retried.
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct Cursor {
    pub generation: String,
    pub offset: u64,
    pub cols: u16,
    pub rows: u16,
}

#[derive(Default)]
pub struct Journal {
    bytes: VecDeque<u8>,
    head: u64,
    barrier: u64,
}

pub const WINDOW: usize = 1024 * 1024;
impl Journal {
    pub fn append(&mut self, data: &[u8]) {
        self.head += data.len() as u64;
        let tail = &data[data.len().saturating_sub(WINDOW)..];
        let discard = (self.bytes.len() + tail.len()).saturating_sub(WINDOW);
        self.bytes.drain(..discard);
        self.bytes.extend(tail);
    }
    pub fn head(&self) -> u64 {
        self.head
    }
    pub fn invalidate(&mut self) {
        self.barrier = self.head;
    }
    pub fn expired(&self, offset: u64) -> bool {
        offset < self.head - self.bytes.len() as u64 || offset > self.head
    }
    fn copy_capped(&self, offset: u64, max_len: usize) -> Vec<u8> {
        let available = (self.head - offset) as usize;
        let len = available.min(max_len);
        if len == 0 {
            return Vec::new();
        }
        let start = self.bytes.len() - available;
        let mut out = Vec::with_capacity(len);
        let (first, second) = self.bytes.as_slices();
        if start < first.len() {
            let take_first = (first.len() - start).min(len);
            out.extend_from_slice(&first[start..start + take_first]);
            let rem = len - take_first;
            if rem > 0 {
                out.extend_from_slice(&second[..rem]);
            }
        } else {
            let s = start - first.len();
            out.extend_from_slice(&second[s..s + len]);
        }
        out
    }
    pub fn delta(&self, offset: u64) -> Option<Vec<u8>> {
        if self.expired(offset) || offset < self.barrier {
            return None;
        }
        Some(self.copy_capped(offset, usize::MAX))
    }
    /// Copy up to `max_len` bytes starting at `offset` if `offset` is retained
    /// and has not crossed an invalidation barrier.
    pub fn delta_capped(&self, offset: u64, max_len: usize) -> Option<Vec<u8>> {
        if self.expired(offset) || offset < self.barrier {
            return None;
        }
        Some(self.copy_capped(offset, max_len))
    }
    /// Copy up to `max_len` raw PTY bytes starting at `offset` for an already
    /// attached live stream. Unlike [`Self::delta`] (used on reconnect), this
    /// ignores alt-screen/resize barriers because an attached terminal is
    /// already consuming the contiguous byte stream in order; it returns `None`
    /// only when `offset` has fallen outside [`WINDOW`] or past `head`.
    pub fn read_capped(&self, offset: u64, max_len: usize) -> Option<Vec<u8>> {
        if self.expired(offset) {
            return None;
        }
        Some(self.copy_capped(offset, max_len))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_window_and_reset_boundaries() {
        let mut journal = Journal::default();
        journal.append(&vec![0; WINDOW + 1]);
        assert!(journal.expired(0));
        assert_eq!(journal.delta(1).unwrap().len(), WINDOW);
        journal.invalidate();
        assert!(journal.delta(1).is_none());
        let cursor = journal.head();
        journal.append(b"\x1b[");
        journal.append("35m界".as_bytes());
        assert_eq!(journal.delta(cursor).unwrap(), "\x1b[35m界".as_bytes());
        assert_eq!(journal.delta(journal.head()).unwrap(), b"");
        assert!(journal.delta(journal.head() + 1).is_none());
    }

    #[test]
    fn capped_reads_preserve_wraparound_bytes_and_barrier_semantics() {
        let mut journal = Journal::default();
        // Push 1.5 MiB of patterned bytes so the internal VecDeque wraps around.
        let total = WINDOW + WINDOW / 2;
        let payload: Vec<u8> = (0..total).map(|i| (i % 251) as u8).collect();
        for chunk in payload.chunks(4096) {
            journal.append(chunk);
        }
        let oldest = journal.head() - WINDOW as u64;
        assert!(journal.read_capped(oldest - 1, 64).is_none());
        assert!(journal.delta_capped(oldest - 1, 64).is_none());
        assert!(journal.read_capped(journal.head() + 1, 64).is_none());

        // Drain the entire 1 MiB retained window in 64 KiB capped chunks and verify exact bytes.
        let mut cursor = oldest;
        let mut rebuilt = Vec::with_capacity(WINDOW);
        while cursor < journal.head() {
            let chunk = journal.read_capped(cursor, 65536).unwrap();
            assert!(!chunk.is_empty() && chunk.len() <= 65536);
            rebuilt.extend_from_slice(&chunk);
            cursor += chunk.len() as u64;
        }
        assert_eq!(rebuilt, &payload[total - WINDOW..]);
        assert_eq!(journal.read_capped(cursor, 65536).unwrap(), b"");
        assert_eq!(journal.read_capped(oldest, 0).unwrap(), b"");

        // Invalidation blocks delta()/delta_capped() across the barrier while
        // read_capped() keeps streaming retained bytes for an already-attached client.
        journal.invalidate();
        assert!(journal.delta(oldest).is_none());
        assert!(journal.delta_capped(oldest, 65536).is_none());
        assert_eq!(
            journal.read_capped(oldest, 128).unwrap(),
            &payload[total - WINDOW..total - WINDOW + 128]
        );
    }
}
