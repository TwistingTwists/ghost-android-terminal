//! Embedded Ghost Web assets. No directory traversal or filesystem access.
use axum::{
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};

const INDEX_HTML: &[u8] = include_bytes!("../../web/index.html");
const APP_JS: &[u8] = include_bytes!("../../web/app.js");
const PROTOCOL_JS: &[u8] = include_bytes!("../../web/protocol.js");
const STYLE_CSS: &[u8] = include_bytes!("../../web/style.css");
const GHOSTTY_WEB_JS: &[u8] = include_bytes!("../../web/vendor/ghostty-web.js");
const GHOSTTY_VT_WASM: &[u8] = include_bytes!("../../web/vendor/ghostty-vt.wasm");

fn asset(content_type: &'static str, body: &'static [u8]) -> Response {
    (
        [(
            header::CONTENT_TYPE,
            header::HeaderValue::from_static(content_type),
        )],
        body,
    )
        .into_response()
}

pub(crate) async fn index() -> Response {
    asset("text/html; charset=utf-8", INDEX_HTML)
}

pub(crate) async fn app_js() -> Response {
    asset("text/javascript; charset=utf-8", APP_JS)
}

pub(crate) async fn protocol_js() -> Response {
    asset("text/javascript; charset=utf-8", PROTOCOL_JS)
}

pub(crate) async fn style_css() -> Response {
    asset("text/css; charset=utf-8", STYLE_CSS)
}

pub(crate) async fn ghostty_web_js() -> Response {
    asset("text/javascript; charset=utf-8", GHOSTTY_WEB_JS)
}

pub(crate) async fn ghostty_vt_wasm() -> Response {
    asset("application/wasm", GHOSTTY_VT_WASM)
}

pub(crate) async fn not_found() -> Response {
    (
        StatusCode::NOT_FOUND,
        [(
            header::CONTENT_TYPE,
            header::HeaderValue::from_static("text/plain; charset=utf-8"),
        )],
        "Not found",
    )
        .into_response()
}
