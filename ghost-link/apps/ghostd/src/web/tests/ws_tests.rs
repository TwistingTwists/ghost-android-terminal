use super::*;
use crate::web::auth::COOKIE_HTTP;
use crate::web::ws::MAX_WS_INBOUND;
use anyhow::{Context, ensure};
use axum::http::StatusCode;
use futures_util::{SinkExt, StreamExt};
use ghost_link::sync::Cursor;
use ghost_link::{DATA, DELTA, DETACH, ERROR, FULL, HEAD, HELLO, OK, PING, PONG, RESIZE, Request};
use tokio::net::TcpStream;
use tokio_tungstenite::{
    MaybeTlsStream, WebSocketStream, connect_async,
    tungstenite::{
        Bytes, Error as WsError, Message,
        client::IntoClientRequest,
        http::{Request as WsRequest, Uri as WsUri},
    },
};

type Client = WebSocketStream<MaybeTlsStream<TcpStream>>;

fn ws_request(
    addr: SocketAddr,
    host: &str,
    origin: Option<&str>,
    cookie: Option<&str>,
    fetch_site: Option<&str>,
) -> WsRequest<()> {
    let uri: WsUri = format!("ws://{addr}/ws").parse().unwrap();
    let mut request: WsRequest<()> = uri.into_client_request().unwrap();
    let headers = request.headers_mut();
    headers.insert("Host", host.parse().unwrap());
    if let Some(origin) = origin {
        headers.insert("Origin", origin.parse().unwrap());
    }
    if let Some(cookie) = cookie {
        headers.insert("Cookie", cookie.parse().unwrap());
    }
    if let Some(fetch_site) = fetch_site {
        headers.insert("Sec-Fetch-Site", fetch_site.parse().unwrap());
    }
    request
}

async fn rejected_status(
    addr: SocketAddr,
    host: &str,
    origin: Option<&str>,
    cookie: Option<&str>,
    fetch_site: Option<&str>,
) -> u16 {
    match connect_async(ws_request(addr, host, origin, cookie, fetch_site)).await {
        Ok((_stream, response)) => response.status().as_u16(),
        Err(WsError::Http(response)) => response.status().as_u16(),
        Err(other) => panic!("unexpected WebSocket error: {other}"),
    }
}

async fn connect_authed(server: &TestServer, peer: &str, secret: &str) -> Result<WsClient> {
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    let request = ws_request(addr, &host, Some(&origin), Some(&cookie), None);
    let (stream, response) = connect_async(request).await.context("WS connect")?;
    assert_eq!(response.status(), StatusCode::SWITCHING_PROTOCOLS);
    Ok(WsClient::new(stream))
}

fn frame(kind: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + payload.len());
    out.push(kind);
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    out
}

fn hello(request: &Request) -> Vec<u8> {
    frame(HELLO, &serde_json::to_vec(request).unwrap())
}

fn frame_limit(kind: u8) -> usize {
    match kind {
        ghost_link::SNAPSHOT | FULL | DELTA => ghost_link::MAX_FRAME,
        DATA => 65536,
        RESIZE => 4,
        PING | PONG | DETACH | ghost_link::REFRESH => 0,
        _ => 8192,
    }
}

enum FrameEvent {
    Frame(u8, Vec<u8>),
    Closed,
}

struct WsClient {
    stream: Client,
    pending: Vec<u8>,
}

impl WsClient {
    fn new(stream: Client) -> Self {
        Self {
            stream,
            pending: Vec::new(),
        }
    }

    async fn send_binary(&mut self, bytes: &[u8]) -> Result<()> {
        self.stream.send(Message::binary(bytes.to_vec())).await?;
        Ok(())
    }

    async fn send_frame(&mut self, kind: u8, payload: &[u8]) -> Result<()> {
        self.send_binary(&frame(kind, payload)).await
    }

    async fn send_hello(&mut self, request: &Request) -> Result<()> {
        self.send_binary(&hello(request)).await
    }

    async fn recv(&mut self) -> Result<Option<Message>> {
        match timeout(WAIT, self.stream.next())
            .await
            .context("WS receive timed out")?
        {
            Some(Ok(message)) => Ok(Some(message)),
            Some(Err(error)) => Err(error.into()),
            None => Ok(None),
        }
    }

