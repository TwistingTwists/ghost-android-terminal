use super::*;
use crate::web::auth::{COOKIE_HTTP, COOKIE_HTTPS};
use serde_json::json;
use std::time::Duration;
use tokio::io::AsyncWriteExt;

fn pair_body(invite: &str, peer: &str, secret: &str) -> Vec<u8> {
    serde_json::to_vec(&json!({
        "invite": invite,
        "peer": peer,
        "secret": secret,
    }))
    .expect("serialize pair body")
}

#[tokio::test]
async fn begin_pairing_invitation_expiry_single_use_and_approval() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, _secret) = peer_and_secret(0x01);
    let (other, _) = peer_and_secret(0x02);

    let full = invite(&state)?;
    let token = invite_token(&full).to_owned();

    {
        let mut access = state.lock().unwrap();
        assert_eq!(
            access.begin_pairing(&peer, "not-the-token").unwrap_err(),
            crate::PairStartError::InvalidInvitation
        );
        assert_eq!(
            access.begin_pairing("not-a-peer", &full).unwrap_err(),
            crate::PairStartError::InvalidPeer
        );
    }

    // The full ghost1 invitation is accepted.
    let rx = state.lock().unwrap().begin_pairing(&peer, &full)?;
    assert!(state.lock().unwrap().invite.is_none());

    // Strictly single use, including a second attempt with the bare token.
    assert!(matches!(
        state
            .lock()
            .unwrap()
            .begin_pairing(&other, &token)
            .unwrap_err(),
        crate::PairStartError::NoInvitation | crate::PairStartError::InvalidInvitation
    ));

    // Approval must name the pending peer; another peer cannot approve it.
    assert!(
        crate::local(
            &mut state.lock().unwrap(),
            &crate::Request::Approve(other.clone()),
            "",
        )
        .is_err()
    );
    assert!(pending_live(&state, &peer));
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )?;
    assert_eq!(
        crate::await_pairing(rx, crate::APPROVAL_TTL).await,
        crate::ApprovalOutcome::Approved
    );
    assert!(state.lock().unwrap().trusted.contains_key(&peer));
    assert!(state.lock().unwrap().dir.join(&peer).exists());

    // Reissued invitations accept the bare token too, but expired ones do not.
    let full = invite(&state)?;
    let bare = invite_token(&full).to_owned();
    let second = state.lock().unwrap().begin_pairing(&other, &bare)?;
    drop(second);
    state.lock().unwrap().clear_dead_pending();
    assert!(state.lock().unwrap().pending.is_none());

    let _expired = invite(&state)?;
    state.lock().unwrap().invite.as_mut().unwrap().1 -= Duration::from_secs(121);
    assert_eq!(
        state
            .lock()
            .unwrap()
            .begin_pairing(&peer, "ghost1.ticket.expired")
            .unwrap_err(),
        crate::PairStartError::InvalidInvitation
    );
    Ok(())
}

#[tokio::test]
async fn live_pending_conflict_does_not_clobber_or_consume_and_invite_is_rejected() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, _) = peer_and_secret(0x03);
    let (other, _) = peer_and_secret(0x04);
    let full = invite(&state)?;
    let token = invite_token(&full).to_owned();
    let started_at = state.lock().unwrap().invite.as_ref().unwrap().1;
    let rx = state.lock().unwrap().begin_pairing(&peer, &token)?;
    assert!(pending_live(&state, &peer));

    // A new Invite is rejected while a pairing waits, and the waiter remains.
    let err = crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Invite,
        "ticket",
    )
    .expect_err("Invite must not displace a live pending pairing");
    assert!(err.to_string().contains("Pairing already in progress"));
    assert!(pending_live(&state, &peer));

    // Even with a valid new invitation, begin_pairing rejects the conflict
    // without consuming it or touching the pending receiver.
    state.lock().unwrap().invite = Some(("second-invite".into(), started_at));
    assert_eq!(
        state
            .lock()
            .unwrap()
            .begin_pairing(&other, "second-invite")
            .unwrap_err(),
        crate::PairStartError::Busy
    );
    assert!(pending_live(&state, &peer));
    assert_eq!(
        state.lock().unwrap().invite.as_ref().unwrap().0,
        "second-invite"
    );
    assert!(
        state
            .lock()
            .unwrap()
            .pending
            .as_ref()
            .is_some_and(|p| p.peer == peer)
    );

    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )?;
    assert_eq!(
        crate::await_pairing(rx, crate::APPROVAL_TTL).await,
        crate::ApprovalOutcome::Approved
    );
    Ok(())
}

