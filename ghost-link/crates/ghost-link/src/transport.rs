//! Iroh only authenticates the peer identity. The server must authorize it before opening a PTY.
use crate::{ALPN, Reader, Writer};
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as B64};
use iroh::{
    Endpoint, EndpointAddr, SecretKey, TransportAddr,
    address_lookup::memory::MemoryLookup,
    endpoint::{Connection, ZeroRttStatus, presets},
};
mod lan;
use std::time::Duration;

const FORWARD: &[u8] = b"ghost/forward/1";
#[derive(Clone)]
pub struct Node {
    endpoint: Endpoint,
    recent: MemoryLookup,
}
pub struct Link(Connection);

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum RouteKind {
    Direct,
    // Preserve the public ghost doctor JSON vocabulary.
    #[serde(rename = "direct")]
    DirectPrivate,
    Relayed,
    Unknown,
}

impl RouteKind {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Direct => "direct",
            Self::DirectPrivate => "direct (private IP)",
            Self::Relayed => "relayed",
            Self::Unknown => "unknown",
        }
    }

    pub fn code(self) -> u8 {
        match self {
            Self::Direct => 1,
            Self::Relayed => 2,
            Self::DirectPrivate => 3,
            Self::Unknown => 0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
pub struct PathSummary {
    pub route: RouteKind,
    pub rtt_ms: Option<u64>,
    pub direct_paths: u8,
    pub relay_paths: u8,
}

fn classify_route(addr: &iroh::TransportAddr) -> RouteKind {
    match addr {
        TransportAddr::Ip(socket) if lan::private_ip(socket.ip()) => RouteKind::DirectPrivate,
        TransportAddr::Ip(_) => RouteKind::Direct,
        TransportAddr::Relay(_) => RouteKind::Relayed,
        _ => RouteKind::Unknown,
    }
}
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
    fn new(endpoint: Endpoint) -> Self {
        let recent = MemoryLookup::new();
        if let Ok(lookup) = endpoint.address_lookup() {
            lookup.add(recent.clone());
        }
        Self { endpoint, recent }
    }

    // Retain one authenticated direct address per host until this Node closes.
    // It supplements the saved ticket and lookup services, never replaces them.
    fn verified_link(&self, id: iroh::EndpointId, conn: Connection) -> Result<Link> {
        ensure!(conn.remote_id() == id, "host identity changed");
        if let Some(path) = conn.paths().iter().find(|p| p.is_selected())
            && let TransportAddr::Ip(addr) = path.remote_addr()
        {
            self.recent
                .set_endpoint_info(EndpointAddr::new(id).with_ip_addr(*addr));
        }
        Ok(Link(conn))
    }

    pub async fn online(&self) {
        let _ = tokio::time::timeout(Duration::from_secs(5), self.endpoint.online()).await;
    }
    pub async fn network_change(&self) {
        self.endpoint.network_change().await;
    }
    pub async fn client(key: &[u8; 32], ticket: &str) -> Result<Self> {
        if emulator_ticket(ticket)? {
            return Ok(Self::new(
                Endpoint::builder(presets::Minimal)
                    .secret_key(SecretKey::from_bytes(key))
                    .bind()
                    .await?,
            ));
        }
        Self::bind(key, false).await
    }
    pub async fn bind(key: &[u8; 32], local: bool) -> Result<Self> {
        Self::bind_endpoint(key, local, false).await
    }
    pub async fn host(key: &[u8; 32], emulator: bool) -> Result<Self> {
        Self::bind_endpoint(key, emulator, true).await
    }
    async fn bind_endpoint(key: &[u8; 32], local: bool, advertise: bool) -> Result<Self> {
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
        let node = Self::new(ep);
        if !local && let Err(err) = node.enable_lan(advertise) {
            eprintln!("Local discovery unavailable: {err}");
        }
        Ok(node)
    }
    pub async fn bind_rendezvous(key: &[u8; 32], local: bool) -> Result<Self> {
        let builder = if local {
            Endpoint::builder(presets::Minimal)
                .clear_ip_transports()
                .bind_addr("127.0.0.1:0")?
        } else {
            Endpoint::builder(presets::N0)
        };
        let ep = builder
            .secret_key(SecretKey::from_bytes(key))
            .alpns(vec![crate::pair_code::PAIR_CODE_ALPN.to_vec()])
            .bind()
            .await?;
        let node = Self::new(ep);
        if !local {
            node.online().await;
        }
        Ok(node)
    }
    pub fn loopback_ticket(&self) -> Result<String> {
        let port = self
            .endpoint
            .bound_sockets()
            .into_iter()
            .find(|a| a.is_ipv4() && a.ip().is_loopback())
            .context("No loopback listener")?
            .port();
        let addr =
            EndpointAddr::new(self.endpoint.id()).with_ip_addr(([127, 0, 0, 1], port).into());
        Ok(B64.encode(serde_json::to_vec(&addr)?))
    }
    pub fn ticket(&self, emulator: bool) -> Result<String> {
        let addr = if emulator {
            let port = self
                .endpoint
                .bound_sockets()
                .into_iter()
                .find(|a| a.is_ipv4())
                .context("no IPv4")?
                .port();
            EndpointAddr::new(self.endpoint.id()).with_ip_addr(([10, 0, 2, 2], port).into())
        } else {
            self.endpoint.addr()
        };
        Ok(B64.encode(serde_json::to_vec(&addr)?))
    }
    pub(crate) async fn accept_incoming(&self) -> Option<iroh::endpoint::Incoming> {
        self.endpoint.accept().await
    }
    pub(crate) async fn finish_incoming(incoming: iroh::endpoint::Incoming) -> Result<Link> {
        Ok(Link(incoming.into_future().await?))
    }
    pub async fn accept(&self) -> Result<Link> {
        let incoming = self.endpoint.accept().await.context("listener closed")?;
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
            .endpoint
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
        let link = self.verified_link(id, conn)?;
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
    pub async fn forward(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, FORWARD).await
    }
    pub async fn exec(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, crate::exec::ALPN).await
    }
    pub async fn dial_rendezvous_id(&self, endpoint_id: &str) -> Result<Link> {
        let id: iroh::EndpointId = endpoint_id.parse()?;
        let conn = self
            .endpoint
            .connect(id, crate::pair_code::PAIR_CODE_ALPN)
            .await?;
        ensure!(conn.remote_id() == id, "host identity changed");
        Ok(Link(conn))
    }
    pub async fn dial_rendezvous_ticket(&self, ticket: &str) -> Result<Link> {
        self.connect(ticket, crate::pair_code::PAIR_CODE_ALPN).await
    }
    async fn connect(&self, ticket: &str, protocol: &[u8]) -> Result<Link> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let conn = self.endpoint.connect(addr, protocol).await?;
        self.verified_link(id, conn)
    }
    pub async fn close(&self) {
        self.endpoint.close().await
    }
}
impl Link {
    pub fn is_preview(&self) -> bool {
        self.0.alpn() == FORWARD
    }
    pub fn is_exec(&self) -> bool {
        self.0.alpn() == crate::exec::ALPN
    }
    pub fn is_pair_code(&self) -> bool {
        self.0.alpn() == crate::pair_code::PAIR_CODE_ALPN
    }
    pub fn path_events(&self) -> iroh::endpoint::PathEventStream {
        self.0.path_events()
    }
    pub fn path_summary(&self) -> PathSummary {
        let paths = self.0.paths();
        let direct_paths = paths
            .iter()
            .filter(|p| p.is_ip())
            .count()
            .try_into()
            .unwrap_or(u8::MAX);
        let relay_paths = paths
            .iter()
            .filter(|p| p.is_relay())
            .count()
            .try_into()
            .unwrap_or(u8::MAX);
        let (route, rtt_ms) = paths.iter().find(|path| path.is_selected()).map_or(
            (RouteKind::Unknown, None),
            |path| {
                (
                    classify_route(path.remote_addr()),
                    Some(path.rtt().as_millis() as u64),
                )
            },
        );
        PathSummary {
            route,
            rtt_ms,
            direct_paths,
            relay_paths,
        }
    }
    pub fn metrics(&self) -> (PathSummary, u64, u64, u64, u64) {
        let stats = self.0.stats();
        (
            self.path_summary(),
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn route_kind_mapping_preserves_jni_wire_codes() {
        let classify = |addr: &str| classify_route(&iroh::TransportAddr::Ip(addr.parse().unwrap()));
        for addr in [
            "192.168.43.1:7",
            "10.0.0.1:7",
            "[::ffff:172.16.0.4]:7",
            "[fd00::5]:7",
        ] {
            assert_eq!(classify(addr), RouteKind::DirectPrivate);
        }
        for addr in ["127.0.0.1:7", "172.32.0.1:7", "[2001:db8::1]:7"] {
            assert_eq!(classify(addr), RouteKind::Direct);
        }
        let relay = iroh::TransportAddr::Relay("https://relay.invalid".parse().unwrap());
        assert_eq!(classify_route(&relay), RouteKind::Relayed);
        assert_eq!(
            serde_json::to_value(RouteKind::DirectPrivate).unwrap(),
            "direct"
        );

        assert_eq!(RouteKind::Direct.code(), 1);
        assert_eq!(RouteKind::Relayed.code(), 2);
        assert_eq!(RouteKind::DirectPrivate.code(), 3);
        assert_eq!(RouteKind::Unknown.code(), 0);

        assert_eq!(RouteKind::Direct.as_str(), "direct");
        assert_eq!(RouteKind::Relayed.as_str(), "relayed");
        assert_eq!(RouteKind::Unknown.as_str(), "unknown");
    }
}
