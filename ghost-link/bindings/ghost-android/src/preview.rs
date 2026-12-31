//! Bind one authenticated HTTP origin to one port-approved Iroh connection.
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use futures_util::{StreamExt, stream::FuturesUnordered};
use ghost_link::{
    response,
    transport::{Link, Node},
};
use http_body_util::{BodyExt, Full, combinators::BoxBody};
use hyper::{
    Request, Response,
    body::{Bytes, Incoming},
    header::*,
    service::service_fn,
};
use hyper_util::rt::{TokioIo, TokioTimer};
use std::{
    convert::Infallible,
    net::{Ipv4Addr, Ipv6Addr},
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncReadExt, AsyncWrite, AsyncWriteExt, copy_bidirectional, join},
    net::{TcpListener, TcpStream},
    time::timeout,
};

type Reply = Response<BoxBody<Bytes, hyper::Error>>;
fn reply(status: u16, text: &'static str) -> Reply {
    Response::builder()
        .status(status)
        .header(CACHE_CONTROL, "no-store")
        .body(
            Full::new(Bytes::from_static(text.as_bytes()))
                .map_err(|never| match never {})
                .boxed(),
        )
        .unwrap()
}

struct Session {
    host: String,
    upstream: String,
    password: String,
    authorization: String,
    attempts: AtomicUsize,
    target: HeaderValue,
}

impl Session {
    fn new(local: u16, remote: u16, path: &str) -> Result<Self> {
        ensure!(
            path.starts_with('/') && !path.starts_with("//") && !path.contains('\\'),
            "Invalid preview path"
        );
        let label = ghost_link::random_key()?[..16]
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect::<String>();
        let host = format!("{label}.localhost:{local}");
        let password = format!(
            "{:08}",
            u32::from_be_bytes(ghost_link::random_key()?[..4].try_into()?) % 100_000_000
        );
        let authorization = format!("Basic {}", STANDARD.encode(format!("ghost:{password}")));
        Ok(Self {
            target: format!("http://{host}{path}").parse()?,
            host,
            upstream: format!("localhost:{remote}"),
            password,
            authorization,
            attempts: AtomicUsize::new(0),
        })
    }

    fn redirect(&self, url: &str) -> Option<String> {
        let rest = url
            .strip_prefix("http://")
            .or_else(|| url.strip_prefix("//"))?;
        let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
        let authority = &rest[..end];
        if authority != self.upstream
            && authority != self.upstream.replace("localhost", "127.0.0.1")
            && !(self.upstream == "localhost:80" && matches!(authority, "localhost" | "127.0.0.1"))
        {
            return None;
        }
        Some(format!("http://{}{}", self.host, &rest[end..]))
    }

    fn authorize<B>(&self, req: &mut Request<B>) -> Result<Option<Reply>> {
        ensure!(
            req.headers()
                .get(HOST)
                .is_some_and(|h| h == self.host.as_str())
                && req.headers().get_all(HOST).iter().count() == 1
        );
        ensure!(
            req.uri().authority().is_none()
                && req.uri().scheme().is_none()
                && req.method() != hyper::Method::CONNECT
        );
        let navigate = req.method() == hyper::Method::GET
            && req
                .headers()
                .get("sec-fetch-mode")
                .is_some_and(|v| v == "navigate")
            && req
                .headers()
                .get("sec-fetch-dest")
                .is_some_and(|v| v == "document")
            && !req.headers().contains_key(REFERER);
        let h = req.headers_mut();
        if let Some(site) = h.get("sec-fetch-site") {
            ensure!(site == "none" || site == "same-origin" || navigate);
        }
        ensure!(self.attempts.load(Ordering::Relaxed) < 8);
        let auth = h.remove(AUTHORIZATION);
        if auth
            .as_ref()
            .is_some_and(|v| !v.as_bytes().starts_with(b"Basic "))
        {
            return Ok(Some(reply(
                403,
                "Apps with their own Authorization header are unsupported.",
            )));
        }
        if !auth
            .as_ref()
            .is_some_and(|v| v == self.authorization.as_str())
        {
            if auth.is_some() {
                self.attempts.fetch_add(1, Ordering::Relaxed);
            }
            let mut res = reply(401, "Sign in with ghost and the code in Ghost Link.");
            res.headers_mut().insert(
                WWW_AUTHENTICATE,
                HeaderValue::from_static("Basic realm=\"Ghost Link\""),
            );
            return Ok(Some(res));
        }
        h.remove(PROXY_AUTHORIZATION);
        if h.contains_key(UPGRADE) {
            ensure!(
                h.get(UPGRADE)
                    .is_some_and(|v| v.as_bytes().eq_ignore_ascii_case(b"websocket"))
                    && h.contains_key(ORIGIN)
            );
        }
        if let Some(origin) = h.get(ORIGIN) {
            ensure!(
                origin == format!("http://{}", self.host).as_str()
                    && h.get_all(ORIGIN).iter().count() == 1
            );
            h.insert(ORIGIN, format!("http://{}", self.upstream).parse()?);
        }
        h.remove(REFERER);
        h.insert(HOST, self.upstream.parse()?);
        Ok(None)
    }
}

