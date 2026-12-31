use crate::State;
use anyhow::{Result, ensure};
use ghost_link::{
    nonce, pair_code,
    transport::{self, Node},
};
use std::time::{Duration, Instant};
use tokio::{sync::watch, task::JoinHandle};

const CODE_TTL: Duration = Duration::from_secs(120);

pub(crate) struct RendezvousHandle {
    cancel: watch::Sender<bool>,
    task: Option<JoinHandle<()>>,
}

impl RendezvousHandle {
    pub(crate) fn spawn(
        ep: Node,
        code_hash: blake3::Hash,
        invitation: String,
        ttl: Duration,
    ) -> Self {
        let (cancel, rx) = watch::channel(false);
        let task = tokio::spawn(pair_code::serve_offer(ep, code_hash, invitation, ttl, rx));
        Self {
            cancel,
            task: Some(task),
        }
    }

    pub(crate) fn cancel(&self) {
        let _ = self.cancel.send(true);
    }

    pub(crate) async fn shutdown(mut self) {
        self.cancel();
        if let Some(task) = self.task.take() {
            let _ = task.await;
        }
    }
}

impl Drop for RendezvousHandle {
    fn drop(&mut self) {
        self.cancel();
    }
}

pub(crate) async fn start_invite_code(state: &State, ticket: &str, local: bool) -> Result<String> {
    ensure!(
        !state.lock().unwrap().pending_is_live(),
        "Pairing already in progress"
    );
    let host_id = transport::host_id(ticket)?;
    let seq = {
        let mut s = state.lock().unwrap();
        ensure!(!s.pending_is_live(), "Pairing already in progress");
        s.rendezvous.take();
        s.invite = None;
        s.pending = None;
        s.invite_seq = s.invite_seq.wrapping_add(1);
        s.invite_seq
    };

    let code = pair_code::generate()?;
    let token = nonce()?;
    let rkey = pair_code::rendezvous_key(&code, pair_code::current_bucket());
    let ep = Node::bind_rendezvous(&rkey, local).await?;
    let invitation = format!("ghost1.{ticket}.{token}");
    let hash = pair_code::code_hash(&code);

    let installed = {
        let mut s = state.lock().unwrap();
        if s.invite_seq != seq {
            Err("Pairing request superseded")
        } else if s.pending_is_live() {
            Err("Pairing already in progress")
        } else {
            s.invite = Some((token, Instant::now()));
            s.pending = None;
            s.rendezvous = Some(RendezvousHandle::spawn(
                ep.clone(),
                hash,
                invitation,
                CODE_TTL,
            ));
            Ok(())
        }
    };
    if let Err(message) = installed {
        ep.close().await;
        anyhow::bail!("{message}");
    }

    Ok(format!("{code}\n{host_id}"))
}
