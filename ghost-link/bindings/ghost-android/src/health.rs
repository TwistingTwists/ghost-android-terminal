//! Heartbeats are advisory. Only a stream failure or an explicit detach
//! should take an attachment away from the user.
use crate::client::{Client, Refresh};
use anyhow::Result;
use ghost_link::{DATA, DELTA, FULL, SNAPSHOT, transport::Link};
use std::{
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    sync::{mpsc::UnboundedSender, watch},
    time::{Instant, sleep_until},
};

pub const HEALTH: u8 = 15; // local JNI bridge only
pub const PATH: u8 = 16; // local JNI bridge only
pub const PING_SENT: u8 = 17; // local JNI bridge only
pub const INTERVAL: Duration = Duration::from_secs(6);
pub const MIN_DEADLINE: Duration = Duration::from_secs(3);

pub const PATH_CLEARED: u8 = 0;
pub const PATH_SLOW: u8 = 1;
pub const PATH_STALLED: u8 = 2;
pub const PATH_COALESCED: u8 = 3;

pub type Local = (u8, Vec<u8>);

static NEXT_PROBE: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Timing {
    pub interval: Duration,
    pub min_deadline: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            interval: INTERVAL,
            min_deadline: MIN_DEADLINE,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Claimed,
    Sent,
    Escalated,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ProbeStatus {
    Cleared,
    Slow,
    Stalled,
    Coalesced,
}

impl ProbeStatus {
    pub fn codes(self) -> (u8, u8) {
        match self {
            Self::Cleared => (0, PATH_CLEARED),
            Self::Slow => (1, PATH_SLOW),
            Self::Stalled => (1, PATH_STALLED),
            Self::Coalesced => (1, PATH_COALESCED),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Claim {
    pub rtt_ms: Option<u64>,
    pub app: u64,
    pub udp: u64,
    pub epoch: u64,
    pub covered: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Probe {
    pub id: u64,
    pub phase: Phase,
    pub claimed_at: Instant,
    pub sent_at: Option<Instant>,
    pub start: Instant,
    pub deadline: Instant,
    pub rtt_ms: Option<u64>,
    pub deadline_ms: u64,
    pub app_at_claim: u64,
    pub app_at_send: Option<u64>,
    pub udp_at_claim: u64,
    pub udp_at_send: Option<u64>,
    pub app_base: u64,
    pub udp_base: u64,
    pub app_seen: u64,
    pub udp_seen: u64,
    pub last_app_at: Instant,
    pub last_udp_at: Instant,
    pub epoch_at_claim: u64,
    pub covered: bool,
    pub status: ProbeStatus,
    pub escalated: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    Idle { next: Instant },
    Slow { next: Instant },
    Escalate { epoch: u64, next: Instant },
    Coalesced { next: Instant },
}

pub fn deadline_for(rtt_ms: Option<u64>, timing: Timing) -> Duration {
    match rtt_ms {
        Some(rtt) => Duration::from_millis(rtt.saturating_mul(4)).max(timing.min_deadline),
        None => timing.interval,
    }
}

// PONGs are unnumbered. Keep at most one outstanding, even on route churn.
pub fn begin(
    pending: &watch::Sender<Option<Probe>>,
    claim: Claim,
    timing: Timing,
) -> Option<Probe> {
    let mut armed = None;
    pending.send_if_modified(|slot| {
        if slot.is_some() {
            return false;
        }
        let now = Instant::now();
        let duration = deadline_for(claim.rtt_ms, timing);
        let deadline_ms = u64::try_from(duration.as_millis()).unwrap_or(u64::MAX);
        let probe = Probe {
            id: NEXT_PROBE.fetch_add(1, Ordering::Relaxed),
            phase: Phase::Claimed,
            claimed_at: now,
            sent_at: None,
            start: now,
            deadline: now + duration,
            rtt_ms: claim.rtt_ms,
            deadline_ms,
            app_at_claim: claim.app,
            app_at_send: None,
            udp_at_claim: claim.udp,
            udp_at_send: None,
            app_base: claim.app,
            udp_base: claim.udp,
            app_seen: claim.app,
            udp_seen: claim.udp,
            last_app_at: now,
            last_udp_at: now,
            epoch_at_claim: claim.epoch,
            covered: claim.covered,
            status: ProbeStatus::Cleared,
            escalated: false,
        };
        *slot = Some(probe);
        armed = Some(probe);
        true
    });
    armed
}

// Record PING write completion without ever reverting an escalated probe.
// A completion before the claim deadline re-anchors the window at completion;
// a completion after it keeps the claim window and baselines.
pub fn mark_sent(
    pending: &watch::Sender<Option<Probe>>,
    claimed: &Probe,
    app: u64,
    udp: u64,
) -> Option<Probe> {
    let mut recorded = None;
    pending.send_if_modified(|slot| {
        let Some(probe) = slot.as_mut() else {
            return false;
        };
        if probe.id != claimed.id || probe.sent_at.is_some() {
            return false;
        }
        let now = Instant::now();
        probe.sent_at = Some(now);
        probe.app_at_send = Some(app);
        probe.udp_at_send = Some(udp);
        if probe.phase != Phase::Escalated {
            probe.phase = Phase::Sent;
            if now < probe.deadline {
                let duration = Duration::from_millis(probe.deadline_ms);
                probe.start = now;
                probe.deadline = now + duration;
                probe.app_base = app;
                probe.udp_base = udp;
                probe.app_seen = app;
                probe.udp_seen = udp;
                probe.last_app_at = now;
                probe.last_udp_at = now;
            }
        }
        recorded = Some(*probe);
        true
    });
    recorded
}

pub fn reanchor(probe: &mut Probe, now: Instant, app: u64, udp: u64) {
    let duration = Duration::from_millis(probe.deadline_ms);
    probe.start = now;
    probe.deadline = now + duration;
    probe.app_base = app;
    probe.udp_base = udp;
    probe.app_seen = app;
    probe.udp_seen = udp;
    probe.last_app_at = now;
    probe.last_udp_at = now;
    probe.status = ProbeStatus::Cleared;
    probe.escalated = false;
    probe.phase = if probe.sent_at.is_some() {
        Phase::Sent
    } else {
        Phase::Claimed
    };
}

fn observe(probe: &mut Probe, now: Instant, app: u64, udp: u64) -> bool {
    let mut advanced = false;
    if app > probe.app_seen {
        probe.app_seen = app;
        probe.last_app_at = now;
        advanced = true;
    }
    if udp > probe.udp_seen {
        probe.udp_seen = udp;
        probe.last_udp_at = now;
        advanced = true;
    }
    advanced
}

// Pure evaluation of one check instant while a probe is outstanding.
// Worst-case detection is INTERVAL + 2 x deadline: a frame arriving just
// before the deadline keeps the path SLOW at the deadline, then escalates to
// STALLED one quiet window (deadline duration) later.
pub fn evaluate(
    mut probe: Probe,
    now: Instant,
    app: u64,
    udp: u64,
    epoch_now: u64,
    adaptive: bool,
) -> (Probe, Outcome) {
    let advanced = observe(&mut probe, now, app, udp);
    let quiet = Duration::from_millis(probe.deadline_ms);
    if probe.phase == Phase::Escalated {
        if advanced {
            probe.status = ProbeStatus::Cleared;
        }
        return (probe, Outcome::Idle { next: now + quiet });
    }
    let last_activity = probe.last_app_at.max(probe.last_udp_at);
    if now < last_activity + quiet {
        probe.status = ProbeStatus::Slow;
        return (
            probe,
            Outcome::Slow {
                next: last_activity + quiet,
            },
        );
    }
    probe.phase = Phase::Escalated;
    probe.escalated = true;
    let next = now + quiet;
    // Gate-off skips epoch/handoff coalescing entirely: every escalated probe
    // requests one legacy refresh. Probes are never covered in gate-off.
    if adaptive && (probe.covered || epoch_now != probe.epoch_at_claim) {
        probe.status = ProbeStatus::Coalesced;
        (probe, Outcome::Coalesced { next })
    } else {
        probe.status = ProbeStatus::Stalled;
        (
            probe,
            Outcome::Escalate {
                epoch: probe.epoch_at_claim,
                next,
            },
        )
    }
}

pub fn record_inbound(kind: u8, bytes: usize, inbound: &AtomicU64) {
    if matches!(kind, DATA | SNAPSHOT | FULL | DELTA) {
        inbound.fetch_add(bytes as u64, Ordering::SeqCst);
    }
}

pub fn ping_sent(probe: &Probe) -> Local {
    let rtt = u32::try_from(probe.rtt_ms.unwrap_or(0)).unwrap_or(u32::MAX);
    let deadline = u32::try_from(probe.deadline_ms).unwrap_or(u32::MAX);
    let mut body = Vec::with_capacity(8);
    body.extend_from_slice(&rtt.to_be_bytes());
    body.extend_from_slice(&deadline.to_be_bytes());
    (PING_SENT, body)
}

pub fn metrics(link: &Link) -> Vec<u8> {
    let (path, up, down, sent, lost) = link.metrics();
    let mut record = vec![path.route.code()];
    for n in [path.rtt_ms.unwrap_or(0), up, down] {
        record.extend(n.to_be_bytes());
    }
    record.extend([path.direct_paths, path.relay_paths]);
    record.extend(sent.to_be_bytes());
    record.extend(lost.to_be_bytes());
    record
}

struct Emitter {
    local: UnboundedSender<Local>,
    health: u8,
    path: u8,
}

impl Emitter {
    fn new(local: UnboundedSender<Local>) -> Self {
        Self {
            local,
            health: 0,
            path: PATH_CLEARED,
        }
    }

    fn send_status(&mut self, status: ProbeStatus) {
        let (health, path) = status.codes();
        if health != self.health {
            self.health = health;
            let _ = self.local.send((HEALTH, vec![health]));
        }
        if path != self.path {
            self.path = path;
            let _ = self.local.send((PATH, vec![path]));
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Event {
    Probe,
    Resume,
    Timer,
}

struct Monitor<U> {
    pending: watch::Sender<Option<Probe>>,
    rx: watch::Receiver<Option<Probe>>,
    resume: watch::Receiver<u64>,
    inbound: Arc<AtomicU64>,
    udp: U,
    client: Arc<Client>,
    emitter: Emitter,
    next_check: Option<Instant>,
}

pub async fn monitor<U>(
    pending: watch::Sender<Option<Probe>>,
    inbound: Arc<AtomicU64>,
    udp: U,
    client: Arc<Client>,
    local: UnboundedSender<Local>,
    _timing: Timing,
) -> Result<()>
where
    U: Fn() -> u64,
{
    let rx = pending.subscribe();
    let resume = client.subscribe_resume();
    let mut monitor = Monitor {
        pending,
        rx,
        resume,
        inbound,
        udp,
        client,
        emitter: Emitter::new(local),
        next_check: None,
    };
    monitor.run().await
}

impl<U> Monitor<U>
where
    U: Fn() -> u64,
{
    async fn wait(&mut self, at: Option<Instant>) -> Result<Event> {
        match at {
            Some(at) => {
                tokio::select! {
                    biased;
                    r = self.resume.changed() => { r?; Ok(Event::Resume) }
                    r = self.rx.changed() => { r?; Ok(Event::Probe) }
                    _ = sleep_until(at) => Ok(Event::Timer),
                }
            }
            None => {
                tokio::select! {
                    biased;
                    r = self.resume.changed() => { r?; Ok(Event::Resume) }
                    r = self.rx.changed() => { r?; Ok(Event::Probe) }
                }
            }
        }
    }

    // Both modes pause evaluation while backgrounded and re-anchor a fresh
    // deadline on Resume; suspended time never counts as a stalled path.
    fn handle_resume(&mut self) {
        self.resume.borrow_and_update();
        let now = Instant::now();
        let app = self.inbound.load(Ordering::SeqCst);
        let udp = (self.udp)();
        let mut anchored = false;
        self.pending.send_if_modified(|slot| {
            let Some(probe) = slot.as_mut() else {
                return false;
            };
            reanchor(probe, now, app, udp);
            anchored = true;
            true
        });
        if anchored {
            self.next_check = None;
            self.emitter.send_status(ProbeStatus::Cleared);
        }
    }

    // Undo an escalation that raced with a suspend: the probe returns to its
    // un-escalated phase and the monitor pauses on the foreground gate.
    // Nothing is emitted; Resume re-anchors the window.
    fn revert_escalation(&mut self, id: u64) {
        self.pending.send_if_modified(|slot| {
            let Some(current) = slot.as_mut() else {
                return false;
            };
            if current.id != id || current.phase != Phase::Escalated {
                return false;
            }
            current.phase = if current.sent_at.is_some() {
                Phase::Sent
            } else {
                Phase::Claimed
            };
            current.escalated = false;
            current.status = ProbeStatus::Cleared;
            true
        });
        self.next_check = None;
    }

    async fn evaluate_probe(&mut self, probe: Probe) -> Result<()> {
        // Suspend can land between the run loop's foreground gate and this
        // call; never evaluate a deadline while backgrounded.
        if !self.client.foreground() {
            return Ok(());
        }
        let adaptive = self.client.adaptive();
        let now = Instant::now();
        let app = self.inbound.load(Ordering::SeqCst);
        let received = (self.udp)();
        let epoch_now = self.client.epoch();
        let mut outcome = Outcome::Idle { next: now };
        let mut evaluated = None;
        self.pending.send_if_modified(|slot| {
            let Some(current) = slot.as_mut() else {
                return false;
            };
            if current.id != probe.id {
                return false;
            }
            let (next, result) = evaluate(*current, now, app, received, epoch_now, adaptive);
            evaluated = Some(next);
            outcome = result;
            if *current == next {
                false
            } else {
                *current = next;
                true
            }
        });
        let Some(evaluated) = evaluated else {
            return Ok(());
        };
        match outcome {
            Outcome::Slow { .. } => {
                self.next_check = None;
                self.emitter.send_status(ProbeStatus::Slow);
            }
            Outcome::Coalesced { next } => {
                self.next_check = Some(next);
                self.emitter.send_status(ProbeStatus::Coalesced);
            }
            Outcome::Idle { next } => {
                self.next_check = Some(next);
                self.emitter.send_status(evaluated.status);
            }
            Outcome::Escalate { epoch, next } => {
                // Suspend may have landed since the pre-check above; skip the
                // forced refresh entirely while backgrounded.
                if !self.client.foreground() {
                    self.revert_escalation(evaluated.id);
                    return Ok(());
                }
                self.next_check = Some(next);
                let refresh = if adaptive {
                    self.client.clone().refresh_for_stall(epoch).await
                } else {
                    // Gate off requests the legacy non-forced notify once per
                    // escalated probe with no epoch/handoff coalescing.
                    self.client.clone().refresh_for_stall_legacy()
                };
                self.finish_escalation(&evaluated, refresh);
            }
        }
        Ok(())
    }

    // Apply the result of a stall refresh. Suspend can race while the refresh
    // await is pending: there is an inherent tiny window where
    // refresh_for_stall has already claimed the epoch and fired the forced
    // rebind before foreground turned false, which only advances the epoch
    // (benign). What must never happen is a warning or a lingering escalated
    // probe while backgrounded, so if foreground is gone the escalation is
    // reverted with no emission and the monitor pauses until Resume
    // re-anchors the window.
    fn finish_escalation(&mut self, evaluated: &Probe, refresh: Refresh) {
        if !self.client.foreground() {
            self.revert_escalation(evaluated.id);
            return;
        }
        let status = match refresh {
            Refresh::Fired => ProbeStatus::Stalled,
            Refresh::Coalesced | Refresh::Unavailable => ProbeStatus::Coalesced,
        };
        let mut alive = false;
        self.pending.send_if_modified(|slot| {
            let Some(current) = slot.as_mut() else {
                return false;
            };
            if current.id != evaluated.id || current.phase != Phase::Escalated {
                return false;
            }
            alive = true;
            if current.status == status {
                return false;
            }
            current.status = status;
            true
        });
        if alive {
            self.emitter.send_status(status);
        }
    }

    async fn run(&mut self) -> Result<()> {
        loop {
            if self.resume.has_changed().unwrap_or(false) {
                self.handle_resume();
                continue;
            }
            let current = *self.rx.borrow_and_update();
            let Some(probe) = current else {
                self.next_check = None;
                self.emitter.send_status(ProbeStatus::Cleared);
                match self.wait(None).await? {
                    Event::Resume => self.handle_resume(),
                    Event::Probe => {}
                    Event::Timer => {}
                }
                continue;
            };
            // Background time is never a stalled path. While the app is not
            // foregrounded, stop evaluating deadlines and wait for Resume (or
            // a PONG clearing the probe).
            if !self.client.foreground() {
                match self.wait(None).await? {
                    Event::Resume => self.handle_resume(),
                    Event::Probe | Event::Timer => {}
                }
                continue;
            }
            let quiet = Duration::from_millis(probe.deadline_ms);
            if probe.phase == Phase::Escalated && self.next_check.is_none() {
                self.next_check = Some(Instant::now() + quiet);
            }
            let at = if probe.phase == Phase::Escalated {
                self.next_check
            } else {
                Some(probe.last_app_at.max(probe.last_udp_at) + quiet)
            };
            if let Some(at) = at
                && Instant::now() < at
            {
                match self.wait(Some(at)).await? {
                    Event::Resume => {
                        self.handle_resume();
                        continue;
                    }
                    Event::Probe => continue,
                    Event::Timer => {}
                }
                // Suspend may arrive while the deadline sleep was pending.
                if !self.client.foreground() {
                    continue;
                }
            }
            self.evaluate_probe(probe).await?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::client::Client;
    use std::sync::atomic::AtomicUsize;
    use tokio::sync::{mpsc::UnboundedReceiver, oneshot};

    struct Harness {
        client: Arc<Client>,
        pending: watch::Sender<Option<Probe>>,
        inbound: Arc<AtomicU64>,
        udp: Arc<AtomicU64>,
        local: UnboundedReceiver<Local>,
        task: tokio::task::JoinHandle<Result<()>>,
        timing: Timing,
    }

    fn harness_with(client: Arc<Client>, timing: Timing) -> Harness {
        let (pending, _) = watch::channel(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let udp = Arc::new(AtomicU64::new(0));
        let (local_tx, local) = tokio::sync::mpsc::unbounded_channel();
        let udp_probe = udp.clone();
        let task = tokio::spawn(monitor(
            pending.clone(),
            inbound.clone(),
            move || udp_probe.load(Ordering::SeqCst),
            client.clone(),
            local_tx,
            timing,
        ));
        Harness {
            client,
            pending,
            inbound,
            udp,
            local,
            task,
            timing,
        }
    }

    async fn adaptive_client(key: u8) -> Arc<Client> {
        let client = Client::with_internet(&[key; 32]).await;
        client.set_adaptive(true);
        client
    }

    fn harness(client: Arc<Client>) -> Harness {
        harness_with(client, Timing::default())
    }

    async fn settle() {
        for _ in 0..16 {
            tokio::task::yield_now().await;
        }
    }

    // Move the paused clock without yielding to the monitor task, as when
    // the process is suspended before an explicit Resume.
    fn jump(duration: Duration) {
        use std::future::Future;
        let mut advance = Box::pin(tokio::time::advance(duration));
        let mut context = std::task::Context::from_waker(std::task::Waker::noop());
        let _ = advance.as_mut().poll(&mut context);
    }

    impl Harness {
        fn claim(&self, rtt_ms: Option<u64>) -> Probe {
            let claim = Claim {
                rtt_ms,
                app: self.inbound.load(Ordering::SeqCst),
                udp: self.udp.load(Ordering::SeqCst),
                epoch: self.client.epoch(),
                covered: self.client.handoff_open(),
            };
            begin(&self.pending, claim, self.timing).expect("claim")
        }

        fn arm(&self, rtt_ms: Option<u64>) -> Probe {
            let claimed = self.claim(rtt_ms);
            mark_sent(
                &self.pending,
                &claimed,
                self.inbound.load(Ordering::SeqCst),
                self.udp.load(Ordering::SeqCst),
            )
            .expect("sent")
        }

        fn record(&self, kind: u8, bytes: usize) {
            record_inbound(kind, bytes, &self.inbound);
        }

        async fn next(&mut self) -> Local {
            self.local.recv().await.expect("local frame")
        }

        async fn expect(&mut self, tag: u8, body: &[u8]) {
            let frame = self.next().await;
            assert_eq!((frame.0, frame.1.as_slice()), (tag, body));
        }

        async fn path_code(&mut self) -> u8 {
            loop {
                let (tag, body) = self.next().await;
                match tag {
                    PATH => return body[0],
                    HEALTH => {}
                    other => panic!("unexpected frame {other}"),
                }
            }
        }

        fn drain(&mut self) -> Vec<Local> {
            let mut frames = Vec::new();
            while let Ok(frame) = self.local.try_recv() {
                frames.push(frame);
            }
            frames
        }

        fn pong(&self) {
            self.pending.send_replace(None);
            self.client.pong_received();
        }

        fn abort(&self) {
            self.task.abort();
        }
    }

    #[tokio::test(start_paused = true)]
    async fn claim_arms_deadline_before_ping_write_completes() {
        let client = adaptive_client(11).await;
        let mut h = harness(client.clone());
        let claimed = h.claim(Some(40));
        assert_eq!(claimed.deadline_ms, 3_000);
        assert_eq!(claimed.phase, Phase::Claimed);
        assert_eq!(
            claimed.deadline,
            claimed.claimed_at + Duration::from_millis(3_000)
        );

        tokio::time::advance(Duration::from_millis(2_999)).await;
        settle().await;
        assert!(h.drain().is_empty());

        tokio::time::advance(Duration::from_millis(1)).await;
        settle().await;
        let frames = h.drain();
        assert!(frames.contains(&(HEALTH, vec![1])));
        assert!(frames.contains(&(PATH, vec![PATH_STALLED])));
        assert_eq!(client.epoch(), 1);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.phase, Phase::Escalated);
        assert!(stored.escalated);
        assert_eq!(stored.status, ProbeStatus::Stalled);

        let late = mark_sent(&h.pending, &claimed, 50, 60).expect("mark sent");
        assert_eq!(late.phase, Phase::Escalated);
        assert_eq!(late.deadline, claimed.deadline);
        assert_eq!(late.deadline_ms, 3_000);
        assert!(late.sent_at.is_some());
        assert_eq!(h.pending.borrow().expect("probe").phase, Phase::Escalated);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn late_write_keeps_claim_deadline_and_baselines() {
        let client = adaptive_client(12).await;
        let mut h = harness(client.clone());
        let claimed = h.claim(Some(40));
        jump(Duration::from_millis(4_000));
        let sent = mark_sent(&h.pending, &claimed, 0, 0).expect("sent");
        assert_eq!(sent.phase, Phase::Sent);
        assert_eq!(sent.start, claimed.start);
        assert_eq!(sent.deadline, claimed.deadline);
        assert_eq!(sent.deadline_ms, 3_000);
        settle().await;
        let frames = h.drain();
        assert!(frames.contains(&(HEALTH, vec![1])));
        assert!(frames.contains(&(PATH, vec![PATH_STALLED])));
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.start, claimed.start);
        assert_eq!(stored.deadline, claimed.deadline);
        assert_eq!(stored.app_base, 0);
        assert_eq!(stored.last_app_at, claimed.claimed_at);
        assert_eq!(stored.phase, Phase::Escalated);
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn single_frame_then_silence_is_slow_then_stalled_once() {
        let client = adaptive_client(13).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(100)).await;
        h.record(DATA, 24);
        tokio::time::advance(Duration::from_millis(2_900)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_SLOW]).await;
        assert_eq!(client.epoch(), 0);
        assert_eq!(h.pending.borrow().expect("probe").status, ProbeStatus::Slow);

        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.phase, Phase::Escalated);
        assert_eq!(stored.status, ProbeStatus::Stalled);

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn continuous_app_frames_stay_slow_without_refresh() {
        let client = adaptive_client(14).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        for window in 0..4 {
            tokio::time::advance(Duration::from_millis(2_900)).await;
            h.record(DATA, 32);
            tokio::time::advance(Duration::from_millis(100)).await;
            if window == 0 {
                h.expect(HEALTH, &[1]).await;
                h.expect(PATH, &[PATH_SLOW]).await;
            } else {
                settle().await;
                settle().await;
                assert!(h.drain().is_empty());
            }
        }
        assert_eq!(client.epoch(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.status, ProbeStatus::Slow);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(!h.task.is_finished());
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn udp_only_traffic_is_slow_never_stalled() {
        let client = adaptive_client(15).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        for window in 0..4 {
            tokio::time::advance(Duration::from_millis(2_900)).await;
            h.udp.fetch_add(100, Ordering::SeqCst);
            tokio::time::advance(Duration::from_millis(100)).await;
            if window == 0 {
                h.expect(HEALTH, &[1]).await;
                h.expect(PATH, &[PATH_SLOW]).await;
            } else {
                settle().await;
                settle().await;
                assert!(h.drain().is_empty());
            }
        }
        assert_eq!(client.epoch(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.status, ProbeStatus::Slow);
        assert_eq!(stored.phase, Phase::Sent);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn later_traffic_after_stall_clears_without_second_refresh() {
        let client = adaptive_client(16).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        let id = h.pending.borrow().expect("probe").id;
        tokio::time::advance(Duration::from_millis(100)).await;
        h.record(DATA, 16);
        tokio::time::advance(Duration::from_millis(2_900)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_SLOW]).await;
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);

        h.record(DATA, 16);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[0]).await;
        h.expect(PATH, &[PATH_CLEARED]).await;
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, id);
        assert_eq!(stored.phase, Phase::Escalated);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(client.epoch(), 1);

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn pong_clears_probe_and_warning_and_next_probe_refreshes() {
        let client = adaptive_client(17).await;
        let mut h = harness(client.clone());
        let first = h.arm(None);
        tokio::time::advance(Duration::from_millis(6_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);

        h.pong();
        h.expect(HEALTH, &[0]).await;
        h.expect(PATH, &[PATH_CLEARED]).await;
        assert!(h.pending.borrow().is_none());
        assert!(!client.handoff_open());

        let second = h.arm(Some(40));
        assert_ne!(second.id, first.id);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 2);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn repeated_network_callbacks_force_each_callback_and_never_feedback_ping() {
        let client = adaptive_client(18).await;
        let (pending, _) = watch::channel::<Option<Probe>>(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let (local_tx, mut local_rx) = tokio::sync::mpsc::unbounded_channel();
        let monitor_task = tokio::spawn(monitor(
            pending.clone(),
            inbound.clone(),
            || 0,
            client.clone(),
            local_tx.clone(),
            Timing::default(),
        ));
        let pings = Arc::new(AtomicUsize::new(0));
        let ping_frames = Arc::new(AtomicUsize::new(0));
        let send_pings = pings.clone();
        let send_frames = ping_frames.clone();
        let send_pending = pending.clone();
        let send_client = client.clone();
        let send_local = local_tx.clone();
        let mut network = client.subscribe_network();
        let send_task = tokio::spawn(async move {
            while network.changed().await.is_ok() {
                let claim = Claim {
                    rtt_ms: Some(40),
                    app: 0,
                    udp: 0,
                    epoch: send_client.epoch(),
                    covered: send_client.handoff_open(),
                };
                if let Some(claimed) = begin(&send_pending, claim, Timing::default()) {
                    send_pings.fetch_add(1, Ordering::SeqCst);
                    if let Some(sent) = mark_sent(&send_pending, &claimed, 0, 0) {
                        send_frames.fetch_add(1, Ordering::SeqCst);
                        let _ = send_local.send(ping_sent(&sent));
                    }
                }
            }
        });

        client.clone().network_changed();
        settle().await;
        settle().await;
        assert_eq!(pings.load(Ordering::SeqCst), 1);
        assert_eq!(ping_frames.load(Ordering::SeqCst), 1);
        let id = pending.borrow().expect("probe").id;
        for _ in 0..2 {
            client.clone().network_changed();
            settle().await;
            settle().await;
        }
        assert_eq!(pings.load(Ordering::SeqCst), 1);
        assert_eq!(ping_frames.load(Ordering::SeqCst), 1);
        assert_eq!(pending.borrow().expect("probe").id, id);
        assert_eq!(*client.subscribe_network().borrow(), 3);
        assert_eq!(client.epoch(), 3);

        tokio::time::advance(Duration::from_millis(3_000)).await;
        settle().await;
        settle().await;
        let mut frames = Vec::new();
        while let Ok(frame) = local_rx.try_recv() {
            frames.push(frame);
        }
        assert!(frames.contains(&(PATH, vec![PATH_COALESCED])));
        assert_eq!(
            pending.borrow().expect("probe").status,
            ProbeStatus::Coalesced
        );
        assert_eq!(client.epoch(), 3);
        assert_eq!(client.handoff_refreshes(), 3);
        assert_eq!(client.legacy_notifies(), 0);
        assert!(client.handoff_open());
        assert_eq!(*client.subscribe_network().borrow(), 3);
        assert_eq!(pings.load(Ordering::SeqCst), 1);
        assert_eq!(ping_frames.load(Ordering::SeqCst), 1);

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(local_rx.try_recv().is_err());
        assert_eq!(client.epoch(), 3);
        assert_eq!(pings.load(Ordering::SeqCst), 1);
        send_task.abort();
        monitor_task.abort();

        // A fired stall refresh bumps only the epoch, never the network watch,
        // so the send loop never emits a feedback ping.
        let client = adaptive_client(19).await;
        let (pending, _) = watch::channel::<Option<Probe>>(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let (local_tx, mut local_rx) = tokio::sync::mpsc::unbounded_channel();
        let monitor_task = tokio::spawn(monitor(
            pending.clone(),
            inbound.clone(),
            || 0,
            client.clone(),
            local_tx.clone(),
            Timing::default(),
        ));
        let claim = Claim {
            rtt_ms: Some(40),
            app: 0,
            udp: 0,
            epoch: client.epoch(),
            covered: client.handoff_open(),
        };
        let claimed = begin(&pending, claim, Timing::default()).expect("claim");
        mark_sent(&pending, &claimed, 0, 0).expect("sent");
        let feedback_pings = Arc::new(AtomicUsize::new(0));
        let counted = feedback_pings.clone();
        let send_pending = pending.clone();
        let send_client = client.clone();
        let mut network = client.subscribe_network();
        let mut changed = client.subscribe_network();
        let send_task = tokio::spawn(async move {
            while network.changed().await.is_ok() {
                let claim = Claim {
                    rtt_ms: Some(40),
                    app: 0,
                    udp: 0,
                    epoch: send_client.epoch(),
                    covered: send_client.handoff_open(),
                };
                if begin(&send_pending, claim, Timing::default()).is_some() {
                    counted.fetch_add(1, Ordering::SeqCst);
                }
            }
        });
        tokio::time::advance(Duration::from_millis(3_000)).await;
        settle().await;
        settle().await;
        let mut frames = Vec::new();
        while let Ok(frame) = local_rx.try_recv() {
            frames.push(frame);
        }
        assert!(frames.contains(&(PATH, vec![PATH_STALLED])));
        assert_eq!(client.epoch(), 1);
        assert_eq!(*changed.borrow_and_update(), 0);
        assert!(!changed.has_changed().unwrap());
        assert_eq!(feedback_pings.load(Ordering::SeqCst), 0);
        send_task.abort();
        monitor_task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_second_callback_without_pong_forces_again_and_keeps_probes_covered() {
        let client = adaptive_client(36).await;
        let mut a = harness(client.clone());
        let mut b = harness(client.clone());

        client.clone().network_changed();
        assert_eq!(client.epoch(), 1);
        assert!(client.handoff_open());
        assert_eq!(client.handoff_refreshes(), 1);
        let first = a.arm(Some(40));
        assert!(first.covered);
        assert_eq!(first.epoch_at_claim, 1);

        tokio::time::advance(Duration::from_millis(1_000)).await;
        settle().await;
        // No PONG arrived; a new network comes up as a second callback. It
        // must force a fresh rebind instead of waiting for a PONG that may
        // never come.
        client.clone().network_changed();
        assert_eq!(client.epoch(), 2);
        assert!(client.handoff_open());
        assert_eq!(client.handoff_refreshes(), 2);
        assert_eq!(client.legacy_notifies(), 0);
        let second = b.arm(Some(40));
        assert!(second.covered);
        assert_eq!(second.epoch_at_claim, 2);

        // Both outstanding probes stay covered and coalesce instead of
        // requesting another refresh for this handoff; neither deadlocks.
        tokio::time::advance(Duration::from_millis(2_000)).await;
        a.expect(HEALTH, &[1]).await;
        a.expect(PATH, &[PATH_COALESCED]).await;
        tokio::time::advance(Duration::from_millis(1_000)).await;
        b.expect(HEALTH, &[1]).await;
        b.expect(PATH, &[PATH_COALESCED]).await;
        assert_eq!(client.epoch(), 2);
        assert_eq!(client.handoff_refreshes(), 2);
        assert!(client.handoff_open());
        assert!(!a.task.is_finished());
        assert!(!b.task.is_finished());

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(a.drain().is_empty());
        assert!(b.drain().is_empty());
        assert!(client.handoff_open());
        assert_eq!(client.handoff_refreshes(), 2);

        // A PONG closes the handoff without another refresh; the next probe
        // is uncovered and can escalate normally.
        a.pong();
        a.expect(HEALTH, &[0]).await;
        a.expect(PATH, &[PATH_CLEARED]).await;
        assert!(!client.handoff_open());
        assert_eq!(client.epoch(), 2);
        assert_eq!(client.handoff_refreshes(), 2);
        assert_eq!(*client.subscribe_network().borrow(), 2);

        let third = a.arm(Some(40));
        assert!(!third.covered);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        a.expect(HEALTH, &[1]).await;
        a.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 3);
        assert_eq!(client.handoff_refreshes(), 3);
        assert_eq!(*client.subscribe_network().borrow(), 2);
        a.abort();
        b.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn handoff_covered_probe_is_coalesced() {
        let client = adaptive_client(20).await;
        let mut h = harness(client.clone());
        client.clone().network_changed();
        let probe = h.arm(Some(40));
        assert!(probe.covered);
        assert_eq!(probe.epoch_at_claim, 1);
        assert_eq!(client.handoff_refreshes(), 1);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_COALESCED]).await;
        assert_eq!(client.epoch(), 1);
        assert_eq!(client.handoff_refreshes(), 1);
        assert_eq!(*client.subscribe_network().borrow(), 1);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.status, ProbeStatus::Coalesced);
        assert_eq!(stored.phase, Phase::Escalated);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn two_sessions_share_one_refresh_and_callback_stall_is_coalesced() {
        let client = adaptive_client(21).await;
        let mut a = harness(client.clone());
        let mut b = harness(client.clone());
        a.arm(Some(40));
        b.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        let a_path = a.path_code().await;
        let b_path = b.path_code().await;
        let mut codes = [a_path, b_path];
        codes.sort();
        assert_eq!(codes, [PATH_STALLED, PATH_COALESCED]);
        assert_eq!(client.epoch(), 1);
        a.abort();
        b.abort();

        let client = adaptive_client(22).await;
        let mut c = harness(client.clone());
        client.clone().network_changed();
        c.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        c.expect(HEALTH, &[1]).await;
        c.expect(PATH, &[PATH_COALESCED]).await;
        assert_eq!(client.epoch(), 1);
        c.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn stall_pong_then_second_stall_refreshes_again() {
        let client = adaptive_client(23).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);

        h.pong();
        h.expect(HEALTH, &[0]).await;
        h.expect(PATH, &[PATH_CLEARED]).await;

        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 2);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn resume_after_time_jump_reanchors_without_warning() {
        let client = adaptive_client(24).await;
        let mut h = harness(client.clone());
        let claimed = h.arm(Some(40));
        settle().await;
        jump(Duration::from_secs(30));
        client.resume();
        settle().await;
        let frames = h.drain();
        assert!(frames.is_empty(), "{frames:?} epoch={}", client.epoch());
        assert_eq!(client.epoch(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(stored.start > claimed.start);
        assert_eq!(stored.deadline - stored.start, Duration::from_millis(3_000));

        tokio::time::advance(Duration::from_millis(2_000)).await;
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 0);

        tokio::time::advance(Duration::from_millis(1_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn suspend_pauses_deadlines_and_resume_restarts_full_window() {
        let client = adaptive_client(31).await;
        let mut h = harness(client.clone());
        let claimed = h.arm(Some(40));
        settle().await;
        client.set_foreground(false);
        jump(Duration::from_secs(30));
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.phase, Phase::Sent);
        assert_eq!(stored.deadline, claimed.deadline);

        client.set_foreground(true);
        client.resume();
        settle().await;
        let frames = h.drain();
        assert!(frames.is_empty(), "{frames:?}");
        assert_eq!(client.epoch(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(stored.start > claimed.start);
        assert_eq!(stored.deadline - stored.start, Duration::from_millis(3_000));

        tokio::time::advance(Duration::from_millis(2_999)).await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 0);

        tokio::time::advance(Duration::from_millis(1)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn pong_while_suspended_still_clears_warning() {
        let client = adaptive_client(32).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);

        client.set_foreground(false);
        jump(Duration::from_secs(30));
        settle().await;
        h.pong();
        h.expect(HEALTH, &[0]).await;
        h.expect(PATH, &[PATH_CLEARED]).await;
        assert!(h.pending.borrow().is_none());
        assert_eq!(client.epoch(), 1);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_monitor_pauses_on_suspend_and_resumes_with_reanchor() {
        let client = Client::with_internet(&[33; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        let claimed = h.arm(Some(40));
        settle().await;
        client.set_foreground(false);
        jump(Duration::from_secs(30));
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.epoch(), 0);
        assert_eq!(client.legacy_notifies(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.phase, Phase::Sent);
        assert_eq!(stored.deadline, claimed.deadline);

        client.set_foreground(true);
        client.resume();
        settle().await;
        let frames = h.drain();
        assert!(frames.is_empty(), "{frames:?}");
        assert_eq!(client.epoch(), 0);
        assert_eq!(client.legacy_notifies(), 0);
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.id, claimed.id);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(stored.start > claimed.start);
        assert_eq!(stored.deadline - stored.start, Duration::from_millis(3_000));

        tokio::time::advance(Duration::from_millis(2_999)).await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.legacy_notifies(), 0);

        tokio::time::advance(Duration::from_millis(1)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        assert!(!client.handoff_open());
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn head_does_not_suppress_stall_but_data_does() {
        let client = adaptive_client(25).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        h.record(ghost_link::HEAD, 128);
        assert_eq!(h.inbound.load(Ordering::SeqCst), 0);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.epoch(), 1);
        h.abort();

        let client = adaptive_client(26).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        h.record(DATA, 16);
        assert_eq!(h.inbound.load(Ordering::SeqCst), 16);
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_SLOW]).await;
        assert_eq!(client.epoch(), 0);
        h.abort();

        let inbound = AtomicU64::new(0);
        for kind in [SNAPSHOT, FULL, DELTA, DATA] {
            record_inbound(kind, 4, &inbound);
        }
        assert_eq!(inbound.load(Ordering::SeqCst), 16);
    }

    #[tokio::test(start_paused = true)]
    async fn ping_sent_encodes_32_bit_values() {
        let pending = watch::channel(None).0;
        let claimed = begin(
            &pending,
            Claim {
                rtt_ms: Some(70_000),
                app: 0,
                udp: 0,
                epoch: 0,
                covered: false,
            },
            Timing::default(),
        )
        .expect("claim");
        assert_eq!(claimed.deadline_ms, 280_000);
        let (tag, body) = ping_sent(&claimed);
        assert_eq!(tag, PING_SENT);
        assert_eq!(body.len(), 8);
        assert_eq!(u32::from_be_bytes(body[0..4].try_into().unwrap()), 70_000);
        assert_eq!(u32::from_be_bytes(body[4..8].try_into().unwrap()), 280_000);

        let pending = watch::channel(None).0;
        let unknown = begin(
            &pending,
            Claim {
                rtt_ms: None,
                app: 0,
                udp: 0,
                epoch: 0,
                covered: false,
            },
            Timing::default(),
        )
        .expect("claim");
        let (_, body) = ping_sent(&unknown);
        assert_eq!(u32::from_be_bytes(body[0..4].try_into().unwrap()), 0);
        assert_eq!(u32::from_be_bytes(body[4..8].try_into().unwrap()), 6_000);
    }

    #[tokio::test(start_paused = true)]
    async fn detach_drops_timer_and_queued_events_without_refresh() {
        let client = adaptive_client(27).await;
        let (pending, _) = watch::channel(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let (local_tx, mut local_rx) = tokio::sync::mpsc::unbounded_channel::<Local>();
        let (detach, detached) = oneshot::channel::<()>();
        let monitor_pending = pending.clone();
        let monitor_client = client.clone();
        let task = tokio::spawn(async move {
            let render = async move {
                detached.await.expect("detach");
                Ok::<(), anyhow::Error>(())
            };
            tokio::select! {
                r = monitor(
                    monitor_pending,
                    inbound,
                    || 0,
                    monitor_client,
                    local_tx,
                    Timing::default(),
                ) => r,
                r = render => r,
            }
        });
        let claim = Claim {
            rtt_ms: Some(40),
            app: 0,
            udp: 0,
            epoch: client.epoch(),
            covered: client.handoff_open(),
        };
        let claimed = begin(&pending, claim, Timing::default()).expect("claim");
        mark_sent(&pending, &claimed, 0, 0).expect("sent");
        detach.send(()).unwrap();
        task.await.unwrap().unwrap();
        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(local_rx.try_recv().is_err());
        assert_eq!(client.epoch(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn blocked_display_consumer_never_blocks_monitor() {
        let client = adaptive_client(28).await;
        let (pending, _) = watch::channel(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let (local_tx, mut local_rx) = tokio::sync::mpsc::unbounded_channel::<Local>();
        let task = tokio::spawn(monitor(
            pending.clone(),
            inbound,
            || 0,
            client.clone(),
            local_tx,
            Timing::default(),
        ));
        let claim = Claim {
            rtt_ms: Some(40),
            app: 0,
            udp: 0,
            epoch: client.epoch(),
            covered: client.handoff_open(),
        };
        let claimed = begin(&pending, claim, Timing::default()).expect("claim");
        mark_sent(&pending, &claimed, 0, 0).expect("sent");
        tokio::time::advance(Duration::from_millis(3_000)).await;
        settle().await;
        settle().await;
        assert!(!task.is_finished());
        assert_eq!(client.epoch(), 1);
        assert_eq!(
            pending.borrow().expect("probe").status,
            ProbeStatus::Stalled
        );

        let mut frames = Vec::new();
        while let Ok(frame) = local_rx.try_recv() {
            frames.push(frame);
        }
        assert!(frames.contains(&(HEALTH, vec![1])));
        assert!(frames.contains(&(PATH, vec![PATH_STALLED])));

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(!task.is_finished());
        task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_watchdog_escalates_at_adaptive_deadline_with_one_legacy_notify() {
        let client = Client::with_internet(&[37; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(2_999)).await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.legacy_notifies(), 0);

        tokio::time::advance(Duration::from_millis(1)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        assert!(!client.handoff_open());
        let stored = h.pending.borrow().expect("probe");
        assert_eq!(stored.phase, Phase::Escalated);
        assert_eq!(stored.status, ProbeStatus::Stalled);

        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.epoch(), 0);

        h.pong();
        h.expect(HEALTH, &[0]).await;
        h.expect(PATH, &[PATH_CLEARED]).await;
        assert!(h.pending.borrow().is_none());
        assert_eq!(client.legacy_notifies(), 1);

        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 2);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_slow_then_stalled_reevaluates_continuously() {
        let client = Client::with_internet(&[38; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(100)).await;
        h.record(DATA, 24);
        tokio::time::advance(Duration::from_millis(2_900)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_SLOW]).await;
        assert_eq!(client.legacy_notifies(), 0);
        assert_eq!(client.epoch(), 0);

        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_unknown_rtt_uses_six_second_deadline() {
        let client = Client::with_internet(&[39; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        h.arm(None);
        tokio::time::advance(Duration::from_millis(5_999)).await;
        settle().await;
        assert!(h.drain().is_empty());
        assert_eq!(client.legacy_notifies(), 0);

        tokio::time::advance(Duration::from_millis(1)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_without_internet_node_reports_unavailable() {
        let client = Client::new(&[40; 32]);
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_COALESCED]).await;
        assert_eq!(client.legacy_notifies(), 0);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        assert!(!client.handoff_open());
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn gate_off_network_changed_is_legacy_and_never_coalesces_probes() {
        let client = Client::with_internet(&[41; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        for n in 1..=2 {
            client.clone().network_changed();
            assert_eq!(client.epoch(), n);
            assert_eq!(*client.subscribe_network().borrow(), n);
            assert_eq!(client.legacy_notifies(), n);
            assert_eq!(client.handoff_refreshes(), 0);
            assert!(!client.handoff_open());
        }
        let probe = h.arm(Some(40));
        assert!(!probe.covered);
        assert_eq!(probe.epoch_at_claim, 2);
        client.clone().network_changed();
        assert_eq!(client.epoch(), 3);
        assert_eq!(client.legacy_notifies(), 3);
        assert_eq!(*client.subscribe_network().borrow(), 3);

        tokio::time::advance(Duration::from_millis(3_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 4);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 3);
        assert_eq!(*client.subscribe_network().borrow(), 3);
        assert!(!client.handoff_open());
        h.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn toggling_gate_switches_refresh_action_for_outstanding_probe() {
        // Probe claimed gate-off, then adaptive turns on before its deadline:
        // escalation switches to the forced, epoch-coalescing refresh.
        let client = Client::with_internet(&[42; 32]).await;
        assert!(!client.adaptive());
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(2_000)).await;
        settle().await;
        client.set_adaptive(true);
        tokio::time::advance(Duration::from_millis(1_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.handoff_refreshes(), 1);
        assert_eq!(client.legacy_notifies(), 0);
        assert_eq!(client.epoch(), 1);
        h.abort();

        // Probe claimed adaptive, then the gate turns off before its deadline:
        // escalation switches to the legacy notify and skips coalescing.
        let client = adaptive_client(43).await;
        let mut h = harness(client.clone());
        h.arm(Some(40));
        tokio::time::advance(Duration::from_millis(2_000)).await;
        settle().await;
        client.set_adaptive(false);
        tokio::time::advance(Duration::from_millis(1_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 0);
        assert_eq!(client.epoch(), 0);
        h.abort();

        // A probe claimed adaptive and covered by a handoff skips coalescing
        // once the gate is off, so it still requests one legacy notify.
        let client = adaptive_client(44).await;
        client.clone().network_changed();
        assert_eq!(client.handoff_refreshes(), 1);
        let mut h = harness(client.clone());
        let probe = h.arm(Some(40));
        assert!(probe.covered);
        tokio::time::advance(Duration::from_millis(2_000)).await;
        settle().await;
        client.set_adaptive(false);
        assert!(!client.handoff_open());
        tokio::time::advance(Duration::from_millis(1_000)).await;
        h.expect(HEALTH, &[1]).await;
        h.expect(PATH, &[PATH_STALLED]).await;
        assert_eq!(client.legacy_notifies(), 1);
        assert_eq!(client.handoff_refreshes(), 1);
        h.abort();
    }

    type Detached = Monitor<fn() -> u64>;

    fn detached_monitor(
        client: Arc<Client>,
        pending: &watch::Sender<Option<Probe>>,
    ) -> (Detached, UnboundedReceiver<Local>) {
        let (local_tx, local_rx) = tokio::sync::mpsc::unbounded_channel::<Local>();
        let monitor = Monitor {
            pending: pending.clone(),
            rx: pending.subscribe(),
            resume: client.subscribe_resume(),
            inbound: Arc::new(AtomicU64::new(0)),
            udp: (|| 0) as fn() -> u64,
            client,
            emitter: Emitter::new(local_tx),
            next_check: None,
        };
        (monitor, local_rx)
    }

    #[tokio::test(start_paused = true)]
    async fn backgrounded_evaluation_skips_refresh_and_emission() {
        let client = adaptive_client(34).await;
        let (pending, _) = watch::channel::<Option<Probe>>(None);
        let claim = Claim {
            rtt_ms: Some(40),
            app: 0,
            udp: 0,
            epoch: client.epoch(),
            covered: client.handoff_open(),
        };
        let claimed = begin(&pending, claim, Timing::default()).expect("claim");
        let sent = mark_sent(&pending, &claimed, 0, 0).expect("sent");
        let (mut monitor, mut local) = detached_monitor(client.clone(), &pending);
        client.set_foreground(false);
        tokio::time::advance(Duration::from_secs(30)).await;
        monitor.evaluate_probe(sent).await.expect("evaluated");
        assert!(local.try_recv().is_err());
        assert_eq!(client.epoch(), 0);
        let stored = pending.borrow().expect("probe");
        assert_eq!(stored.id, sent.id);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(!stored.escalated);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.deadline, sent.deadline);
        assert!(monitor.next_check.is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn suspend_while_refresh_pending_reverts_escalation_without_warning() {
        let client = adaptive_client(35).await;
        let (pending, _) = watch::channel::<Option<Probe>>(None);
        let claim = Claim {
            rtt_ms: Some(40),
            app: 0,
            udp: 0,
            epoch: client.epoch(),
            covered: client.handoff_open(),
        };
        let claimed = begin(&pending, claim, Timing::default()).expect("claim");
        let sent = mark_sent(&pending, &claimed, 0, 0).expect("sent");
        let (escalated, outcome) = evaluate(sent, sent.deadline, 0, 0, client.epoch(), true);
        assert!(matches!(outcome, Outcome::Escalate { .. }));
        assert_eq!(escalated.phase, Phase::Escalated);
        assert_eq!(escalated.status, ProbeStatus::Stalled);
        pending.send_replace(Some(escalated));
        let (mut monitor, mut local) = detached_monitor(client.clone(), &pending);
        monitor.next_check = Some(sent.deadline + Duration::from_millis(3_000));
        client.set_foreground(false);
        monitor.finish_escalation(&escalated, Refresh::Fired);
        assert!(local.try_recv().is_err());
        assert_eq!(client.epoch(), 0);
        assert!(monitor.next_check.is_none());
        let stored = pending.borrow().expect("probe");
        assert_eq!(stored.id, sent.id);
        assert_eq!(stored.phase, Phase::Sent);
        assert!(!stored.escalated);
        assert_eq!(stored.status, ProbeStatus::Cleared);
        assert_eq!(stored.deadline, sent.deadline);
    }
}