type Listeners = (TcpListener, TcpListener);

async fn bind_pair(port: u16) -> std::io::Result<Listeners> {
    let v4 = TcpListener::bind((Ipv4Addr::LOCALHOST, port)).await?;
    let v6 = TcpListener::bind((Ipv6Addr::LOCALHOST, v4.local_addr()?.port())).await?;
    Ok((v4, v6))
}

async fn listeners(remote: u16, local: u16) -> Result<Listeners> {
    if local != 0 {
        ensure!(local >= 1024, "Invalid fixed phone port");
        return bind_pair(local).await.with_context(|| {
            format!(
                "Phone port {local} is unavailable. Stop its tunnel or choose another --local port."
            )
        });
    }
    // Reserve both sockets together. A failed IPv6 bind drops the IPv4 reservation.
    // Bound the search before asking the OS for an ephemeral port.
    if remote >= 1024 {
        for candidate in remote..=remote.saturating_add(31) {
            if let Ok(pair) = bind_pair(candidate).await {
                return Ok(pair);
            }
        }
    }
    for _ in 0..4 {
        if let Ok(pair) = bind_pair(0).await {
            return Ok(pair);
        }
    }
    anyhow::bail!("No available loopback port")
}

struct Preview {
    link: Arc<Link>,
    control: ghost_link::Reader,
    _keep: ghost_link::Writer,
    sockets: Listeners,
    seconds: u64,
}

// Older daemons interpret the zero negotiation marker as an unapproved port.
// Only this specific reply permits retrying the numeric protocol on a fresh link.
fn legacy_reply(message: &str) -> bool {
    message
        .strip_prefix("On the host run ghostctl preview 0 ")
        .is_some_and(|id| id.len() == 64 && id.bytes().all(|c| c.is_ascii_hexdigit()))
}

async fn negotiate(node: &Node, addr: &str, port: u16) -> Result<Preview> {
    for legacy in [false, true] {
        let link = Arc::new(
            node.connect(addr, ghost_link::transport::Protocol::Forward)
                .await
                .context("Cannot connect to host")?,
        );
        let (mut control, mut tx) = link.outgoing().await?;
        if !legacy {
            tx.write_u16(0).await?;
        }
        tx.write_u16(port).await?;
        let reply = match response(&mut control).await {
            Err(error) if !legacy && legacy_reply(&error.to_string()) => {
                link.close();
                continue;
            }
            other => other?,
        };
        let (seconds, local) = if legacy {
            (reply.parse()?, 0)
        } else {
            let (ttl, fixed) = reply
                .split_once(' ')
                .context("Invalid phone port response")?;
            (ttl.parse()?, fixed.parse()?)
        };
        let sockets = listeners(port, local).await;
        if !legacy {
            let bound = match &sockets {
                Ok((v4, _)) => v4.local_addr()?.port(),
                Err(_) => 0,
            };
            tx.write_u16(bound).await?;
            let ack = response(&mut control).await;
            if sockets.is_ok() {
                ack?;
            }
        }
        return Ok(Preview {
            link,
            control,
            _keep: tx,
            sockets: sockets?,
            seconds,
        });
    }
    unreachable!("legacy exchange never retries")
}

