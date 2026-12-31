//! The runtime is process-wide. Keys, sockets and pending dials live only as
//! long as the Android LinkAccess that owns them.
use anyhow::{Context, Result, ensure};
use ghost_link::transport::{self, Node};
use std::{
    collections::HashMap,
    sync::{
        Arc, LazyLock, Mutex, OnceLock,
        atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering},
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

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refresh {
    Fired,
    Coalesced,
    Unavailable,
}

pub struct Client {
    owner: String,
    activity: ghost_link::files::Activity,
    internet: OnceCell<Node>,
    emulator: OnceCell<Node>,
    pub closed: watch::Sender<bool>,
    changed: watch::Sender<u64>,
    epoch: AtomicU64,
    handoff_open: AtomicBool,
    handoff_dirty: AtomicBool,
    adaptive: AtomicBool,
    foregrounded: AtomicBool,
    // Test-only instrumentation counters; never read in production builds.
    #[cfg(test)]
    handoff_refreshes: AtomicU64,
    #[cfg(test)]
    legacy_notifies: AtomicU64,
    resume: watch::Sender<u64>,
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
            epoch: AtomicU64::new(0),
            handoff_open: AtomicBool::new(false),
            handoff_dirty: AtomicBool::new(false),
            adaptive: AtomicBool::new(false),
            foregrounded: AtomicBool::new(true),
            #[cfg(test)]
            handoff_refreshes: AtomicU64::new(0),
            #[cfg(test)]
            legacy_notifies: AtomicU64::new(0),
            resume: watch::channel(0).0,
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
    pub fn subscribe_closed(&self) -> watch::Receiver<bool> {
        self.closed.subscribe()
    }
    pub fn note_input(&self) {
        self.activity.input();
    }
    pub fn epoch(&self) -> u64 {
        self.epoch.load(Ordering::SeqCst)
    }
    pub fn handoff_open(&self) -> bool {
        self.handoff_open.load(Ordering::SeqCst)
    }
    pub fn adaptive(&self) -> bool {
        self.adaptive.load(Ordering::SeqCst)
    }
    pub fn set_adaptive(&self, on: bool) {
        self.adaptive.store(on, Ordering::SeqCst);
        if !on {
            self.handoff_open.store(false, Ordering::SeqCst);
            self.handoff_dirty.store(false, Ordering::SeqCst);
        }
    }
    // Foreground visibility gates the adaptive monitor's deadline evaluation.
    // The legacy monitor ignores it.
    pub fn foreground(&self) -> bool {
        self.foregrounded.load(Ordering::SeqCst)
    }
    pub fn set_foreground(&self, on: bool) {
        if self.foregrounded.load(Ordering::SeqCst) != on {
            self.foregrounded.store(on, Ordering::SeqCst);
        }
    }
    // Resume only signals the adaptive monitor to re-anchor its probe. The
    // foreground flag is set separately by the JNI resume operation.
    pub fn resume(&self) {
        self.resume.send_modify(|v| *v = v.wrapping_add(1));
    }
    #[cfg(test)]
    pub fn handoff_refreshes(&self) -> u64 {
        self.handoff_refreshes.load(Ordering::SeqCst)
    }
    #[cfg(test)]
    pub fn legacy_notifies(&self) -> u64 {
        self.legacy_notifies.load(Ordering::SeqCst)
    }
    pub fn subscribe_resume(&self) -> watch::Receiver<u64> {
        self.resume.subscribe()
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
    // A stall refresh touches only the internet node and never bumps the
    // network watch, so it cannot feed back into the ping loop.
    pub async fn refresh_for_stall(self: &Arc<Self>, epoch_seen: u64) -> Refresh {
        if self.epoch.load(Ordering::SeqCst) != epoch_seen {
            return Refresh::Coalesced;
        }
        let Some(node) = self.internet.get().cloned() else {
            return Refresh::Unavailable;
        };
        if self
            .epoch
            .compare_exchange(
                epoch_seen,
                epoch_seen.wrapping_add(1),
                Ordering::SeqCst,
                Ordering::SeqCst,
            )
            .is_err()
        {
            return Refresh::Coalesced;
        }
        node.force_network_change().await;
        Refresh::Fired
    }
    pub fn network_changed(self: Arc<Self>) {
        self.changed.send_modify(|v| *v = v.wrapping_add(1));
        self.epoch.fetch_add(1, Ordering::SeqCst);
        if !self.adaptive() {
            if let Some(node) = self.internet.get().cloned() {
                #[cfg(test)]
                self.legacy_notifies.fetch_add(1, Ordering::SeqCst);
                runtime().spawn(async move {
                    node.network_change().await;
                });
            }
            return;
        }
        if self.handoff_open.load(Ordering::SeqCst) {
            self.handoff_dirty.store(true, Ordering::SeqCst);
            return;
        }
        let Some(node) = self.internet.get().cloned() else {
            return;
        };
        if self
            .handoff_open
            .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .is_err()
        {
            self.handoff_dirty.store(true, Ordering::SeqCst);
            return;
        }
        // Adaptive handoffs use the forced rebind because netwatch may see no
        // interface change in the silent-loss case.
        #[cfg(test)]
        self.handoff_refreshes.fetch_add(1, Ordering::SeqCst);
        runtime().spawn(async move {
            node.force_network_change().await;
        });
    }
    pub fn pong_received(self: &Arc<Self>) {
        if !self.adaptive() {
            return;
        }
        if self.handoff_dirty.swap(false, Ordering::SeqCst) {
            self.handoff_open.store(true, Ordering::SeqCst);
            self.epoch.fetch_add(1, Ordering::SeqCst);
            if let Some(node) = self.internet.get().cloned() {
                #[cfg(test)]
                self.handoff_refreshes.fetch_add(1, Ordering::SeqCst);
                runtime().spawn(async move {
                    node.force_network_change().await;
                });
            }
        } else {
            self.handoff_open.store(false, Ordering::SeqCst);
        }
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
    #[cfg(test)]
    pub(crate) async fn with_internet(key: &[u8; 32]) -> Arc<Self> {
        let client = Self::new(key);
        let key = *key;
        let node = runtime()
            .spawn(async move { Node::bind(&key, true).await })
            .await
            .expect("test node task")
            .expect("local test node");
        assert!(client.internet.set(node).is_ok(), "internet node");
        client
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

    #[tokio::test(start_paused = true)]
    async fn stall_refresh_without_internet_node_is_unavailable_and_leaves_epoch() {
        let client = Client::new(&[9; 32]);
        assert_eq!(client.epoch(), 0);
        assert_eq!(client.refresh_for_stall(0).await, Refresh::Unavailable);
        assert_eq!(client.epoch(), 0);
        assert_eq!(client.refresh_for_stall(5).await, Refresh::Coalesced);
        assert_eq!(client.epoch(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn first_stall_refresh_fires_and_advances_epoch() {
        let client = Client::with_internet(&[7; 32]).await;
        assert_eq!(client.epoch(), 0);
        assert_eq!(client.refresh_for_stall(0).await, Refresh::Fired);
        assert_eq!(client.epoch(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn second_session_with_stale_epoch_is_coalesced() {
        let client = Client::with_internet(&[6; 32]).await;
        assert_eq!(client.refresh_for_stall(0).await, Refresh::Fired);
        let a = client.clone();
        let b = client.clone();
        let (first, second) = tokio::join!(a.refresh_for_stall(1), b.refresh_for_stall(1));
        assert_eq!([first, second], [Refresh::Fired, Refresh::Coalesced]);
        assert_eq!(client.epoch(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_network_changed_opens_handoff_once_with_forced_refresh() {
        let client = Client::with_internet(&[3; 32]).await;
        client.set_adaptive(true);
        assert!(!client.handoff_open());
        client.clone().network_changed();
        assert_eq!(client.epoch(), 1);
        assert!(client.handoff_open());
        assert!(!client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 1);
        assert_eq!(client.legacy_notifies(), 0);
        client.clone().network_changed();
        client.clone().network_changed();
        assert_eq!(client.epoch(), 3);
        assert!(client.handoff_open());
        assert!(client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 1);
        assert_eq!(client.legacy_notifies(), 0);
        assert_eq!(*client.subscribe_network().borrow(), 3);
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_handoff_without_internet_node_marks_nothing_covered() {
        let client = Client::new(&[15; 32]);
        client.set_adaptive(true);
        client.clone().network_changed();
        assert_eq!(client.epoch(), 1);
        assert_eq!(*client.subscribe_network().borrow(), 1);
        assert!(!client.handoff_open());
        assert!(!client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn pong_with_dirty_handoff_forces_one_refresh_and_keeps_handoff_open() {
        let client = Client::with_internet(&[4; 32]).await;
        client.set_adaptive(true);
        client.clone().network_changed();
        client.clone().network_changed();
        assert_eq!(client.epoch(), 2);
        assert_eq!(client.handoff_refreshes(), 1);
        client.pong_received();
        assert_eq!(client.epoch(), 3);
        assert!(client.handoff_open());
        assert!(!client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 2);
        client.pong_received();
        assert_eq!(client.epoch(), 3);
        assert!(!client.handoff_open());
    }

    #[tokio::test(start_paused = true)]
    async fn pong_without_dirty_closes_handoff() {
        let client = Client::with_internet(&[8; 32]).await;
        client.set_adaptive(true);
        client.clone().network_changed();
        assert!(client.handoff_open());
        assert_eq!(client.epoch(), 1);
        assert_eq!(client.handoff_refreshes(), 1);
        client.pong_received();
        assert!(!client.handoff_open());
        assert_eq!(client.epoch(), 1);
        assert_eq!(client.handoff_refreshes(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn pong_with_dirty_without_internet_node_does_not_panic() {
        let client = Client::new(&[12; 32]);
        client.set_adaptive(true);
        client.clone().network_changed();
        assert_eq!(client.epoch(), 1);
        assert!(!client.handoff_open());
        // Open handoff bookkeeping then mark dirty without a node.
        client.handoff_open.store(true, Ordering::SeqCst);
        client.clone().network_changed();
        assert!(client.handoff_dirty.load(Ordering::SeqCst));
        client.pong_received();
        assert_eq!(client.epoch(), 3);
        assert!(client.handoff_open());
        assert!(!client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_off_network_changed_is_legacy_every_callback() {
        let client = Client::with_internet(&[13; 32]).await;
        assert!(!client.adaptive());
        for n in 1..=3 {
            client.clone().network_changed();
            assert_eq!(*client.subscribe_network().borrow(), n);
            assert_eq!(client.epoch(), n);
            assert!(!client.handoff_open());
            assert!(!client.handoff_dirty.load(Ordering::SeqCst));
            assert_eq!(client.handoff_refreshes(), 0);
        }
        assert_eq!(client.legacy_notifies(), 3);
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_off_pong_is_a_no_op() {
        let client = Client::with_internet(&[14; 32]).await;
        assert!(!client.adaptive());
        client.handoff_open.store(true, Ordering::SeqCst);
        client.handoff_dirty.store(true, Ordering::SeqCst);
        client.pong_received();
        assert_eq!(client.epoch(), 0);
        assert!(client.handoff_open());
        assert!(client.handoff_dirty.load(Ordering::SeqCst));
        assert_eq!(client.handoff_refreshes(), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn stall_refresh_never_bumps_changed_watch() {
        let client = Client::with_internet(&[5; 32]).await;
        let mut changed = client.subscribe_network();
        assert_eq!(client.refresh_for_stall(0).await, Refresh::Fired);
        assert!(!changed.has_changed().unwrap());
        assert_eq!(*changed.borrow_and_update(), 0);
        assert_eq!(client.refresh_for_stall(1).await, Refresh::Fired);
        assert!(!changed.has_changed().unwrap());
    }

    #[tokio::test(start_paused = true)]
    async fn resume_bumps_only_resume_watch() {
        let client = Client::with_internet(&[2; 32]).await;
        let mut resume = client.subscribe_resume();
        let changed = client.subscribe_network();
        assert_eq!(*resume.borrow(), 0);
        client.resume();
        assert!(resume.has_changed().unwrap());
        assert_eq!(*resume.borrow_and_update(), 1);
        assert!(!changed.has_changed().unwrap());
        assert_eq!(client.epoch(), 0);
        client.resume();
        assert_eq!(*resume.borrow_and_update(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn foreground_and_resume_are_independent_signals() {
        let client = Client::with_internet(&[16; 32]).await;
        let mut resume = client.subscribe_resume();
        let changed = client.subscribe_network();
        assert!(client.foreground());
        client.set_foreground(false);
        assert!(!client.foreground());
        assert!(!resume.has_changed().unwrap());
        client.resume();
        assert!(resume.has_changed().unwrap());
        assert_eq!(*resume.borrow_and_update(), 1);
        assert!(!client.foreground());
        assert!(!changed.has_changed().unwrap());
        assert_eq!(client.epoch(), 0);
        client.set_foreground(true);
        assert!(client.foreground());
        assert!(!resume.has_changed().unwrap());
    }

    #[tokio::test(start_paused = true)]
    async fn adaptive_round_trips() {
        let client = Client::with_internet(&[10; 32]).await;
        assert!(!client.adaptive());
        client.set_adaptive(true);
        assert!(client.adaptive());
        client.set_adaptive(false);
        assert!(!client.adaptive());
    }
}
