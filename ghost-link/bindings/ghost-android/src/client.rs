//! The runtime is process-wide. Keys, sockets and pending dials live only as
//! long as the Android LinkAccess that owns them.
use anyhow::{Context, Result, ensure};
use ghost_link::transport::{self, Node};
use std::{
    collections::HashMap,
    sync::{
        Arc, LazyLock, Mutex, OnceLock,
        atomic::{AtomicI64, Ordering},
    },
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
    activity: ghost_link::files::Activity,
    internet: OnceCell<Node>,
    emulator: OnceCell<Node>,
    pub closed: watch::Sender<bool>,
    changed: watch::Sender<u64>,
}
impl Client {
    pub fn new(key: &[u8; 32]) -> Arc<Self> {
        Arc::new(Self {
            owner: transport::identity(key),
            activity: Default::default(),
            internet: OnceCell::new(),
            emulator: OnceCell::new(),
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
    pub fn subscribe_network(&self) -> watch::Receiver<u64> {
        self.changed.subscribe()
    }
    pub fn note_input(&self) {
        self.activity.input();
    }
    pub async fn transfer(
        &self,
        node: &Node,
        addr: &str,
        op: &str,
        arg: &str,
        data: i32,
        ctrl: i32,
    ) -> Result<String> {
        super::files_io::run(node, addr, op, arg, data, ctrl, &self.activity).await
    }
    pub fn network_changed(self: Arc<Self>) {
        self.changed.send_modify(|v| *v = v.wrapping_add(1));
        runtime().spawn(async move {
            if let Some(node) = self.internet.get() {
                node.network_change().await;
            }
        });
    }
    pub async fn internet_node(&self, key: &[u8; 32]) -> Result<&Node> {
        ensure!(
            self.owner == transport::identity(key),
            "Phone identity changed"
        );
        self.internet
            .get_or_try_init(|| Node::bind(key, false))
            .await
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
