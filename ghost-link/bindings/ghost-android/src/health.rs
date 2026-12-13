//! A PONG proves both directions work, even for silent prompts. Incoming log
//! output alone cannot tell us whether keystrokes are making it to the host.
use crate::client::Client;
use anyhow::{Result, bail};
use ghost_link::transport::{Link, Node};
use std::time::Duration;
use tokio::{
    sync::watch,
    time::{Instant, sleep_until, timeout},
};

pub const HEALTH: u8 = 15; // local JNI bridge only
const STALL: Duration = Duration::from_secs(3);
const ACTIVE: Duration = Duration::from_secs(1);
const IDLE: Duration = Duration::from_secs(6);

pub struct Probes {
    pub pending: watch::Sender<Option<Instant>>,
    last: Option<Instant>,
    active_until: Instant,
}
impl Probes {
    pub fn new(pending: watch::Sender<Option<Instant>>) -> Self {
        Self {
            pending,
            last: None,
            active_until: Instant::now(),
        }
    }
    pub fn next(&self) -> Instant {
        let now = Instant::now();
        self.last
            .map_or(now, |t| {
                t + if now < self.active_until {
                    ACTIVE
                } else {
                    IDLE
                }
            })
            .max(now)
    }
    pub fn begin(&mut self, input: bool) -> bool {
        let now = Instant::now();
        if input {
            self.active_until = now + Duration::from_secs(5);
            if self.last.is_some_and(|t| now.duration_since(t) < ACTIVE) {
                return false;
            }
        }
        self.last = Some(now);
        self.pending.send_if_modified(|at| {
            if at.is_some() {
                return false;
            }
            *at = Some(now);
            true
        })
    }
}

pub async fn monitor(
    client: &Client,
    node: &Node,
    addr: &str,
    mut pending: watch::Receiver<Option<Instant>>,
    updates: watch::Sender<u8>,
) -> Result<()> {
    loop {
        let started = *pending.borrow_and_update();
        if let Some(start) = started {
            let recover = async {
                sleep_until(start + Duration::from_millis(1500)).await;
                updates.send_replace(1);
                sleep_until(start + STALL).await;
                updates.send_replace(2);
                // Do not submit a second attach. The old stream keeps receiving
                // while we warm a transport. A PONG cancels this whole future.
                let replacement = timeout(Duration::from_secs(9), node.dial(addr)).await??;
                Ok::<_, anyhow::Error>(replacement)
            };
            tokio::select! {
                biased;
                r=pending.changed()=>{r?;updates.send_replace(0);}
                result=recover=>{
                    client.prepare(result?);
                    bail!("Transport stalled, replacement ready");
                }
            }
        } else {
            pending.changed().await?;
        }
    }
}

pub fn metrics(link: &Link) -> Vec<u8> {
    let (path, ms, up, down) = link.metrics();
    let (direct, relay) = link.path_counts();
    let mut record = vec![path];
    for n in [ms, up, down] {
        record.extend(n.to_be_bytes());
    }
    record.extend([direct, relay]);
    record
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn typing_probes_an_idle_link_and_never_postpones_an_outstanding_deadline() {
        let (tx, rx) = watch::channel(None);
        let mut p = Probes::new(tx);
        p.last = Some(Instant::now() - Duration::from_secs(2));
        assert!(p.next() > Instant::now());
        assert!(p.begin(true));
        let first = *rx.borrow();
        assert!(first.is_some());
        assert!(!p.begin(true));
        assert!(!p.begin(false));
        assert_eq!(*rx.borrow(), first);
        p.pending.send_replace(None);
        assert!(p.begin(false));
    }
}
