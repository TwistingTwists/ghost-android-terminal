mod exec;
mod files;
mod images;
mod pair_code;
mod preview;
mod session;
mod web;
use anyhow::{Context, Result, ensure};
use ghost_link::{
    transport::{Node, Protocol},
    *,
};
use session::{AttachMode, Session};
use std::{
    collections::HashMap,
    fmt, fs,
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::PathBuf,
    sync::{Arc, Mutex, atomic::Ordering},
    time::{Duration, Instant},
};
use tokio::{
    io::AsyncWriteExt,
    net::UnixListener,
    sync::{Semaphore, oneshot, watch},
    time::timeout,
};

const MAX_CONCURRENT_HANDSHAKES: usize = 32;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(8);
const INVITE_TTL: Duration = Duration::from_secs(120);
pub(crate) const APPROVAL_TTL: Duration = Duration::from_secs(90);
const USAGE: &str = "Usage: ghostd [--emulator] [--web [--web-host <host[:port]>]] | ghostd upgrade | ghostd images ...";

/// Pairing and browser/phone trust state:
///
///   no invitation
///     -> local Invite / InviteCode (token, 120s TTL, single use)
///   invitation
///     -> Request::Pair or POST /api/pair with a valid peer id
///   pending { peer, started<90s, tx }
///     -> local Approve(peer): writes devices/<peer>, watch=true
///   trusted
///     -> local Revoke(peer): deletes devices/<peer>, drops watch, closes WS
///
///   pending -> 90s timeout, dropped receiver, or cancel -> cleared
///   invitation with a live pending pair -> rejected without consuming the new invite
struct PendingPairing {
    peer: String,
    started: Instant,
    tx: watch::Sender<bool>,
}

impl PendingPairing {
    fn is_live(&self) -> bool {
        self.tx.receiver_count() > 0 && self.started.elapsed() < APPROVAL_TTL
    }
}

/// Why a pairing attempt could not begin. Each variant maps to a distinct
/// HTTP status on the web adapter while keeping the framed protocol message.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PairStartError {
    InvalidPeer,
    NoInvitation,
    InvalidInvitation,
    Busy,
}

impl fmt::Display for PairStartError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::InvalidPeer => "Invalid peer ID",
            Self::NoInvitation => "No active invitation",
            Self::InvalidInvitation => "Invalid or expired invitation",
            Self::Busy => "Pairing already in progress",
        })
    }
}

impl std::error::Error for PairStartError {}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ApprovalOutcome {
    Approved,
    TimedOut,
    Cancelled,
}

/// Wait up to `deadline` for explicit local approval. A dropped sender means the
/// pending attempt was cancelled or replaced, never that the peer was approved.
pub(crate) async fn await_pairing(
    mut wait: watch::Receiver<bool>,
    deadline: Duration,
) -> ApprovalOutcome {
    match timeout(deadline, wait.wait_for(|approved| *approved)).await {
        Ok(Ok(_)) => ApprovalOutcome::Approved,
        Ok(Err(_)) => ApprovalOutcome::Cancelled,
        Err(_) => ApprovalOutcome::TimedOut,
    }
}

/// Browser and phone device IDs are 64 lowercase hexadecimal characters.
/// Reject anything else, including uppercase duplicates and path separators,
/// before a device ID reaches `devices/<id>`.
pub(crate) fn valid_peer_id(peer: &str) -> bool {
    peer.len() == 64 && peer.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// Accept a full `ghost1.<ticket>.<token>` invitation or a bare token.
pub(crate) fn invitation_token(invite: &str) -> &str {
    let invite = invite.trim();
    match invite.strip_prefix("ghost1.") {
        Some(rest) => rest.rsplit_once('.').map_or("", |(_, token)| token),
        None => invite,
    }
}

#[derive(Debug, Default, PartialEq, Eq)]
struct DaemonFlags {
    emulator: bool,
    web: bool,
    web_host: Option<String>,
}

fn parse_daemon_flags(args: &[String]) -> Result<DaemonFlags> {
    let mut flags = DaemonFlags::default();
    let mut args = args.iter();
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--emulator" => flags.emulator = true,
            "--web" => flags.web = true,
            "--web-host" => {
                let value = args
                    .next()
                    .context(format!("--web-host requires a value\n{USAGE}"))?;
                ensure!(
                    !value.starts_with('-'),
                    "--web-host requires a value\n{USAGE}"
                );
                ensure!(
                    flags.web_host.is_none(),
                    "--web-host may be given once\n{USAGE}"
                );
                flags.web_host = Some(value.clone());
            }
            other => anyhow::bail!("Unknown argument: {other}\n{USAGE}"),
        }
    }
    ensure!(
        flags.web || flags.web_host.is_none(),
        "--web-host requires --web\n{USAGE}"
    );
    Ok(flags)
}

struct Access {
    previews: HashMap<u16, preview::Grant>,
    next_grant_id: u64,
    home: PathBuf,
    dir: PathBuf,
    trusted: HashMap<String, watch::Sender<bool>>,
    invite: Option<(String, Instant)>,
    invite_seq: u64,
    rendezvous: Option<pair_code::RendezvousHandle>,
    pending: Option<PendingPairing>,
    sessions: HashMap<String, Arc<Session>>,
    inbox_hashes: HashMap<String, files::HashCache>,
    offer_signals: HashMap<String, watch::Sender<u64>>,
    offer_watchers: HashMap<String, (u64, oneshot::Sender<()>)>,
    next_watcher_id: u64,
}
type State = Arc<Mutex<Access>>;

impl Access {
    fn prune_ended(&mut self) {
        self.sessions
            .retain(|_, shell| !shell.ended.load(Ordering::Acquire));
    }

    pub(crate) fn notify_offer(&mut self, peer: &str) {
        if !self.trusted.contains_key(peer) {
            return;
        }
        self.offer_signals
            .entry(peer.to_owned())
            .or_insert_with(|| watch::channel(0).0)
            .send_modify(|v| *v = v.wrapping_add(1));
    }

