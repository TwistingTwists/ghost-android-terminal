//! Heartbeats are advisory. Only a stream failure or an explicit detach
//! should take an attachment away from the user.
use anyhow::Result;
use ghost_link::transport::Link;
use std::time::Duration;
use tokio::{
    sync::watch,
    time::{Instant, sleep_until},
};

pub const HEALTH: u8 = 15; // local JNI bridge only
pub const INTERVAL: Duration = Duration::from_secs(6);

// PONGs are unnumbered. Keep at most one outstanding, even on route churn.
pub fn begin(pending: &watch::Sender<Option<Instant>>) -> bool {
    pending.send_if_modified(|at| {
        if at.is_some() {
            return false;
        }
        *at = Some(Instant::now());
        true
    })
}

pub async fn monitor(
    mut pending: watch::Receiver<Option<Instant>>,
    updates: watch::Sender<u8>,
) -> Result<()> {
    loop {
        let started = *pending.borrow_and_update();
        if let Some(start) = started {
            tokio::select! {
                biased;
                r = pending.changed() => { r?; continue; }
                _ = sleep_until(start + INTERVAL) => updates.send_replace(1),
            };
        }
        pending.changed().await?;
        updates.send_replace(0);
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

    #[tokio::test(start_paused = true)]
    async fn delayed_pong_only_updates_diagnostics_and_recovers_in_place() {
        let (tx, rx) = watch::channel(None);
        let (updates, mut status) = watch::channel(0);
        let task = tokio::spawn(monitor(rx, updates));
        assert!(begin(&tx));
        tokio::time::advance(Duration::from_secs(4)).await;
        assert!(!begin(&tx));
        assert_eq!(*status.borrow(), 0);
        status.changed().await.unwrap();
        assert_eq!(*status.borrow_and_update(), 1);
        tokio::time::advance(Duration::from_secs(30)).await;
        assert!(!task.is_finished());
        assert!(!begin(&tx));
        tx.send_replace(None);
        status.changed().await.unwrap();
        assert_eq!(*status.borrow(), 0);
        assert!(begin(&tx));
        task.abort();
    }
}