    fn take_frame(&mut self) -> Result<Option<(u8, Vec<u8>)>> {
        if self.pending.len() < 5 {
            return Ok(None);
        }
        let kind = self.pending[0];
        let len = u32::from_be_bytes([
            self.pending[1],
            self.pending[2],
            self.pending[3],
            self.pending[4],
        ]) as usize;
        if len > frame_limit(kind) {
            bail!("server frame kind {kind} exceeds limit: {len}");
        }
        if self.pending.len() < 5 + len {
            return Ok(None);
        }
        let payload = self.pending[5..5 + len].to_vec();
        self.pending.drain(..5 + len);
        Ok(Some((kind, payload)))
    }

    async fn next_event(&mut self) -> Result<FrameEvent> {
        loop {
            if let Some((kind, payload)) = self.take_frame()? {
                return Ok(FrameEvent::Frame(kind, payload));
            }
            let Some(message) = self.recv().await? else {
                return Ok(FrameEvent::Closed);
            };
            match message {
                Message::Binary(bytes) => self.pending.extend_from_slice(&bytes),
                Message::Ping(_) | Message::Pong(_) => {}
                Message::Close(_) => return Ok(FrameEvent::Closed),
                Message::Text(_) => bail!("server sent an unexpected text WebSocket message"),
                Message::Frame(_) => {}
            }
        }
    }

    async fn expect_frame(&mut self, expected: u8) -> Result<Vec<u8>> {
        match self.next_event().await? {
            FrameEvent::Frame(kind, payload) if kind == expected => Ok(payload),
            FrameEvent::Frame(kind, _) => bail!("expected frame {expected}, got {kind}"),
            FrameEvent::Closed => bail!("closed before frame {expected}"),
        }
    }
}

async fn wait_closed(client: &mut WsClient) -> Result<()> {
    timeout(WAIT, async {
        loop {
            match client.stream.next().await {
                None | Some(Err(_)) | Some(Ok(Message::Close(_))) => return,
                Some(Ok(_)) => {}
            }
        }
    })
    .await
    .context("WebSocket did not close promptly")?;
    Ok(())
}

struct SyncHeader {
    flags: u8,
    offset: u64,
    generation: String,
    cols: u16,
    rows: u16,
}

fn sync_header(payload: &[u8]) -> Result<SyncHeader> {
    ensure!(payload.len() >= 56, "sync frame too short");
    let cols = u16::from_be_bytes([payload[52], payload[53]]);
    let rows = u16::from_be_bytes([payload[54], payload[55]]);
    Ok(SyncHeader {
        flags: payload[0],
        offset: u64::from_be_bytes(payload[1..9].try_into().unwrap()),
        generation: String::from_utf8(payload[9..52].to_vec())?,
        cols,
        rows,
    })
}

fn contains(haystack: &[u8], needle: &[u8]) -> bool {
    haystack
        .windows(needle.len())
        .any(|window| window == needle)
}

fn sync_request(id: &str, create: bool, cursor: Option<Cursor>) -> Request {
    Request::Sync {
        id: id.to_owned(),
        create,
        cursor,
        images: false,
    }
}

fn terminate_all(state: &State) {
    for session in state.lock().unwrap().sessions.values() {
        let _ = session.terminate();
    }
}