    pub(crate) fn pending_is_live(&self) -> bool {
        self.pending.as_ref().is_some_and(PendingPairing::is_live)
    }

    /// Drop a pending attempt whose waiting receiver is already gone. Never
    /// clears a live attempt because a new one is only installed after the
    /// liveness check in `begin_pairing`.
    pub(crate) fn clear_dead_pending(&mut self) {
        if self
            .pending
            .as_ref()
            .is_some_and(|pending| pending.tx.receiver_count() == 0)
        {
            self.pending = None;
        }
    }

    /// Check and consume the invitation, clear its rendezvous, and install a
    /// pending approval that a local `ghostctl approve` must accept.
    pub(crate) fn begin_pairing(
        &mut self,
        peer: &str,
        invite: &str,
    ) -> Result<watch::Receiver<bool>, PairStartError> {
        if !valid_peer_id(peer) {
            return Err(PairStartError::InvalidPeer);
        }
        let token = invitation_token(invite);
        if token.is_empty() {
            return Err(PairStartError::InvalidInvitation);
        }
        let Some((auth, at)) = self.invite.as_ref() else {
            return Err(PairStartError::NoInvitation);
        };
        if auth != token || at.elapsed() >= INVITE_TTL {
            return Err(PairStartError::InvalidInvitation);
        }
        if self.pending_is_live() {
            return Err(PairStartError::Busy);
        }
        self.pending = None;
        self.invite = None;
        self.rendezvous.take();
        let (tx, rx) = watch::channel(false);
        self.pending = Some(PendingPairing {
            peer: peer.to_owned(),
            started: Instant::now(),
            tx,
        });
        eprintln!(
            "Compare the device ID before approving. Full shell access as your user.\nghostctl approve {peer}"
        );
        Ok(rx)
    }

    pub(crate) fn trusted_watch(&self, peer: &str) -> Option<watch::Receiver<bool>> {
        self.trusted.get(peer).map(watch::Sender::subscribe)
    }

    pub(crate) fn is_trusted(&self, peer: &str) -> bool {
        self.trusted.contains_key(peer)
    }
}