pub async fn run(
    node: &Node,
    addr: &str,
    args: &str,
    ready: &mut (impl AsyncWrite + Unpin),
) -> Result<String> {
    let (port, path) = args.split_once('/').context("Missing port")?;
    let port = port.parse::<u16>()?;
    ensure!(port > 0, "Invalid host port");
    let Preview {
        link,
        mut control,
        _keep,
        sockets: (listener, v6),
        seconds,
    } = timeout(Duration::from_secs(22), negotiate(node, addr, port))
        .await
        .context("Host did not respond")??;
    let session = Arc::new(Session::new(
        listener.local_addr()?.port(),
        port,
        &format!("/{path}"),
    )?);
    ready
        .write_all(
            format!(
                "{seconds} {} {}\n",
                session.password,
                session.target.to_str()?
            )
            .as_bytes(),
        )
        .await?;
    let mut tasks = FuturesUnordered::new();
    loop {
        tokio::select! {
            biased;
            _=control.read_u8()=>anyhow::bail!("Preview ended. Check the connection or renew the host grant."),
            Some(_)=tasks.next(),if !tasks.is_empty()=>{},
            incoming=async {tokio::select!{a=listener.accept()=>a,b=v6.accept()=>b}},if tasks.len()<32=>{
                let (tcp,_)=incoming?;
                tasks.push(browser(tcp,session.clone(),link.clone()));
            }
        }
    }
}

