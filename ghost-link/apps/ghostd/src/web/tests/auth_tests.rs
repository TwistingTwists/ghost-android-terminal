use super::*;
use crate::valid_peer_id;
use crate::web::auth::{
    COOKIE_HTTP, COOKIE_HTTPS, authenticate, is_https, peer_matches_secret, session_cookie,
    sha256_hex,
};
use axum::http::{HeaderMap, HeaderValue, Uri, header};

fn cookie_headers(value: &str) -> HeaderMap {
    let mut headers = HeaderMap::new();
    headers.insert(header::COOKIE, HeaderValue::from_str(value).unwrap());
    headers
}

#[test]
fn browser_identity_format_and_secret_binding() {
    let (peer, secret) = peer_and_secret(0x2a);
    assert!(valid_peer_id(&peer));
    assert!(valid_peer_id(&secret));
    assert!(peer_matches_secret(&peer, &secret));
    assert_eq!(sha256_hex(secret.as_bytes()), peer);

    assert!(!peer_matches_secret(&peer, "0".repeat(64).as_str()));
    assert!(!peer_matches_secret(&peer.to_uppercase(), &secret));
    assert!(!peer_matches_secret("../evil", &secret));
    assert!(!valid_peer_id(&peer[..63]));
    assert!(!valid_peer_id(&format!("{peer}0")));
    assert!(!valid_peer_id(&"A".repeat(64)));
    assert!(!valid_peer_id(&secret.to_uppercase()));
}

#[test]
fn cookies_authenticate_only_well_formed_lowercase_bound_secrets() {
    let (peer, secret) = peer_and_secret(0x11);
    let good = format!("{peer}.{secret}");

    let mut headers = HeaderMap::new();
    headers.insert(
        header::COOKIE,
        HeaderValue::from_str(&format!("theme=dark; {COOKIE_HTTP}={good}; other=1")).unwrap(),
    );
    assert_eq!(authenticate(&headers).as_deref(), Some(peer.as_str()));

    let mut https_headers = HeaderMap::new();
    https_headers.insert(
        header::COOKIE,
        HeaderValue::from_str(&format!("{COOKIE_HTTPS}={good}")).unwrap(),
    );
    assert_eq!(authenticate(&https_headers).as_deref(), Some(peer.as_str()));

    assert!(authenticate(&HeaderMap::new()).is_none());
    for bad in [
        format!("{COOKIE_HTTP}={peer}"),
        format!("{COOKIE_HTTP}={peer}.{}", "0".repeat(64)),
        format!("{COOKIE_HTTP}={}.{secret}", peer.to_uppercase()),
        format!("{COOKIE_HTTP}=../.{secret}"),
        format!("{COOKIE_HTTP}={peer}.../{secret}"),
        format!("{COOKIE_HTTP}={peer}.{secret}extra"),
        format!("{COOKIE_HTTP}={}", secret),
        format!("unknown={good}"),
    ] {
        assert!(
            authenticate(&cookie_headers(&bad)).is_none(),
            "accepted cookie {bad}"
        );
    }

    // A bad first cookie does not prevent a later valid one from authenticating.
    let mut mix = HeaderMap::new();
    mix.insert(
        header::COOKIE,
        HeaderValue::from_str(&format!("{COOKIE_HTTP}=bad; {COOKIE_HTTP}={good}")).unwrap(),
    );
    assert_eq!(authenticate(&mix).as_deref(), Some(peer.as_str()));
}

#[test]
fn session_cookie_flags_match_transport_security() {
    let (peer, secret) = peer_and_secret(0x22);
    let plain = session_cookie(&peer, &secret, false);
    assert!(plain.starts_with(&format!("{COOKIE_HTTP}={peer}.{secret};")));
    assert!(plain.contains("HttpOnly"));
    assert!(plain.contains("SameSite=Strict"));
    assert!(plain.contains("Path=/"));
    assert!(!plain.contains("Secure"));

    let secure = session_cookie(&peer, &secret, true);
    assert!(secure.starts_with(&format!("{COOKIE_HTTPS}={peer}.{secret};")));
    assert!(secure.contains("Secure"));
    assert!(secure.contains("HttpOnly"));
    assert!(secure.contains("SameSite=Strict"));
    assert!(secure.contains("Path=/"));
}

#[test]
fn https_detection_accepts_forwarded_proto_and_uri_scheme() {
    let uri = "/ws".parse::<Uri>().unwrap();
    let mut headers = HeaderMap::new();
    assert!(!is_https(&headers, &uri));
    for value in ["https", "HTTPS", "http, https", "https,"] {
        headers.insert("x-forwarded-proto", HeaderValue::from_str(value).unwrap());
        assert!(is_https(&headers, &uri), "x-forwarded-proto={value}");
    }
    headers.remove("x-forwarded-proto");
    headers.insert(
        "forwarded",
        HeaderValue::from_static("for=1.2.3.4;proto=https;host=box.ts.net"),
    );
    assert!(is_https(&headers, &uri));
    headers.insert("forwarded", HeaderValue::from_static("proto=http"));
    assert!(!is_https(&headers, &uri));
    let https_uri = "https://box.ts.net/ws".parse::<Uri>().unwrap();
    assert!(is_https(&HeaderMap::new(), &https_uri));
}
