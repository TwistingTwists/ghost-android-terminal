//! Iroh only authenticates the peer identity. The server must authorize it before opening a PTY.
use crate::{ALPN, Reader, Writer};
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use iroh::{
    Endpoint, EndpointAddr, SecretKey,
    endpoint::{Connection, ZeroRttStatus, presets},
};
use std::time::Duration;

const FORWARD: &[u8] = b"ghost/forward/1";
pub struct Node(Endpoint);
pub struct Link(Connection);
pub fn identity(key: &[u8; 32]) -> String {
    SecretKey::from_bytes(key).public().to_string()
}
pub fn host_id(ticket: &str) -> Result<String> {
    Ok(decode(ticket)?.id.to_string())
}
fn decode(ticket: &str) -> Result<EndpointAddr> {
    ensure!(ticket.len() <= 4096, "invalid address");
    Ok(serde_json::from_slice(&B64.decode(ticket)?)?)
}
pub fn emulator_ticket(ticket: &str) -> Result<bool> {
    let addr = decode(ticket)?;
    Ok(addr.addrs.len() == 1
        && addr
            .ip_addrs()
            .any(|a| a.ip() == std::net::Ipv4Addr::new(10, 0, 2, 2)))
}
impl Node {
    pub async fn network_change(&self) {
        self.0.network_change().await;
    }
    pub async fn client(key: &[u8; 32], ticket: &str) -> Result<Self> {
        if emulator_ticket(ticket)? {
            return Ok(Self(
                Endpoint::builder(presets::Minimal)
                    .secret_key(SecretKey::from_bytes(key))
                    .bind()
                    .await?,
            ));
        }
        Self::bind(key, false).await
    }
    pub async fn bind(key: &[u8; 32], local: bool) -> Result<Self> {
        let builder = if local {
            Endpoint::builder(presets::Minimal)
                .clear_ip_transports()
                .bind_addr("127.0.0.1:0")?
        } else {
            Endpoint::builder(presets::N0)
        };
        let ep = builder
            .secret_key(SecretKey::from_bytes(key))
            .alpns(vec![
                ALPN.to_vec(),
                FORWARD.to_vec(),
                crate::exec::ALPN.to_vec(),
            ])
            .bind()
            .await?;
        Ok(Self(ep))
    }
    pub fn loopback_ticket(&self) -> Result<String> {
        let port = self
            .0
            .bound_sockets()
            .into_iter()
            .find(|a| a.is_ipv4() && a.ip().is_loopback())
            .context("No loopback listener")?
            .port();
        let addr = EndpointAddr::new(self.0.id()).with_ip_addr(([127, 0, 0, 1], port).into());
        Ok(B64.encode(serde_json::to_vec(&addr)?))
    }
    pub async fn ticket(&self, emulator: bool) -> Result<String> {
        let addr = if emulator {
            let port = self
                .0
                .bound_sockets()
                .into_iter()
                .find(|a| a.is_ipv4())
                .context("no IPv4")?
                .port();
            EndpointAddr::new(self.0.id()).with_ip_addr(([10, 0, 2, 2], port).into())
        } else {
            let _ = tokio::time::timeout(Duration::from_secs(5), self.0.online()).await;
            self.0.addr()
        };
        Ok(B64.encode(serde_json::to_vec(&addr)?))
    }
    pub async fn accept(&self) -> Result<Link> {
        let incoming = self.0.accept().await.context("listener closed")?;
        Ok(Link(
            tokio::time::timeout(Duration::from_secs(8), incoming.into_future()).await??,
        ))
    }
    /// The only early data allowed is a fixed, read-only discovery request.
    /// Never accept a caller-supplied request here. Attach transfers a writer.
    pub async fn discover(&self, ticket: &str) -> Result<String> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let dial = self
            .0
            .connect_with_opts(addr, ALPN, Default::default())
            .await?;
        let (conn, early) = match dial.into_0rtt() {
            Err(normal) => (normal.await?, None),
            Ok(attempt) => {
                let sent = async {
                    let (mut tx, rx) = attempt.open_bi().await?;
                    crate::write(
                        &mut tx,
                        crate::HELLO,
                        &serde_json::to_vec(&crate::Request::Discover)?,
                    )
                    .await?;
                    tx.finish()?;
                    Ok::<_, anyhow::Error>(rx)
                }
                .await;
                match attempt.handshake_completed().await? {
                    ZeroRttStatus::Accepted(conn) => (conn, Some(sent?)),
                    ZeroRttStatus::Rejected(conn) => (conn, None),
                }
            }
        };
        ensure!(conn.remote_id() == id, "host identity changed");
        let link = Link(conn);
        let mut input: Reader = match early {
            Some(rx) => Box::new(rx),
            None => {
                let (rx, mut tx) = link.outgoing().await?;
                crate::request(&mut tx, &crate::Request::Discover).await?;
                rx
            }
        };
        let result = crate::response(&mut input).await;
        link.close();
        result
    }

    pub async fn dial(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, ALPN).await
    }
    pub async fn preview(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, FORWARD).await
    }
    pub async fn exec(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, crate::exec::ALPN).await
    }
    async fn connect(&self, ticket: &str, protocol: &[u8]) -> Result<Link> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let conn = self.0.connect(addr, protocol).await?;
        ensure!(conn.remote_id() == id, "host identity changed");
        Ok(Link(conn))
    }
    pub async fn close(&self) {
        self.0.close().await
    }
}
impl Link {
    pub fn is_preview(&self) -> bool {
        self.0.alpn() == FORWARD
    }
    pub fn is_exec(&self) -> bool {
        self.0.alpn() == crate::exec::ALPN
    }
    pub fn path_events(&self) -> iroh::endpoint::PathEventStream {
        self.0.path_events()
    }
    pub fn path_counts(&self) -> (u8, u8) {
        let paths = self.0.paths();
        (
            paths.iter().filter(|p| p.is_ip()).count() as u8,
            paths.iter().filter(|p| p.is_relay()).count() as u8,
        )
    }
    pub fn metrics(&self) -> (u8, u64, u64, u64, u64, u64) {
        let stats = self.0.stats();
        let paths = self.0.paths();
        let (route, rtt) = paths
            .iter()
            .find(|path| path.is_selected())
            .map_or((0, 0), |path| {
                (
                    if path.is_ip() {
                        1
                    } else if path.is_relay() {
                        2
                    } else {
                        0
                    },
                    path.rtt().as_millis() as u64,
                )
            });
        (
            route,
            rtt,
            stats.udp_tx.bytes,
            stats.udp_rx.bytes,
            stats.sent_packets,
            stats.lost_packets,
        )
    }
    pub fn peer(&self) -> String {
        self.0.remote_id().to_string()
    }
    pub async fn incoming(&self) -> Result<(Reader, Writer)> {
        let (tx, rx) = self.0.accept_bi().await?;
        Ok((Box::new(rx), Box::new(tx)))
    }
    pub async fn outgoing(&self) -> Result<(Reader, Writer)> {
        let (tx, rx) = self.0.open_bi().await?;
        Ok((Box::new(rx), Box::new(tx)))
    }
    pub fn close(&self) {
        self.0.close(0u32.into(), b"detached")
    }
    pub async fn closed(&self) {
        self.0.closed().await;
    }
}
