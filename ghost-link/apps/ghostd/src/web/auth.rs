//! Browser identity, cookie authentication, and HTTPS detection.
use axum::http::{HeaderMap, Uri, header};
use sha2::{Digest, Sha256};
use std::fmt::Write;

pub(crate) const COOKIE_HTTP: &str = "ghost_web";
pub(crate) const COOKIE_HTTPS: &str = "__Host-ghost_web";

pub(crate) fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    let mut out = String::with_capacity(64);
    for byte in digest {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

/// The browser derives its peer ID as the lowercase SHA-256 of its 64-character
/// hex secret text (the value sent in JSON).
pub(crate) fn peer_matches_secret(peer: &str, secret: &str) -> bool {
    crate::valid_peer_id(peer)
        && crate::valid_peer_id(secret)
        && sha256_hex(secret.as_bytes()) == peer
}

fn verify_cookie_value(value: &str) -> Option<String> {
    let (peer, secret) = value.split_once('.')?;
    if !crate::valid_peer_id(peer)
        || !crate::valid_peer_id(secret)
        || !peer_matches_secret(peer, secret)
    {
        return None;
    }
    Some(peer.to_owned())
}

/// Return the authenticated browser peer ID from a `ghost_web` or
/// `__Host-ghost_web` cookie. Loopback is never a credential.
pub(crate) fn authenticate(headers: &HeaderMap) -> Option<String> {
    for header_value in headers.get_all(header::COOKIE) {
        let Ok(text) = header_value.to_str() else {
            continue;
        };
        for part in text.split(';') {
            let Some((name, value)) = part.trim().split_once('=') else {
                continue;
            };
            if name != COOKIE_HTTP && name != COOKIE_HTTPS {
                continue;
            }
            if let Some(peer) = verify_cookie_value(value.trim()) {
                return Some(peer);
            }
        }
    }
    None
}

pub(crate) fn session_cookie(peer: &str, secret: &str, secure: bool) -> String {
    let value = format!("{peer}.{secret}");
    if secure {
        format!("{COOKIE_HTTPS}={value}; HttpOnly; Secure; SameSite=Strict; Path=/")
    } else {
        format!("{COOKIE_HTTP}={value}; HttpOnly; SameSite=Strict; Path=/")
    }
}

/// Decide the Secure cookie attribute from the request, including Tailscale
/// Serve's `X-Forwarded-Proto: https`. Forwarded headers are used only here,
/// never for authentication or authorization.
pub(crate) fn is_https(headers: &HeaderMap, uri: &Uri) -> bool {
    if super::origin::request_scheme_is_https(uri) {
        return true;
    }
    let forwarded_proto = headers.get_all("x-forwarded-proto").iter().any(|value| {
        value.to_str().is_ok_and(|text| {
            text.split(',')
                .any(|part| part.trim().eq_ignore_ascii_case("https"))
        })
    });
    if forwarded_proto {
        return true;
    }
    headers.get_all("forwarded").iter().any(|value| {
        value.to_str().is_ok_and(|text| {
            text.split([',', ';']).any(|part| {
                part.trim().split_once('=').is_some_and(|(name, proto)| {
                    name.trim().eq_ignore_ascii_case("proto")
                        && proto.trim().trim_matches('"').eq_ignore_ascii_case("https")
                })
            })
        })
    })
}