fn local(state: &mut Access, req: &Request, ticket: &str) -> Result<String> {
    match req {
        Request::Invite => {
            ensure!(!state.pending_is_live(), "Pairing already in progress");
            state.pending = None;
            state.rendezvous.take();
            state.invite_seq = state.invite_seq.wrapping_add(1);
            let token = nonce()?;
            state.invite = Some((token.clone(), Instant::now()));
            Ok(format!("ghost1.{ticket}.{token}"))
        }
        Request::Approve(peer) => {
            ensure!(valid_peer_id(peer), "Invalid device ID");
            let pending = state.pending.as_ref().context("No pending pairing")?;
            ensure!(
                pending.peer == *peer && pending.started.elapsed() < APPROVAL_TTL,
                "Request expired or identity mismatch"
            );
            let device_path = state.dir.join(peer);
            let prior_device = fs::read(&device_path).ok();
            fs::write(&device_path, b"approved")?;
            // Notify the waiter before inserting trust so a dropped receiver
            // fails without leaving a trusted peer or a new device file behind.
            if pending.tx.send(true).is_err() {
                match prior_device {
                    Some(bytes) => {
                        let _ = fs::write(&device_path, bytes);
                    }
                    None => {
                        let _ = fs::remove_file(&device_path);
                    }
                }
                state.pending = None;
                anyhow::bail!("Request expired or identity mismatch");
            }
            state.pending = None;
            state.trusted.insert(peer.clone(), watch::channel(true).0);
            Ok("Approved".into())
        }
        Request::Revoke(peer) => {
            ensure!(state.trusted.contains_key(peer), "Unknown peer");
            fs::remove_file(state.dir.join(peer))?;
            state.trusted.remove(peer);
            state.previews.retain(|_, grant| &grant.peer != peer);
            state.inbox_hashes.remove(peer);
            state.offer_signals.remove(peer);
            state.offer_watchers.remove(peer);
            Ok("Revoked".into())
        }
        Request::OfferNotify(peer) => {
            ensure!(state.trusted.contains_key(peer), "Unknown peer");
            state.notify_offer(peer);
            Ok("Notified".into())
        }
        Request::Preview { port, peer } => state.grant_preview(*port, peer.as_deref()),
        Request::StopPreview(port) => {
            state
                .previews
                .remove(port)
                .context("No preview on this port")?;
            Ok("Preview stopped".into())
        }
        Request::List => {
            state.prune_ended();
            let mut text = state.list_previews();
            if let Some(pending) = &state.pending
                && pending.is_live()
            {
                text += &format!("pending {}\n", pending.peer);
            }
            for peer in state.trusted.keys() {
                text += &format!("trusted {peer}\n");
            }
            for (id, s) in &state.sessions {
                text += &format!(
                    "session {id} pid={} owner={} generation={}\n",
                    s.pid, s.owner, s.generation
                );
            }
            Ok(text)
        }
        _ => anyhow::bail!("Unknown action"),
    }
}
fn reserve(state: &mut Access, owner: &str, req: &Request) -> Result<Option<Arc<Session>>> {
    let (Request::Create(id) | Request::Attach(id) | Request::Terminate(id)) = req else {
        anyhow::bail!("Invalid action")
    };
    ensure!(valid_id(id), "Invalid session ID");
    if let Request::Create(_) = req {
        state.prune_ended();
        ensure!(!state.sessions.contains_key(id), "Session ID already used");
        ensure!(state.sessions.len() < 24, "Session limit reached");
        let shell = Arc::new(Session::open(id, owner.to_owned(), &state.home)?);
        state.sessions.insert(id.clone(), shell.clone());
        return Ok(Some(shell));
    }
    let shell = state
        .sessions
        .get(id)
        .filter(|s| owner == "local" || s.owner == owner)
        .context("Session unavailable")?
        .clone();
    if matches!(req, Request::Terminate(_)) {
        shell.terminate()?;
        state.sessions.remove(id);
        return Ok(None);
    }
    ensure!(!shell.ended.load(Ordering::Acquire), "Session ended");
    Ok(Some(shell))
}
async fn handle(
    state: &State,
    peer: &str,
    ticket: &str,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    let req = timeout(Duration::from_secs(10), receive(input)).await??;
    if let Request::Pair(token) = &req {
        ensure!(peer != "local", "Pair remotely");
        let wait = state.lock().unwrap().begin_pairing(peer, token)?;
        match await_pairing(wait, APPROVAL_TTL).await {
            ApprovalOutcome::Approved => return write(out, OK, b"paired").await,
            ApprovalOutcome::TimedOut => {
                state.lock().unwrap().clear_dead_pending();
                anyhow::bail!("Pairing timed out");
            }
            ApprovalOutcome::Cancelled => anyhow::bail!("Pairing cancelled"),
        }
    }
    if matches!(req, Request::InviteCode) {
        ensure!(peer == "local", "Local control only");
        let msg = pair_code::start_invite_code(state, ticket, false).await?;
        return write(out, OK, msg.as_bytes()).await;
    }
    if let Request::Revoke(target) = &req {
        ensure!(peer == "local", "Local control only");
        let (msg, root) = {
            let mut s = state.lock().unwrap();
            let root = s.home.join("files").join(target);
            let msg = local(&mut s, &req, ticket)?;
            (msg, root)
        };
        // Re-pairing must not silently re-offer previously shared files.
        if let Err(e) = offers::clear_all(&root) {
            eprintln!("Could not clear revoked file offers: {e}");
        }
        return write(out, OK, msg.as_bytes()).await;
    }
    if matches!(
        req,
        Request::Preview { .. }
            | Request::StopPreview(_)
            | Request::Invite
            | Request::List
            | Request::Approve(_)
            | Request::OfferNotify(_)
    ) {
        ensure!(peer == "local", "Local control only");
        let msg = local(&mut state.lock().unwrap(), &req, ticket)?;
        return write(out, OK, msg.as_bytes()).await;
    }
    match req {
        Request::Tunnel {
            session,
            generation,
            port,
            reports,
        } => {
            ensure!(peer == "local", "Local control only");
            let mode = if reports {
                preview::TunnelMode::Auto
            } else {
                preview::TunnelMode::Legacy
            };
            return preview::serve_tunnel(state, session, generation, port, mode, input, out).await;
        }
        Request::PhoneTunnel {
            session,
            generation,
            port,
            local,
        } => {
            ensure!(peer == "local", "Local control only");
            return preview::serve_tunnel(
                state,
                session,
                generation,
                port,
                preview::TunnelMode::Fixed(local),
                input,
                out,
            )
            .await;
        }
        _ => {}
    }
    if matches!(req, Request::Discover) {
        let ids = {
            let s = state.lock().unwrap();
            ensure!(s.trusted.contains_key(peer), "Device not authorized");
            let mut ids = s
                .sessions
                .iter()
                .filter(|(_, shell)| shell.owner == peer && !shell.ended.load(Ordering::Acquire))
                .map(|(id, _)| id.clone())
                .collect::<Vec<_>>();
            ids.sort();
            ids.join("\n")
        };
        return write(out, OK, ids.as_bytes()).await;
    }
    if let Request::Files(action) = req {
        return files::handle(state, peer, action, input, out).await;
    }
    if matches!(req, Request::WatchOffers) {
        return files::watch(state, peer, false, input, out).await;
    }
    if matches!(req, Request::WatchAllOffers) {
        return files::watch(state, peer, true, input, out).await;
    }
    if let Request::ImageFile(shell, file) = req {
        return images::resume(state, peer, shell, file, input, out).await;
    }
    if let Request::Upload(offer) = req {
        return images::receive(state, peer, offer, input, out).await;
    }
    let (req, mode) = match req {
        Request::Sync {
            id,
            create,
            cursor,
            images,
        } => {
            ensure!(!create || cursor.is_none(), "Invalid session cursor");
            (
                if create {
                    Request::Create(id)
                } else {
                    Request::Attach(id)
                },
                Some((cursor, images)),
            )
        }
        other => (other, None),
    };
    let mode = match &mode {
        Some((cursor, images)) => AttachMode::Sync(cursor.as_ref(), *images),
        None => AttachMode::Legacy,
    };
    let (session, mut revoke) = {
        let mut s = state.lock().unwrap();
        let auth = if peer == "local" {
            None
        } else {
            Some(
                s.trusted
                    .get(peer)
                    .context("Device not authorized")?
                    .subscribe(),
            )
        };
        (reserve(&mut s, peer, &req)?, auth)
    };
    if let Some(session) = session {
        if let Some(watch) = revoke.as_mut() {
            tokio::select! { _=watch.changed()=>Err(anyhow::anyhow!("Device access revoked")),r=session.attach(peer,input,out,mode)=>r }
        } else {
            session.attach(peer, input, out, mode).await
        }
    } else {
        write(out, OK, b"terminated").await
    }
}
async fn run(state: State, peer: String, ticket: String, input: Reader, mut out: Writer) {
    let mut input: Reader = Box::new(tokio::io::BufReader::with_capacity(16 * 1024, input));
    if let Err(error) = handle(&state, &peer, &ticket, &mut input, &mut out).await {
        eprintln!("Session stopped: {error:#}");
        let _ = timeout(
            Duration::from_secs(2),
            write(&mut out, ERROR, error.to_string().as_bytes()),
        )
        .await;
    }
    let _ = out.shutdown().await;
}