#[tokio::test]
async fn dropped_receiver_fails_approval_and_stale_pending_is_cleared() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, _) = peer_and_secret(0x05);
    let full = invite(&state)?;
    let rx = state.lock().unwrap().begin_pairing(&peer, &full)?;
    drop(rx);
    assert!(!pending_live(&state, &peer));
    let err = crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )
    .expect_err("Approve must fail after the waiting receiver disappears");
    assert!(
        err.to_string()
            .contains("Request expired or identity mismatch")
    );
    let device_path = state.lock().unwrap().dir.join(&peer);
    assert!(
        !device_path.exists(),
        "failed Approve must remove devices/<id>"
    );
    assert!(state.lock().unwrap().pending.is_none());
    assert!(!state.lock().unwrap().trusted.contains_key(&peer));
    Ok(())
}

#[tokio::test]
async fn failed_approval_restores_prior_device_file_and_leaves_no_trust() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, _) = peer_and_secret(0x0d);
    let device_path = state.lock().unwrap().dir.join(&peer);
    std::fs::write(&device_path, b"previous")?;
    let full = invite(&state)?;
    let rx = state.lock().unwrap().begin_pairing(&peer, &full)?;
    drop(rx);
    let err = crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )
    .expect_err("Approve must fail and roll back when the receiver is gone");
    assert!(
        err.to_string()
            .contains("Request expired or identity mismatch")
    );
    assert_eq!(std::fs::read(&device_path)?, b"previous");
    assert!(state.lock().unwrap().pending.is_none());
    assert!(!state.lock().unwrap().trusted.contains_key(&peer));
    Ok(())
}

#[tokio::test(start_paused = true)]
async fn await_pairing_reports_timeout_and_cancellation() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, _) = peer_and_secret(0x06);
    let token = invite_token(&invite(&state)?).to_owned();
    let rx = state.lock().unwrap().begin_pairing(&peer, &token)?;
    assert_eq!(
        crate::await_pairing(rx, crate::APPROVAL_TTL).await,
        crate::ApprovalOutcome::TimedOut
    );
    assert!(!pending_live(&state, &peer));
    assert!(
        crate::local(
            &mut state.lock().unwrap(),
            &crate::Request::Approve(peer.clone()),
            "",
        )
        .is_err()
    );
    state.lock().unwrap().clear_dead_pending();
    assert!(state.lock().unwrap().pending.is_none());

    let token = invite_token(&invite(&state)?).to_owned();
    let rx = state.lock().unwrap().begin_pairing(&peer, &token)?;
    state.lock().unwrap().pending = None;
    assert_eq!(
        crate::await_pairing(rx, crate::APPROVAL_TTL).await,
        crate::ApprovalOutcome::Cancelled
    );
    Ok(())
}

