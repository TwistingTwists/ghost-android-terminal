//! Heartbeats are advisory. Only a stream failure or an explicit detach
//! should take an attachment away from the user.
use anyhow::Result;
use ghost_link::transport::Link;
use std::{
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    sync::watch,
    time::{Instant, sleep_until},
};

pub const HEALTH: u8 = 15; // local JNI bridge only
pub const PATH: u8 = 16; // local JNI bridge only
pub const PING_SENT: u8 = 17; // local JNI bridge only
pub const INTERVAL: Duration = Duration::from_secs(6);
pub const MIN_DEADLINE: Duration = Duration::from_secs(3);
pub const SUSPEND_SLACK: Duration = Duration::from_secs(1);

pub const PATH_CLEARED: u8 = 0;
pub const PATH_SLOW: u8 = 1;
pub const PATH_STALLED: u8 = 2;
pub const PATH_COALESCED: u8 = 3;

pub type Local = (u8, Vec<u8>);

static NEXT_PROBE: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Probe {
    pub id: u64,
    pub sent: bool,
    pub start: Instant,
    pub deadline: Instant,
    pub rtt_ms: Option<u64>,
    pub deadline_ms: u64,
    pub bytes_at_send: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Status {
    pub delayed: bool,
    pub path: u8,
}

impl Default for Status {
    fn default() -> Self {
        Self {
            delayed: false,
            path: PATH_CLEARED,
        }
    }
}

pub fn deadline_for(rtt_ms: Option<u64>) -> Duration {
    match rtt_ms {
        Some(rtt) => Duration::from_millis(rtt.saturating_mul(4)).max(MIN_DEADLINE),
        None => INTERVAL,
    }
}

// PONGs are unnumbered. Keep at most one outstanding, even on route churn.
pub fn begin(pending: &watch::Sender<Option<Probe>>) -> Option<Probe> {
    let mut armed = None;
    pending.send_if_modified(|slot| {
        if slot.is_some() {
            return false;
        }
        let now = Instant::now();
        let probe = Probe {
            id: NEXT_PROBE.fetch_add(1, Ordering::Relaxed),
            sent: false,
            start: now,
            deadline: now,
            rtt_ms: None,
            deadline_ms: 0,
            bytes_at_send: 0,
        };
        *slot = Some(probe);
        armed = Some(probe);
        true
    });
    armed
}

// Anchor the deadline and byte snapshot at PING write completion. Returns
// None if a PONG already cleared the claimed probe.
pub fn mark_sent(
    pending: &watch::Sender<Option<Probe>>,
    claimed: &Probe,
    rtt_ms: Option<u64>,
    inbound: &AtomicU64,
) -> Option<Probe> {
    let mut recorded = None;
    pending.send_if_modified(|slot| {
        let Some(probe) = *slot else {
            return false;
        };
        if probe.id != claimed.id || probe.sent {
            return false;
        }
        let now = Instant::now();
        let duration = deadline_for(rtt_ms);
        let updated = Probe {
            sent: true,
            start: now,
            deadline: now + duration,
            rtt_ms,
            deadline_ms: u64::try_from(duration.as_millis()).unwrap_or(u64::MAX),
            bytes_at_send: inbound.load(Ordering::SeqCst),
            ..probe
        };
        *slot = Some(updated);
        recorded = Some(updated);
        true
    });
    recorded
}

fn saturating_u16(value: u64) -> u16 {
    u16::try_from(value).unwrap_or(u16::MAX)
}

pub fn ping_sent(probe: &Probe) -> Local {
    let rtt = saturating_u16(probe.rtt_ms.unwrap_or(0));
    let deadline = saturating_u16(probe.deadline_ms);
    let mut body = Vec::with_capacity(4);
    body.extend_from_slice(&rtt.to_be_bytes());
    body.extend_from_slice(&deadline.to_be_bytes());
    (PING_SENT, body)
}

pub async fn monitor<F>(
    mut pending: watch::Receiver<Option<Probe>>,
    inbound: Arc<AtomicU64>,
    status: watch::Sender<Status>,
    refresh: F,
) -> Result<()>
where
    F: Fn() -> bool,
{
    loop {
        let Some(mut probe) = *pending.borrow_and_update() else {
            pending.changed().await?;
            continue;
        };
        let mut deadline = probe.sent.then_some(probe.deadline);
        let mut expired = false;
        loop {
            if expired {
                pending.changed().await?;
            } else if let Some(at) = deadline {
                tokio::select! {
                    biased;
                    changed = pending.changed() => changed?,
                    _ = sleep_until(at) => {
                        let now = Instant::now();
                        if now > at + SUSPEND_SLACK {
                            deadline = Some(now + (probe.deadline - probe.start));
                            continue;
                        }
                        let path = if inbound.load(Ordering::SeqCst) > probe.bytes_at_send {
                            PATH_SLOW
                        } else if refresh() {
                            PATH_STALLED
                        } else {
                            PATH_COALESCED
                        };
                        status.send_replace(Status {
                            delayed: true,
                            path,
                        });
                        expired = true;
                        continue;
                    }
                }
            } else {
                pending.changed().await?;
            }
            match *pending.borrow_and_update() {
                None => {
                    status.send_replace(Status::default());
                    break;
                }
                Some(updated) if updated.id == probe.id => {
                    if updated.sent && !probe.sent && !expired {
                        probe = updated;
                        deadline = Some(updated.deadline);
                    }
                    continue;
                }
                Some(other) => {
                    status.send_replace(Status::default());
                    probe = other;
                    deadline = probe.sent.then_some(probe.deadline);
                    expired = false;
                }
            }
        }
    }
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::client::Client;
    use std::sync::atomic::AtomicUsize;
    use tokio::sync::oneshot;

    struct Harness {
        pending: watch::Sender<Option<Probe>>,
        inbound: Arc<AtomicU64>,
        status: watch::Receiver<Status>,
        task: tokio::task::JoinHandle<Result<()>>,
    }

    fn harness<F>(refresh: F) -> Harness
    where
        F: Fn() -> bool + Send + 'static,
    {
        let (pending, pending_rx) = watch::channel(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let (status, status_rx) = watch::channel(Status::default());
        let task = tokio::spawn(monitor(pending_rx, inbound.clone(), status, refresh));
        Harness {
            pending,
            inbound,
            status: status_rx,
            task,
        }
    }

    fn arm(h: &Harness, rtt_ms: Option<u64>) -> Probe {
        let claimed = begin(&h.pending).expect("claim");
        mark_sent(&h.pending, &claimed, rtt_ms, &h.inbound).expect("sent")
    }

    async fn settle() {
        for _ in 0..8 {
            tokio::task::yield_now().await;
        }
    }

    async fn next_status(rx: &mut watch::Receiver<Status>) -> Status {
        rx.changed().await.expect("monitor alive");
        *rx.borrow_and_update()
    }

    #[tokio::test(start_paused = true)]
    async fn deadline_follows_selected_rtt_with_floor_and_unknown_fallback() {
        let inbound = Arc::new(AtomicU64::new(0));
        for (rtt, expected_ms) in [(None, 6_000), (Some(2_000), 8_000), (Some(40), 3_000)] {
            let (pending, _) = watch::channel(None);
            let claimed = begin(&pending).expect("claim");
            let probe = mark_sent(&pending, &claimed, rtt, &inbound).expect("sent");
            assert_eq!(probe.deadline_ms, expected_ms);
            let stored = *pending.borrow();
            assert_eq!(stored.expect("probe").deadline_ms, expected_ms);
            let (tag, body) = ping_sent(&probe);
            assert_eq!(tag, PING_SENT);
            assert_eq!(body.len(), 4);
            let reported_rtt = u16::from_be_bytes([body[0], body[1]]);
            let reported_deadline = u16::from_be_bytes([body[2], body[3]]);
            assert_eq!(reported_rtt, rtt.unwrap_or(0) as u16);
            assert_eq!(reported_deadline, expected_ms as u16);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn deadline_and_snapshot_anchor_at_send_completion() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        let claimed = begin(&h.pending).expect("claim");
        tokio::time::advance(Duration::from_secs(30)).await;
        h.inbound.fetch_add(100, Ordering::SeqCst);
        settle().await;
        assert!(!h.status.has_changed().unwrap());
        assert_eq!(refreshes.load(Ordering::SeqCst), 0);

        let probe = mark_sent(&h.pending, &claimed, Some(40), &h.inbound).expect("sent");
        assert_eq!(probe.bytes_at_send, 100);
        assert_eq!(probe.deadline_ms, 3_000);
        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_STALLED
            }
        );
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);
        h.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn late_pong_with_ongoing_traffic_reports_slow_without_refresh() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        arm(&h, Some(40));
        tokio::time::advance(Duration::from_secs(1)).await;
        h.inbound.fetch_add(64, Ordering::SeqCst);

        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_SLOW
            }
        );
        assert_eq!(refreshes.load(Ordering::SeqCst), 0);

        h.pending.send_replace(None);
        assert_eq!(next_status(&mut h.status).await, Status::default());
        h.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_sessions_share_one_refresh_window() {
        let client = Client::with_internet(&[7; 32]).await;
        let fired = Arc::new(AtomicUsize::new(0));
        let attempts = Arc::new(AtomicUsize::new(0));
        let first = client.clone();
        let first_fired = fired.clone();
        let first_attempts = attempts.clone();
        let mut h_a = harness(move || {
            first_attempts.fetch_add(1, Ordering::SeqCst);
            let ok = first.refresh_for_stall();
            if ok {
                first_fired.fetch_add(1, Ordering::SeqCst);
            }
            ok
        });
        let second = client.clone();
        let second_fired = fired.clone();
        let second_attempts = attempts.clone();
        let mut h_b = harness(move || {
            second_attempts.fetch_add(1, Ordering::SeqCst);
            let ok = second.refresh_for_stall();
            if ok {
                second_fired.fetch_add(1, Ordering::SeqCst);
            }
            ok
        });
        arm(&h_a, Some(40));
        arm(&h_b, Some(40));

        let status_a = next_status(&mut h_a.status).await;
        let status_b = next_status(&mut h_b.status).await;
        assert!(status_a.delayed && status_b.delayed);
        let codes = [status_a.path, status_b.path];
        assert!(codes.contains(&PATH_STALLED));
        assert!(codes.contains(&PATH_COALESCED));
        assert_eq!(attempts.load(Ordering::SeqCst), 2);
        assert_eq!(fired.load(Ordering::SeqCst), 1);

        let mut changed = client.subscribe_network();
        assert!(!changed.has_changed().unwrap());
        assert_eq!(*changed.borrow_and_update(), 0);

        h_a.task.abort();
        h_b.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn android_network_change_stamps_the_refresh_window() {
        let client = Client::with_internet(&[3; 32]).await;
        let mut changed = client.subscribe_network();
        client.clone().network_changed();
        assert_eq!(*changed.borrow_and_update(), 1);
        tokio::time::advance(Duration::from_secs(3)).await;
        assert!(!client.refresh_for_stall());
        tokio::time::advance(Duration::from_secs(4)).await;
        assert!(client.refresh_for_stall());
        assert_eq!(*changed.borrow_and_update(), 1);
        tokio::time::advance(Duration::from_secs(5)).await;
        assert!(!client.refresh_for_stall());
        tokio::time::advance(Duration::from_secs(2)).await;
        assert!(client.refresh_for_stall());
    }

    #[tokio::test(start_paused = true)]
    async fn stall_refresh_does_not_bump_network_watch() {
        let client = Client::with_internet(&[5; 32]).await;
        let mut changed = client.subscribe_network();
        assert!(client.refresh_for_stall());
        assert_eq!(*changed.borrow_and_update(), 0);
        assert!(!changed.has_changed().unwrap());
    }

    #[tokio::test(start_paused = true)]
    async fn suspension_overshoot_rearms_without_warning_or_refresh() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        arm(&h, Some(40));
        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        assert!(!h.status.has_changed().unwrap());
        assert_eq!(refreshes.load(Ordering::SeqCst), 0);
        assert!(h.pending.borrow().is_some());

        tokio::time::advance(Duration::from_secs(2)).await;
        settle().await;
        assert!(!h.status.has_changed().unwrap());

        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_STALLED
            }
        );
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);
        h.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn repeated_callbacks_keep_single_probe_and_single_refresh() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        let claimed = begin(&h.pending).expect("claim");
        for _ in 0..5 {
            assert!(begin(&h.pending).is_none());
        }
        assert_eq!((*h.pending.borrow()).unwrap().id, claimed.id);
        let probe = mark_sent(&h.pending, &claimed, None, &h.inbound).expect("sent");
        assert_eq!((*h.pending.borrow()).unwrap(), probe);
        for _ in 0..5 {
            assert!(begin(&h.pending).is_none());
        }

        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_STALLED
            }
        );
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);

        tokio::time::advance(Duration::from_secs(20)).await;
        settle().await;
        assert!(!h.status.has_changed().unwrap());
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);
        assert!(begin(&h.pending).is_none());

        h.pending.send_replace(None);
        assert_eq!(next_status(&mut h.status).await, Status::default());
        assert!(begin(&h.pending).is_some());
        h.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_probe_does_not_refresh_twice_after_later_traffic() {
        let attempts = Arc::new(AtomicUsize::new(0));
        let counted = attempts.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        arm(&h, Some(40));
        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_STALLED
            }
        );
        assert_eq!(attempts.load(Ordering::SeqCst), 1);

        h.inbound.fetch_add(128, Ordering::SeqCst);
        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        assert!(!h.status.has_changed().unwrap());
        assert_eq!(attempts.load(Ordering::SeqCst), 1);
        assert!(begin(&h.pending).is_none());

        h.pending.send_replace(None);
        assert_eq!(next_status(&mut h.status).await, Status::default());
        h.task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn detach_drops_timer_without_warning_or_refresh() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let (pending, pending_rx) = watch::channel(None);
        let inbound = Arc::new(AtomicU64::new(0));
        let probe_inbound = inbound.clone();
        let (status, status_rx) = watch::channel(Status::default());
        let status_probe = status.clone();
        let (detach, detached) = oneshot::channel::<()>();
        let task = tokio::spawn(async move {
            let render = async move {
                detached.await.expect("detach");
                Ok::<(), anyhow::Error>(())
            };
            tokio::select! {
                r = monitor(pending_rx, inbound, status, move || {
                    counted.fetch_add(1, Ordering::SeqCst);
                    true
                }) => r,
                r = render => r,
            }
        });
        let claimed = begin(&pending).expect("claim");
        assert!(mark_sent(&pending, &claimed, Some(40), &probe_inbound).is_some());
        detach.send(()).unwrap();
        task.await.unwrap().unwrap();
        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        assert!(!status_rx.has_changed().unwrap());
        assert_eq!(*status_rx.borrow(), Status::default());
        assert_eq!(refreshes.load(Ordering::SeqCst), 0);
        drop(status_probe);
    }

    #[tokio::test(start_paused = true)]
    async fn delayed_pong_only_updates_diagnostics_and_recovers_in_place() {
        let refreshes = Arc::new(AtomicUsize::new(0));
        let counted = refreshes.clone();
        let mut h = harness(move || {
            counted.fetch_add(1, Ordering::SeqCst);
            true
        });
        arm(&h, None);
        tokio::time::advance(Duration::from_secs(4)).await;
        settle().await;
        assert!(!h.status.has_changed().unwrap());
        assert!(begin(&h.pending).is_none());

        let status = next_status(&mut h.status).await;
        assert_eq!(
            status,
            Status {
                delayed: true,
                path: PATH_STALLED
            }
        );
        tokio::time::advance(Duration::from_secs(30)).await;
        settle().await;
        assert!(!h.task.is_finished());
        assert!(!h.status.has_changed().unwrap());
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);
        assert!(begin(&h.pending).is_none());

        h.pending.send_replace(None);
        assert_eq!(next_status(&mut h.status).await, Status::default());
        assert!(begin(&h.pending).is_some());
        h.task.abort();
    }
}
