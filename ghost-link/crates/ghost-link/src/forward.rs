//! Client-side generic TCP port forwarding over `ghost/forward/1`.
//!
//! ```text
//! Connecting ──► Authorized(link, ctrl_r, ctrl_w, ttl) ──► Active(listener) ──► Draining ──► Closed
//!     │                        │                                  │               │
//!     │ open() err             │ bind_loopback() err / drop       │ cancel / EOF /│ Drop /
//!     ▼                        ▼                                  │ link.closed() │ shutdown
//!   Closed                   Closed                               └───────────────┴──► Closed
//! ```

use anyhow::{Result, ensure};

/// Parse a strict ASCII decimal port number (`0..=65535`).
pub fn parse_port(s: &str) -> Result<u16> {
    ensure!(
        !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()),
        "Invalid port '{s}'"
    );
    s.parse::<u16>()
        .map_err(|_| anyhow::anyhow!("Invalid port '{s}'"))
}

/// Local-to-remote TCP port forwarding specification.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PortForwardSpec {
    pub local_port: u16,
    pub remote_port: u16,
}

impl PortForwardSpec {
    /// Parse `"<REMOTE>"` or `"<LOCAL>:<REMOTE>"` with an optional `--local` override.
    pub fn parse(spec: &str, local_override: Option<u16>) -> Result<Self> {
        if let Some((local_str, remote_str)) = spec.split_once(':') {
            ensure!(
                local_override.is_none(),
                "Specify local port with either LOCAL:REMOTE or --local, not both"
            );
            let local_port = parse_port(local_str)?;
            let remote_port = parse_port(remote_str)?;
            ensure!(remote_port > 0, "Remote port must be 1..=65535");
            return Ok(Self {
                local_port,
                remote_port,
            });
        }
        let remote_port = parse_port(spec)?;
        ensure!(remote_port > 0, "Remote port must be 1..=65535");
        Ok(Self {
            local_port: local_override.unwrap_or(remote_port),
            remote_port,
        })
    }
}

