//! Iroh only authenticates the peer identity. The server must authorize it before opening a PTY.
use crate::{ALPN, Reader, Writer};
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use iroh::{
    Endpoint, EndpointAddr, SecretKey,
    endpoint::{Connection, presets},
};
use std::time::Duration;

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
impl Node {
    pub async fn client(key: &[u8; 32], ticket: &str) -> Result<Self> {
        let addr = decode(ticket)?;
        if addr.addrs.len() == 1
            && addr
                .ip_addrs()
                .any(|a| a.ip() == std::net::Ipv4Addr::new(10, 0, 2, 2))
        {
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
            .alpns(vec![ALPN.to_vec()])
            .bind()
            .await?;
        Ok(Self(ep))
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
    pub async fn dial(&self, ticket: &str) -> Result<Link> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let conn = self.0.connect(addr, ALPN).await?;
        ensure!(conn.remote_id() == id, "host identity changed");
        Ok(Link(conn))
    }
    pub async fn close(&self) {
        self.0.close().await
    }
}
impl Link {
    pub fn metrics(&self) -> (u8, u64, u64, u64) {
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
        (route, rtt, stats.udp_tx.bytes, stats.udp_rx.bytes)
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