// One HTTP transaction per downstream socket. Keep the driver and any upgraded
// WebSocket in this task so dropping the preview also drops every live socket.
async fn browser(tcp: TcpStream, session: Arc<Session>, link: Arc<Link>) -> Result<()> {
    let target = session.clone();
    let (tx, mut rx) = tokio::sync::mpsc::channel(1);
    let service = service_fn(move |mut req: Request<Incoming>| {
        let session = session.clone();
        let tx = tx.clone();
        async move {
            let res = match session.authorize(&mut req) {
                Err(_) => reply(403, "Preview access denied"),
                Ok(Some(res)) => res,
                Ok(None) => {
                    let (send, receive) = tokio::sync::oneshot::channel();
                    tx.send((req, send)).await.ok();
                    receive
                        .await
                        .unwrap_or_else(|_| reply(502, "Host port unavailable"))
                }
            };
            Ok::<_, Infallible>(res)
        }
    });
    let server = hyper::server::conn::http1::Builder::new()
        .keep_alive(false)
        .timer(TokioTimer::new())
        .header_read_timeout(Duration::from_secs(10))
        .serve_connection(TokioIo::new(tcp), service)
        .with_upgrades();
    tokio::pin!(server);
    let (mut req, send) = tokio::select! {
        result=&mut server=>return Ok(result?),
        Some(pair)=rx.recv()=>pair,
    };
    let client = async {
        let (mut r, mut w) = link.outgoing().await?;
        w.write_u8(1).await?;
        response(&mut r).await?;
        let (mut sender, driver) =
            hyper::client::conn::http1::handshake(TokioIo::new(join(r, w))).await?;
        let mut driver = Box::pin(driver.with_upgrades());
        let upgrade = hyper::upgrade::on(&mut req);
        let response = sender.send_request(req);
        tokio::pin!(response);
        let (mut res, driver) = tokio::select! {
            result=&mut response=>(result?,Some(driver)),
            result=&mut driver=>{result?;(response.await?,None)}
        };
        if let Some(location) = res.headers().get(LOCATION).and_then(|h| h.to_str().ok())
            && let Some(url) = target.redirect(location)
        {
            res.headers_mut().insert(LOCATION, url.parse()?);
        }
        res.headers_mut().remove(WWW_AUTHENTICATE);
        let switching = res.status() == 101;
        let remote = hyper::upgrade::on(&mut res);
        res.headers_mut()
            .insert(REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
        ensure!(send.send(res.map(BodyExt::boxed)).is_ok());
        Ok::<_, anyhow::Error>((driver, switching, upgrade, remote))
    };
    let mut start = Box::pin(timeout(Duration::from_secs(60), client));
    let result = tokio::select! {
        result=&mut server=>return Ok(result?),
        result=&mut start=>result,
    };
    drop(start);
    match result {
        Ok(Ok((mut driver, true, inbound, outbound))) => {
            if let Some(driver) = driver.as_mut() {
                tokio::try_join!(server.as_mut(), driver.as_mut())?;
            } else {
                server.await?;
            }
            let (a, b) = tokio::try_join!(inbound, outbound)?;
            copy_bidirectional(&mut TokioIo::new(a), &mut TokioIo::new(b)).await?;
        }
        Ok(Ok((Some(mut driver), false, _, _))) => tokio::select! {
            result=&mut server=>result?,
            _=&mut driver=>server.await?,
        },
        _ => server.await?,
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncBufReadExt, BufReader};

    #[tokio::test]
    async fn concurrent_hosts_share_a_remote_port_but_never_a_listener() -> Result<()> {
        let (first, v6) = listeners(0, 0).await?;
        let port = first.local_addr()?.port();
        let (second, third) = tokio::try_join!(listeners(port, 0), listeners(port, 0))?;
        let a = second.0.local_addr()?.port();
        let b = third.0.local_addr()?.port();
        assert_ne!(a, b);
        assert_ne!(port, a);
        assert_ne!(port, b);
        assert_eq!(second.1.local_addr()?.port(), a);
        assert_eq!(third.1.local_addr()?.port(), b);
        assert!(listeners(port, port).await.is_err());
        drop(first);
        // An IPv6-only conflict must release the provisional IPv4 socket.
        assert!(listeners(port, port).await.is_err());
        drop(TcpListener::bind((Ipv4Addr::LOCALHOST, port)).await?);
        drop(v6);
        let fixed = listeners(a, port).await?;
        assert_eq!(fixed.0.local_addr()?.port(), port);
        assert!(listeners(port, a).await.is_err());
        assert!(listeners(port, 80).await.is_err());
        Ok(())
    }

    #[tokio::test]
    async fn only_legacy_port_zero_rejection_retries_on_a_new_link() -> Result<()> {
        assert!(!legacy_reply("Device not authorized"));
        assert!(!legacy_reply("On the host run ghostctl preview 8791 phone"));
        let host = Node::bind(&[31; 32], true).await?;
        let phone = Node::bind(&[32; 32], true).await?;
        let ticket = host.loopback_ticket()?;
        let server = async {
            let old = host.accept().await?;
            let (mut input, mut out) = old.incoming().await?;
            assert_eq!(input.read_u16().await?, 0);
            let message = format!("On the host run ghostctl preview 0 {}", old.peer());
            ghost_link::write(&mut out, ghost_link::ERROR, message.as_bytes()).await?;
            let next = host.accept().await?;
            let (mut input, mut out) = next.incoming().await?;
            assert_eq!(input.read_u16().await?, 8791);
            ghost_link::write(&mut out, ghost_link::OK, b"123").await?;
            next.closed().await;
            Ok::<_, anyhow::Error>(())
        };
        let client = async {
            let preview = negotiate(&phone, &ticket, 8791).await?;
            assert_eq!(preview.seconds, 123);
            preview.link.close();
            Ok::<_, anyhow::Error>(())
        };
        timeout(Duration::from_secs(12), async {
            tokio::try_join!(server, client)
        })
        .await??;
        Ok(())
    }

    #[test]
    fn restrict_browser_origin_and_credentials() -> Result<()> {
        let s = Session::new(55000, 6078, "/a?x=1#b")?;
        let request = || Request::builder().uri("/").header(HOST, &s.host);
        let mut bare = request().body(())?;
        assert_eq!(s.authorize(&mut bare)?.unwrap().status(), 401);
        let auth = || request().header(AUTHORIZATION, &s.authorization);
        let mut foreign = auth().header(ORIGIN, "https://other.invalid").body(())?;
        assert!(s.authorize(&mut foreign).is_err());
        let mut ws = auth().header(UPGRADE, "websocket").body(())?;
        assert!(s.authorize(&mut ws).is_err());
        let mut valid = auth()
            .header(ORIGIN, format!("http://{}", s.host))
            .body(())?;
        assert!(s.authorize(&mut valid)?.is_none());
        assert_eq!(valid.headers()[HOST], "localhost:6078");
        assert_eq!(valid.headers()[ORIGIN], "http://localhost:6078");
        assert!(!valid.headers().contains_key(AUTHORIZATION));
        assert_eq!(
            s.redirect("http://127.0.0.1:6078/a?x=1#b").unwrap(),
            s.target
        );
        assert!(s.redirect("//localhost:60780/a").is_none());
        for _ in 0..8 {
            let mut bad = request().header(AUTHORIZATION, "Basic bogus").body(())?;
            assert_eq!(s.authorize(&mut bad)?.unwrap().status(), 401);
        }
        assert!(s.authorize(&mut auth().body(())?).is_err());
        Ok(())
    }

    #[tokio::test]
    async fn http_and_websocket_over_iroh() -> Result<()> {
        timeout(Duration::from_secs(12), exchange()).await?
    }
    async fn exchange() -> Result<()> {
        let mac = Node::bind(&[3; 32], true).await?;
        let phone = Node::bind(&[4; 32], true).await?;
        let ticket = mac.loopback_ticket()?;
        let server = async {
            let link = mac.accept().await?;
            for upgrade in [false, true] {
                let (mut r, mut w) = link.incoming().await?;
                ensure!(r.read_u8().await? == 1);
                ghost_link::write(&mut w, ghost_link::OK, b"").await?;
                let mut r = BufReader::new(r);
                let mut head = String::new();
                while !head.ends_with("\r\n\r\n") {
                    ensure!(r.read_line(&mut head).await? > 0);
                }
                ensure!(!head.to_lowercase().contains("authorization"));
                if upgrade {
                    w.write_all(b"HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n").await?;
                    let mut frame = [0; 8];
                    r.read_exact(&mut frame).await?;
                    ensure!(frame == [0x81, 0x82, 1, 2, 3, 4, b'h' ^ 1, b'i' ^ 2]);
                    w.write_all(&[0x81, 2, b'h', b'i']).await?;
                    let _ = r.read_u8().await;
                    w.shutdown().await?;
                    link.closed().await;
                } else {
                    w.write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok",
                    )
                    .await?;
                    w.shutdown().await?;
                }
            }
            Ok::<_, anyhow::Error>(())
        };
        let client = async {
            let link = Arc::new(
                phone
                    .connect(&ticket, ghost_link::transport::Protocol::Forward)
                    .await?,
            );
            let (v4, _v6) = listeners(0, 0).await?;
            let addr = v4.local_addr()?;
            let s = Arc::new(Session::new(addr.port(), 6078, "/")?);
            for upgrade in [false, true] {
                let mut socket = BufReader::new(TcpStream::connect(addr).await?);
                let proxy = browser(v4.accept().await?.0, s.clone(), link.clone());
                let s = s.clone();
                let request = async move {
                    let extra = if upgrade {
                        "Connection: Upgrade\r\nUpgrade: websocket\r\n"
                    } else {
                        ""
                    };
                    socket.write_all(format!("GET / HTTP/1.1\r\nHost: {}\r\nAuthorization: {}\r\nOrigin: http://{}\r\n{extra}\r\n",s.host,s.authorization,s.host).as_bytes()).await?;
                    let mut head = String::new();
                    while !head.ends_with("\r\n\r\n") {
                        ensure!(socket.read_line(&mut head).await? > 0);
                    }
                    if upgrade {
                        ensure!(head.contains("101 Switching"), "{head}");
                        socket
                            .write_all(&[0x81, 0x82, 1, 2, 3, 4, b'h' ^ 1, b'i' ^ 2])
                            .await?;
                        let mut frame = [0; 4];
                        socket.read_exact(&mut frame).await?;
                        ensure!(frame == [0x81, 2, b'h', b'i']);
                    } else {
                        ensure!(head.contains("200 OK"), "{head}");
                        let mut bytes = [0; 2];
                        socket.read_exact(&mut bytes).await?;
                        ensure!(&bytes == b"ok");
                    }
                    Ok::<_, anyhow::Error>(())
                };
                tokio::try_join!(request, proxy)?;
            }
            Ok::<_, anyhow::Error>(())
        };
        tokio::try_join!(client, server)?;
        Ok(())
    }
}
