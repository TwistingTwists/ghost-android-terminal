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
    pub fn delta(&self, offset: u64) -> Option<Vec<u8>> {
        if self.expired(offset) || offset < self.barrier {
            return None;
        }
        let start = self.bytes.len() - (self.head - offset) as usize;
        Some(self.bytes.range(start..).copied().collect())
    }
}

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
