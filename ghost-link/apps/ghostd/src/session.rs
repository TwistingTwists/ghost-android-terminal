use anyhow::{Context, Result, ensure};
use ghost_link::*;
use portable_pty::{ChildKiller, CommandBuilder, MasterPty, PtySize, native_pty_system};
use std::{
    io::{Read, Write},
    path::Path,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};
use tokio::sync::{broadcast, mpsc, watch};

struct Screen {
    parser: vt100::Parser,
    journal: sync::Journal,
    changes: broadcast::Sender<Vec<u8>>,
    size: PtySize,
}
const HISTORY: usize = 2000;

#[derive(Clone, Copy)]
pub enum AttachMode<'a> {
    Legacy,
    Sync(Option<&'a sync::Cursor>, bool),
}

impl Screen {
    fn process(&mut self, bytes: &[u8]) {
        let was_alt = self.parser.screen().alternate_screen();
        self.parser.process(bytes);
        self.journal.append(bytes);
        if was_alt || self.parser.screen().alternate_screen() {
            self.journal.invalidate();
        }
        let _ = self.changes.send(bytes.to_vec());
    }

    fn history(&mut self) -> (Vec<u8>, bool) {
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

    // Capture history, cursor and subscriber under the same mutex as PTY output.
    fn sync(
        &mut self,
        generation: &str,
        cursor: Option<&sync::Cursor>,
    ) -> (u8, Vec<u8>, broadcast::Receiver<Vec<u8>>) {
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
        let mut buf = vec![u8::from(gap)];
        buf.extend(self.journal.head().to_be_bytes());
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
        (kind, buf, self.changes.subscribe())
    }

    fn initial(
        &mut self,
        generation: &str,
        mode: AttachMode<'_>,
    ) -> (u8, Vec<u8>, broadcast::Receiver<Vec<u8>>) {
        if let AttachMode::Sync(cursor, images) = mode {
            let (kind, mut bytes, changes) = self.sync(generation, cursor);
            if images {
                bytes[0] |= upload::SUPPORTED | upload::RESUMABLE;
            }
            return (kind, bytes, changes);
        }
        let (frame, rx) = self.snapshot();
        (SNAPSHOT, frame, rx)
    }

    // Take the snapshot and subscribe under the same lock as process() + send().
    fn snapshot(&self) -> (Vec<u8>, broadcast::Receiver<Vec<u8>>) {
        let screen = self.parser.screen();
        let mut buf = Vec::new();
        buf.extend(self.size.cols.to_be_bytes());
        buf.extend(self.size.rows.to_be_bytes());
        buf.extend(b"\x1bc");
        if screen.alternate_screen() {
            buf.extend(b"\x1b[?1049h");
        }
        buf.extend(screen.state_formatted());
        (buf, self.changes.subscribe())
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
    screen: Arc<Mutex<Screen>>,
}
impl Session {
    pub(super) fn recently_interactive(&self, peer: &str) -> bool {
        self.owner == peer && self.activity.recent()
    }

    pub fn open(session_id: &str, owner: String, home_dir: &Path) -> Result<Self> {
        let size = PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        };
        let generation = nonce()?;
        let pair = native_pty_system().openpty(size)?;
        let mut reader = pair.master.try_clone_reader()?;
        let mut sink = pair.master.take_writer()?;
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
        let mut child = pair.slave.spawn_command(cmd)?;
        drop(pair.slave);
        let pid = child.process_id().context("no PID")?;
        let killer = Mutex::new(child.clone_killer());
        let ended = Arc::new(AtomicBool::new(false));
        let done = ended.clone();
        let (ended_tx, _ended_rx) = watch::channel(false);
        let ended_tx_reader = ended_tx.clone();
        let screen = Arc::new(Mutex::new(Screen {
            parser: vt100::Parser::new(24, 80, HISTORY),
            journal: sync::Journal::default(),
            changes: broadcast::channel(128).0,
            size,
        }));
        let output = screen.clone();
        thread::spawn(move || {
            let mut buf = [0; 8192];
            while let Ok(n) = reader.read(&mut buf) {
                if n == 0 {
                    break;
                }
                let mut state = output.lock().unwrap();
                state.process(&buf[..n]);
            }
            done.store(true, Ordering::Release);
            ended_tx_reader.send_replace(true);
            let _ = output.lock().unwrap().changes.send(Vec::new());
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
        let _ = self.screen.lock().unwrap().changes.send(Vec::new());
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
        let mut state = self.screen.lock().unwrap();
        let size = PtySize {
            rows,
            cols,
            pixel_width: 0,
            pixel_height: 0,
        };
        self.master.lock().unwrap().resize(size)?;
        if size.cols != state.size.cols || size.rows != state.size.rows {
            state.journal.invalidate();
        }
        state.parser.screen_mut().set_size(rows, cols);
        state.size = size;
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

    async fn interact(
        &self,
        input: &mut Reader,
        out: &mut Writer,
        mode: AttachMode<'_>,
    ) -> Result<()> {
        ensure!(!self.ended.load(Ordering::Acquire), "Session ended");
        let (kind, snapshot, mut changes) =
            self.screen.lock().unwrap().initial(&self.generation, mode);
        write(out, OK, self.generation.as_bytes()).await?;
        write(out, kind, &snapshot).await?;
        let (actions, mut events) = mpsc::channel(8);
        // Never cancel a partially read length prefix when terminal output arrives.
        let incoming = async {
            loop {
                let (kind, b) =
                    tokio::time::timeout(Duration::from_secs(40), read(input)).await??;
                match kind {
                    DATA => {
                        self.activity.input();
                        self.writer.send(b).await?
                    }
                    RESIZE => self.resize(&b)?,
                    REFRESH | PING => actions.send(kind).await?,
                    DETACH => return Ok::<(), anyhow::Error>(()),
                    _ => anyhow::bail!("invalid input"),
                }
            }
        };
        let outgoing = async {
            loop {
                tokio::select! {
                    Some(kind)=events.recv()=>if kind==PING {
                        if matches!(mode,AttachMode::Sync(..)) {
                            let head = self.screen.lock().unwrap().journal.head();
                            write(out,HEAD,&head.to_be_bytes()).await?;
                        }
                        write(out,PONG,&[]).await?
                    }
                    else {
                        let (kind,snapshot,next)=self.screen.lock().unwrap().initial(&self.generation,match mode {AttachMode::Legacy=>AttachMode::Legacy, AttachMode::Sync(_,images)=>AttachMode::Sync(None,images)});
                        changes=next;
                        write(out,kind,&snapshot).await?;
                    },
                    bytes=changes.recv()=> {
                        let bytes=bytes?;
                        if bytes.is_empty(){write(out,DETACH,&[]).await?; return Ok::<(),anyhow::Error>(())}
                        write(out,DATA,&bytes).await?;
                    }
                }
            }
        };
        tokio::select! {result=incoming=>result,result=outgoing=>result}
    }
}

#[test]
fn idle_alternate_screen_restores_cursor_style_and_wide_cells() {
    let mut screen = Screen {
        parser: vt100::Parser::new(24, 80, HISTORY),
        journal: sync::Journal::default(),
        changes: broadcast::channel(2).0,
        size: PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        },
    };
    screen
        .parser
        .process("\x1b[?1049h\x1b[5;8H\x1b[32m界TUI\x1b[?25l".as_bytes());
    let (bytes, mut changes) = screen.snapshot();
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
    screen.changes.send(vec![1]).unwrap();
    assert_eq!(changes.try_recv().unwrap(), vec![1]);
}

#[cfg(test)]
mod sync_tests {
    use super::*;
    fn screen() -> Screen {
        Screen {
            parser: vt100::Parser::new(24, 80, HISTORY),
            journal: sync::Journal::default(),
            changes: broadcast::channel(32).0,
            size: PtySize {
                rows: 24,
                cols: 80,
                pixel_width: 0,
                pixel_height: 0,
            },
        }
    }
    fn cursor(generation: &str, offset: u64) -> sync::Cursor {
        sync::Cursor {
            generation: generation.to_owned(),
            offset,
            cols: 80,
            rows: 24,
        }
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
            let (kind, delta, mut updates) = host.sync(&generation, Some(&start));
            assert_eq!(kind, DELTA);
            assert_eq!(&delta[56..], &data[cut..]);
            local.process(&delta[56..]);
            host.process(b"live");
            local.process(&updates.try_recv().unwrap());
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
}
