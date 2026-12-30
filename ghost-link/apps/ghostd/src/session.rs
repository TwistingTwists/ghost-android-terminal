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

struct Screen {
    parser: vt100::Parser,
    journal: sync::Journal,
    size: PtySize,
}
const HISTORY: usize = 2000;
const DATA_CHUNK: usize = 65536;
const OUTPUT_COALESCE_WINDOW: Duration = Duration::from_millis(2);
const RESYNC_PACE_WINDOW: Duration = Duration::from_millis(16);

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
    fn process(&mut self, bytes: &[u8]) {
        let was_alt = self.parser.screen().alternate_screen();
        self.parser.process(bytes);
        self.journal.append(bytes);
        if was_alt || self.parser.screen().alternate_screen() {
            self.journal.invalidate();
        }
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

    // Capture history and cursor under the same mutex as PTY output.
    fn sync(&mut self, generation: &str, cursor: Option<&sync::Cursor>) -> (u8, Vec<u8>, u64) {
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
    fn snapshot(&self) -> (Vec<u8>, u64) {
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
        let screen = Arc::new(ScreenLock::new(Screen {
            parser: vt100::Parser::new(24, 80, HISTORY),
            journal: sync::Journal::default(),
            size,
        }));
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
    let mut screen = Screen {
        parser: vt100::Parser::new(24, 80, HISTORY),
        journal: sync::Journal::default(),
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
        Screen {
            parser: vt100::Parser::new(24, 80, HISTORY),
            journal: sync::Journal::default(),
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
        // Saturate ScreenLock in a tight loop simulating continuous PTY scrolling.
        let chunk = vec![b'\n'; 4096];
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
            let (k_rsz, p_rsz) =
                tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
            assert_eq!(k_rsz, FULL);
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
}
