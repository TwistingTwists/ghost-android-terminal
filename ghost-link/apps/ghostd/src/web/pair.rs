//! Pairing and identity endpoints.
use super::{AppState, auth, json, origin, text};
use axum::{
    body::Body,
    extract::{Request, State},
    http::{HeaderMap, StatusCode, header},
    response::Response,
};
use futures_util::StreamExt;
use tokio::time::timeout;

/// Drop guard that releases a pending attempt when the HTTP handler is
/// cancelled by a browser abort, so Approve's receiver_count guard fails.
struct PendingCleanup(crate::State);

impl Drop for PendingCleanup {
    fn drop(&mut self) {
        let mut access = self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        access.clear_dead_pending();
    }
}

const MAX_PAIR_DRAIN: usize = 64 * 1024;

async fn read_body(body: Body) -> Result<Vec<u8>, StatusCode> {
    let mut stream = body.into_data_stream();
    let mut bytes = Vec::new();
    let mut too_large = false;
    let mut drained = 0usize;
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| StatusCode::BAD_REQUEST)?;
        if too_large || bytes.len().saturating_add(chunk.len()) > super::MAX_PAIR_BODY {
            too_large = true;
            bytes.clear();
            drained = drained.saturating_add(chunk.len());
            if drained > MAX_PAIR_DRAIN {
                return Err(StatusCode::PAYLOAD_TOO_LARGE);
            }
            continue;
        }
        bytes.extend_from_slice(&chunk);
    }
    if too_large {
        Err(StatusCode::PAYLOAD_TOO_LARGE)
    } else {
        Ok(bytes)
    }
}

fn pair_start_status(error: crate::PairStartError) -> (StatusCode, &'static str) {
    match error {
        crate::PairStartError::InvalidPeer => (StatusCode::BAD_REQUEST, "Invalid browser ID"),
        crate::PairStartError::NoInvitation | crate::PairStartError::InvalidInvitation => {
            (StatusCode::FORBIDDEN, "Invalid or expired invitation")
        }
        crate::PairStartError::Busy => (StatusCode::CONFLICT, "Pairing already in progress"),
    }
}

pub(crate) async fn pair(State(app): State<AppState>, request: Request) -> Response {
    let (parts, body) = request.into_parts();
    if let Err(failure) = origin::check_cross_origin(&parts.headers, &app.hosts) {
        return text(StatusCode::FORBIDDEN, failure.message());
    }
    let body = match timeout(app.pair_body_timeout, read_body(body)).await {
        Err(_) => return text(StatusCode::REQUEST_TIMEOUT, "Pairing request timed out"),
        Ok(Ok(body)) => body,
        Ok(Err(status)) => {
            return text(
                status,
                if status == StatusCode::PAYLOAD_TOO_LARGE {
                    "Pairing request body is too large"
                } else {
                    "Could not read pairing request"
                },
            );
        }
    };
    let Ok(value) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return text(StatusCode::BAD_REQUEST, "Malformed pairing request");
    };
    let Some(object) = value.as_object() else {
        return text(StatusCode::BAD_REQUEST, "Malformed pairing request");
    };
    let (Some(invite), Some(peer), Some(secret)) = (
        object.get("invite").and_then(serde_json::Value::as_str),
        object.get("peer").and_then(serde_json::Value::as_str),
        object.get("secret").and_then(serde_json::Value::as_str),
    ) else {
        return text(StatusCode::BAD_REQUEST, "Malformed pairing request");
    };
    if !crate::valid_peer_id(peer) || !crate::valid_peer_id(secret) {
        return text(StatusCode::BAD_REQUEST, "Malformed browser identity");
    }
    if !auth::peer_matches_secret(peer, secret) {
        return text(StatusCode::BAD_REQUEST, "Browser ID does not match secret");
    }
    let peer = peer.to_owned();
    let secret = secret.to_owned();
    // Acquire the pairing concurrency slot only after the short body read, so
    // stalled request bodies cannot occupy all pair slots.
    let Ok(_slot) = app.pair_slots.clone().try_acquire_owned() else {
        return text(
            StatusCode::TOO_MANY_REQUESTS,
            "Too many pairing requests in progress",
        );
    };
    // Declared before the receiver so cancellation drops our wait receiver
    // before the cleanup guard runs.
    let wait = {
        let mut access = app.state.lock().unwrap_or_else(|p| p.into_inner());
        match access.begin_pairing(&peer, invite) {
            Ok(wait) => wait,
            Err(error) => {
                let (status, message) = pair_start_status(error);
                return text(status, message);
            }
        }
    };
    let _cleanup = PendingCleanup(app.state.clone());
    let outcome = crate::await_pairing(wait, app.pairing_timeout).await;
    match outcome {
        crate::ApprovalOutcome::Approved => {
            let secure = auth::is_https(&parts.headers, &parts.uri);
            let mut response = json(serde_json::json!({ "peer": peer }));
            let cookie = auth::session_cookie(&peer, &secret, secure);
            if let Ok(value) = header::HeaderValue::from_str(&cookie) {
                response.headers_mut().insert(header::SET_COOKIE, value);
            }
            response
        }
        crate::ApprovalOutcome::TimedOut => text(StatusCode::REQUEST_TIMEOUT, "Pairing timed out"),
        crate::ApprovalOutcome::Cancelled => {
            text(StatusCode::CONFLICT, "Pairing was cancelled or superseded")
        }
    }
}

pub(crate) async fn me(State(app): State<AppState>, headers: HeaderMap) -> Response {
    let Some(peer) = auth::authenticate(&headers) else {
        return json(serde_json::json!({ "paired": false }));
    };
    let paired = app
        .state
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .is_trusted(&peer);
    if paired {
        json(serde_json::json!({ "paired": true, "peer": peer }))
    } else {
        json(serde_json::json!({ "paired": false }))
    }
}
