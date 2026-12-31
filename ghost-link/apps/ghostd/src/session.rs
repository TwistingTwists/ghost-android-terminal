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

mod screen;
pub use screen::AttachMode;
use screen::{DATA_CHUNK, Screen};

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
                    head_writer.store(state.head(), Ordering::Release);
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
            _ = superseded => Err(anyhow::anyhow!("Session taken over")),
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
                    let coalesce_until =
                        if !coalesce_window.is_zero() && available < DATA_CHUNK as u64 && !ended {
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

#[cfg(test)]
mod stream_tests;
