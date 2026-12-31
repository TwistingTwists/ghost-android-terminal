mod auth_tests;
mod http_tests;
mod origin_tests;
mod pairing_tests;
mod ws_tests;

use crate::{Access, State};
use anyhow::{Context, Result, bail};
use std::{
    collections::HashMap,
    net::SocketAddr,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::watch,
    task::JoinHandle,
    time::timeout,
};

pub(crate) const WAIT: Duration = Duration::from_secs(5);
pub(crate) const TEST_HOST: &str = "127.0.0.1:7681";
pub(crate) const TEST_ORIGIN: &str = "http://127.0.0.1:7681";

pub(crate) fn temp_state() -> Result<(tempfile::TempDir, State)> {
    let temp = tempfile::tempdir()?;
    let devices = temp.path().join("devices");
    std::fs::create_dir_all(&devices)?;
    let state = Arc::new(Mutex::new(Access {
        previews: HashMap::new(),
        next_grant_id: 0,
        home: temp.path().to_path_buf(),
        dir: devices,
        trusted: HashMap::new(),
        invite: None,
        invite_seq: 0,
        rendezvous: None,
        pending: None,
        sessions: HashMap::new(),
        inbox_hashes: HashMap::new(),
        offer_signals: HashMap::new(),
        offer_watchers: HashMap::new(),
        next_watcher_id: 0,
    }));
    Ok((temp, state))
}

pub(crate) fn peer_and_secret(seed: u8) -> (String, String) {
    let secret = format!("{seed:02x}").repeat(32);
    let peer = crate::web::auth::sha256_hex(secret.as_bytes());
    (peer, secret)
}

pub(crate) fn trust(state: &State, peer: &str) -> Result<()> {
    let mut access = state.lock().unwrap();
    std::fs::write(access.dir.join(peer), b"approved")?;
    access
        .trusted
        .insert(peer.to_owned(), watch::channel(true).0);
    Ok(())
}

/// Issue a full `ghost1.<ticket>.<token>` invitation through the local path.
pub(crate) fn invite(state: &State) -> Result<String> {
    let mut access = state.lock().unwrap();
    crate::local(&mut access, &crate::Request::Invite, "ticket")
}

pub(crate) fn invite_token(invite: &str) -> &str {
    invite.rsplit_once('.').map_or(invite, |(_, token)| token)
}

pub(crate) fn pending_live(state: &State, peer: &str) -> bool {
    state
        .lock()
        .unwrap()
        .pending
        .as_ref()
        .is_some_and(|pending| pending.peer == peer && pending.tx.receiver_count() > 0)
}

pub(crate) async fn wait_until(mut condition: impl FnMut() -> bool) -> bool {
    timeout(WAIT, async {
        loop {
            if condition() {
                return;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .is_ok()
}

pub(crate) struct TestServer {
    pub(crate) addr: SocketAddr,
    task: JoinHandle<()>,
}

impl TestServer {
    pub(crate) async fn start(state: State, config: crate::web::WebConfig) -> Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let addr = listener.local_addr()?;
        let app = crate::web::router(state, config);
        let task = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        Ok(Self { addr, task })
    }

    /// Bind an ephemeral loopback port with the production default Host
    /// allowlist; tests send TEST_HOST/TEST_ORIGIN headers to it.
    pub(crate) async fn start_local(state: State) -> Result<Self> {
        Self::start_local_timeouts(state, crate::APPROVAL_TTL, crate::web::PAIR_BODY_TIMEOUT).await
    }

    pub(crate) async fn start_local_with(state: State, pairing_timeout: Duration) -> Result<Self> {
        Self::start_local_timeouts(state, pairing_timeout, crate::web::PAIR_BODY_TIMEOUT).await
    }

    pub(crate) async fn start_local_timeouts(
        state: State,
        pairing_timeout: Duration,
        pair_body_timeout: Duration,
    ) -> Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let addr = listener.local_addr()?;
        let mut config = crate::web::WebConfig::new(None)?;
        config.pairing_timeout = pairing_timeout;
        config.pair_body_timeout = pair_body_timeout;
        let app = crate::web::router(state, config);
        let task = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        Ok(Self { addr, task })
    }

    pub(crate) async fn stop(mut self) {
        self.task.abort();
        let _ = (&mut self.task).await;
    }
}

impl Drop for TestServer {
    fn drop(&mut self) {
        self.task.abort();
    }
}

#[derive(Debug)]
pub(crate) struct Reply {
    pub(crate) status: u16,
    pub(crate) headers: Vec<(String, String)>,
    pub(crate) body: Vec<u8>,
}

impl Reply {
    pub(crate) fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }
}

fn parse_reply(raw: &[u8]) -> Result<Reply> {
    let split = raw
        .windows(4)
        .position(|window| window == b"\r\n\r\n")
        .context("HTTP response missing header terminator")?;
    let head = std::str::from_utf8(&raw[..split])?;
    let mut lines = head.split("\r\n");
    let status_line = lines.next().context("missing HTTP status line")?;
    let status = status_line
        .split_whitespace()
        .nth(1)
        .context("missing HTTP status")?
        .parse::<u16>()?;
    let headers = lines
        .filter_map(|line| line.split_once(':'))
        .map(|(key, value)| (key.trim().to_ascii_lowercase(), value.trim().to_owned()))
        .collect();
    Ok(Reply {
        status,
        headers,
        body: raw[split + 4..].to_vec(),
    })
}

/// Minimal raw HTTP/1.1 client so tests control Host, Origin, Cookie and can
/// close a connection mid-request without an HTTP client abstraction.
pub(crate) async fn http(
    addr: SocketAddr,
    method: &str,
    path: &str,
    headers: &[(&str, &str)],
    body: &[u8],
) -> Result<Reply> {
    let mut stream = TcpStream::connect(addr).await?;
    let mut request = format!("{method} {path} HTTP/1.1\r\n");
    let has_host = headers
        .iter()
        .any(|(key, _)| key.eq_ignore_ascii_case("host"));
    if !has_host {
        request.push_str(&format!("Host: {addr}\r\n"));
    }
    request.push_str("Connection: close\r\n");
    for (key, value) in headers {
        request.push_str(&format!("{key}: {value}\r\n"));
    }
    if method != "GET" || !body.is_empty() {
        request.push_str(&format!("Content-Length: {}\r\n", body.len()));
    }
    request.push_str("\r\n");
    stream.write_all(request.as_bytes()).await?;
    stream.write_all(body).await?;
    stream.flush().await?;
    let mut raw = Vec::new();
    timeout(WAIT, stream.read_to_end(&mut raw)).await??;
    if raw.is_empty() {
        bail!("empty HTTP response");
    }
    parse_reply(&raw)
}