#[cfg(feature = "iroh")]
mod session {
    use crate::{Reader, Writer, response, transport::Link};
    use anyhow::{Context, Result, ensure};
    use std::{net::SocketAddr, sync::Arc, time::Duration};
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt, copy_bidirectional, join},
        net::{TcpListener, TcpStream},
        sync::watch,
        task::JoinSet,
        time::timeout,
    };

    const MAX_CONCURRENT_STREAMS: usize = 32;
    const STREAM_OPEN_TIMEOUT: Duration = Duration::from_secs(10);

    struct LinkCloseGuard(Option<Arc<Link>>);

    impl LinkCloseGuard {
        fn disarm(mut self) -> Arc<Link> {
            self.0.take().expect("link guard active")
        }
    }

    impl Drop for LinkCloseGuard {
        fn drop(&mut self) {
            if let Some(link) = self.0.take() {
                link.close();
            }
        }
    }

    struct AuthorizedState {
        link: Arc<Link>,
        ctrl_r: Reader,
        ctrl_w: Writer,
        ttl_secs: u64,
    }

    /// Authorized `ghost/forward/1` session prior to binding a local loopback listener.
    ///
    /// Dropping a `ForwardSession` without transitioning into `ActiveForward` closes
    /// the underlying `Link` immediately so the host releases its grant state.
    pub struct ForwardSession {
        state: Option<AuthorizedState>,
    }

    impl Drop for ForwardSession {
        fn drop(&mut self) {
            if let Some(state) = self.state.take() {
                state.link.close();
            }
        }
    }

    impl ForwardSession {
        /// Open and authorize a `ghost/forward/1` control stream for `remote_port`.
        pub async fn open(link: Link, remote_port: u16) -> Result<Self> {
            let guard = LinkCloseGuard(Some(Arc::new(link)));
            ensure!(remote_port > 0, "Invalid remote port");
            let link_ref = guard.0.as_ref().expect("link guard active");
            let (mut ctrl_r, mut ctrl_w) = link_ref.outgoing().await?;
            ctrl_w.write_all(&remote_port.to_be_bytes()).await?;
            ctrl_w.flush().await?;
            let ttl_secs = response(&mut ctrl_r)
                .await?
                .parse::<u64>()
                .context("Invalid forward TTL from host")?;
            Ok(Self {
                state: Some(AuthorizedState {
                    link: guard.disarm(),
                    ctrl_r,
                    ctrl_w,
                    ttl_secs,
                }),
            })
        }

        /// Remaining host grant duration in seconds reported at authorization time.
        pub fn ttl_secs(&self) -> u64 {
            self.state.as_ref().map_or(0, |s| s.ttl_secs)
        }

        /// Bind `127.0.0.1:<local_port>` and transition into [`ActiveForward`].
        pub async fn bind_loopback(mut self, local_port: u16) -> Result<ActiveForward> {
            let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, local_port))
                .await
                .with_context(|| format!("Could not bind 127.0.0.1:{local_port}"))?;
            let state = self.state.take().expect("forward session active");
            Ok(ActiveForward {
                listener: Some(listener),
                state: Some(state),
            })
        }
    }

    /// Bound loopback TCP listener paired with an authorized `ghost/forward/1` session.
    ///
    /// Dropping `ActiveForward` closes the underlying `Link`.
    pub struct ActiveForward {
        listener: Option<TcpListener>,
        state: Option<AuthorizedState>,
    }

    impl Drop for ActiveForward {
        fn drop(&mut self) {
            if let Some(state) = self.state.take() {
                state.link.close();
            }
        }
    }

    impl ActiveForward {
        /// Bound loopback socket address (`127.0.0.1:<port>`).
        pub fn local_addr(&self) -> Result<SocketAddr> {
            self.listener
                .as_ref()
                .context("Forward listener closed")?
                .local_addr()
                .map_err(Into::into)
        }

        /// Remaining host grant duration in seconds reported at authorization time.
        pub fn ttl_secs(&self) -> u64 {
            self.state.as_ref().map_or(0, |s| s.ttl_secs)
        }

        /// Accept loopback TCP connections and relay them until `cancel`, control EOF,
        /// or link close, then drain and close cleanly.
        pub async fn serve(mut self, mut cancel: watch::Receiver<bool>) -> Result<()> {
            let listener = self.listener.take().context("Forward listener closed")?;
            let state = self.state.take().context("Forward session closed")?;
            let guard = LinkCloseGuard(Some(state.link));
            let link = Arc::clone(guard.0.as_ref().expect("link guard active"));
            let mut ctrl_r = state.ctrl_r;
            let ctrl_w = state.ctrl_w;

            let mut tasks = JoinSet::new();
            let mut accept_err = None;
            loop {
                if *cancel.borrow() {
                    break;
                }
                tokio::select! {
                    biased;
                    res = cancel.changed() => {
                        if res.is_err() || *cancel.borrow() {
                            break;
                        }
                    }
                    _ = ctrl_r.read_u8() => break,
                    _ = link.closed() => break,
                    Some(_) = tasks.join_next(), if !tasks.is_empty() => {}
                    accepted = listener.accept(), if tasks.len() < MAX_CONCURRENT_STREAMS => {
                        match accepted {
                            Ok((tcp, _)) => {
                                tasks.spawn(forward_stream(Arc::clone(&link), tcp));
                            }
                            Err(err) => {
                                accept_err = Some(err.into());
                                break;
                            }
                        }
                    }
                }
            }

            drop(listener);
            drop(ctrl_w);
            drop(ctrl_r);
            tasks.shutdown().await;
            let link = guard.disarm();
            link.close();
            if let Some(err) = accept_err {
                return Err(err);
            }
            Ok(())
        }
    }

    async fn forward_stream(link: Arc<Link>, mut tcp: TcpStream) -> Result<()> {
        let _ = tcp.set_nodelay(true);
        let (rx, tx) = timeout(STREAM_OPEN_TIMEOUT, async {
            let (mut rx, mut tx) = link.outgoing().await?;
            tx.write_u8(1).await?;
            tx.flush().await?;
            // Pass `rx` directly without buffering so server-speaks-first bytes
            // immediately following the `OK` frame remain unread for `copy_bidirectional`.
            response(&mut rx).await?;
            Ok::<_, anyhow::Error>((rx, tx))
        })
        .await
        .context("Timed out opening forwarded stream")??;
        copy_bidirectional(&mut join(rx, tx), &mut tcp).await?;
        Ok(())
    }
}

