//! A preview connection is bound to one approved port for its entire lifetime.
use super::*;
use ghost_link::transport::Link;
use tokio::{
    io::{AsyncReadExt, copy_bidirectional, join},
    net::TcpStream,
    task::JoinSet,
};

pub(super) struct Grant {
    pub peer: String,
    until: Instant,
    stop: watch::Sender<()>,
}

pub(super) fn grant(s: &mut Access, port: u16, peer: Option<&str>) -> Result<String> {
    ensure!(port > 0, "Invalid port");
    let peer = match peer {
        Some(id) => {
            ensure!(s.trusted.contains_key(id), "Unknown device");
            id.to_owned()
        }
        None => {
            ensure!(
                s.trusted.len() == 1,
                "Specify a trusted device from ghostctl list"
            );
            s.trusted.keys().next().unwrap().clone()
        }
    };
    s.previews.retain(|_, g| g.until > Instant::now());
    ensure!(
        s.previews.len() < 16 || s.previews.contains_key(&port),
        "Preview limit reached"
    );
    s.previews.insert(
        port,
        Grant {
            peer: peer.clone(),
            until: Instant::now() + Duration::from_secs(1800),
            stop: watch::channel(()).0,
        },
    );
    Ok(format!(
        "Allowed 127.0.0.1:{port} for {peer} for 30 minutes. Stop with ghostctl stop-preview {port}"
    ))
}

pub(super) fn list(s: &mut Access) -> String {
    s.previews.retain(|_, g| g.until > Instant::now());
    s.previews
        .iter()
        .map(|(port, g)| {
            format!(
                "preview {port} {} {}s\n",
                g.peer,
                g.until.saturating_duration_since(Instant::now()).as_secs()
            )
        })
        .collect()
}

fn authorize(s: &Access, peer: &str, port: u16) -> Result<(Instant, watch::Receiver<()>)> {
    ensure!(s.trusted.contains_key(peer), "Device not authorized");
    let g = s
        .previews
        .get(&port)
        .filter(|g| g.peer == peer && g.until > Instant::now())
        .with_context(|| format!("On the host run ghostctl preview {port} {peer}"))?;
    Ok((g.until, g.stop.subscribe()))
}

async fn connect(port: u16) -> Result<TcpStream> {
    Ok(timeout(
        Duration::from_secs(4),
        TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, port)),
    )
    .await??)
}

pub(super) async fn serve(state: &State, link: &Link) -> Result<()> {
    let (port, mut input, mut output) = timeout(Duration::from_secs(8), async {
        let (mut r, w) = link.incoming().await?;
        Ok::<_, anyhow::Error>((r.read_u16().await?, r, w))
    })
    .await??;
    let auth = authorize(&state.lock().unwrap(), &link.peer(), port);
    let start = async {
        let grant = auth?;
        drop(
            connect(port)
                .await
                .context("No IPv4 localhost server on this port")?,
        );
        Ok::<_, anyhow::Error>(grant)
    }
    .await;
    let (until, mut stop) = match start {
        Ok(grant) => grant,
        Err(e) => {
            write(&mut output, ERROR, e.to_string().as_bytes()).await?;
            let _ = timeout(Duration::from_secs(2), link.closed()).await;
            return Ok(());
        }
    };
    ensure!(
        stop.has_changed().is_ok() && until > Instant::now(),
        "Grant expired"
    );
    let seconds = until.saturating_duration_since(Instant::now()).as_secs();
    write(&mut output, OK, seconds.to_string().as_bytes()).await?;
    let mut tasks = JoinSet::new();
    loop {
        tokio::select! {
            biased;
            _=stop.changed()=>break,
            _=tokio::time::sleep_until(until.into())=>break,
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
    use tokio::{io::AsyncWriteExt, net::TcpListener};

    #[tokio::test]
    async fn port_bound_to_one_device_until_stop() -> Result<()> {
        let mut s = Access {
            dir: PathBuf::new(),
            trusted: HashMap::new(),
            previews: HashMap::new(),
            sessions: HashMap::new(),
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
        };
        let server = TcpListener::bind("127.0.0.1:0").await?;
        let port = server.local_addr()?.port();
        let phone = Node::bind(&[1; 32], true).await?;
        let mac = Node::bind(&[2; 32], true).await?;
        let peer = transport::identity(&[1; 32]);
        s.trusted.insert(peer.clone(), watch::channel(true).0);
        grant(&mut s, port, None)?;
        s.trusted.insert("other".into(), watch::channel(true).0);
        assert!(grant(&mut s, port, None).is_err());
        assert!(authorize(&s, "other", port).is_err());
        assert!(authorize(&s, &peer, port - 1).is_err());
        let state = Arc::new(Mutex::new(s));
        let serving = state.clone();
        let ticket = mac.loopback_ticket()?;
        let worker = tokio::spawn(async move {
            let link = mac.accept().await?;
            ensure!(link.is_preview());
            serve(&serving, &link).await
        });
        timeout(Duration::from_secs(10), async {
            let link = phone.preview(&ticket).await?;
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
}