#[tokio::test]
async fn ws_requires_origin_and_cookie_and_answers_ping_and_discover() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x51);
    let (untrusted_peer, untrusted_secret) = peer_and_secret(0x52);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    let untrusted = format!("{COOKIE_HTTP}={untrusted_peer}.{untrusted_secret}");

    assert_eq!(
        rejected_status(addr, &host, Some(&origin), None, None).await,
        401
    );
    assert_eq!(
        rejected_status(addr, &host, Some(&origin), Some(&untrusted), None).await,
        403
    );
    assert_eq!(
        rejected_status(addr, &host, None, Some(&cookie), None).await,
        403
    );
    assert_eq!(
        rejected_status(
            addr,
            &host,
            Some("http://evil.example"),
            Some(&cookie),
            None
        )
        .await,
        403
    );
    assert_eq!(
        rejected_status(
            addr,
            &host,
            Some(&origin),
            Some(&cookie),
            Some("cross-site")
        )
        .await,
        403
    );
    assert_eq!(
        rejected_status(addr, "evil.example", Some(&origin), Some(&cookie), None).await,
        403
    );

    let mut ws = connect_authed(&server, &peer, &secret).await?;
    // A WebSocket Ping gets a Pong even while no Ghost Link frame is pending.
    ws.stream
        .send(Message::Ping(Bytes::from_static(b"ping-payload")))
        .await?;
    let pong = timeout(WAIT, async {
        loop {
            match ws.recv().await? {
                Some(Message::Pong(payload)) => return Ok::<_, anyhow::Error>(payload),
                Some(Message::Binary(_)) => {}
                Some(_) => {}
                None => bail!("closed before Pong"),
            }
        }
    })
    .await??;
    assert_eq!(&pong[..], b"ping-payload");

    // Discover is the existing framed request and returns an empty OK list.
    ws.send_hello(&Request::Discover).await?;
    assert_eq!(ws.expect_frame(OK).await?, Vec::<u8>::new());
    assert!(matches!(ws.next_event().await?, FrameEvent::Closed));
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_sync_shell_echo_resize_ping_detach_then_delta_and_full() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x53);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;

    let mut ws = connect_authed(&server, &peer, &secret).await?;
    ws.send_hello(&sync_request("web-shell", true, None))
        .await?;
    let generation = String::from_utf8(ws.expect_frame(OK).await?)?;
    assert_eq!(generation.len(), 43);
    let full = ws.expect_frame(FULL).await?;
    let header = sync_header(&full)?;
    assert_eq!(header.generation, generation);
    assert_eq!((header.cols, header.rows), (80, 24));
    let mut cursor = Cursor {
        generation: generation.clone(),
        offset: header.offset,
        cols: header.cols,
        rows: header.rows,
    };

    // Type into the shell and observe the PTY output through DATA frames.
    ws.send_frame(DATA, b"echo web-probe-53\r").await?;
    let mut output = Vec::new();
    timeout(WAIT, async {
        while !contains(&output, b"web-probe-53") {
            match ws.next_event().await? {
                FrameEvent::Frame(DATA, payload) => {
                    cursor.offset += payload.len() as u64;
                    output.extend_from_slice(&payload);
                }
                FrameEvent::Frame(kind, _) => bail!("unexpected frame {kind}"),
                FrameEvent::Closed => bail!("closed before echo output"),
            }
        }
        Ok::<_, anyhow::Error>(())
    })
    .await??;

    // Resizing invalidates the journal barrier; resize, update the browser
    // cursor geometry, then ping and drain DATA until the reported head.
    let resize = [(100u16).to_be_bytes(), (30u16).to_be_bytes()].concat();
    ws.send_frame(RESIZE, &resize).await?;
    cursor.cols = 100;
    cursor.rows = 30;
    ws.send_frame(PING, &[]).await?;
    let mut head = None;
    timeout(WAIT, async {
        loop {
            match ws.next_event().await? {
                FrameEvent::Frame(DATA, payload) => cursor.offset += payload.len() as u64,
                FrameEvent::Frame(HEAD, payload) => {
                    ensure!(payload.len() == 8, "HEAD must be 8 bytes");
                    head = Some(u64::from_be_bytes(payload.try_into().unwrap()));
                }
                FrameEvent::Frame(PONG, payload) => {
                    ensure!(payload.is_empty(), "PONG must be empty");
                    break;
                }
                FrameEvent::Frame(kind, _) => bail!("unexpected frame {kind}"),
                FrameEvent::Closed => bail!("closed before PONG"),
            }
        }
        Ok::<_, anyhow::Error>(())
    })
    .await??;
    let head = head.context("PING did not return HEAD")?;
    while cursor.offset < head {
        match ws.next_event().await? {
            FrameEvent::Frame(DATA, payload) => cursor.offset += payload.len() as u64,
            FrameEvent::Frame(kind, _) => bail!("unexpected frame {kind} while draining"),
            FrameEvent::Closed => bail!("closed while draining"),
        }
    }

    // Explicit DETACH closes the WebSocket but keeps the PTY session alive.
    ws.send_frame(DETACH, &[]).await?;
    wait_closed(&mut ws).await?;
    {
        let access = state.lock().unwrap();
        let session = access.sessions.get("web-shell").context("session gone")?;
        assert!(!session.ended.load(std::sync::atomic::Ordering::Acquire));
    }

    // Reconnect with the matching cursor and geometry resumes with DELTA and
    // never replays input typed before the cursor.
    let mut resumed = connect_authed(&server, &peer, &secret).await?;
    resumed
        .send_hello(&sync_request("web-shell", false, Some(cursor.clone())))
        .await?;
    assert_eq!(
        String::from_utf8(resumed.expect_frame(OK).await?)?,
        generation
    );
    let delta = resumed.expect_frame(DELTA).await?;
    let delta_header = sync_header(&delta)?;
    assert_eq!(delta_header.generation, generation);
    assert_eq!((delta_header.cols, delta_header.rows), (100, 30));
    assert!(delta_header.offset >= cursor.offset);
    assert!(!contains(&delta[56..], b"echo web-probe-53"));
    resumed.stream.send(Message::Close(None)).await?;
    wait_closed(&mut resumed).await?;

    // A stale generation forces FULL with the gap flag and a full snapshot.
    let mut wrong_gen = connect_authed(&server, &peer, &secret).await?;
    let bad_cursor = Cursor {
        generation: "x".repeat(43),
        ..cursor.clone()
    };
    wrong_gen
        .send_hello(&sync_request("web-shell", false, Some(bad_cursor)))
        .await?;
    assert_eq!(
        String::from_utf8(wrong_gen.expect_frame(OK).await?)?,
        generation
    );
    let full = wrong_gen.expect_frame(FULL).await?;
    let full_header = sync_header(&full)?;
    assert_eq!(full_header.flags & 1, 1, "stale generation must set gap");
    assert_eq!(full_header.generation, generation);
    assert_eq!((full_header.cols, full_header.rows), (100, 30));

    // An out-of-range offset also forces FULL.
    let mut wrong_offset = connect_authed(&server, &peer, &secret).await?;
    let bad_offset = Cursor {
        offset: u64::MAX,
        ..cursor.clone()
    };
    wrong_offset
        .send_hello(&sync_request("web-shell", false, Some(bad_offset)))
        .await?;
    assert_eq!(
        String::from_utf8(wrong_offset.expect_frame(OK).await?)?,
        generation
    );
    let full = wrong_offset.expect_frame(FULL).await?;
    assert_eq!(sync_header(&full)?.flags & 1, 1);

    terminate_all(&state);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_message_boundaries_zero_length_and_coalesced_frames() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x54);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;

    // One HELLO frame split across three WebSocket binary messages.
    let discover = frame(HELLO, &serde_json::to_vec(&Request::Discover)?);
    let cuts = [1, 4, discover.len()];
    let mut split = connect_authed(&server, &peer, &secret).await?;
    let mut start = 0;
    for end in cuts {
        split.send_binary(&discover[start..end]).await?;
        start = end;
    }
    assert_eq!(split.expect_frame(OK).await?, Vec::<u8>::new());

    // A zero-length binary message is not EOF: the next frame still arrives.
    let mut empty = connect_authed(&server, &peer, &secret).await?;
    empty.send_binary(&[]).await?;
    empty.send_binary(&discover).await?;
    assert_eq!(empty.expect_frame(OK).await?, Vec::<u8>::new());

    // Three frames coalesced into one WebSocket binary message.
    let mut combined = connect_authed(&server, &peer, &secret).await?;
    let mut batch = hello(&sync_request("combo", true, None));
    batch.extend_from_slice(&frame(
        RESIZE,
        &[(90u16).to_be_bytes(), (25u16).to_be_bytes()].concat(),
    ));
    batch.extend_from_slice(&frame(PING, &[]));
    combined.send_binary(&batch).await?;
    assert_eq!(combined.expect_frame(OK).await?.len(), 43);
    assert!(matches!(
        combined.next_event().await?,
        FrameEvent::Frame(FULL, _)
    ));
    let mut saw_head = false;
    let mut saw_pong = false;
    timeout(WAIT, async {
        while !(saw_head && saw_pong) {
            match combined.next_event().await? {
                FrameEvent::Frame(DATA, _) => {}
                FrameEvent::Frame(HEAD, payload) => {
                    ensure!(payload.len() == 8, "HEAD length");
                    saw_head = true;
                }
                FrameEvent::Frame(PONG, payload) => {
                    ensure!(payload.is_empty(), "PONG empty");
                    saw_pong = true;
                }
                FrameEvent::Frame(kind, _) => bail!("unexpected frame {kind}"),
                FrameEvent::Closed => bail!("closed before PONG"),
            }
        }
        Ok::<_, anyhow::Error>(())
    })
    .await??;
    terminate_all(&state);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_text_close_mid_frame_and_oversized_messages_terminate() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x55);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state).await?;

    // Text is a protocol error and closes the connection.
    let mut text = connect_authed(&server, &peer, &secret).await?;
    text.stream.send(Message::text("not-a-frame")).await?;
    wait_closed(&mut text).await?;

    // Close sent in the middle of a length-prefixed frame closes promptly.
    let mut partial = connect_authed(&server, &peer, &secret).await?;
    let discover = frame(HELLO, &serde_json::to_vec(&Request::Discover)?);
    partial.send_binary(&discover[..3]).await?;
    partial.stream.send(Message::Close(None)).await?;
    wait_closed(&mut partial).await?;

    // Oversized inbound message is rejected without panicking or hanging.
    let mut huge = connect_authed(&server, &peer, &secret).await?;
    let oversized = vec![0u8; MAX_WS_INBOUND + 1];
    let _ = huge.send_binary(&oversized).await;
    wait_closed(&mut huge).await?;

    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_second_tab_supersedes_and_detach_leaves_session_alive() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x56);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;

    let mut first = connect_authed(&server, &peer, &secret).await?;
    first
        .send_hello(&sync_request("shared", true, None))
        .await?;
    assert_eq!(first.expect_frame(OK).await?.len(), 43);
    assert!(matches!(
        first.next_event().await?,
        FrameEvent::Frame(FULL, _)
    ));

    let mut second = connect_authed(&server, &peer, &secret).await?;
    second
        .send_hello(&sync_request("shared", false, None))
        .await?;
    assert_eq!(second.expect_frame(OK).await?.len(), 43);
    assert!(matches!(
        second.next_event().await?,
        FrameEvent::Frame(FULL, _)
    ));
    let takeover = timeout(WAIT, async {
        loop {
            match first.next_event().await? {
                FrameEvent::Frame(ERROR, payload) => {
                    return Ok::<String, anyhow::Error>(String::from_utf8(payload)?);
                }
                FrameEvent::Frame(_, _) => {}
                FrameEvent::Closed => bail!("superseded tab closed without takeover ERROR"),
            }
        }
    })
    .await??;
    assert_eq!(takeover, "Session taken over");
    wait_closed(&mut first).await?;
    // The superseding tab stays attached and responsive to PING.
    second.send_frame(PING, &[]).await?;
    let mut saw_pong = false;
    timeout(WAIT, async {
        while !saw_pong {
            match second.next_event().await? {
                FrameEvent::Frame(DATA, _) | FrameEvent::Frame(HEAD, _) => {}
                FrameEvent::Frame(PONG, payload) => {
                    ensure!(payload.is_empty(), "PONG empty");
                    saw_pong = true;
                }
                FrameEvent::Frame(kind, _) => bail!("unexpected frame {kind}"),
                FrameEvent::Closed => bail!("superseding tab closed"),
            }
        }
        Ok::<_, anyhow::Error>(())
    })
    .await??;

    {
        let access = state.lock().unwrap();
        let session = access.sessions.get("shared").context("session gone")?;
        assert!(!session.ended.load(std::sync::atomic::Ordering::Acquire));
    }
    second.send_frame(DETACH, &[]).await?;
    wait_closed(&mut second).await?;
    {
        let access = state.lock().unwrap();
        let session = access.sessions.get("shared").context("session gone")?;
        assert!(!session.ended.load(std::sync::atomic::Ordering::Acquire));
    }

    // A dropped socket without DETACH also leaves the PTY alive.
    let mut third = connect_authed(&server, &peer, &secret).await?;
    third
        .send_hello(&sync_request("shared", false, None))
        .await?;
    assert_eq!(third.expect_frame(OK).await?.len(), 43);
    third.stream.send(Message::Close(None)).await?;
    wait_closed(&mut third).await?;
    {
        let access = state.lock().unwrap();
        let session = access.sessions.get("shared").context("session gone")?;
        assert!(!session.ended.load(std::sync::atomic::Ordering::Acquire));
    }
    terminate_all(&state);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_revocation_closes_live_connection_and_rejects_new() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x57);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;

    let mut ws = connect_authed(&server, &peer, &secret).await?;
    ws.send_hello(&sync_request("revoke-shell", true, None))
        .await?;
    assert_eq!(ws.expect_frame(OK).await?.len(), 43);
    assert!(matches!(ws.next_event().await?, FrameEvent::Frame(FULL, _)));

    let devices = state.lock().unwrap().dir.clone();
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Revoke(peer.clone()),
        "",
    )?;
    assert!(!devices.join(&peer).exists());
    wait_closed(&mut ws).await?;
    assert!(!state.lock().unwrap().trusted.contains_key(&peer));

    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    assert_eq!(
        rejected_status(addr, &host, Some(&origin), Some(&cookie), None).await,
        403
    );
    terminate_all(&state);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_owner_filter_and_local_only_actions_rejected_for_browser() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x58);
    let (other, _) = peer_and_secret(0x59);
    trust(&state, &peer)?;
    trust(&state, &other)?;
    {
        let mut access = state.lock().unwrap();
        crate::reserve(&mut access, &other, &Request::Create("owner-shell".into()))?;
        crate::reserve(&mut access, &peer, &Request::Create("browser-shell".into()))?;
    }
    let server = TestServer::start_local(state.clone()).await?;

    let mut discover = connect_authed(&server, &peer, &secret).await?;
    discover.send_hello(&Request::Discover).await?;
    let ids = String::from_utf8(discover.expect_frame(OK).await?)?;
    assert_eq!(ids, "browser-shell");

    // Another owner's session is unavailable to this browser identity.
    let mut foreign = connect_authed(&server, &peer, &secret).await?;
    foreign
        .send_hello(&sync_request("owner-shell", false, None))
        .await?;
    let error = String::from_utf8(foreign.expect_frame(ERROR).await?)?;
    assert!(error.contains("Session unavailable"), "got {error:?}");
    wait_closed(&mut foreign).await?;

    // Local admin/control requests are refused over WebSocket.
    for request in [
        Request::List,
        Request::Invite,
        Request::InviteCode,
        Request::Approve(other.clone()),
        Request::Revoke(other.clone()),
        Request::Preview {
            port: 6078,
            peer: None,
        },
        Request::StopPreview(6078),
        Request::OfferNotify(other.clone()),
    ] {
        let mut denied = connect_authed(&server, &peer, &secret).await?;
        denied.send_hello(&request).await?;
        let error = String::from_utf8(denied.expect_frame(ERROR).await?)?;
        assert!(
            error.contains("Local control only"),
            "{request:?} produced {error:?}"
        );
        wait_closed(&mut denied).await?;
    }

    terminate_all(&state);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn ws_revoke_before_first_frame_closes_promptly_and_watch_is_shared() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x5a);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;
    let mut ws = connect_authed(&server, &peer, &secret).await?;
    // Revoke immediately after the upgrade, before any Ghost Link HELLO.
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Revoke(peer.clone()),
        "",
    )?;
    wait_closed(&mut ws).await?;
    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    assert_eq!(
        rejected_status(
            server.addr,
            TEST_HOST,
            Some(TEST_ORIGIN),
            Some(&cookie),
            None
        )
        .await,
        403
    );
    server.stop().await;
    Ok(())
}
