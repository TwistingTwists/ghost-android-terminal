mod client;
mod errors;
mod exec_io;
mod files_io;
mod health;
mod preview;
use anyhow::{Context, Result, ensure};
use client::Client;
use futures_util::StreamExt;
use ghost_link::{transport, *};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JString},
    sys::jstring,
};
use std::{
    os::{
        fd::{BorrowedFd, RawFd},
        unix::net::UnixStream,
    },
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{io::AsyncReadExt, time::timeout};

const MAX_ERROR_DETAIL_LEN: usize = 200;
const MAX_TOKEN_LEN: usize = 256;
const CLAIM_TIMEOUT: Duration = Duration::from_secs(25);

fn sanitize_detail(detail: &str, secrets: &[&str]) -> Option<String> {
    let trimmed = detail.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_ERROR_DETAIL_LEN
        || !trimmed.bytes().all(|b| (0x20..=0x7e).contains(&b))
        || trimmed.to_ascii_lowercase().contains("ghost1.")
        || secrets
            .iter()
            .any(|secret| !secret.is_empty() && trimmed.contains(secret))
    {
        return None;
    }
    Some(trimmed.to_owned())
}

fn sanitize_link_error(prefix: &str, err: &anyhow::Error, secrets: &[&str]) -> anyhow::Error {
    match sanitize_detail(&err.to_string(), secrets) {
        Some(clean) => anyhow::anyhow!("{prefix}: {clean}"),
        None => anyhow::anyhow!("{prefix}"),
    }
}

fn validate_claimed_invitation(claimed: &str) -> Result<()> {
    let trimmed = claimed.trim();
    let mut parts = trimmed.split('.');
    let (Some("ghost1"), Some(ticket), Some(token), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        anyhow::bail!("Received invalid pairing invitation");
    };
    ensure!(
        !ticket.is_empty()
            && ticket
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        "Received invalid pairing invitation"
    );
    ensure!(
        (1..=MAX_TOKEN_LEN).contains(&token.len())
            && token
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        "Received invalid pairing invitation"
    );
    transport::host_id(ticket)
        .map_err(|_| anyhow::anyhow!("Received invalid pairing invitation"))?;
    Ok(())
}

async fn claim_code(client: &Client, key: &[u8; 32], raw_code: &str, ctrl: i32) -> Result<String> {
    let normalized =
        pair_code::normalize(raw_code).map_err(|_| anyhow::anyhow!("Invalid pairing code"))?;
    let trimmed_raw = raw_code.trim();
    let secrets = [normalized.as_str(), raw_code, trimmed_raw];
    let claim = async {
        let node = client
            .internet_node(key)
            .await
            .map_err(|err| sanitize_link_error("Could not start network client", &err, &secrets))?;
        let claimed = pair_code::claim_by_code(node, &normalized, CLAIM_TIMEOUT)
            .await
            .map_err(|err| sanitize_link_error("Could not claim pairing code", &err, &secrets))?;
        validate_claimed_invitation(&claimed)?;
        Ok::<_, anyhow::Error>(claimed)
    };
    if ctrl >= 0 {
        let mut control = socket(ctrl)?;
        tokio::select! {
            biased;
            _ = control.read_u8() => anyhow::bail!("Pairing lookup cancelled"),
            result = claim => result,
        }
    } else {
        claim.await
    }
}

fn socket(fd: RawFd) -> Result<tokio::net::UnixStream> {
    ensure!(fd >= 0);
    // SAFETY: the Kotlin worker owns both descriptors until this native call returns.
    let stream = UnixStream::from(unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()?);
    stream.set_nonblocking(true)?;
    Ok(tokio::net::UnixStream::from_std(stream)?)
}
async fn bridge(
    client: Arc<Client>,
    link: &transport::Link,
    (input, mut out): (Reader, Writer),
    data: i32,
    ctrl: i32,
    timing: health::Timing,
) -> Result<()> {
    let mut input = tokio::io::BufReader::with_capacity(16 * 1024, input);
    let mut keys = socket(data)?;
    let (ops, mut display) = socket(ctrl)?.into_split();
    let mut ops = tokio::io::BufReader::new(ops);
    let (probe, _) = tokio::sync::watch::channel(None);
    let inbound = Arc::new(AtomicU64::new(0));
    let (local, mut local_rx) = tokio::sync::mpsc::unbounded_channel::<health::Local>();
    let render_inbound = inbound.clone();
    let monitor_inbound = inbound.clone();
    let send_local = local.clone();
    let monitor_local = local;
    let mut network = client.subscribe_network();
    let mut paths = link.path_events();
    let render = async {
        loop {
            // Retain the in-flight read across status changes. A cancelled
            // read could otherwise discard half a frame header.
            let frame = read(&mut input);
            tokio::pin!(frame);
            let (kind, b) = loop {
                tokio::select! {
                    result=&mut frame=>break result?,
                    Some(_)=paths.next()=>{
                        write(&mut display, METRICS, &health::metrics(link)).await?;
                    }
                    Some((tag, body))=local_rx.recv()=>{
                        write(&mut display, tag, &body).await?;
                    }
                }
            };
            match kind {
                PONG => {
                    probe.send_replace(None);
                    client.pong_received();
                    write(&mut display, METRICS, &health::metrics(link)).await?;
                }
                ERROR => anyhow::bail!("{}", String::from_utf8_lossy(&b)),
                DETACH => return Ok::<(), anyhow::Error>(()),
                DATA | SNAPSHOT | FULL | DELTA => {
                    health::record_inbound(kind, b.len(), &render_inbound);
                    write(&mut display, kind, &b).await?;
                }
                HEAD => {
                    write(&mut display, kind, &b).await?;
                }
                _ => anyhow::bail!("Session ended"),
            }
        }
    };
    let (tx, mut rx) = tokio::sync::mpsc::channel(8);
    let controls = async {
        loop {
            let (kind, b) = read(&mut ops).await?;
            ensure!(matches!(kind, DETACH | RESIZE | REFRESH));
            tx.send((kind, b)).await?;
        }
        #[allow(unreachable_code)]
        Ok::<(), anyhow::Error>(())
    };

    let send = async {
        let mut heartbeat = tokio::time::interval(health::INTERVAL);
        heartbeat.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut buf = [0; 8192];
        loop {
            let ping = tokio::select! {
                _=heartbeat.tick()=>true,
                change=network.changed()=>{ change?; true }
                Some((kind,b))=rx.recv()=>{
                    write(&mut out,kind,&b).await?;
                    if kind==DETACH {break}
                    false
                }
                n=keys.read(&mut buf)=>{
                    let n=n?;
                    if n==0 {break}
                    client.note_input();
                    write(&mut out,DATA,&buf[..n]).await?;
                    false
                }
            };
            if ping {
                let (path, _, down, _, _) = link.metrics();
                let claim = health::Claim {
                    rtt_ms: path.rtt_ms,
                    app: inbound.load(Ordering::SeqCst),
                    udp: down,
                    epoch: client.epoch(),
                    covered: client.handoff_open(),
                };
                if let Some(claimed) = health::begin(&probe, claim, timing) {
                    write(&mut out, PING, &[]).await?;
                    let app = inbound.load(Ordering::SeqCst);
                    let udp = link.metrics().2;
                    if let Some(sent) = health::mark_sent(&probe, &claimed, app, udp) {
                        let _ = send_local.send(health::ping_sent(&sent));
                    }
                }
            }
        }
        Ok::<(), anyhow::Error>(())
    };
    let monitor_client = client.clone();
    let monitor_link = link;
    let monitor_probe = probe.clone();
    tokio::select! {
        r=render=>r,
        r=controls=>r,
        r=send=>r,
        r=health::monitor(
            monitor_probe,
            monitor_inbound,
            move || monitor_link.metrics().2,
            monitor_client,
            monitor_local,
            timing,
        )=>r,
    }
}
async fn run(
    client: &Arc<Client>,
    key: &[u8; 32],
    addr: &str,
    op: &str,
    id: &str,
    data: i32,
    ctrl: i32,
) -> Result<String> {
    if op == "claim-code" {
        return claim_code(client, key, id, ctrl).await;
    }
    let (id, cursor) = if matches!(op, "attach" | "create") {
        let mut parts = id.split(':');
        let id = parts.next().unwrap();
        let cursor = if let Some(generation) = parts.next() {
            Some(sync::Cursor {
                generation: generation.to_owned(),
                offset: parts.next().context("Missing revision")?.parse()?,
                cols: parts.next().context("Missing columns")?.parse()?,
                rows: parts.next().context("Missing rows")?.parse()?,
            })
        } else {
            None
        };
        (id, cursor)
    } else {
        (id, None)
    };
    let node = client.node(key, addr).await?;
    if op == "preview" {
        let mut channel = socket(ctrl)?;
        let (mut cancel, mut ready) = channel.split();
        return tokio::select! {
            biased;
            _=cancel.read_u8()=>Ok(String::new()),
            result=preview::run(node,addr,id,&mut ready)=>result,
        };
    }
    if op == "exec" {
        return exec_io::run(node, addr, id, socket(data)?).await;
    }
    if op == "file-watch" {
        return files_io::watch(node, addr, false, data, ctrl, client.subscribe_network()).await;
    }
    if op == "file-watch-all" {
        return files_io::watch(node, addr, true, data, ctrl, client.subscribe_network()).await;
    }
    if op.starts_with("file-") {
        return client.transfer(node, addr, op, id, data, ctrl).await;
    }
    if op == "upload" {
        let mut parts = id.split(':');
        let offer = upload::Offer {
            id: parts.next().context("Missing session")?.into(),
            generation: parts.next().context("Missing generation")?.into(),
            extension: parts.next().context("Missing image type")?.into(),
        };
        let mut source = socket(data)?;
        let mut cancel = socket(ctrl)?;
        let transfer = async {
            let link = timeout(
                Duration::from_secs(12),
                node.connect(addr, ghost_link::transport::Protocol::Terminal),
            )
            .await??;
            let (mut r, mut w) = link.outgoing().await?;
            let result = upload::send(&mut source, &mut r, &mut w, offer).await;
            link.close();
            result
        };
        return tokio::select! {
            biased;
            _ = cancel.read_u8() => anyhow::bail!("Upload cancelled"),
            result = timeout(Duration::from_secs(180), transfer) => result?,
        };
    }
    if op == "discover" {
        return timeout(Duration::from_secs(12), node.discover(addr))
            .await
            .context("Host unreachable")?;
    }
    let mut req = match op {
        "pair" => Request::Pair(id.into()),
        "create" | "attach" => Request::Sync {
            id: id.into(),
            create: op == "create",
            images: true,
            cursor,
        },
        "terminate" => Request::Terminate(id.into()),
        _ => anyhow::bail!("Invalid operation"),
    };
    let connecting = async {
        loop {
            let link = timeout(
                Duration::from_secs(10),
                node.connect(addr, ghost_link::transport::Protocol::Terminal),
            )
            .await
            .context("Host unreachable")??;
            let (mut r, mut w) = link.outgoing().await?;
            request(&mut w, &req).await?;
            let wait = if op == "pair" { 95 } else { 6 };
            let reply = timeout(Duration::from_secs(wait), response(&mut r))
                .await
                .context("Host did not respond")?;
            // Only an explicit pre-dispatch rejection by a legacy decoder permits
            // retrying a create. Never repeat a mutation on transport failure.
            if let Err(error) = &reply
                && matches!(req, Request::Sync { .. })
                && error.to_string().starts_with("unknown variant `Sync`")
            {
                link.close();
                req = if op == "create" {
                    Request::Create(id.into())
                } else {
                    Request::Attach(id.into())
                };
                continue;
            }
            break Ok::<_, anyhow::Error>((link, r, w, reply.context("Host response")?));
        }
    };
    // Kotlin sends no controls until the first snapshot. A closed UI during a
    // dial must cancel it before a stale attach can supersede a newer one.
    let (link, r, w, reply) = if ctrl >= 0 {
        let mut control = socket(ctrl)?;
        tokio::select! {
            biased;
            _ = control.read_u8() => anyhow::bail!("Attachment cancelled"),
            result = connecting => result?,
        }
    } else {
        connecting.await?
    };
    let result = async {
        if matches!(op, "create" | "attach") {
            bridge(
                client.clone(),
                &link,
                (r, w),
                data,
                ctrl,
                health::Timing::default(),
            )
            .await?
        }
        Ok(reply)
    }
    .await;
    link.close();
    result
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_local_ghostterm_link_transport_LinkNative_call(
    mut env: JNIEnv,
    _this: JObject,
    secret: JByteArray,
    addr: JString,
    op: JString,
    id: JString,
    data: i32,
    ctrl: i32,
    scope: i64,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<_> {
        let key: [u8; 32] = env
            .convert_byte_array(&secret)?
            .try_into()
            .map_err(|_| anyhow::anyhow!("Invalid device key"))?;
        let addr: String = env.get_string(&addr)?.into();
        let op: String = env.get_string(&op)?.into();
        let id: String = env.get_string(&id)?.into();
        let value = match op.as_str() {
            "device" => transport::identity(&key),
            "host" => transport::host_id(&addr)?,
            "validate-code" => {
                pair_code::normalize(&id).map_err(|_| anyhow::anyhow!("Invalid pairing code"))?
            }
            "open" => Client::register(&key).to_string(),
            "close" => {
                Client::release(scope);
                String::new()
            }
            "network" => {
                Client::get(scope)?.network_changed();
                String::new()
            }
            "suspend" => {
                Client::get(scope)?.set_foreground(false);
                String::new()
            }
            "resume" => {
                let client = Client::get(scope)?;
                client.set_foreground(true);
                client.resume();
                String::new()
            }
            "recovery" => {
                Client::get(scope)?.set_adaptive(id == "1");
                String::new()
            }
            _ => {
                let client = if scope == 0 {
                    Client::new(&key)
                } else {
                    Client::get(scope)?
                };
                let mut closed = client.subscribe_closed();
                ensure!(!*closed.borrow(), "Ghost Link locked");
                client::runtime().block_on(async {
                    tokio::select! {
                        biased;
                        _=closed.changed()=>anyhow::bail!("Ghost Link locked"),
                        result=run(&client,&key,&addr,&op,&id,data,ctrl)=>result
                    }
                })?
            }
        };
        Ok(env.new_string(value)?.into_raw())
    }));
    let (code, message) = match result {
        Ok(Ok(s)) => return s,
        Ok(Err(e)) => (errors::classify(&e), format!("{e:#}")),
        Err(_) => (errors::Code::Other, "Ghost Link stopped".into()),
    };
    if errors::throw(&mut env, code, &message).is_err()
        && matches!(env.exception_check(), Ok(false))
    {
        let _ = env.throw_new("java/io/IOException", message);
    }
    std::ptr::null_mut()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn validate_claimed_invitation_and_sanitization_redact_secrets() -> Result<()> {
        let key = random_key()?;
        let node = transport::Node::bind(&key, true).await?;
        let ticket = node.loopback_ticket()?;
        node.close().await;

        let valid = format!("ghost1.{ticket}.SecretToken_123");
        validate_claimed_invitation(&valid)?;

        for bad in [
            format!("ghost2.{ticket}.SecretToken_123"),
            format!("ghost1.{ticket}"),
            format!("ghost1.{ticket}.SecretToken_123.extra"),
            "ghost1.not_a_ticket.SecretToken_123".to_owned(),
            format!("ghost1.{ticket}.bad token"),
        ] {
            let err = validate_claimed_invitation(&bad).unwrap_err();
            let text = format!("{err:#}");
            assert!(!text.contains("ghost1."));
            assert!(!text.contains(&ticket));
            assert!(!text.contains("SecretToken_123"));
        }

        let raw_err = anyhow::anyhow!("failed for able-zonal ghost1.{ticket}.SecretToken_123");
        let sanitized = sanitize_link_error(
            "Could not claim pairing code",
            &raw_err,
            &["able-zonal", "ABLE ZONAL"],
        );
        let msg = sanitized.to_string();
        assert_eq!(msg, "Could not claim pairing code");
        assert!(!msg.contains("able-zonal"));
        assert!(!msg.contains("ghost1."));
        assert!(!msg.contains(&ticket));

        let clean_err = anyhow::anyhow!("No active pairing code found");
        let kept = sanitize_link_error("Could not claim pairing code", &clean_err, &["able-zonal"]);
        assert_eq!(
            kept.to_string(),
            "Could not claim pairing code: No active pairing code found"
        );
        Ok(())
    }

    #[tokio::test]
    async fn bridge_stall_refreshes_and_pong_clears_on_real_loopback_link() -> Result<()> {
        use std::os::{fd::AsRawFd, unix::net::UnixStream as StdUnixStream};
        use tokio::io::AsyncWriteExt;

        let key = [41; 32];
        let client = Client::with_internet(&key).await;
        client.set_adaptive(true);
        let host = transport::Node::host(&[42; 32], true).await?;
        let ticket = host.loopback_ticket()?;
        let node = client.node(&key, &ticket).await?;
        let (client_link, host_link) = timeout(Duration::from_secs(5), async {
            tokio::try_join!(
                node.connect(&ticket, transport::Protocol::Terminal),
                host.accept()
            )
        })
        .await
        .context("connect timeout")??;
        let (input, output) = timeout(Duration::from_secs(5), client_link.outgoing())
            .await
            .context("outgoing timeout")??;

        let (bridge_data, data_test) = StdUnixStream::pair()?;
        let (bridge_ctrl, ctrl_test) = StdUnixStream::pair()?;
        data_test.set_nonblocking(true)?;
        ctrl_test.set_nonblocking(true)?;
        let data_fd = bridge_data.as_raw_fd();
        let ctrl_fd = bridge_ctrl.as_raw_fd();
        let mut keys = tokio::net::UnixStream::from_std(data_test)?;
        let ctrl = tokio::net::UnixStream::from_std(ctrl_test)?;
        let (mut ctrl_rx, ctrl_keep) = ctrl.into_split();

        let timing = health::Timing {
            interval: Duration::from_millis(400),
            min_deadline: Duration::from_millis(250),
        };
        let bridge_client = client.clone();
        let bridge_task = tokio::spawn(async move {
            let result = bridge(
                bridge_client,
                &client_link,
                (input, output),
                data_fd,
                ctrl_fd,
                timing,
            )
            .await;
            let _keep = (bridge_data, bridge_ctrl);
            result
        });

        let (mut host_rx, mut host_tx) = timeout(Duration::from_secs(5), host_link.incoming())
            .await
            .context("incoming timeout")??;
        let frame = timeout(Duration::from_secs(5), read(&mut host_rx)).await??;
        assert_eq!(frame, (PING, Vec::new()));

        let mut ping_sent = false;
        let mut health_on = false;
        loop {
            let (tag, body) = timeout(Duration::from_secs(5), read(&mut ctrl_rx)).await??;
            match tag {
                health::PING_SENT => {
                    assert!(!ping_sent);
                    assert_eq!(body.len(), 8);
                    let deadline = u32::from_be_bytes(body[4..8].try_into().unwrap());
                    assert!(deadline >= 250);
                    ping_sent = true;
                }
                health::HEALTH => health_on = body.first() == Some(&1),
                health::PATH if body == [health::PATH_STALLED] => break,
                health::PATH => {}
                METRICS => {}
                other => anyhow::bail!("unexpected bridge frame {other}"),
            }
        }
        assert!(ping_sent);
        assert!(health_on);
        assert_eq!(client.epoch(), 1);

        write(&mut host_tx, PONG, &[]).await?;
        loop {
            let (tag, body) = timeout(Duration::from_secs(5), read(&mut ctrl_rx)).await??;
            if tag == health::PATH && body == [health::PATH_CLEARED] {
                break;
            }
        }
        assert_eq!(client.epoch(), 1);

        keys.write_all(b"x").await?;
        loop {
            let (kind, body) = timeout(Duration::from_secs(5), read(&mut host_rx)).await??;
            match kind {
                DATA => {
                    assert_eq!(body, b"x");
                    break;
                }
                PING => {}
                other => anyhow::bail!("unexpected host frame {other}"),
            }
        }
        assert!(!bridge_task.is_finished());

        write(&mut host_tx, DETACH, &[]).await?;
        let outcome = timeout(Duration::from_secs(5), bridge_task)
            .await
            .context("bridge timeout")?;
        outcome.map_err(|err| anyhow::anyhow!("bridge join: {err}"))??;
        drop(ctrl_keep);
        host_link.close();
        Ok(())
    }
}
