//! Ghost Web: a loopback HTTP/WebSocket adapter over the Ghost Link framed protocol.
//!
//! A browser is an ordinary trusted peer whose 64-character lowercase hex ID is
//! paired through the same single-use invitation and local approval as a phone.
//! The only transport difference is that HTTP carries the peer credential in an
//! HttpOnly cookie and WebSocket bytes are bridged onto `handle`/`run`.
use anyhow::{Context, Result};
use axum::{
    Router,
    extract::{Request, State},
    http::{HeaderName, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use std::sync::Arc;
use std::time::Duration;
use tokio::{
    net::TcpListener,
    sync::{Semaphore, watch},
};

mod auth;
mod origin;
mod pair;
mod static_files;
#[cfg(test)]
mod tests;
mod ws;

pub(crate) const WEB_BIND: &str = "127.0.0.1:7681";
pub(crate) const MAX_PAIR_BODY: usize = 4 * 1024;
pub(crate) const MAX_PAIR_CONCURRENT: usize = 4;
pub(crate) const MAX_WS_CONCURRENT: usize = 48;
pub(crate) const PAIR_BODY_TIMEOUT: Duration = Duration::from_secs(5);
const X_CONTENT_TYPE_OPTIONS: HeaderName = HeaderName::from_static("x-content-type-options");
const REFERRER_POLICY: HeaderName = HeaderName::from_static("referrer-policy");

#[derive(Clone, Debug)]
pub struct WebConfig {
    hosts: origin::AllowedHosts,
    pairing_timeout: Duration,
    pair_body_timeout: Duration,
}

impl WebConfig {
    pub fn new(web_host: Option<&str>) -> Result<Self> {
        Ok(Self {
            hosts: origin::AllowedHosts::new(web_host)?,
            pairing_timeout: crate::APPROVAL_TTL,
            pair_body_timeout: PAIR_BODY_TIMEOUT,
        })
    }
}

#[derive(Clone)]
pub(crate) struct AppState {
    pub(crate) state: crate::State,
    pub(crate) hosts: origin::AllowedHosts,
    pub(crate) pair_slots: Arc<Semaphore>,
    pub(crate) ws_slots: Arc<Semaphore>,
    pub(crate) pairing_timeout: Duration,
    pub(crate) pair_body_timeout: Duration,
    pub(crate) content_security_policy: HeaderValue,
}

fn content_security_policy(hosts: &origin::AllowedHosts) -> String {
    let websocket = hosts.websocket_sources().join(" ");
    format!(
        "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; connect-src 'self' {websocket}; img-src 'self' data:; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
    )
}

pub(crate) fn router(state: crate::State, config: WebConfig) -> Router {
    let policy = content_security_policy(&config.hosts);
    let content_security_policy = HeaderValue::from_str(&policy)
        .unwrap_or_else(|_| HeaderValue::from_static("default-src 'none'"));
    let app = AppState {
        state,
        hosts: config.hosts,
        pair_slots: Arc::new(Semaphore::new(MAX_PAIR_CONCURRENT)),
        ws_slots: Arc::new(Semaphore::new(MAX_WS_CONCURRENT)),
        pairing_timeout: config.pairing_timeout,
        pair_body_timeout: config.pair_body_timeout,
        content_security_policy,
    };
    Router::new()
        .route("/", get(static_files::index))
        .route("/app.js", get(static_files::app_js))
        .route("/protocol.js", get(static_files::protocol_js))
        .route("/style.css", get(static_files::style_css))
        .route("/ghostty-web.js", get(static_files::ghostty_web_js))
        .route("/ghostty-vt.wasm", get(static_files::ghostty_vt_wasm))
        .route("/api/pair", post(pair::pair))
        .route("/api/me", get(pair::me))
        .route("/ws", get(ws::upgrade))
        .fallback(static_files::not_found)
        .layer(middleware::from_fn_with_state(app.clone(), security_guard))
        .with_state(app)
}

pub(crate) async fn serve(
    listener: TcpListener,
    state: crate::State,
    config: WebConfig,
    mut shutdown: watch::Receiver<bool>,
) -> Result<()> {
    axum::serve(listener, router(state, config))
        .with_graceful_shutdown(async move {
            let _ = shutdown.wait_for(|stop| *stop).await;
        })
        .await
        .context("Ghost Web listener failed")?;
    Ok(())
}

/// Reject any request whose Host is not allowlisted, including static assets
/// and API errors. Security headers and API no-store apply to every response.
async fn security_guard(State(app): State<AppState>, request: Request, next: Next) -> Response {
    let path = request.uri().path().to_owned();
    let mut response = match origin::check_host(request.headers(), &app.hosts) {
        Ok(_) => next.run(request).await,
        Err(failure) => text(StatusCode::FORBIDDEN, failure.message()),
    };
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        app.content_security_policy.clone(),
    );
    headers.insert(X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    headers.insert(REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    if path.starts_with("/api/") || path == "/ws" {
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    }
    response
}

pub(crate) fn text(status: StatusCode, message: &'static str) -> Response {
    (
        status,
        [(
            header::CONTENT_TYPE,
            HeaderValue::from_static("text/plain; charset=utf-8"),
        )],
        message,
    )
        .into_response()
}

pub(crate) fn json(body: serde_json::Value) -> Response {
    (
        [(
            header::CONTENT_TYPE,
            HeaderValue::from_static("application/json"),
        )],
        body.to_string(),
    )
        .into_response()
}
