//! The runtime is process-wide. Keys, sockets and pending dials live only as
//! long as the Android LinkAccess that owns them.
use anyhow::{Context, Result, ensure};
use ghost_link::transport::{self, Link, Node};
use std::{
    collections::HashMap,
    sync::{
        Arc, LazyLock, Mutex, OnceLock,
        atomic::{AtomicI64, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{
    runtime::Runtime,
    sync::{OnceCell, watch},
};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static CLIENTS: LazyLock<Mutex<HashMap<i64, Arc<Client>>>> = LazyLock::new(Default::default);
static NEXT: AtomicI64 = AtomicI64::new(1);

pub fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("Ghost Link runtime")
    })
}

pub struct Client {
    owner: String,
    internet: OnceCell<Node>,
    emulator: OnceCell<Node>,
    // A replacement has completed QUIC but has never sent a shell request.
    warm: Mutex<Option<(Instant, Link)>>,
    pub closed: watch::Sender<bool>,
    pub changed: watch::Sender<u64>,
}
impl Client {
    pub fn new(key: &[u8; 32]) -> Arc<Self> {
        Arc::new(Self {
            owner: transport::identity(key),
            internet: OnceCell::new(),
            emulator: OnceCell::new(),
            warm: Mutex::new(None),
            closed: watch::channel(false).0,
            changed: watch::channel(0).0,
        })
    }
    pub fn register(key: &[u8; 32]) -> i64 {
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        CLIENTS.lock().unwrap().insert(id, Self::new(key));
        id
    }
    pub fn get(id: i64) -> Result<Arc<Self>> {
        CLIENTS
            .lock()
            .unwrap()
            .get(&id)
            .cloned()
            .context("Ghost Link locked")
    }
    pub fn release(id: i64) {
        if let Some(client) = CLIENTS.lock().unwrap().remove(&id) {
            client.closed.send_replace(true);
            runtime().spawn(async move {
                if let Some(node) = client.internet.get() {
                    node.close().await;
                }
                if let Some(node) = client.emulator.get() {
                    node.close().await;
                }
            });
        }
    }
    pub fn network_changed(self: Arc<Self>) {
        self.changed.send_modify(|v| *v = v.wrapping_add(1));
        runtime().spawn(async move {
            if let Some(node) = self.internet.get() {
                node.network_change().await;
            }
        });
    }
    pub async fn node(&self, key: &[u8; 32], addr: &str) -> Result<&Node> {
        ensure!(
            self.owner == transport::identity(key),
            "Phone identity changed"
        );
        let slot = if transport::emulator_ticket(addr)? {
            &self.emulator
        } else {
            &self.internet
        };
        slot.get_or_try_init(|| Node::client(key, addr)).await
    }
    pub fn prepare(&self, link: Link) {
        *self.warm.lock().unwrap() = Some((Instant::now(), link));
    }
    pub fn take(&self, addr: &str) -> Result<Option<Link>> {
        let host = transport::host_id(addr)?;
        let mut warm = self.warm.lock().unwrap();
        if warm.as_ref().is_some_and(|(_, link)| link.peer() == host) {
            let (at, link) = warm.take().unwrap();
            if at.elapsed() < Duration::from_secs(5) {
                return Ok(Some(link));
            }
            link.close();
        }
        Ok(None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn closing_one_unlock_only_cancels_its_own_calls() {
        let a = Client::register(&[1; 32]);
        let b = Client::register(&[1; 32]);
        let first = Client::get(a).unwrap();
        let second = Client::get(b).unwrap();
        first.clone().network_changed();
        assert_eq!(*first.changed.borrow(), 1);
        assert_eq!(*second.changed.borrow(), 0);
        Client::release(a);
        assert!(*first.closed.borrow());
        assert!(!*second.closed.borrow());
        assert!(Client::get(a).is_err());
        Client::release(b);
    }
}
