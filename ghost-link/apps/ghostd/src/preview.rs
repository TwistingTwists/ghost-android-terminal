//! A preview connection is bound to one approved port for its entire lifetime.
use super::*;
use ghost_link::transport::Link;
use tokio::{
    io::{AsyncReadExt, copy_bidirectional, join},
    net::TcpStream,
    task::JoinSet,
};

pub(super) enum TunnelMode {
    Legacy,
    Auto,
    Fixed(u16),
}

#[derive(Clone, Debug)]
pub(super) enum GrantKind {
    Preview {
        until: Instant,
    },
    Tunnel {
        session: String,
        local: Option<u16>,
        reports: Option<watch::Sender<u16>>,
    },
}

pub(super) struct Grant {
    pub id: u64,
    pub peer: String,
    pub kind: GrantKind,
    stop: watch::Sender<()>,
}

impl Grant {
    pub(super) fn is_active(&self, now: Instant) -> bool {
        match &self.kind {
            GrantKind::Preview { until } => *until > now,
            GrantKind::Tunnel { .. } => true,
        }
    }

    fn remaining_secs(&self, now: Instant) -> u64 {
        match &self.kind {
            GrantKind::Preview { until } => until.saturating_duration_since(now).as_secs(),
            GrantKind::Tunnel { .. } => 1800,
        }
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

struct TunnelGrantGuard<'a> {
    state: &'a State,
    port: u16,
    grant_id: u64,
}

impl Drop for TunnelGrantGuard<'_> {
    fn drop(&mut self) {
        let mut s = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if s.previews
            .get(&self.port)
            .is_some_and(|g| g.id == self.grant_id)
        {
            s.previews.remove(&self.port);
        }
    }
}

impl Access {
    fn next_grant_id(&mut self) -> u64 {
        self.next_grant_id = self.next_grant_id.wrapping_add(1).max(1);
        self.next_grant_id
    }

    pub(super) fn grant_preview(&mut self, port: u16, peer: Option<&str>) -> Result<String> {
        ensure!(port > 0, "Invalid port");
        let peer = match peer {
            Some(id) => {
                ensure!(self.trusted.contains_key(id), "Unknown device");
                id.to_owned()
            }
            None => {
                ensure!(
                    self.trusted.len() == 1,
                    "Specify a trusted device from ghostctl list"
                );
                self.trusted
                    .keys()
                    .next()
                    .context("Unknown device")?
                    .clone()
            }
        };
        let now = Instant::now();
        self.previews.retain(|_, g| g.is_active(now));
        ensure!(
            self.previews.len() < 16 || self.previews.contains_key(&port),
            "Preview limit reached"
        );
        let id = self.next_grant_id();
        self.previews.insert(
            port,
            Grant {
                id,
                peer: peer.clone(),
                kind: GrantKind::Preview {
                    until: now + Duration::from_secs(1800),
                },
                stop: watch::channel(()).0,
            },
        );
        Ok(format!(
            "Allowed 127.0.0.1:{port} for {peer} for 30 minutes. Stop with ghostctl stop-preview {port}"
        ))
    }

    pub(super) fn list_previews(&mut self) -> String {
        let now = Instant::now();
        self.previews.retain(|_, g| g.is_active(now));
        self.previews
            .iter()
            .map(|(port, g)| match &g.kind {
                GrantKind::Preview { .. } => {
                    format!("preview {port} {} {}s\n", g.peer, g.remaining_secs(now))
                }
                GrantKind::Tunnel { session, local, .. } => {
                    let suffix = local.map_or_else(String::new, |p| format!(" local={p}"));
                    format!("tunnel {port} {} session={session}{suffix}\n", g.peer)
                }
            })
            .collect()
    }
}

struct Approval {
    until: Option<Instant>,
    stop: watch::Receiver<()>,
    local: Option<u16>,
    reports: Option<watch::Sender<u16>>,
}

