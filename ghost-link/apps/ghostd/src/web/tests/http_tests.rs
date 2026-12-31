use super::*;
use crate::web::auth::COOKIE_HTTP;

const CSP: &str = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; connect-src 'self' ws://127.0.0.1:7681 ws://localhost:7681; img-src 'self' data:; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

#[tokio::test]
async fn static_assets_content_types_headers_and_unknown_routes() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let server = TestServer::start(state, crate::web::WebConfig::new(None)?).await?;
    let addr = server.addr;
    let host = "127.0.0.1:7681";
    let host_header = [("Host", host)];

    let cases: [(&str, &str, Option<&[u8]>); 6] = [
        ("/", "text/html; charset=utf-8", Some(b"Ghost Web")),
        ("/app.js", "text/javascript; charset=utf-8", None),
        ("/protocol.js", "text/javascript; charset=utf-8", None),
        ("/style.css", "text/css; charset=utf-8", None),
        ("/ghostty-web.js", "text/javascript; charset=utf-8", None),
        ("/ghostty-vt.wasm", "application/wasm", Some(b"\0asm")),
    ];
    for (path, content_type, needle) in cases {
        let reply = http(addr, "GET", path, &host_header, &[]).await?;
        assert_eq!(reply.status, 200, "GET {path}");
        assert_eq!(
            reply.header("content-type"),
            Some(content_type),
            "GET {path}"
        );
        assert_eq!(reply.header("x-content-type-options"), Some("nosniff"));
        assert_eq!(reply.header("referrer-policy"), Some("no-referrer"));
        assert_eq!(reply.header("content-security-policy"), Some(CSP));
        assert!(!reply.body.is_empty(), "GET {path} body");
        if let Some(needle) = needle {
            assert!(
                reply
                    .body
                    .windows(needle.len())
                    .any(|window| window == needle),
                "GET {path} missing {needle:?}"
            );
        }
    }

    for path in [
        "/missing",
        "/vendor/ghostty-web.js",
        "/../Cargo.toml",
        "/api/unknown",
    ] {
        let reply = http(addr, "GET", path, &host_header, &[]).await?;
        assert_eq!(reply.status, 404, "GET {path}");
    }

    let bad_host = http(addr, "GET", "/", &[("Host", "evil.example:7681")], &[]).await?;
    assert_eq!(bad_host.status, 403);
    let missing_host_reply = {
        // Raw request with no Host header needs a custom socket write.
        let mut stream = TcpStream::connect(addr).await?;
        stream
            .write_all(b"GET / HTTP/1.0\r\nConnection: close\r\n\r\n")
            .await?;
        let mut raw = Vec::new();
        timeout(WAIT, stream.read_to_end(&mut raw)).await??;
        parse_reply(&raw)?
    };
    assert_eq!(missing_host_reply.status, 403);
    assert_eq!(
        missing_host_reply.header("content-security-policy"),
        Some(CSP)
    );

    let post_static = http(addr, "POST", "/", &host_header, b"").await?;
    assert_eq!(post_static.status, 405);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn static_csp_allows_only_configured_websocket_origins() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let config = crate::web::WebConfig::new(Some("box.ts.net"))?;
    let server = TestServer::start(state, config).await?;
    let reply = http(server.addr, "GET", "/", &[("Host", TEST_HOST)], &[]).await?;
    assert_eq!(reply.status, 200);
    let expected = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; connect-src 'self' ws://127.0.0.1:7681 ws://localhost:7681 wss://box.ts.net ws://box.ts.net; img-src 'self' data:; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";
    assert_eq!(reply.header("content-security-policy"), Some(expected));
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn api_me_checks_cookie_secret_binding_and_trust() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x33);
    trust(&state, &peer)?;
    let server = TestServer::start_local(state.clone()).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let headers = [("Host", host.as_str())];

    let no_cookie = http(addr, "GET", "/api/me", &headers, &[]).await?;
    assert_eq!(no_cookie.status, 200);
    assert_eq!(no_cookie.header("content-type"), Some("application/json"));
    assert_eq!(no_cookie.header("cache-control"), Some("no-store"));
    let body: serde_json::Value = serde_json::from_slice(&no_cookie.body)?;
    assert_eq!(body, serde_json::json!({"paired": false}));

    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    let good = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", cookie.as_str())],
        &[],
    )
    .await?;
    assert_eq!(good.status, 200);
    let body: serde_json::Value = serde_json::from_slice(&good.body)?;
    assert_eq!(body, serde_json::json!({"paired": true, "peer": peer}));

    let wrong_secret = format!("{COOKIE_HTTP}={peer}.{}", "f".repeat(64));
    let reply = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", wrong_secret.as_str())],
        &[],
    )
    .await?;
    let body: serde_json::Value = serde_json::from_slice(&reply.body)?;
    assert_eq!(body, serde_json::json!({"paired": false}));

    let uppercase_peer = format!("{COOKIE_HTTP}={}.{secret}", peer.to_uppercase());
    let reply = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", uppercase_peer.as_str())],
        &[],
    )
    .await?;
    let body: serde_json::Value = serde_json::from_slice(&reply.body)?;
    assert_eq!(body, serde_json::json!({"paired": false}));

    let (untrusted_peer, untrusted_secret) = peer_and_secret(0x44);
    let untrusted = format!("{COOKIE_HTTP}={untrusted_peer}.{untrusted_secret}");
    let reply = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", untrusted.as_str())],
        &[],
    )
    .await?;
    let body: serde_json::Value = serde_json::from_slice(&reply.body)?;
    assert_eq!(body, serde_json::json!({"paired": false}));

    // Revocation removes the trust sender; the same valid cookie stops pairing.
    state
        .lock()
        .unwrap()
        .trusted
        .remove(&peer)
        .expect("trusted sender");
    let revoked = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", cookie.as_str())],
        &[],
    )
    .await?;
    let body: serde_json::Value = serde_json::from_slice(&revoked.body)?;
    assert_eq!(body, serde_json::json!({"paired": false}));

    // Bad Host is rejected for API routes too.
    let bad = http(addr, "GET", "/api/me", &[("Host", "evil.example")], &[]).await?;
    assert_eq!(bad.status, 403);

    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn pair_endpoint_enforces_origin_body_limit_auth_and_errors() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x55);
    let server = TestServer::start_local(state.clone()).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let valid_body = serde_json::to_vec(&serde_json::json!({
        "invite": "ghost1.ticket.token",
        "peer": peer,
        "secret": secret,
    }))?;

    // Missing Origin, cross-origin, cross-site and bad Host are all forbidden.
    let missing_origin = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Content-Type", "application/json"),
        ],
        &valid_body,
    )
    .await?;
    assert_eq!(missing_origin.status, 403);

    let cross_origin = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", "http://evil.example"),
            ("Content-Type", "application/json"),
        ],
        &valid_body,
    )
    .await?;
    assert_eq!(cross_origin.status, 403);

    let cross_site = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Sec-Fetch-Site", "cross-site"),
            ("Content-Type", "application/json"),
        ],
        &valid_body,
    )
    .await?;
    assert_eq!(cross_site.status, 403);

    let bad_host = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", "evil.example"),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &valid_body,
    )
    .await?;
    assert_eq!(bad_host.status, 403);

    // Malformed JSON and identity mismatches are 400s.
    let malformed = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        b"{not json",
    )
    .await?;
    assert_eq!(malformed.status, 400);

    let mismatched = serde_json::to_vec(&serde_json::json!({
        "invite": "ghost1.ticket.token",
        "peer": peer,
        "secret": "0".repeat(64),
    }))?;
    let reply = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &mismatched,
    )
    .await?;
    assert_eq!(reply.status, 400);

    let oversized = vec![b'x'; crate::web::MAX_PAIR_BODY + 1];
    let reply = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &oversized,
    )
    .await?;
    assert_eq!(reply.status, 413);
    assert_eq!(reply.header("cache-control"), Some("no-store"));

    // An invalid invitation is 403 and leaves no pending attempt.
    let reply = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &valid_body,
    )
    .await?;
    assert_eq!(reply.status, 403);
    assert!(state.lock().unwrap().pending.is_none());

    // /ws requires authentication before the upgrade handshake.
    let ws_anon = http(
        addr,
        "GET",
        "/ws",
        &[("Host", host.as_str()), ("Origin", origin.as_str())],
        &[],
    )
    .await?;
    assert_eq!(ws_anon.status, 401);

    let (untrusted_peer, untrusted_secret) = peer_and_secret(0x66);
    let untrusted_cookie = format!("{COOKIE_HTTP}={untrusted_peer}.{untrusted_secret}");
    let ws_untrusted = http(
        addr,
        "GET",
        "/ws",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Cookie", untrusted_cookie.as_str()),
        ],
        &[],
    )
    .await?;
    assert_eq!(ws_untrusted.status, 403);

    server.stop().await;
    Ok(())
}
