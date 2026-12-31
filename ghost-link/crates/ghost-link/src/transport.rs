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
pub struct Link(Connection, Protocol);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Protocol {
    Terminal,
    Forward,
    Exec,
    PairCode,
}

impl Protocol {
    const HOST: [Self; 3] = [Self::Terminal, Self::Forward, Self::Exec];
    fn alpn(self) -> &'static [u8] {
        match self {
            Self::Terminal => ALPN,
            Self::Forward => FORWARD,
            Self::Exec => crate::exec::ALPN,
            Self::PairCode => crate::PAIR_CODE_ALPN,
        }
    }

    fn negotiated(bytes: &[u8]) -> Result<Self> {
        Self::HOST
            .into_iter()
            .chain([Self::PairCode])
            .find(|p| p.alpn() == bytes)
            .context("unsupported Ghost Link protocol")
    }
}

pub struct Incoming(iroh::endpoint::Incoming);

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
const EMULATOR_HOST: std::net::Ipv4Addr = std::net::Ipv4Addr::new(10, 0, 2, 2);

fn encode(addr: &EndpointAddr) -> Result<String> {
    Ok(B64.encode(serde_json::to_vec(addr)?))
}
fn decode(ticket: &str) -> Result<EndpointAddr> {
    ensure!(ticket.len() <= 4096, "invalid address");
    Ok(serde_json::from_slice(&B64.decode(ticket)?)?)
}
pub fn emulator_ticket(ticket: &str) -> Result<bool> {
    let addr = decode(ticket)?;
    Ok(addr.addrs.len() == 1 && addr.ip_addrs().any(|a| a.ip() == EMULATOR_HOST))
}
async fn send_early_discovery(
    attempt: &iroh::endpoint::OutgoingZeroRttConnection,
) -> Result<Reader> {
    let (mut tx, rx) = attempt.open_bi().await?;
    crate::write(
        &mut tx,
        crate::HELLO,
        &serde_json::to_vec(&crate::Request::Discover)?,
    )
    .await?;
    tx.finish()?;
    Ok(Box::new(rx))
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
        self.remember_direct_path(&conn);
        Link::negotiated(conn)
    }

    fn remember_direct_path(&self, conn: &Connection) {
        if let Some(path) = conn.paths().iter().find(|p| p.is_selected())
            && let TransportAddr::Ip(addr) = path.remote_addr()
        {
            self.recent
                .set_endpoint_info(EndpointAddr::new(conn.remote_id()).with_ip_addr(*addr));
        }
    }

    async fn online(&self) {
        let _ = tokio::time::timeout(Duration::from_secs(5), self.endpoint.online()).await;
    }
    pub async fn network_change(&self) {
        self.endpoint.network_change().await;
    }
    /// Force a transport rebind and QUIC local-address change even when the OS
    /// reports no interface change.
    pub async fn force_network_change(&self) {
        self.endpoint.force_network_change().await;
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
        let node = Self::bind_endpoint(key, emulator, true).await?;
        if !emulator {
            node.online().await;
        }
        Ok(node)
    }
    async fn bind_endpoint(key: &[u8; 32], local: bool, advertise: bool) -> Result<Self> {
        let node = Self::listen(key, local, &Protocol::HOST).await?;
        if !local && let Err(err) = node.enable_lan(advertise) {
            eprintln!("Local discovery unavailable: {err}");
        }
        Ok(node)
    }
    async fn listen(key: &[u8; 32], local: bool, protocols: &[Protocol]) -> Result<Self> {
        let builder = if local {
            Endpoint::builder(presets::Minimal)
                .clear_ip_transports()
                .bind_addr("127.0.0.1:0")?
        } else {
            Endpoint::builder(presets::N0)
        };
        let ep = builder
            .secret_key(SecretKey::from_bytes(key))
            .alpns(protocols.iter().map(|p| p.alpn().to_vec()).collect())
            .bind()
            .await?;
        Ok(Self::new(ep))
    }
    pub async fn bind_rendezvous(key: &[u8; 32], local: bool) -> Result<Self> {
        let node = Self::listen(key, local, &[Protocol::PairCode]).await?;
        if !local {
            node.online().await;
        }
        Ok(node)
    }
    fn ipv4_ticket(&self, ip: std::net::Ipv4Addr) -> Result<String> {
        let socket = self
            .endpoint
            .bound_sockets()
            .into_iter()
            .find(|a| a.is_ipv4() && (!ip.is_loopback() || a.ip().is_loopback()))
            .context("No matching IPv4 listener")?;
        encode(&EndpointAddr::new(self.endpoint.id()).with_ip_addr((ip, socket.port()).into()))
    }
    pub fn loopback_ticket(&self) -> Result<String> {
        self.ipv4_ticket(std::net::Ipv4Addr::LOCALHOST)
    }
    pub fn ticket(&self, emulator: bool) -> Result<String> {
        if emulator {
            self.ipv4_ticket(EMULATOR_HOST)
        } else {
            encode(&self.endpoint.addr())
        }
    }
    pub async fn accept_incoming(&self) -> Option<Incoming> {
        self.endpoint.accept().await.map(Incoming)
    }
    pub async fn finish_incoming(incoming: Incoming) -> Result<Link> {
        Link::negotiated(incoming.0.into_future().await?)
    }
    pub async fn accept(&self) -> Result<Link> {
        let incoming = self.accept_incoming().await.context("listener closed")?;
        tokio::time::timeout(Duration::from_secs(8), Self::finish_incoming(incoming)).await?
    }
    /// The only early data allowed is a fixed, read-only discovery request.
    /// Never accept a caller-supplied request here. Attach transfers a writer.
    pub async fn discover(&self, ticket: &str) -> Result<String> {
        let (link, early) = self.open_discovery(ticket).await?;
        let mut input: Reader = match early {
            Some(rx) => rx,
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

    async fn open_discovery(&self, ticket: &str) -> Result<(Link, Option<Reader>)> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let dial = self
            .endpoint
            .connect_with_opts(addr, ALPN, Default::default())
            .await?;
        let (conn, early) = match dial.into_0rtt() {
            Err(normal) => (normal.await?, None),
            Ok(attempt) => {
                let sent = send_early_discovery(&attempt).await;
                match attempt.handshake_completed().await? {
                    ZeroRttStatus::Accepted(conn) => (conn, Some(sent?)),
                    ZeroRttStatus::Rejected(conn) => (conn, None),
                }
            }
        };
        let link = self.verified_link(id, conn)?;
        Ok((link, early))
    }
    pub(crate) async fn dial_rendezvous_id(&self, endpoint_id: &str) -> Result<Link> {
        let id: iroh::EndpointId = endpoint_id.parse()?;
        let conn = self.endpoint.connect(id, crate::PAIR_CODE_ALPN).await?;
        ensure!(conn.remote_id() == id, "host identity changed");
        Link::negotiated(conn)
    }
    pub async fn connect(&self, ticket: &str, protocol: Protocol) -> Result<Link> {
        let addr = decode(ticket)?;
        let id = addr.id;
        let conn = self.endpoint.connect(addr, protocol.alpn()).await?;
        self.verified_link(id, conn)
    }
    pub async fn close(&self) {
        self.endpoint.close().await
    }
}
impl Link {
    fn negotiated(conn: Connection) -> Result<Self> {
        let protocol = Protocol::negotiated(conn.alpn())?;
        Ok(Self(conn, protocol))
    }
    pub fn protocol(&self) -> Protocol {
        self.1
    }
    pub fn path_events(&self) -> iroh::endpoint::PathEventStream {
        self.0.path_events()
    }
    pub fn path_summary(&self) -> PathSummary {
        PathSummary::snapshot(&self.0)
    }
}
impl PathSummary {
    fn snapshot(connection: &Connection) -> Self {
        let paths = connection.paths();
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
}
impl Link {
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

    #[test]
    fn host_protocols_are_distinct_from_pairing_and_unknown_services() {
        for protocol in Protocol::HOST.into_iter().chain([Protocol::PairCode]) {
            assert_eq!(Protocol::negotiated(protocol.alpn()).unwrap(), protocol);
        }
        assert!(!Protocol::HOST.contains(&Protocol::PairCode));
        assert!(Protocol::negotiated(b"ghost/unknown/1").is_err());
    }
}