fn spawn_incoming(
    incoming: ghost_link::transport::Incoming,
    state: State,
    handshakes: Arc<Semaphore>,
    cap: Arc<Semaphore>,
    previews: Arc<Semaphore>,
    handshake_timeout: Duration,
) -> bool {
    let Ok(handshake_permit) = handshakes.try_acquire_owned() else {
        drop(incoming);
        return false;
    };
    tokio::spawn(async move {
        let link = match timeout(handshake_timeout, Node::finish_incoming(incoming)).await {
            Ok(Ok(link)) => link,
            Ok(Err(e)) => {
                eprintln!("Handshake failed: {e:#}");
                return;
            }
            Err(_) => {
                eprintln!("Handshake failed: deadline has elapsed");
                return;
            }
        };
        drop(handshake_permit);
        let pool = if link.protocol() == Protocol::Forward {
            previews
        } else {
            cap
        };
        let Ok(_permit) = pool.try_acquire_owned() else {
            link.close();
            return;
        };
        match link.protocol() {
            Protocol::Forward => {
                let _ = preview::serve(&state, &link).await;
            }
            Protocol::Exec => {
                let _ = exec::serve(&state, &link).await;
            }
            Protocol::Terminal => {
                if let Ok(Ok((r, w))) = timeout(Duration::from_secs(8), link.incoming()).await {
                    run(state, link.peer(), String::new(), r, w).await;
                    let _ = timeout(Duration::from_secs(2), link.closed()).await;
                }
            }
            // Pairing is served exclusively by the rendezvous endpoint.
            Protocol::PairCode => {}
        }
        link.close();
    });
    true
}
#[tokio::main]
async fn main() -> Result<()> {
    if matches!(std::env::args().nth(1).as_deref(), Some("--version" | "-V")) {
        println!("{} {}", env!("CARGO_PKG_NAME"), env!("CARGO_PKG_VERSION"));
        return Ok(());
    }
    let args: Vec<_> = std::env::args().skip(1).collect();
    if args.first().is_some_and(|arg| arg == "upgrade") {
        let status = std::process::Command::new("bash")
            .args(["-c", include_str!("../upgrade.sh"), "ghostd-upgrade"])
            .arg(std::env::current_exe()?)
            .arg(env!("CARGO_PKG_VERSION"))
            .args(&args[1..])
            .status()?;
        ensure!(status.success(), "Upgrade failed");
        return Ok(());
    }
    let path = local_socket()?;
    let dir = path.parent().context("Invalid home")?;
    fs::create_dir_all(dir)?;
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    if args.first().is_some_and(|arg| arg == "images") {
        return images::manage(dir, &args[1..]);
    }
    let flags = parse_daemon_flags(&args)?;
    let lock = fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(dir.join("lock"))?;
    lock.try_lock().context("ghostd already running")?;
    if path.exists() {
        fs::remove_file(&path)?
    }
    let listener = UnixListener::bind(&path)?;
    fs::set_permissions(&path, fs::Permissions::from_mode(0o600))?;
    let secret = dir.join("identity");
    if !secret.exists() {
        fs::write(&secret, random_key()?)?
    }
    fs::set_permissions(&secret, fs::Permissions::from_mode(0o600))?;
    let key = fs::read(secret)?
        .try_into()
        .map_err(|_| anyhow::anyhow!("Invalid identity"))?;
    let emulator = flags.emulator;
    let web_config = flags
        .web
        .then(|| web::WebConfig::new(flags.web_host.as_deref()))
        .transpose()?;
    let ep = Node::host(&key, emulator).await?;
    let devices = dir.join("devices");
    fs::create_dir_all(&devices)?;
    let mut trusted = HashMap::new();
    for file in fs::read_dir(&devices)? {
        let id = file?.file_name().to_string_lossy().into_owned();
        if id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit()) {
            trusted.insert(id, watch::channel(true).0);
        }
    }
    let state = Arc::new(Mutex::new(Access {
        home: dir.to_path_buf(),
        dir: devices,
        next_grant_id: 0,
        trusted,
        invite: None,
        invite_seq: 0,
        rendezvous: None,
        pending: None,
        previews: Default::default(),
        sessions: HashMap::new(),
        inbox_hashes: HashMap::new(),
        offer_signals: HashMap::new(),
        offer_watchers: HashMap::new(),
        next_watcher_id: 0,
    }));
    let handshakes = Arc::new(Semaphore::new(MAX_CONCURRENT_HANDSHAKES));
    let cap = Arc::new(Semaphore::new(48));
    let previews = Arc::new(Semaphore::new(4));
    eprintln!(
        "Host {}. Run ghostctl invite to pair.",
        transport::identity(&key)
    );
    let (web_shutdown, mut web_task) = match web_config {
        Some(config) => {
            let listener = tokio::net::TcpListener::bind(web::WEB_BIND)
                .await
                .with_context(|| {
                    format!(
                        "Ghost Web could not bind {}; another process may be using the port",
                        web::WEB_BIND
                    )
                })?;
            let (shutdown, rx) = watch::channel(false);
            let state = state.clone();
            let task = tokio::spawn(async move {
                if let Err(error) = web::serve(listener, state, config, rx).await {
                    eprintln!("Ghost Web stopped: {error:#}");
                }
            });
            eprintln!("Ghost Web listening on http://{}", web::WEB_BIND);
            (Some(shutdown), Some(task))
        }
        None => (None, None),
    };
    let mut cleanup = tokio::time::interval(Duration::from_secs(15));
    let mut accepting = Box::pin(ep.accept_incoming());
    loop {
        tokio::select! {
            _=tokio::signal::ctrl_c()=>break,
            _=cleanup.tick()=>state.lock().unwrap().prune_ended(),
            stream=listener.accept()=>{
                let (r,w)=stream?.0.into_split();
                // An invitation must reflect interfaces acquired since startup.
                let ticket = ep.ticket(emulator)?;
                tokio::spawn(run(state.clone(),"local".into(),ticket,Box::new(r),Box::new(w)));
            }
            incoming=&mut accepting=>{
                let Some(incoming) = incoming else { break; };
                accepting = Box::pin(ep.accept_incoming());
                spawn_incoming(
                    incoming,
                    state.clone(),
                    handshakes.clone(),
                    cap.clone(),
                    previews.clone(),
                    HANDSHAKE_TIMEOUT,
                );
            }
        }
    }
    if let Some(shutdown) = web_shutdown {
        let _ = shutdown.send(true);
    }
    if let Some(mut task) = web_task.take()
        && timeout(Duration::from_secs(2), &mut task).await.is_err()
    {
        task.abort();
        let _ = task.await;
    }
    let rendezvous = state.lock().unwrap().rendezvous.take();
    if let Some(handle) = rendezvous {
        let _ = timeout(Duration::from_secs(2), handle.shutdown()).await;
    }
    for s in state.lock().unwrap().sessions.values() {
        let _ = s.terminate();
    }
    ep.close().await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn test_state() -> State {
        let root = std::env::temp_dir().join(nonce().unwrap());
        Arc::new(Mutex::new(Access {
            dir: root.clone(),
            home: root,
            next_grant_id: 0,
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
            trusted: HashMap::new(),
            previews: Default::default(),
            sessions: HashMap::new(),
            inbox_hashes: HashMap::new(),
            offer_signals: HashMap::new(),
            offer_watchers: HashMap::new(),
            next_watcher_id: 0,
        }))
    }
    async fn attempt(state: &State, who: &str, req: Request) -> Result<()> {
        let (mut tx, rx) = tokio::io::duplex(4096);
        write(&mut tx, HELLO, &serde_json::to_vec(&req)?).await?;
        let mut input: Reader = Box::new(rx);
        let mut out: Writer = Box::new(tokio::io::sink());
        handle(state, who, "", &mut input, &mut out).await
    }
    async fn wait_for_approval(
        state: &State,
        device: &str,
        mut attempt: std::pin::Pin<&mut impl Future<Output = Result<()>>>,
    ) {
        timeout(Duration::from_secs(2), async {
            loop {
                tokio::select! {
                    biased;
                    result = &mut attempt => panic!("expected explicit approval, got {result:?}"),
                    _ = tokio::task::yield_now() => {}
                }
                if state
                    .lock()
                    .unwrap()
                    .pending
                    .as_ref()
                    .is_some_and(|pending| {
                        pending.peer == device && pending.tx.receiver_count() > 0
                    })
                {
                    return;
                }
            }
        })
        .await
        .expect("pair request never reached approval");
    }

    #[tokio::test]
    async fn pairing_expiry_approval_and_revocation() -> Result<()> {
        let s = test_state();
        let device = "a".repeat(64);
        let dir = s.lock().unwrap().dir.clone();
        fs::create_dir(&dir)?;
        let issue = || -> Result<String> {
            let mut access = s.lock().unwrap();
            local(&mut access, &Request::Invite, "ticket")?;
            Ok(access.invite.as_ref().unwrap().0.clone())
        };
        let expired = issue()?;
        s.lock().unwrap().invite.as_mut().unwrap().1 -= Duration::from_secs(121);
        assert!(attempt(&s, &device, Request::Pair(expired)).await.is_err());
        let token = issue()?;
        let mut future = Box::pin(attempt(&s, &device, Request::Pair(token.clone())));
        wait_for_approval(&s, &device, future.as_mut()).await;
        assert!(attempt(&s, "another", Request::Pair(token)).await.is_err());
        assert!(
            attempt(&s, &device, Request::Create("test".into()))
                .await
                .is_err()
        );
        assert!(
            attempt(&s, &device, Request::Approve(device.clone()))
                .await
                .is_err()
        );
        assert!(
            attempt(&s, "local", Request::Approve("wrong".into()))
                .await
                .is_err()
        );
        attempt(&s, "local", Request::Approve(device.clone())).await?;
        future.await?;
        let mut access = s.lock().unwrap().trusted[&device].subscribe();
        attempt(&s, "local", Request::Revoke(device.clone())).await?;
        assert!(access.changed().await.is_err());
        assert!(
            attempt(&s, &device, Request::Create("test".into()))
                .await
                .is_err()
        );
        assert!(s.lock().unwrap().sessions.is_empty());
        fs::remove_dir(dir)?;
        Ok(())
    }

    #[tokio::test]
    async fn discovery_requires_approval_and_filters_by_owner() -> Result<()> {
        let state = test_state();
        assert!(attempt(&state, "phone", Request::Discover).await.is_err());
        {
            let mut s = state.lock().unwrap();
            s.trusted.insert("phone".into(), watch::channel(true).0);
            for name in ["phone", "other", "local"] {
                reserve(&mut s, name, &Request::Create(name.into()))?;
            }
        }
        let (mut sender, rx) = tokio::io::duplex(1024);
        write(&mut sender, HELLO, &serde_json::to_vec(&Request::Discover)?).await?;
        let (mut receiver, tx) = tokio::io::duplex(1024);
        let mut input: Reader = Box::new(rx);
        let mut out: Writer = Box::new(tx);
        handle(&state, "phone", "", &mut input, &mut out).await?;
        assert_eq!(read(&mut receiver).await?, (OK, b"phone".to_vec()));
        for session in state.lock().unwrap().sessions.values() {
            session.terminate()?;
        }
        Ok(())
    }

    #[tokio::test]
    async fn list_and_create_reclaim_exits_before_the_cleanup_tick() -> Result<()> {
        let state = test_state();
        let mut s = state.lock().unwrap();
        let create = Request::Create("task".into());
        let live = reserve(&mut s, "local", &Request::Create("live".into()))?.unwrap();
        reserve(&mut s, "local", &create)?.unwrap().terminate()?;
        let list = local(&mut s, &Request::List, "")?;
        assert!(list.contains("session live "));
        assert!(!list.contains("session task "));
        reserve(&mut s, "local", &create)?.unwrap().terminate()?;
        reserve(&mut s, "local", &create)?.unwrap().terminate()?;
        live.terminate()
    }

    #[tokio::test]
    async fn shell_owner_and_single_writer() -> Result<()> {
        let state = test_state();
        let shell = {
            let mut guard = state.lock().unwrap();
            let shell = reserve(&mut guard, "phone", &Request::Create("a".into()))?.unwrap();
            assert!(reserve(&mut guard, "other", &Request::Attach("a".into())).is_err());
            assert!(reserve(&mut guard, "other", &Request::Terminate("a".into())).is_err());
            assert!(reserve(&mut guard, "phone", &Request::Create("a".into())).is_err());
            shell
        };
        let (mut client, server) = tokio::io::duplex(8192);
        let (r, w) = tokio::io::split(server);
        let task = tokio::spawn(async move {
            let mut input: Reader = Box::new(r);
            let mut output: Writer = Box::new(w);
            shell
                .attach("phone", &mut input, &mut output, AttachMode::Legacy)
                .await
        });
        assert_eq!(read(&mut client).await?.0, OK);
        assert_eq!(read(&mut client).await?.0, SNAPSHOT);
        let second = state.lock().unwrap().sessions["a"].clone();
        let (mut receiver, w) = tokio::io::duplex(512);
        let mut stream: Writer = Box::new(w);
        let mut empty: Reader = Box::new(tokio::io::empty());
        second
            .attach("local", &mut empty, &mut stream, AttachMode::Legacy)
            .await?;
        assert_eq!(read(&mut receiver).await?.0, ERROR);
        let (mut detach, r) = tokio::io::duplex(512);
        write(&mut detach, DETACH, &[]).await?;
        let mut next: Reader = Box::new(r);
        let (mut reader, w) = tokio::io::duplex(8192);
        let mut writer: Writer = Box::new(w);
        second
            .attach("phone", &mut next, &mut writer, AttachMode::Legacy)
            .await?;
        assert_eq!(read(&mut reader).await?.0, OK);
        assert_eq!(read(&mut reader).await?.0, SNAPSHOT);
        let taken_over = timeout(Duration::from_secs(1), task)
            .await??
            .expect_err("superseded attach must report takeover");
        assert_eq!(taken_over.to_string(), "Session taken over");
        reserve(
            &mut state.lock().unwrap(),
            "phone",
            &Request::Terminate("a".into()),
        )?;
        assert!(second.ended.load(Ordering::Acquire));
        Ok(())
    }

    #[tokio::test]
    async fn invite_code_cancellation_and_explicit_approval_preserved() -> Result<()> {
        let s = test_state();
        let dir = s.lock().unwrap().dir.clone();
        fs::create_dir(&dir)?;
        let host_key = random_key()?;
        let host_id = transport::identity(&host_key);
        let host_ep = Node::bind(&host_key, true).await?;
        let ticket = host_ep.loopback_ticket()?;
        let device = "b".repeat(64);

        // Remote peers must not invoke InviteCode.
        assert!(attempt(&s, &device, Request::InviteCode).await.is_err());

        // Issuing InviteCode installs invite + active rendezvous.
        let out = pair_code::start_invite_code(&s, &ticket, true).await?;
        let (code, got_host) = out.split_once('\n').context("missing host id")?;
        assert_eq!(got_host, host_id);
        assert_eq!(ghost_link::pair_code::normalize(code)?, code);
        let first_token = s.lock().unwrap().invite.as_ref().unwrap().0.clone();
        assert!(s.lock().unwrap().rendezvous.is_some());

        // Issuing Invite replaces InviteCode and cancels the prior rendezvous.
        let replaced_inv = local(&mut s.lock().unwrap(), &Request::Invite, &ticket)?;
        assert!(replaced_inv.starts_with(&format!("ghost1.{ticket}.")));
        assert!(s.lock().unwrap().rendezvous.is_none());
        assert!(
            attempt(&s, &device, Request::Pair(first_token))
                .await
                .is_err()
        );

        // Re-issuing InviteCode, then consuming via Request::Pair requires explicit Approve.
        let _ = pair_code::start_invite_code(&s, &ticket, true).await?;
        let code_token = s.lock().unwrap().invite.as_ref().unwrap().0.clone();
        assert!(s.lock().unwrap().rendezvous.is_some());
        let mut pair_fut = Box::pin(attempt(&s, &device, Request::Pair(code_token)));
        wait_for_approval(&s, &device, pair_fut.as_mut()).await;
        assert!(s.lock().unwrap().rendezvous.is_none());
        attempt(&s, "local", Request::Approve(device.clone())).await?;
        pair_fut.await?;

        host_ep.close().await;
        fs::remove_dir_all(&dir)?;
        Ok(())
    }

    fn b64url_decode(s: &str) -> Vec<u8> {
        const TABLE: &[u8; 64] =
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        let mut out = Vec::new();
        let mut buf = 0u32;
        let mut bits = 0u8;
        for b in s.bytes() {
            let val = TABLE.iter().position(|&c| c == b).unwrap() as u32;
            buf = (buf << 6) | val;
            bits += 6;
            if bits >= 8 {
                bits -= 8;
                out.push((buf >> bits) as u8);
            }
        }
        out
    }

    fn b64url_encode(data: &[u8]) -> String {
        const TABLE: &[u8; 64] =
            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        let mut out = String::new();
        let mut i = 0;
        while i < data.len() {
            let b0 = data[i] as u32;
            let b1 = if i + 1 < data.len() {
                data[i + 1] as u32
            } else {
                0
            };
            let b2 = if i + 2 < data.len() {
                data[i + 2] as u32
            } else {
                0
            };
            let triple = (b0 << 16) | (b1 << 8) | b2;
            out.push(TABLE[((triple >> 18) & 0x3f) as usize] as char);
            out.push(TABLE[((triple >> 12) & 0x3f) as usize] as char);
            if i + 1 < data.len() {
                out.push(TABLE[((triple >> 6) & 0x3f) as usize] as char);
            }
            if i + 2 < data.len() {
                out.push(TABLE[(triple & 0x3f) as usize] as char);
            }
            i += 3;
        }
        out
    }

    fn ticket_with_port(ticket: &str, new_port: u16) -> (String, u16) {
        let mut json: serde_json::Value =
            serde_json::from_slice(&b64url_decode(ticket)).expect("valid ticket json");
        let addrs = json["addrs"].as_array_mut().expect("addrs array");
        let ip_str = addrs[0]["Ip"].as_str().expect("ip addr").to_owned();
        let orig_port: u16 = ip_str.rsplit_once(':').unwrap().1.parse().unwrap();
        addrs[0]["Ip"] = serde_json::Value::String(format!("127.0.0.1:{new_port}"));
        (
            b64url_encode(&serde_json::to_vec(&json).unwrap()),
            orig_port,
        )
    }

    /// Forward only the first QUIC Initial datagram from a client to `host_port`,
    /// then blackhole all subsequent packets so the host's `Incoming` stalls in TLS/QUIC handshake.
    async fn stall_handshake(host_ticket: &str) -> Result<(Node, tokio::net::UdpSocket)> {
        let proxy = tokio::net::UdpSocket::bind("127.0.0.1:0").await?;
        let proxy_port = proxy.local_addr()?.port();
        let (proxy_ticket, host_port) = ticket_with_port(host_ticket, proxy_port);
        let client_key = random_key()?;
        let client = Node::bind(&client_key, true).await?;

        let mut buf = [0u8; 4096];
        let (n, _) = tokio::select! {
            result = client.connect(&proxy_ticket, ghost_link::transport::Protocol::Terminal) => anyhow::bail!(
                "dial ended before sending a QUIC Initial: {:?}", result.err()
            ),
            datagram = proxy.recv_from(&mut buf) => datagram?,
        };
        proxy.send_to(&buf[..n], ("127.0.0.1", host_port)).await?;
        // Keep the socket bound for the stall. No task can forward the server's reply.
        Ok((client, proxy))
    }

    #[tokio::test]
    async fn concurrent_accept_not_blocked_by_stalled_handshake_and_bounds_saturation() -> Result<()>
    {
        let host_key = random_key()?;
        let host = Node::bind(&host_key, true).await?;
        let ticket = host.loopback_ticket()?;

        let healthy_key = random_key()?;
        let healthy_id = transport::identity(&healthy_key);
        let healthy_client = Node::bind(&healthy_key, true).await?;

        let state = test_state();
        state
            .lock()
            .unwrap()
            .trusted
            .insert(healthy_id, watch::channel(true).0);

        let handshakes = Arc::new(Semaphore::new(2));
        let cap = Arc::new(Semaphore::new(8));
        let previews = Arc::new(Semaphore::new(2));
        let (admitted, mut admissions) = tokio::sync::mpsc::unbounded_channel();
        let handshake_timeout = Duration::from_millis(1200);

        let host_loop = host.clone();
        let state_loop = state.clone();
        let hs_loop = handshakes.clone();
        let cap_loop = cap.clone();
        let prev_loop = previews.clone();
        let server = tokio::spawn(async move {
            while let Some(incoming) = host_loop.accept_incoming().await {
                let accepted = spawn_incoming(
                    incoming,
                    state_loop.clone(),
                    hs_loop.clone(),
                    cap_loop.clone(),
                    prev_loop.clone(),
                    handshake_timeout,
                );
                if admitted.send(accepted).is_err() {
                    break;
                }
            }
        });

        // The server reports the result of each admission before accepting another.
        let _first = timeout(Duration::from_secs(2), stall_handshake(&ticket)).await??;
        assert_eq!(
            timeout(Duration::from_secs(2), admissions.recv()).await?,
            Some(true)
        );
        assert_eq!(handshakes.available_permits(), 1);

        // The healthy request must finish within half the handshake deadline, while
        // the stalled request still occupies its slot.
        let sessions = timeout(handshake_timeout / 2, healthy_client.discover(&ticket))
            .await
            .expect("healthy client was head-of-line blocked by stalled handshake")?;
        assert!(sessions.is_empty());
        assert!(admissions.try_recv()?);
        assert_eq!(handshakes.available_permits(), 1);

        let _second = timeout(Duration::from_secs(2), stall_handshake(&ticket)).await??;
        assert_eq!(
            timeout(Duration::from_secs(2), admissions.recv()).await?,
            Some(true)
        );
        assert_eq!(handshakes.available_permits(), 0);

        let _excess = timeout(Duration::from_secs(2), stall_handshake(&ticket)).await??;
        assert_eq!(
            timeout(Duration::from_secs(2), admissions.recv()).await?,
            Some(false)
        );

        // Acquiring both slots waits for both timeout paths to release their permits.
        let recovered = timeout(Duration::from_secs(3), handshakes.acquire_many(2))
            .await
            .expect("handshake permits did not recover after timeout")?;
        drop(recovered);

        let sessions = timeout(Duration::from_secs(2), healthy_client.discover(&ticket)).await??;
        assert!(sessions.is_empty());

        healthy_client.close().await;
        host.close().await;
        let _ = timeout(Duration::from_secs(2), server).await;
        Ok(())
    }

    #[tokio::test]
    async fn offer_notify_and_watch_offers_enforce_local_and_trust_boundaries() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let devices = root.join("devices");
        fs::create_dir_all(&devices)?;
        let device = "c".repeat(64);
        fs::write(devices.join(&device), b"approved")?;
        let state = Arc::new(Mutex::new(Access {
            home: root.clone(),
            dir: devices,
            next_grant_id: 0,
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
            trusted: HashMap::from([(device.clone(), watch::channel(true).0)]),
            previews: Default::default(),
            sessions: HashMap::new(),
            inbox_hashes: HashMap::new(),
            offer_signals: HashMap::new(),
            offer_watchers: HashMap::new(),
            next_watcher_id: 0,
        }));

        // Remote peer cannot send OfferNotify.
        let err = attempt(&state, &device, Request::OfferNotify(device.clone()))
            .await
            .unwrap_err();
        assert_eq!(err.to_string(), "Local control only");

        // Local OfferNotify rejects unknown/untrusted peer.
        let err = attempt(&state, "local", Request::OfferNotify("d".repeat(64)))
            .await
            .unwrap_err();
        assert_eq!(err.to_string(), "Unknown peer");

        // Start WatchOffers via handle().
        let (client, server) = tokio::io::duplex(8192);
        let (mut cr, mut cw) = tokio::io::split(client);
        let (sr, sw) = tokio::io::split(server);
        let state_task = state.clone();
        let peer_task = device.clone();
        let watch_task = tokio::spawn(async move {
            let mut input: Reader = Box::new(sr);
            let mut out: Writer = Box::new(sw);
            handle(&state_task, &peer_task, "", &mut input, &mut out).await
        });

        write(&mut cw, HELLO, &serde_json::to_vec(&Request::WatchOffers)?).await?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Vec::new())
        );

        // Stage offer.json and trigger OfferNotify over local handle().
        let peer_dir = root.join("files").join(&device);
        fs::create_dir_all(&peer_dir)?;
        let outgoing = peer_dir.join("outgoing");
        fs::write(&outgoing, b"payload")?;
        let offer = ghost_link::files::Offer::inspect(&outgoing, "demo.bin".into()).await?;
        fs::write(peer_dir.join("offer.json"), offer.json()?)?;

        attempt(&state, "local", Request::OfferNotify(device.clone())).await?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, offer.json()?.into_bytes())
        );

        // Revoke over local handle() terminates watcher with "Device access revoked"
        // and clears offers.json, offers/, offer.json, and outgoing.
        let staged_tmp = peer_dir.join(".stage-revoke");
        fs::write(&staged_tmp, b"queued")?;
        let queued = ghost_link::files::Offer::inspect(&staged_tmp, "queued.bin".into()).await?;
        {
            ghost_link::offers::Queue::lock(&peer_dir)?.commit(&[
                ghost_link::offers::StagedOffer {
                    offer: queued.clone(),
                    temp: staged_tmp,
                },
            ])?;
        }
        assert!(peer_dir.join("offers.json").exists());
        assert!(peer_dir.join("offers").join(&queued.hash).exists());

        attempt(&state, "local", Request::Revoke(device.clone())).await?;
        let err = timeout(Duration::from_secs(2), watch_task)
            .await??
            .unwrap_err();
        assert_eq!(err.to_string(), "Device access revoked");
        assert!(!peer_dir.join("offers.json").exists());
        assert!(!peer_dir.join("offers").exists());
        assert!(!peer_dir.join("offer.json").exists());
        assert!(!peer_dir.join("outgoing").exists());
        Ok(())
    }

    #[test]
    fn daemon_flags_accept_combinations_and_reject_bad_usage() {
        let parse = |args: &[&str]| {
            parse_daemon_flags(&args.iter().map(ToString::to_string).collect::<Vec<_>>())
        };
        assert_eq!(parse(&[]).unwrap(), DaemonFlags::default());
        assert_eq!(
            parse(&["--emulator"]).unwrap(),
            DaemonFlags {
                emulator: true,
                web: false,
                web_host: None,
            }
        );
        assert_eq!(
            parse(&["--web", "--emulator"]).unwrap(),
            DaemonFlags {
                emulator: true,
                web: true,
                web_host: None,
            }
        );
        assert_eq!(
            parse(&["--emulator", "--web-host", "box.ts.net:8443", "--web"]).unwrap(),
            DaemonFlags {
                emulator: true,
                web: true,
                web_host: Some("box.ts.net:8443".into()),
            }
        );
        assert!(
            parse(&["--unknown"])
                .unwrap_err()
                .to_string()
                .contains("Unknown argument")
        );
        assert!(parse(&["--web", "--web-host"]).is_err());
        assert!(parse(&["--web-host", "box.ts.net"]).is_err());
        assert!(parse(&["--web", "--web-host", "--emulator"]).is_err());
        assert!(parse(&["--web", "--web-host", "a", "--web-host", "b"]).is_err());
    }

    #[test]
    fn invitation_tokens_accept_full_or_bare() {
        assert_eq!(invitation_token("ghost1.ticket.token"), "token");
        assert_eq!(invitation_token("  bare-token  "), "bare-token");
        assert_eq!(invitation_token("ghost1.only-ticket"), "");
        assert_eq!(invitation_token(""), "");
    }

    #[tokio::test]
    async fn invite_code_rejects_live_pending_without_clobbering() -> Result<()> {
        let s = test_state();
        let dir = s.lock().unwrap().dir.clone();
        fs::create_dir(&dir)?;
        let device = "f".repeat(64);
        let token = {
            let mut access = s.lock().unwrap();
            local(&mut access, &Request::Invite, "ticket")?;
            access.invite.as_ref().unwrap().0.clone()
        };
        let rx = s.lock().unwrap().begin_pairing(&device, &token)?;
        let err = attempt(&s, "local", Request::InviteCode)
            .await
            .expect_err("InviteCode must not clobber a live pending pair");
        assert!(
            err.to_string().contains("Pairing already in progress"),
            "unexpected error: {err}"
        );
        assert!(
            s.lock()
                .unwrap()
                .pending
                .as_ref()
                .is_some_and(|pending| pending.peer == device && pending.tx.receiver_count() > 0)
        );
        local(
            &mut s.lock().unwrap(),
            &Request::Approve(device.clone()),
            "",
        )?;
        assert_eq!(
            await_pairing(rx, APPROVAL_TTL).await,
            ApprovalOutcome::Approved
        );
        fs::remove_dir_all(dir)?;
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn framed_pair_timeout_clears_pending_and_unblocks_new_invite() -> Result<()> {
        let s = test_state();
        let dir = s.lock().unwrap().dir.clone();
        fs::create_dir(&dir)?;
        let device = "e".repeat(64);
        let issue = || -> Result<String> {
            let mut access = s.lock().unwrap();
            local(&mut access, &Request::Invite, "ticket")?;
            Ok(access.invite.as_ref().unwrap().0.clone())
        };
        let token = issue()?;
        let mut future = Box::pin(attempt(&s, &device, Request::Pair(token)));
        wait_for_approval(&s, &device, future.as_mut()).await;
        tokio::time::advance(APPROVAL_TTL + Duration::from_secs(1)).await;
        assert!(future.await.is_err());
        assert!(!s.lock().unwrap().pending_is_live());
        // A timed-out pending receiver must not block a fresh invitation.
        assert!(!issue()?.is_empty());
        fs::remove_dir_all(dir)?;
        Ok(())
    }
}