fn authorize(s: &Access, peer: &str, port: u16) -> Result<Approval> {
    ensure!(s.trusted.contains_key(peer), "Device not authorized");
    let now = Instant::now();
    let g = s
        .previews
        .get(&port)
        .filter(|g| g.peer == peer && g.is_active(now))
        .with_context(|| format!("On the host run ghostctl preview {port} {peer}"))?;
    let (until, local, reports) = match &g.kind {
        GrantKind::Preview { until } => (Some(*until), None, None),
        GrantKind::Tunnel { local, reports, .. } => (None, *local, reports.clone()),
    };
    Ok(Approval {
        until,
        stop: g.stop.subscribe(),
        local,
        reports,
    })
}

async fn connect(port: u16) -> Result<TcpStream> {
    Ok(timeout(
        Duration::from_secs(4),
        TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, port)),
    )
    .await??)
}

// Legacy clients send only the remote port. A zero prefix opts into the
// phone bind handshake. No data streams are accepted before the final OK.
async fn handshake(
    port: u16,
    phone: bool,
    approval: &Approval,
    input: &mut Reader,
    output: &mut Writer,
) -> Result<()> {
    ensure!(
        phone || approval.local.is_none(),
        "A fixed phone port requires an updated Ghost Android app"
    );
    drop(
        connect(port)
            .await
            .context("No IPv4 localhost server on this port")?,
    );
    let now = Instant::now();
    ensure!(
        approval.stop.has_changed().is_ok() && approval.until.is_none_or(|u| u > now),
        "Grant expired"
    );
    let seconds = approval.until.map_or(if phone { 0 } else { 1800 }, |u| {
        u.saturating_duration_since(now).as_secs().max(1)
    });
    if !phone {
        return write(output, OK, seconds.to_string().as_bytes()).await;
    }
    let local = approval.local.unwrap_or(0);
    write(output, OK, format!("{seconds} {local}").as_bytes()).await?;
    let bound = input.read_u16().await?;
    ensure!(
        approval.stop.has_changed().is_ok() && approval.until.is_none_or(|u| u > Instant::now()),
        "Grant expired"
    );
    if bound < 1024 || (local != 0 && local != bound) {
        if let Some(reports) = &approval.reports {
            let _ = reports.send(0);
        }
        anyhow::bail!("Phone could not bind the requested port");
    }
    write(output, OK, b"").await?;
    if let Some(reports) = &approval.reports {
        let _ = reports.send(bound);
    }
    Ok(())
}

async fn reject(link: &Link, output: &mut Writer, error: anyhow::Error) -> Result<()> {
    write(output, ERROR, error.to_string().as_bytes()).await?;
    let _ = timeout(Duration::from_secs(2), link.closed()).await;
    Ok(())
}

pub(super) async fn serve(state: &State, link: &Link) -> Result<()> {
    let (port, phone, mut input, mut output) = timeout(Duration::from_secs(8), async {
        let (mut r, w) = link.incoming().await?;
        let first = r.read_u16().await?;
        let port = if first == 0 {
            r.read_u16().await?
        } else {
            first
        };
        Ok::<_, anyhow::Error>((port, first == 0, r, w))
    })
    .await??;
    let auth = authorize(&state.lock().unwrap(), &link.peer(), port);
    let approval = match auth {
        Ok(grant) => grant,
        Err(error) => return reject(link, &mut output, error).await,
    };
    let mut stop = approval.stop.clone();
    let mut tasks = JoinSet::new();
    let expiry = async {
        match approval.until {
            Some(u) => tokio::time::sleep_until(u.into()).await,
            None => std::future::pending::<()>().await,
        }
    };
    tokio::pin!(expiry);
    let start = tokio::select! {
        biased;
        _ = stop.changed() => return Ok(()),
        _ = &mut expiry => return Ok(()),
        result = timeout(Duration::from_secs(12), handshake(port, phone, &approval, &mut input, &mut output)) => result?,
    };
    if let Err(error) = start {
        return tokio::select! {
            _ = stop.changed() => Ok(()),
            _ = &mut expiry => Ok(()),
            result = reject(link, &mut output, error) => result,
        };
    }
    loop {
        tokio::select! {
            biased;
            _=stop.changed()=>break,
            _=&mut expiry=>break,
            _=input.read_u8()=>break,
            Some(_)=tasks.join_next(),if !tasks.is_empty()=>{},
            pair=link.incoming(),if tasks.len()<32=>{
                let (r,w)=pair?;
                tasks.spawn(forward(port,r,w));
            }
        }
    }
    tasks.shutdown().await;
    Ok(())
}