#[cfg(feature = "iroh")]
pub use session::{ActiveForward, ForwardSession};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_port_forward_spec_accepts_valid_and_rejects_malformed() {
        assert_eq!(
            PortForwardSpec::parse("5432", None).unwrap(),
            PortForwardSpec {
                local_port: 5432,
                remote_port: 5432,
            }
        );
        assert_eq!(
            PortForwardSpec::parse("15432:5432", None).unwrap(),
            PortForwardSpec {
                local_port: 15432,
                remote_port: 5432,
            }
        );
        assert_eq!(
            PortForwardSpec::parse("0:5432", None).unwrap(),
            PortForwardSpec {
                local_port: 0,
                remote_port: 5432,
            }
        );
        assert_eq!(
            PortForwardSpec::parse("5432", Some(0)).unwrap(),
            PortForwardSpec {
                local_port: 0,
                remote_port: 5432,
            }
        );
        assert_eq!(
            PortForwardSpec::parse("5432", Some(15432)).unwrap(),
            PortForwardSpec {
                local_port: 15432,
                remote_port: 5432,
            }
        );

        assert!(PortForwardSpec::parse("15432:5432", Some(9000)).is_err());
        assert!(PortForwardSpec::parse("0", None).is_err());
        assert!(PortForwardSpec::parse("8080:0", None).is_err());
        assert!(PortForwardSpec::parse(":8080", None).is_err());
        assert!(PortForwardSpec::parse("8080:", None).is_err());
        assert!(PortForwardSpec::parse("+8080", None).is_err());
        assert!(PortForwardSpec::parse("-1", None).is_err());
        assert!(PortForwardSpec::parse("65536", None).is_err());
        assert!(PortForwardSpec::parse("1:2:3", None).is_err());
        assert!(PortForwardSpec::parse("", None).is_err());
    }

    #[cfg(feature = "iroh")]
    mod iroh_tests {
        use super::*;
        use crate::{ERROR, OK, transport::Node, write};
        use std::time::Duration;
        use tokio::{
            io::{
                AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader, copy_bidirectional, join,
            },
            net::{TcpListener, TcpStream},
            sync::watch,
            task::JoinSet,
            time::timeout,
        };

        async fn spawn_echo_banner_server() -> Result<(u16, tokio::task::JoinHandle<()>)> {
            let listener = TcpListener::bind("127.0.0.1:0").await?;
            let port = listener.local_addr()?.port();
            let handle = tokio::spawn(async move {
                let mut conns = JoinSet::new();
                while let Ok((mut tcp, _)) = listener.accept().await {
                    conns.spawn(async move {
                        let _ = tcp.set_nodelay(true);
                        if tcp.write_all(b"HELLO\n").await.is_err() {
                            return;
                        }
                        let mut buf = [0u8; 4096];
                        while let Ok(n) = tcp.read(&mut buf).await {
                            if n == 0 || tcp.write_all(&buf[..n]).await.is_err() {
                                break;
                            }
                        }
                    });
                }
            });
            Ok((port, handle))
        }

        async fn serve_mock_host(
            host: Node,
            allowed_peer: String,
            allowed_port: u16,
            mut stop: watch::Receiver<bool>,
        ) -> Result<()> {
            let link = host.accept().await?;
            ensure!(link.protocol() == crate::transport::Protocol::Forward);
            let (mut ctrl_r, mut ctrl_w) = link.incoming().await?;
            let requested_port = ctrl_r.read_u16().await?;

            if link.peer() != allowed_peer {
                write(&mut ctrl_w, ERROR, b"Device not authorized").await?;
                let _ = timeout(Duration::from_secs(2), link.closed()).await;
                return Ok(());
            }
            if requested_port != allowed_port {
                write(
                    &mut ctrl_w,
                    ERROR,
                    format!("On the host run ghostctl preview {requested_port}").as_bytes(),
                )
                .await?;
                let _ = timeout(Duration::from_secs(2), link.closed()).await;
                return Ok(());
            }
            if TcpStream::connect(("127.0.0.1", requested_port))
                .await
                .is_err()
            {
                write(&mut ctrl_w, ERROR, b"No IPv4 localhost server on this port").await?;
                let _ = timeout(Duration::from_secs(2), link.closed()).await;
                return Ok(());
            }

            write(&mut ctrl_w, OK, b"1800").await?;
            let mut streams = JoinSet::new();
            loop {
                if *stop.borrow() {
                    break;
                }
                tokio::select! {
                    biased;
                    _ = stop.changed() => break,
                    _ = ctrl_r.read_u8() => break,
                    _ = link.closed() => break,
                    Some(_) = streams.join_next(), if !streams.is_empty() => {}
                    pair = link.incoming(), if streams.len() < 32 => {
                        let (mut r, mut w) = match pair {
                            Ok(pair) => pair,
                            Err(_) => break,
                        };
                        streams.spawn(async move {
                            if r.read_u8().await? != 1 {
                                return Ok::<_, anyhow::Error>(());
                            }
                            let mut tcp = match TcpStream::connect(("127.0.0.1", requested_port)).await {
                                Ok(s) => s,
                                Err(_) => return write(&mut w, ERROR, b"Port unavailable").await,
                            };
                            write(&mut w, OK, b"").await?;
                            copy_bidirectional(&mut join(r, w), &mut tcp).await?;
                            Ok(())
                        });
                    }
                }
            }
            drop(ctrl_w);
            drop(ctrl_r);
            streams.shutdown().await;
            link.close();
            Ok(())
        }

        async fn open_pair(
            host_key: &[u8; 32],
            client_key: &[u8; 32],
        ) -> Result<(Node, Node, String, String)> {
            let host = Node::bind(host_key, true).await?;
            let client = Node::bind(client_key, true).await?;
            let ticket = host.loopback_ticket()?;
            let client_id = crate::transport::identity(client_key);
            Ok((host, client, ticket, client_id))
        }

        #[tokio::test]
        async fn forward_relays_banner_and_concurrent_binary_streams() -> Result<()> {
            let (remote_port, echo_task) = spawn_echo_banner_server().await?;
            let (host, client, ticket, client_id) = open_pair(&[10; 32], &[11; 32]).await?;
            let (stop_tx, stop_rx) = watch::channel(false);
            let host_task = tokio::spawn(serve_mock_host(
                host.clone(),
                client_id,
                remote_port,
                stop_rx,
            ));

            let link = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let session = ForwardSession::open(link, remote_port).await?;
            assert_eq!(session.ttl_secs(), 1800);
            let active = session.bind_loopback(0).await?;
            let local_addr = active.local_addr()?;
            assert!(local_addr.ip().is_loopback());

            let (cancel_tx, cancel_rx) = watch::channel(false);
            let serve_task = tokio::spawn(active.serve(cancel_rx));

            let mut clients = JoinSet::new();
            for i in 0..8u8 {
                clients.spawn(async move {
                    let tcp = TcpStream::connect(local_addr).await?;
                    let (r, mut w) = tcp.into_split();
                    let mut reader = BufReader::new(r);
                    let mut banner = String::new();
                    reader.read_line(&mut banner).await?;
                    ensure!(banner == "HELLO\n", "unexpected banner: {banner:?}");

                    let payload = vec![i, 0, 0xff, 0x42, b'\n', i ^ 0xaa];
                    w.write_all(&payload).await?;
                    w.shutdown().await?;
                    let mut echoed = Vec::new();
                    reader.read_to_end(&mut echoed).await?;
                    ensure!(echoed == payload, "payload mismatch for stream {i}");
                    Ok::<_, anyhow::Error>(())
                });
            }
            while let Some(res) = clients.join_next().await {
                res??;
            }

            let _ = cancel_tx.send(true);
            timeout(Duration::from_secs(5), serve_task).await???;
            let _ = stop_tx.send(true);
            let _ = timeout(Duration::from_secs(5), host_task).await;

            // Listener must be closed immediately after `serve` returns.
            assert!(TcpStream::connect(local_addr).await.is_err());

            client.close().await;
            host.close().await;
            echo_task.abort();
            Ok(())
        }

        #[tokio::test]
        async fn forward_rejects_unauthorized_unapproved_and_missing_server() -> Result<()> {
            let (remote_port, echo_task) = spawn_echo_banner_server().await?;

            // 1. Unauthorized peer
            let (host, client, ticket, _) = open_pair(&[20; 32], &[21; 32]).await?;
            let (_stop_tx, stop_rx) = watch::channel(false);
            let host_task = tokio::spawn(serve_mock_host(
                host.clone(),
                "different-peer".to_owned(),
                remote_port,
                stop_rx,
            ));
            let link = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let err = ForwardSession::open(link, remote_port)
                .await
                .err()
                .expect("unauthorized peer must fail");
            assert!(format!("{err:#}").contains("Device not authorized"));
            host_task.await??;
            client.close().await;
            host.close().await;

            // 2. Unapproved port
            let (host, client, ticket, client_id) = open_pair(&[22; 32], &[23; 32]).await?;
            let (_stop_tx, stop_rx) = watch::channel(false);
            let host_task = tokio::spawn(serve_mock_host(
                host.clone(),
                client_id.clone(),
                remote_port,
                stop_rx,
            ));
            let unapproved_port = if remote_port == u16::MAX {
                remote_port - 1
            } else {
                remote_port + 1
            };
            let link = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let err = ForwardSession::open(link, unapproved_port)
                .await
                .err()
                .expect("unapproved port must fail");
            assert!(format!("{err:#}").contains("ghostctl preview"));
            host_task.await??;
            client.close().await;
            host.close().await;

            // 3. No server listening on approved port
            echo_task.abort();
            let dead_listener = TcpListener::bind("127.0.0.1:0").await?;
            let dead_port = dead_listener.local_addr()?.port();
            drop(dead_listener);
            let (host, client, ticket, client_id) = open_pair(&[24; 32], &[25; 32]).await?;
            let (_stop_tx, stop_rx) = watch::channel(false);
            let host_task =
                tokio::spawn(serve_mock_host(host.clone(), client_id, dead_port, stop_rx));
            let link = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let err = ForwardSession::open(link, dead_port)
                .await
                .err()
                .expect("missing server must fail");
            assert!(format!("{err:#}").contains("No IPv4 localhost server"));
            host_task.await??;
            client.close().await;
            host.close().await;

            Ok(())
        }

        #[tokio::test]
        async fn host_stop_and_early_drop_close_active_streams_and_link() -> Result<()> {
            let (remote_port, echo_task) = spawn_echo_banner_server().await?;
            let (host, client, ticket, client_id) = open_pair(&[30; 32], &[31; 32]).await?;
            let (stop_tx, stop_rx) = watch::channel(false);
            let host_task = tokio::spawn(serve_mock_host(
                host.clone(),
                client_id.clone(),
                remote_port,
                stop_rx,
            ));

            let link = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let session = ForwardSession::open(link, remote_port).await?;
            let active = session.bind_loopback(0).await?;
            let local_addr = active.local_addr()?;

            let (_cancel_tx, cancel_rx) = watch::channel(false);
            let serve_task = tokio::spawn(active.serve(cancel_rx));

            // Keep an active TCP stream open across host stop.
            let mut tcp = TcpStream::connect(local_addr).await?;
            let mut line = [0u8; 6];
            tcp.read_exact(&mut line).await?;
            assert_eq!(&line, b"HELLO\n");

            // Host initiates StopPreview -> closes control stream & link.
            let _ = stop_tx.send(true);
            timeout(Duration::from_secs(5), serve_task).await???;
            timeout(Duration::from_secs(5), host_task).await???;

            // Active stream must see EOF/close and new connects must fail.
            let mut byte = [0u8; 1];
            assert_eq!(
                timeout(Duration::from_secs(2), tcp.read(&mut byte)).await??,
                0
            );
            assert!(TcpStream::connect(local_addr).await.is_err());

            // Verify dropping ForwardSession before bind closes the link immediately.
            let occupied = TcpListener::bind("127.0.0.1:0").await?;
            let occupied_port = occupied.local_addr()?.port();
            let (_stop_tx2, stop_rx2) = watch::channel(false);
            let host_task2 = tokio::spawn(serve_mock_host(
                host.clone(),
                client_id,
                remote_port,
                stop_rx2,
            ));
            let link2 = client
                .connect(&ticket, crate::transport::Protocol::Forward)
                .await?;
            let session2 = ForwardSession::open(link2, remote_port).await?;
            assert!(session2.bind_loopback(occupied_port).await.is_err());
            timeout(Duration::from_secs(5), host_task2).await???;
            drop(occupied);

            client.close().await;
            host.close().await;
            echo_task.abort();
            Ok(())
        }
    }
}