#[tokio::test]
async fn pair_http_approval_sets_cookie_and_devices_entry() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x07);
    let server = TestServer::start_local(state.clone()).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let full = invite(&state)?;
    let body = pair_body(&full, &peer, &secret);
    let task = tokio::spawn({
        let host = host.clone();
        let origin = origin.clone();
        let body = body.clone();
        async move {
            http(
                addr,
                "POST",
                "/api/pair",
                &[
                    ("Host", host.as_str()),
                    ("Origin", origin.as_str()),
                    ("Content-Type", "application/json"),
                ],
                &body,
            )
            .await
        }
    });
    assert!(wait_until(|| pending_live(&state, &peer)).await);
    assert!(state.lock().unwrap().invite.is_none());
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )?;
    let reply = timeout(WAIT, task).await???;
    assert_eq!(reply.status, 200);
    let value: serde_json::Value = serde_json::from_slice(&reply.body)?;
    assert_eq!(value, json!({ "peer": peer }));
    assert_eq!(
        reply.header("set-cookie"),
        Some(format!("{COOKIE_HTTP}={peer}.{secret}; HttpOnly; SameSite=Strict; Path=/").as_str())
    );
    assert_eq!(reply.header("cache-control"), Some("no-store"));
    assert!(reply.header("content-security-policy").is_some());

    let devices: Vec<String> = std::fs::read_dir(state.lock().unwrap().dir.clone())?
        .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    assert_eq!(devices, vec![peer.clone()]);

    let cookie = format!("{COOKIE_HTTP}={peer}.{secret}");
    let me = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host.as_str()), ("Cookie", cookie.as_str())],
        &[],
    )
    .await?;
    let value: serde_json::Value = serde_json::from_slice(&me.body)?;
    assert_eq!(value, json!({ "paired": true, "peer": peer }));

    // Reusing the consumed invitation is a single-use violation.
    let reuse = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &body,
    )
    .await?;
    assert_eq!(reuse.status, 403);
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn pair_http_https_tailscale_origin_gets_host_cookie() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x08);
    let server = TestServer::start(
        state.clone(),
        crate::web::WebConfig::new(Some("box.ts.net"))?,
    )
    .await?;
    let addr = server.addr;
    let host = "127.0.0.1:7681";
    let origin = "https://box.ts.net";
    let full = invite(&state)?;
    let bare = invite_token(&full);
    let body = pair_body(bare, &peer, &secret);
    let task = tokio::spawn({
        let body = body.clone();
        async move {
            http(
                addr,
                "POST",
                "/api/pair",
                &[
                    ("Host", host),
                    ("Origin", origin),
                    ("X-Forwarded-Proto", "https"),
                    ("Content-Type", "application/json"),
                ],
                &body,
            )
            .await
        }
    });
    assert!(wait_until(|| pending_live(&state, &peer)).await);
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )?;
    let reply = timeout(WAIT, task).await???;
    assert_eq!(reply.status, 200);
    assert_eq!(
        reply.header("set-cookie"),
        Some(
            format!("{COOKIE_HTTPS}={peer}.{secret}; HttpOnly; Secure; SameSite=Strict; Path=/")
                .as_str()
        )
    );
    let secure_cookie = format!("{COOKIE_HTTPS}={peer}.{secret}");
    let me = http(
        addr,
        "GET",
        "/api/me",
        &[("Host", host), ("Cookie", secure_cookie.as_str())],
        &[],
    )
    .await?;
    let value: serde_json::Value = serde_json::from_slice(&me.body)?;
    assert_eq!(value, json!({ "paired": true, "peer": peer }));
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn pair_http_conflict_keeps_first_waiting_pair() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x09);
    let (other, other_secret) = peer_and_secret(0x0a);
    let server = TestServer::start_local(state.clone()).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let full = invite(&state)?;
    let started_at = state.lock().unwrap().invite.as_ref().unwrap().1;
    let body = pair_body(&full, &peer, &secret);
    let task = tokio::spawn({
        let host = host.clone();
        let origin = origin.clone();
        let body = body.clone();
        async move {
            http(
                addr,
                "POST",
                "/api/pair",
                &[
                    ("Host", host.as_str()),
                    ("Origin", origin.as_str()),
                    ("Content-Type", "application/json"),
                ],
                &body,
            )
            .await
        }
    });
    assert!(wait_until(|| pending_live(&state, &peer)).await);
    assert!(
        crate::local(
            &mut state.lock().unwrap(),
            &crate::Request::Invite,
            "ticket"
        )
        .is_err()
    );
    state.lock().unwrap().invite = Some(("second-invite".into(), started_at));
    let second = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &pair_body("second-invite", &other, &other_secret),
    )
    .await?;
    assert_eq!(second.status, 409);
    assert!(pending_live(&state, &peer));
    assert_eq!(
        state.lock().unwrap().invite.as_ref().unwrap().0,
        "second-invite"
    );
    crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )?;
    let first = timeout(WAIT, task).await???;
    assert_eq!(first.status, 200);
    server.stop().await;
    Ok(())
}