/// Register and hold a session-scoped tunnel grant until control EOF, stop, revoke, or shell exit.
///
/// ```text
/// Opening ──► Active(grant_id, stop) ──► Closing ──► Closed
///    │                  │                    │
///    │ invalid/conflict │ control EOF / stop │ drop guard removes only grant_id
///    ▼                  │ revoke / shell end │ (drops `stop`, closing active forwards)
///  Closed               └────────────────────┘
/// ```
pub(super) async fn serve_tunnel(
    state: &State,
    session: String,
    generation: String,
    port: u16,
    mode: TunnelMode,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    let local = match mode {
        TunnelMode::Fixed(p) => {
            ensure!(p >= 1024, "Invalid phone port");
            Some(p)
        }
        _ => None,
    };
    let (reports, mut report_rx) = watch::channel(0u16);
    let (grant_id, owner, mut stop_rx, mut revoke, mut ended_rx) = {
        let mut s = state.lock().unwrap();
        ensure!(port > 0, "Invalid port");
        ensure!(valid_id(&session), "Invalid session ID");
        let shell = s
            .sessions
            .get(&session)
            .context("Session unavailable")?
            .clone();
        ensure!(
            !generation.is_empty()
                && constant_time_eq(shell.generation.as_bytes(), generation.as_bytes()),
            "Session generation mismatch"
        );
        ensure!(!shell.ended.load(Ordering::Acquire), "Session ended");
        ensure!(
            shell.owner != "local",
            "Run ghost tunnel inside a remote Ghost Link shell"
        );
        let revoke = s
            .trusted
            .get(&shell.owner)
            .context("Device not authorized")?
            .subscribe();
        let now = Instant::now();
        s.previews.retain(|_, g| g.is_active(now));
        ensure!(
            !s.previews.contains_key(&port),
            "Port {port} already has an active preview or tunnel"
        );
        ensure!(s.previews.len() < 16, "Preview limit reached");
        let ended_rx = shell.subscribe_ended();
        ensure!(!*ended_rx.borrow(), "Session ended");
        let grant_id = s.next_grant_id();
        let (stop_tx, stop_rx) = watch::channel(());
        let owner = shell.owner.clone();
        s.previews.insert(
            port,
            Grant {
                id: grant_id,
                peer: owner.clone(),
                kind: GrantKind::Tunnel {
                    session: session.clone(),
                    local,
                    reports: (!matches!(mode, TunnelMode::Legacy)).then_some(reports),
                },
                stop: stop_tx,
            },
        );
        (grant_id, owner, stop_rx, revoke, ended_rx)
    };
    let guard = TunnelGrantGuard {
        state,
        port,
        grant_id,
    };
    let owner_short: String = owner.chars().take(12).collect();
    write(
        out,
        OK,
        format!("Tunneling 127.0.0.1:{port} for {owner_short}").as_bytes(),
    )
    .await?;
    let publish = async {
        while report_rx.changed().await.is_ok() {
            let port = *report_rx.borrow_and_update();
            write(out, OK, port.to_string().as_bytes()).await?;
        }
        Ok::<_, anyhow::Error>(())
    };
    tokio::select! {
        biased;
        _ = input.read_u8() => {}
        _ = stop_rx.changed() => {}
        _ = revoke.changed() => {}
        _ = ended_rx.wait_for(|&ended| ended) => {}
        _ = publish, if !matches!(mode, TunnelMode::Legacy) => {}
    }
    drop(guard);
    Ok(())
}

