mod exec;
mod files;
mod images;
mod pair_code;
mod preview;
mod session;
use anyhow::{Context, Result, ensure};
use ghost_link::{transport::Node, *};
use session::{AttachMode, Session};
use std::{
    collections::HashMap,
    fs,
    os::unix::fs::{OpenOptionsExt, PermissionsExt},
    path::PathBuf,
    sync::{Arc, Mutex, atomic::Ordering},
    time::{Duration, Instant},
};
use tokio::{
    net::UnixListener,
    sync::{Semaphore, watch},
    time::timeout,
};

struct Access {
    previews: HashMap<u16, preview::Grant>,
    next_grant_id: u64,
    home: PathBuf,
    dir: PathBuf,
    trusted: HashMap<String, watch::Sender<bool>>,
    invite: Option<(String, Instant)>,
    invite_seq: u64,
    rendezvous: Option<pair_code::RendezvousHandle>,
    pending: Option<(String, Instant, watch::Sender<bool>)>,
    sessions: HashMap<String, Arc<Session>>,
}
type State = Arc<Mutex<Access>>;

impl Access {
    fn prune_ended(&mut self) {
        self.sessions
            .retain(|_, shell| !shell.ended.load(Ordering::Acquire));
    }
}

fn local(state: &mut Access, req: &Request, ticket: &str) -> Result<String> {
    match req {
        Request::Invite => {
            state.rendezvous.take();
            state.invite_seq = state.invite_seq.wrapping_add(1);
            let token = nonce()?;
            state.invite = Some((token.clone(), Instant::now()));
            state.pending = None;
            Ok(format!("ghost1.{ticket}.{token}"))
        }
        Request::Approve(peer) => {
            let (who, start, tx) = state.pending.as_ref().context("No pending pairing")?;
            ensure!(
                who == peer && start.elapsed() < Duration::from_secs(90) && tx.receiver_count() > 0,
                "Request expired or identity mismatch"
            );
            fs::write(state.dir.join(peer), b"approved")?;
            let (_, _, tx) = state.pending.take().unwrap();
            state.trusted.insert(peer.clone(), watch::channel(true).0);
            tx.send(true)?;
            Ok("Approved".into())
        }
        Request::Revoke(peer) => {
            ensure!(state.trusted.contains_key(peer), "Unknown peer");
            let root = state
                .dir
                .parent()
                .context("Invalid home")?
                .join("files")
                .join(peer);
            fs::remove_file(state.dir.join(peer))?;
            state.trusted.remove(peer);
            state.previews.retain(|_, grant| &grant.peer != peer);
            // Re-pairing must not silently re-offer a previously shared file.
            for name in ["offer.json", "outgoing"] {
                if let Err(e) = fs::remove_file(root.join(name))
                    && e.kind() != std::io::ErrorKind::NotFound
                {
                    eprintln!("Could not clear revoked file offer: {e}");
                }
            }
            Ok("Revoked".into())
        }
        Request::Preview { port, peer } => preview::grant(state, *port, peer.as_deref()),
        Request::StopPreview(port) => {
            state
                .previews
                .remove(port)
                .context("No preview on this port")?;
            Ok("Preview stopped".into())
        }
        Request::List => {
            state.prune_ended();
            let mut text = preview::list(state);
            if let Some((peer, at, tx)) = &state.pending
                && tx.receiver_count() > 0
                && at.elapsed() < Duration::from_secs(90)
            {
                text += &format!("pending {peer}\n");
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
        let mut wait = {
            let mut s = state.lock().unwrap();
            let (auth, at) = s.invite.as_ref().context("No active invitation")?;
            ensure!(
                auth == token && at.elapsed() < Duration::from_secs(120),
                "Invalid or expired invitation"
            );
            s.invite = None;
            s.rendezvous.take();
            let (tx, rx) = watch::channel(false);
            s.pending = Some((peer.into(), Instant::now(), tx));
            eprintln!(
                "Compare the device ID before approving. Full shell access as your user.\nghostctl approve {peer}"
            );
            rx
        };
        timeout(Duration::from_secs(90), wait.changed()).await??;
        return write(out, OK, b"paired").await;
    }
    if matches!(req, Request::InviteCode) {
        ensure!(peer == "local", "Local control only");
        let msg = pair_code::start_invite_code(state, ticket, false).await?;
        return write(out, OK, msg.as_bytes()).await;
    }
    if matches!(
        req,
        Request::Preview { .. }
            | Request::StopPreview(_)
            | Request::Invite
            | Request::List
            | Request::Approve(_)
            | Request::Revoke(_)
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
async fn run(state: State, peer: String, ticket: String, mut input: Reader, mut out: Writer) {
    if let Err(error) = handle(&state, &peer, &ticket, &mut input, &mut out).await {
        eprintln!("Session stopped: {error:#}");
        let _ = timeout(
            Duration::from_secs(2),
            write(&mut out, ERROR, error.to_string().as_bytes()),
        )
        .await;
    }
    use tokio::io::AsyncWriteExt;
    let _ = out.shutdown().await;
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
    ensure!(
        args.is_empty() || args == ["--emulator"],
        "Usage: ghostd [upgrade | images | --emulator]"
    );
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
    let emulator = std::env::args().nth(1).as_deref() == Some("--emulator");
    let ep = Node::host(&key, emulator).await?;
    if !emulator {
        ep.online().await;
    }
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
    }));
    let cap = Arc::new(Semaphore::new(48));
    let previews = Arc::new(Semaphore::new(4));
    eprintln!(
        "Host {}. Run ghostctl invite to pair.",
        transport::identity(&key)
    );
    let mut cleanup = tokio::time::interval(Duration::from_secs(15));
    let mut accepting = Box::pin(ep.accept());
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
            result=&mut accepting=>{
                accepting = Box::pin(ep.accept());
                let link=match result {Ok(link)=>link, Err(e)=>{eprintln!("Handshake failed: {e:#}");continue;}};
                let pool = if link.is_preview() { &previews } else { &cap };
                let Ok(permit)=pool.clone().try_acquire_owned() else{link.close();continue};
                let s=state.clone();
                tokio::spawn(async move{
                    let _permit=permit;
                    if link.is_preview() {
                        let _ = preview::serve(&s,&link).await;
                        link.close();
                        return;
                    }
                    if link.is_exec() {
                        let _ = exec::serve(&s,&link).await;
                        link.close();
                        return;
                    }
                    if let Ok(Ok((r,w)))=timeout(Duration::from_secs(8),link.incoming()).await {
                        run(s,link.peer(),String::new(),r,w).await;
                        let _=timeout(Duration::from_secs(2),link.closed()).await;
                    }
                    link.close();
                });
            }
        }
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
                    .is_some_and(|(who, _, tx)| who == device && tx.receiver_count() > 0)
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
        timeout(Duration::from_secs(1), task).await???;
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
}