#[tokio::test(start_paused = true)]
async fn pair_http_timeout_returns_408_and_clears_pending() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x0b);
    let server = TestServer::start_local_with(state.clone(), Duration::from_secs(1)).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let body = pair_body(&invite(&state)?, &peer, &secret);
    let reply = http(
        addr,
        "POST",
        "/api/pair",
        &[
            ("Host", host.as_str()),
            ("Origin", origin.as_str()),
            ("Content-Type", "application/json"),
        ],
        &body,
    )
    .await?;
    assert_eq!(reply.status, 408);
    assert!(state.lock().unwrap().pending.is_none());
    assert!(!state.lock().unwrap().trusted.contains_key(&peer));
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn pair_http_client_disconnect_releases_pending_receiver() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x0c);
    let server = TestServer::start_local(state.clone()).await?;
    let addr = server.addr;
    let host = TEST_HOST.to_string();
    let origin = TEST_ORIGIN.to_string();
    let body = pair_body(&invite(&state)?, &peer, &secret);
    let mut stream = TcpStream::connect(addr).await?;
    let request = format!(
        "POST /api/pair HTTP/1.1\r\nHost: {host}\r\nOrigin: {origin}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n",
        body.len()
    );
    stream.write_all(request.as_bytes()).await?;
    stream.write_all(&body).await?;
    stream.flush().await?;
    assert!(wait_until(|| pending_live(&state, &peer)).await);
    drop(stream);
    let released = wait_until(|| {
        let access = state.lock().unwrap();
        access
            .pending
            .as_ref()
            .is_none_or(|pending| pending.tx.receiver_count() == 0)
    })
    .await;
    assert!(
        released,
        "pending receiver was not dropped after client disconnect"
    );
    assert!(
        state.lock().unwrap().pending.is_none(),
        "client disconnect must clear pending, not leave a stale attempt"
    );
    let err = crate::local(
        &mut state.lock().unwrap(),
        &crate::Request::Approve(peer.clone()),
        "",
    )
    .expect_err("Approve must fail after the HTTP client disconnects");
    let message = err.to_string();
    assert!(
        message.contains("Request expired or identity mismatch")
            || message.contains("No pending pairing"),
        "unexpected Approve error: {message}"
    );
    server.stop().await;
    Ok(())
}

#[tokio::test(start_paused = true)]
async fn pair_http_body_timeout_returns_408_without_holding_pair_state() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let server = TestServer::start_local_timeouts(
        state.clone(),
        crate::APPROVAL_TTL,
        Duration::from_secs(1),
    )
    .await?;
    let mut stream = TcpStream::connect(server.addr).await?;
    let partial = format!(
        "POST /api/pair HTTP/1.1\r\nHost: {TEST_HOST}\r\nOrigin: {TEST_ORIGIN}\r\nContent-Type: application/json\r\nContent-Length: 100\r\nConnection: close\r\n\r\n{{"
    );
    stream.write_all(partial.as_bytes()).await?;
    stream.flush().await?;
    let mut raw = Vec::new();
    timeout(WAIT, stream.read_to_end(&mut raw)).await??;
    let reply = parse_reply(&raw)?;
    assert_eq!(reply.status, 408);
    assert!(state.lock().unwrap().pending.is_none());
    server.stop().await;
    Ok(())
}

#[tokio::test]
async fn pair_http_rejects_configured_host_scheme_and_default_port_mismatches() -> Result<()> {
    let (_temp, state) = temp_state()?;
    let (peer, secret) = peer_and_secret(0x0e);
    let server = TestServer::start(
        state.clone(),
        crate::web::WebConfig::new(Some("box.ts.net"))?,
    )
    .await?;
    let full = invite(&state)?;
    let body = pair_body(&full, &peer, &secret);
    for (host, origin) in [
        ("box.ts.net", "http://box.ts.net"),
        ("box.ts.net", "http://box.ts.net:443"),
        ("box.ts.net", "https://box.ts.net:8443"),
        ("box.ts.net", "https://box.ts.net:80"),
        ("127.0.0.1:7681", "http://box.ts.net"),
    ] {
        let reply = http(
            server.addr,
            "POST",
            "/api/pair",
            &[
                ("Host", host),
                ("Origin", origin),
                ("Content-Type", "application/json"),
            ],
            &body,
        )
        .await?;
        assert_eq!(reply.status, 403, "host {host} origin {origin}");
        assert!(
            state.lock().unwrap().invite.is_some(),
            "rejected origin consumed invite: {host} {origin}"
        );
    }
    // Allowed Tailscale Serve rewrite reaches body parsing (400), not an origin rejection.
    let malformed = http(
        server.addr,
        "POST",
        "/api/pair",
        &[
            ("Host", TEST_HOST),
            ("Origin", "https://box.ts.net"),
            ("Content-Type", "application/json"),
        ],
        b"{",
    )
    .await?;
    assert_eq!(malformed.status, 400);
    assert!(state.lock().unwrap().invite.is_some());
    server.stop().await;
    Ok(())
}