async fn forward(port: u16, mut r: Reader, mut w: Writer) -> Result<()> {
    ensure!(
        timeout(Duration::from_secs(5), r.read_u8()).await?? == 1,
        "Invalid stream"
    );
    let mut tcp = match connect(port).await {
        Ok(s) => s,
        Err(_) => return write(&mut w, ERROR, b"Port unavailable").await,
    };
    write(&mut w, OK, b"").await?;
    copy_bidirectional(&mut join(r, w), &mut tcp).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ghost_link::forward::ForwardSession;
    use tokio::{
        io::{AsyncWriteExt, duplex, split},
        net::TcpListener,
    };

    fn test_access() -> Access {
        Access {
            home: PathBuf::new(),
            dir: PathBuf::new(),
            next_grant_id: 0,
            trusted: HashMap::new(),
            previews: HashMap::new(),
            sessions: HashMap::new(),
            inbox_hashes: HashMap::new(),
            offer_signals: HashMap::new(),
            offer_watchers: HashMap::new(),
            next_watcher_id: 0,
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
        }
    }

    async fn spawn_tunnel_via_run(
        state: State,
        session: &str,
        generation: &str,
        port: u16,
    ) -> Result<(Reader, Writer, tokio::task::JoinHandle<()>)> {
        start_control(
            state,
            Request::Tunnel {
                reports: false,
                session: session.to_owned(),
                generation: generation.to_owned(),
                port,
            },
        )
        .await
    }

    async fn start_control(
        state: State,
        req: Request,
    ) -> Result<(Reader, Writer, tokio::task::JoinHandle<()>)> {
        let generation = match &req {
            Request::Tunnel { generation, .. } | Request::PhoneTunnel { generation, .. } => {
                generation.as_str()
            }
            _ => unreachable!(),
        };
        let (client, server) = duplex(4096);
        let (cr, cw) = split(client);
        let (sr, sw) = split(server);
        let mut cr: Reader = Box::new(cr);
        let mut cw: Writer = Box::new(cw);
        let sr: Reader = Box::new(sr);
        let sw: Writer = Box::new(sw);
        let task = tokio::spawn(run(state, "local".into(), String::new(), sr, sw));
        request(&mut cw, &req).await?;
        let ack = response(&mut cr).await?;
        assert!(!ack.contains(generation));
        Ok((cr, cw, task))
    }

    async fn assert_clean_eof(mut r: Reader, task: tokio::task::JoinHandle<()>) -> Result<()> {
        let mut buf = [0u8; 64];
        let n = timeout(Duration::from_secs(2), r.read(&mut buf)).await??;
        assert_eq!(n, 0, "unexpected trailing frame after tunnel closed");
        timeout(Duration::from_secs(2), task).await??;
        Ok(())
    }

    #[tokio::test]
    async fn phone_tunnel_bind_reports_compatibility_and_stop_during_handshake() -> Result<()> {
        let server = TcpListener::bind("127.0.0.1:0").await?;
        let port = server.local_addr()?.port();
        let phone = Node::bind(&[25; 32], true).await?;
        let mac = Node::bind(&[26; 32], true).await?;
        let peer = transport::identity(&[25; 32]);
        let mut s = test_access();
        s.trusted.insert(peer.clone(), watch::channel(true).0);
        let shell = reserve(&mut s, &peer, &Request::Create("work".into()))?.unwrap();
        let state = Arc::new(Mutex::new(s));
        let ticket = mac.loopback_ticket()?;
        let attempt = |v2: bool| {
            let serving = state.clone();
            let mac = mac.clone();
            let phone = phone.clone();
            let ticket = ticket.clone();
            async move {
                let worker = tokio::spawn(async move {
                    let link = mac.accept().await?;
                    let result = serve(&serving, &link).await;
                    link.close();
                    result
                });
                let link = phone
                    .connect(&ticket, ghost_link::transport::Protocol::Forward)
                    .await?;
                let (r, mut w) = link.outgoing().await?;
                if v2 {
                    w.write_u16(0).await?;
                }
                w.write_u16(port).await?;
                Ok::<_, anyhow::Error>((link, r, w, worker))
            }
        };
        timeout(Duration::from_secs(15), async {
            let fixed = |local| Request::PhoneTunnel {
                session: "work".into(),
                generation: shell.generation.clone(),
                port,
                local,
            };
            assert!(start_control(state.clone(), fixed(1023)).await.is_err());
            let (mut ctrl, _write, task) = start_control(state.clone(), fixed(9001)).await?;

            // An old app or desktop client cannot downgrade a fixed port.
            let (link, mut r, _w, worker) = attempt(false).await?;
            assert!(
                response(&mut r)
                    .await
                    .unwrap_err()
                    .to_string()
                    .contains("updated")
            );
            link.close();
            worker.await??;

            // A failed bind keeps the grant available for a retry, but no stream is forwarded.
            for bound in [0, 9002, 9001] {
                let (link, mut r, mut w, worker) = attempt(true).await?;
                assert_eq!(response(&mut r).await?, "0 9001");
                w.write_u16(bound).await?;
                if bound == 9001 {
                    assert_eq!(response(&mut r).await?, "");
                    assert_eq!(response(&mut ctrl).await?, "9001");
                } else {
                    assert!(response(&mut r).await.is_err());
                    assert_eq!(response(&mut ctrl).await?, "0");
                }
                link.close();
                worker.await??;
            }
            let (_link, mut r, _w, worker) = attempt(true).await?;
            assert_eq!(response(&mut r).await?, "0 9001");
            local(&mut state.lock().unwrap(), &Request::StopPreview(port), "")?;
            worker.await??;
            assert!(response(&mut r).await.is_err());
            assert_clean_eof(ctrl, task).await?;

            for reports in [false, true] {
                let (mut ctrl, mut write, task) = start_control(
                    state.clone(),
                    Request::Tunnel {
                        session: "work".into(),
                        generation: shell.generation.clone(),
                        port,
                        reports,
                    },
                )
                .await?;
                let (link, mut r, mut w, worker) = attempt(true).await?;
                assert_eq!(response(&mut r).await?, "0 0");
                w.write_u16(45678).await?;
                assert_eq!(response(&mut r).await?, "");
                if reports {
                    assert_eq!(response(&mut ctrl).await?, "45678");
                }
                write.shutdown().await?;
                assert_clean_eof(ctrl, task).await?;
                worker.await??;
                link.close();
            }
            Ok::<_, anyhow::Error>(())
        })
        .await??;
        shell.terminate()?;
        Ok(())
    }

    #[test]
    fn legacy_tunnel_request_has_no_reports() -> Result<()> {
        let old = r#"{"Tunnel":{"session":"work","generation":"secret","port":1234}}"#;
        assert!(matches!(
            serde_json::from_str::<Request>(old)?,
            Request::Tunnel { reports: false, .. }
        ));
        Ok(())
    }

    #[tokio::test]
    async fn port_bound_to_one_device_until_stop() -> Result<()> {
        let mut s = test_access();
        let server = TcpListener::bind("127.0.0.1:0").await?;
        let port = server.local_addr()?.port();
        let phone = Node::bind(&[1; 32], true).await?;
        let mac = Node::bind(&[2; 32], true).await?;
        let peer = transport::identity(&[1; 32]);
        s.trusted.insert(peer.clone(), watch::channel(true).0);
        s.grant_preview(port, None)?;
        s.trusted.insert("other".into(), watch::channel(true).0);
        assert!(s.grant_preview(port, None).is_err());
        assert!(authorize(&s, "other", port).is_err());
        assert!(authorize(&s, &peer, port - 1).is_err());
        let state = Arc::new(Mutex::new(s));
        let serving = state.clone();
        let ticket = mac.loopback_ticket()?;
        let worker = tokio::spawn(async move {
            let link = mac.accept().await?;
            ensure!(link.protocol() == ghost_link::transport::Protocol::Forward);
            serve(&serving, &link).await
        });
        timeout(Duration::from_secs(10), async {
            let link = phone
                .connect(&ticket, ghost_link::transport::Protocol::Forward)
                .await?;
            let (mut r, mut w) = link.outgoing().await?;
            w.write_u16(port).await?;
            response(&mut r).await?;
            drop(server.accept().await?);
            let mut streams = Vec::new();
            for n in 0..2 {
                let (mut rx, mut tx) = link.outgoing().await?;
                tx.write_u8(1).await?;
                response(&mut rx).await?;
                let (mut tcp, _) = server.accept().await?;
                tcp.write_u8(n).await?;
                assert_eq!(rx.read_u8().await?, n);
                tx.write_u8(n + 10).await?;
                assert_eq!(tcp.read_u8().await?, n + 10);
                streams.push((tcp, rx, tx));
            }
            local(&mut state.lock().unwrap(), &Request::StopPreview(port), "")?;
            worker.await??;
            for (mut tcp, _, _) in streams {
                assert!(tcp.read_u8().await.is_err());
            }
            Ok::<_, anyhow::Error>(())
        })
        .await??;
        Ok(())
    }

    #[tokio::test]
    async fn tunnel_rejects_wrong_generation_local_shell_remote_caller_and_collision() -> Result<()>
    {
        let mut s = test_access();
        let peer = transport::identity(&[1; 32]);
        s.trusted.insert(peer.clone(), watch::channel(true).0);
        let remote = reserve(&mut s, &peer, &Request::Create("work".into()))?.unwrap();
        let local_shell = reserve(&mut s, "local", &Request::Create("local-sh".into()))?.unwrap();
        s.grant_preview(6078, Some(&peer))?;
        let state = Arc::new(Mutex::new(s));

        // Remote peer cannot open a local control tunnel.
        let (mut tx, rx) = duplex(1024);
        write(
            &mut tx,
            HELLO,
            &serde_json::to_vec(&Request::Tunnel {
                reports: false,
                session: "work".into(),
                generation: remote.generation.clone(),
                port: 6079,
            })?,
        )
        .await?;
        let mut r: Reader = Box::new(rx);
        let mut w: Writer = Box::new(tokio::io::sink());
        assert!(handle(&state, &peer, "", &mut r, &mut w).await.is_err());

        // Wrong generation is rejected and never echoed.
        let wrong = "wrong-generation-secret";
        let mut empty: Reader = Box::new(tokio::io::empty());
        let mut sink: Writer = Box::new(tokio::io::sink());
        let err = serve_tunnel(
            &state,
            "work".into(),
            wrong.into(),
            6079,
            TunnelMode::Legacy,
            &mut empty,
            &mut sink,
        )
        .await
        .unwrap_err();
        assert!(!err.to_string().contains(wrong));
        assert!(!err.to_string().contains(&remote.generation));

        // Local-owned shell is rejected.
        let err = serve_tunnel(
            &state,
            "local-sh".into(),
            local_shell.generation.clone(),
            6079,
            TunnelMode::Legacy,
            &mut empty,
            &mut sink,
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("remote Ghost Link shell"));

        // Port collision is rejected without clobbering existing preview.
        let err = serve_tunnel(
            &state,
            "work".into(),
            remote.generation.clone(),
            6078,
            TunnelMode::Legacy,
            &mut empty,
            &mut sink,
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("already has an active"));
        assert!(matches!(
            state.lock().unwrap().previews.get(&6078).map(|g| &g.kind),
            Some(GrantKind::Preview { .. })
        ));

        remote.terminate()?;
        local_shell.terminate()?;
        Ok(())
    }

    #[tokio::test]
    async fn tunnel_forward_lifecycle_and_non_clobbering_cleanup() -> Result<()> {
        let server = TcpListener::bind("127.0.0.1:0").await?;
        let port = server.local_addr()?.port();
        let echo_task = tokio::spawn(async move {
            while let Ok((mut tcp, _)) = server.accept().await {
                tokio::spawn(async move {
                    let _ = tcp.write_all(b"BANNER\n").await;
                    let mut buf = [0u8; 256];
                    while let Ok(n) = tcp.read(&mut buf).await {
                        if n == 0 || tcp.write_all(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                });
            }
        });

        let mac = Node::bind(&[10; 32], true).await?;
        let owner_node = Node::bind(&[11; 32], true).await?;
        let other_node = Node::bind(&[12; 32], true).await?;
        let owner_id = transport::identity(&[11; 32]);
        let other_id = transport::identity(&[12; 32]);
        let ticket = mac.loopback_ticket()?;

        let tmp = tempfile::tempdir()?;
        let devices = tmp.path().join("devices");
        fs::create_dir(&devices)?;
        fs::write(devices.join(&owner_id), b"approved")?;
        fs::write(devices.join(&other_id), b"approved")?;

        let mut s = test_access();
        s.home = tmp.path().to_path_buf();
        s.dir = devices;
        s.trusted.insert(owner_id.clone(), watch::channel(true).0);
        s.trusted.insert(other_id.clone(), watch::channel(true).0);
        let state = Arc::new(Mutex::new(s));

        // 1. Tunnel grant allows ForwardSession for owning peer, rejects other peer, and closes on control EOF.
        let shell1 = reserve(
            &mut state.lock().unwrap(),
            &owner_id,
            &Request::Create("s1".into()),
        )?
        .unwrap();
        let (ctrl_r, mut ctrl_w, tunnel_task) =
            spawn_tunnel_via_run(state.clone(), "s1", &shell1.generation, port).await?;
        assert!(
            state
                .lock()
                .unwrap()
                .list_previews()
                .contains(&format!("tunnel {port} {owner_id} session=s1\n"))
        );

        // Other peer rejected.
        let reject_serving = state.clone();
        let reject_accept = tokio::spawn({
            let mac = mac.clone();
            async move {
                let link = mac.accept().await?;
                serve(&reject_serving, &link).await?;
                link.close();
                Ok::<_, anyhow::Error>(())
            }
        });
        let other_link = other_node
            .connect(&ticket, ghost_link::transport::Protocol::Forward)
            .await?;
        assert!(ForwardSession::open(other_link, port).await.is_err());
        reject_accept.await??;

        // Owning peer relays TCP traffic through ghost/forward/1.
        let fwd_serving = state.clone();
        let fwd_accept = tokio::spawn({
            let mac = mac.clone();
            async move {
                let link = mac.accept().await?;
                serve(&fwd_serving, &link).await?;
                link.close();
                Ok::<_, anyhow::Error>(())
            }
        });
        let owner_link = owner_node
            .connect(&ticket, ghost_link::transport::Protocol::Forward)
            .await?;
        let fwd_sess = ForwardSession::open(owner_link, port).await?;
        assert_eq!(fwd_sess.ttl_secs(), 1800);
        let active = fwd_sess.bind_loopback(0).await?;
        let local_addr = active.local_addr()?;
        let (_cancel_tx, cancel_rx) = watch::channel(false);
        let active_task = tokio::spawn(active.serve(cancel_rx));

        let mut tcp = tokio::net::TcpStream::connect(local_addr).await?;
        let mut banner = [0u8; 7];
        tcp.read_exact(&mut banner).await?;
        assert_eq!(&banner, b"BANNER\n");
        tcp.write_all(b"ping").await?;
        let mut echoed = [0u8; 4];
        tcp.read_exact(&mut echoed).await?;
        assert_eq!(&echoed, b"ping");

        // Close tunnel control stream -> active stream and listener tear down cleanly, grant removed.
        ctrl_w.shutdown().await?;
        drop(ctrl_w);
        assert_clean_eof(ctrl_r, tunnel_task).await?;
        timeout(Duration::from_secs(2), active_task).await???;
        timeout(Duration::from_secs(2), fwd_accept).await???;
        let mut eof_buf = [0u8; 1];
        assert_eq!(
            timeout(Duration::from_secs(2), tcp.read(&mut eof_buf)).await??,
            0
        );
        assert!(!state.lock().unwrap().previews.contains_key(&port));

        // 2. Request::StopPreview closes active forward and tunnel cleanly.
        let (ctrl_r, _ctrl_w, tunnel_task) =
            spawn_tunnel_via_run(state.clone(), "s1", &shell1.generation, port).await?;
        let fwd_serving = state.clone();
        let fwd_accept = tokio::spawn({
            let mac = mac.clone();
            async move {
                let link = mac.accept().await?;
                serve(&fwd_serving, &link).await?;
                link.close();
                Ok::<_, anyhow::Error>(())
            }
        });
        let owner_link = owner_node
            .connect(&ticket, ghost_link::transport::Protocol::Forward)
            .await?;
        let active = ForwardSession::open(owner_link, port)
            .await?
            .bind_loopback(0)
            .await?;
        let local_addr = active.local_addr()?;
        let (_cancel_tx, cancel_rx) = watch::channel(false);
        let active_task = tokio::spawn(active.serve(cancel_rx));
        let mut tcp = tokio::net::TcpStream::connect(local_addr).await?;
        tcp.read_exact(&mut banner).await?;

        local(&mut state.lock().unwrap(), &Request::StopPreview(port), "")?;
        assert_clean_eof(ctrl_r, tunnel_task).await?;
        timeout(Duration::from_secs(2), active_task).await???;
        timeout(Duration::from_secs(2), fwd_accept).await???;
        assert_eq!(
            timeout(Duration::from_secs(2), tcp.read(&mut eof_buf)).await??,
            0
        );

        // 3. shell.terminate() closes active forward and tunnel cleanly.
        let (ctrl_r, _ctrl_w, tunnel_task) =
            spawn_tunnel_via_run(state.clone(), "s1", &shell1.generation, port).await?;
        let fwd_serving = state.clone();
        let fwd_accept = tokio::spawn({
            let mac = mac.clone();
            async move {
                let link = mac.accept().await?;
                serve(&fwd_serving, &link).await?;
                link.close();
                Ok::<_, anyhow::Error>(())
            }
        });
        let owner_link = owner_node
            .connect(&ticket, ghost_link::transport::Protocol::Forward)
            .await?;
        let active = ForwardSession::open(owner_link, port)
            .await?
            .bind_loopback(0)
            .await?;
        let local_addr = active.local_addr()?;
        let (_cancel_tx, cancel_rx) = watch::channel(false);
        let active_task = tokio::spawn(active.serve(cancel_rx));
        let mut tcp = tokio::net::TcpStream::connect(local_addr).await?;
        tcp.read_exact(&mut banner).await?;

        shell1.terminate()?;
        assert_clean_eof(ctrl_r, tunnel_task).await?;
        timeout(Duration::from_secs(2), active_task).await???;
        timeout(Duration::from_secs(2), fwd_accept).await???;
        assert_eq!(
            timeout(Duration::from_secs(2), tcp.read(&mut eof_buf)).await??,
            0
        );
        assert!(!state.lock().unwrap().previews.contains_key(&port));

        // 4. grant_id non-clobbering cleanup when replaced.
        let shell2 = reserve(
            &mut state.lock().unwrap(),
            &owner_id,
            &Request::Create("s2".into()),
        )?
        .unwrap();
        let (ctrl_r, _ctrl_w, tunnel_task) =
            spawn_tunnel_via_run(state.clone(), "s2", &shell2.generation, port).await?;
        let tunnel_grant_id = state.lock().unwrap().previews[&port].id;
        state.lock().unwrap().grant_preview(port, Some(&owner_id))?;
        let replacement_id = state.lock().unwrap().previews[&port].id;
        assert_ne!(tunnel_grant_id, replacement_id);
        assert_clean_eof(ctrl_r, tunnel_task).await?;
        assert_eq!(
            state.lock().unwrap().previews.get(&port).map(|g| g.id),
            Some(replacement_id)
        );
        local(&mut state.lock().unwrap(), &Request::StopPreview(port), "")?;

        // 5. Request::Revoke closes active forward and tunnel cleanly.
        let (ctrl_r, _ctrl_w, tunnel_task) =
            spawn_tunnel_via_run(state.clone(), "s2", &shell2.generation, port).await?;
        let fwd_serving = state.clone();
        let fwd_accept = tokio::spawn({
            let mac = mac.clone();
            async move {
                let link = mac.accept().await?;
                serve(&fwd_serving, &link).await?;
                link.close();
                Ok::<_, anyhow::Error>(())
            }
        });
        let owner_link = owner_node
            .connect(&ticket, ghost_link::transport::Protocol::Forward)
            .await?;
        let active = ForwardSession::open(owner_link, port)
            .await?
            .bind_loopback(0)
            .await?;
        let local_addr = active.local_addr()?;
        let (_cancel_tx, cancel_rx) = watch::channel(false);
        let active_task = tokio::spawn(active.serve(cancel_rx));
        let mut tcp = tokio::net::TcpStream::connect(local_addr).await?;
        tcp.read_exact(&mut banner).await?;

        local(&mut state.lock().unwrap(), &Request::Revoke(owner_id), "")?;
        assert_clean_eof(ctrl_r, tunnel_task).await?;
        timeout(Duration::from_secs(2), active_task).await???;
        timeout(Duration::from_secs(2), fwd_accept).await???;
        assert_eq!(
            timeout(Duration::from_secs(2), tcp.read(&mut eof_buf)).await??,
            0
        );
        assert!(!state.lock().unwrap().previews.contains_key(&port));

        shell2.terminate()?;
        owner_node.close().await;
        other_node.close().await;
        mac.close().await;
        echo_task.abort();
        Ok(())
    }
}
