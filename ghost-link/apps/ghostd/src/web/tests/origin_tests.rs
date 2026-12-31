use crate::web::origin::{
    AllowedHosts, Authority, GuardFailure, Origin, Scheme, check_cross_origin, check_host,
    parse_origin,
};
use axum::http::{HeaderMap, HeaderValue, header};

fn headers(pairs: &[(&str, &str)]) -> HeaderMap {
    let mut map = HeaderMap::new();
    for (name, value) in pairs {
        map.append(
            axum::http::HeaderName::from_bytes(name.as_bytes()).unwrap(),
            HeaderValue::from_str(value).unwrap(),
        );
    }
    map
}

fn authority(raw: &str) -> Authority {
    Authority::parse(raw).expect("valid authority")
}

fn origin(raw: &str) -> Origin {
    parse_origin(raw).expect("valid origin")
}

#[test]
fn authority_and_origin_parsing_keep_exact_ports_and_scheme() {
    assert_eq!(
        authority("Example.TS.NET:443"),
        authority("example.ts.net:443")
    );
    assert_ne!(authority("example.ts.net:443"), authority("example.ts.net"));
    assert_ne!(authority("example.ts.net:80"), authority("example.ts.net"));
    assert_ne!(authority("127.0.0.1:7681"), authority("127.0.0.1:7682"));
    assert_eq!(
        origin("https://Example.TS.NET"),
        Origin {
            scheme: Scheme::Https,
            authority: authority("example.ts.net"),
        }
    );
    assert_eq!(
        origin("http://127.0.0.1:7681/"),
        Origin {
            scheme: Scheme::Http,
            authority: authority("127.0.0.1:7681"),
        }
    );
    assert_eq!(
        origin("http://[::1]:7681").authority,
        authority("[::1]:7681")
    );
    for reject in [
        "",
        "user@host",
        "host/path",
        "host?query",
        "host#fragment",
        "host:notaport",
        "host:0",
        "host:70000",
        "host with space",
        "http://host",
    ] {
        assert!(Authority::parse(reject).is_none(), "accepted {reject:?}");
    }
    for reject in [
        "null",
        "ws://127.0.0.1:7681",
        "ftp://127.0.0.1:7681",
        "http://127.0.0.1:7681/path",
        "http://127.0.0.1:7681?query",
        "https://",
    ] {
        assert!(parse_origin(reject).is_none(), "accepted origin {reject:?}");
    }
}

#[test]
fn loopback_requires_http_exact_port_and_configured_requires_https() {
    let hosts = AllowedHosts::new(None).unwrap();
    assert!(hosts.allows(&authority("127.0.0.1:7681")));
    assert!(hosts.allows(&authority("LOCALHOST:7681")));
    assert!(!hosts.allows(&authority("127.0.0.1:7682")));
    assert!(!hosts.allows(&authority("127.0.0.1")));
    assert!(!hosts.allows(&authority("localhost:80")));
    assert!(!hosts.allows(&authority("evil.example:7681")));
    assert_eq!(
        hosts.websocket_sources(),
        vec!["ws://127.0.0.1:7681", "ws://localhost:7681"]
    );

    let loopback = authority("127.0.0.1:7681");
    assert!(hosts.accepts_origin(&loopback, &origin("http://127.0.0.1:7681")));
    assert!(!hosts.accepts_origin(&loopback, &origin("http://localhost:7681")));
    assert!(!hosts.accepts_origin(&loopback, &origin("https://127.0.0.1:7681")));
    assert!(!hosts.accepts_origin(&loopback, &origin("http://127.0.0.1:7682")));
    assert!(!hosts.accepts_origin(&loopback, &origin("http://127.0.0.1")));
    assert!(!hosts.accepts_origin(&loopback, &origin("http://127.0.0.1:80")));

    let configured = AllowedHosts::new(Some("Box.TS.NET")).unwrap();
    let tailnet = authority("box.ts.net");
    assert!(configured.allows(&tailnet));
    // Host allowlist stays exact: box.ts.net does not admit explicit :443 Host.
    assert!(!configured.allows(&authority("box.ts.net:443")));
    assert!(configured.accepts_origin(&tailnet, &origin("https://box.ts.net")));
    assert!(configured.accepts_origin(&tailnet, &origin("https://box.ts.net:443")));
    // Tailscale Serve may forward HTTP to loopback while the browser keeps its origin.
    assert!(configured.accepts_origin(&loopback, &origin("https://box.ts.net")));
    assert!(configured.accepts_origin(&loopback, &origin("https://box.ts.net:443")));
    // Scheme and port mismatches are rejected on both preserved and rewritten Host.
    for bad in [
        "http://box.ts.net",
        "http://box.ts.net:443",
        "https://box.ts.net:8443",
        "https://box.ts.net:80",
    ] {
        assert!(
            !configured.accepts_origin(&tailnet, &origin(bad)),
            "accepted configured origin {bad}"
        );
        assert!(
            !configured.accepts_origin(&loopback, &origin(bad)),
            "accepted rewrite origin {bad}"
        );
    }
    assert!(!configured.accepts_origin(&tailnet, &origin("http://127.0.0.1:7681")));
    assert!(!configured.accepts_origin(&loopback, &origin("http://localhost:7681")));
    assert!(!configured.accepts_origin(&loopback, &origin("https://evil.example")));
    assert_eq!(
        configured.websocket_sources(),
        vec![
            "ws://127.0.0.1:7681",
            "ws://localhost:7681",
            "wss://box.ts.net",
            "ws://box.ts.net",
        ]
    );

    let ported = AllowedHosts::new(Some("box.ts.net:8443")).unwrap();
    let ported_host = authority("box.ts.net:8443");
    assert!(ported.allows(&ported_host));
    assert!(!ported.allows(&tailnet));
    assert!(ported.accepts_origin(&ported_host, &origin("https://box.ts.net:8443")));
    assert!(ported.accepts_origin(&loopback, &origin("https://box.ts.net:8443")));
    assert!(!ported.accepts_origin(&ported_host, &origin("https://box.ts.net")));
    assert!(!ported.accepts_origin(&ported_host, &origin("https://box.ts.net:443")));
    assert!(!ported.accepts_origin(&loopback, &origin("https://box.ts.net:9999")));
    assert_eq!(
        ported.websocket_sources(),
        vec![
            "ws://127.0.0.1:7681",
            "ws://localhost:7681",
            "wss://box.ts.net:8443",
            "ws://box.ts.net:8443",
        ]
    );

    for bad in [
        "http://box.ts.net",
        "https://box.ts.net",
        "box.ts.net/path",
        "",
        "box.ts.net:99999",
        "box.ts.net:0",
    ] {
        assert!(
            AllowedHosts::new(Some(bad)).is_err(),
            "accepted --web-host {bad}"
        );
    }
    assert!(AllowedHosts::new(Some("box.ts.net:443")).is_ok());
    assert!(AllowedHosts::new(Some("box.ts.net:8443")).is_ok());
}

#[test]
fn cross_origin_checks_cover_scheme_port_rebinding_and_fetch_site() {
    let hosts = AllowedHosts::new(None).unwrap();
    let same = headers(&[
        ("host", "127.0.0.1:7681"),
        ("origin", "http://127.0.0.1:7681"),
    ]);
    assert!(check_cross_origin(&same, &hosts).is_ok());
    assert!(check_host(&same, &hosts).is_ok());

    let missing_origin = headers(&[("host", "127.0.0.1:7681")]);
    assert_eq!(
        check_cross_origin(&missing_origin, &hosts).unwrap_err(),
        GuardFailure::OriginMissing
    );
    assert!(check_host(&missing_origin, &hosts).is_ok());

    for bad_origin in [
        "http://localhost:7681",
        "http://127.0.0.1:7682",
        "https://127.0.0.1:7681",
        "http://127.0.0.1",
    ] {
        let case = headers(&[("host", "127.0.0.1:7681"), ("origin", bad_origin)]);
        assert_eq!(
            check_cross_origin(&case, &hosts).unwrap_err(),
            GuardFailure::CrossOrigin,
            "origin {bad_origin}"
        );
    }

    let rebinding = headers(&[
        ("host", "evil.example:7681"),
        ("origin", "http://127.0.0.1:7681"),
    ]);
    assert_eq!(
        check_cross_origin(&rebinding, &hosts).unwrap_err(),
        GuardFailure::Host
    );
    assert_eq!(
        check_host(&rebinding, &hosts).unwrap_err(),
        GuardFailure::Host
    );

    let invalid_origin = headers(&[("host", "127.0.0.1:7681"), ("origin", "null")]);
    assert_eq!(
        check_cross_origin(&invalid_origin, &hosts).unwrap_err(),
        GuardFailure::OriginInvalid
    );

    let cross_site = headers(&[
        ("host", "127.0.0.1:7681"),
        ("origin", "http://127.0.0.1:7681"),
        ("sec-fetch-site", "cross-site"),
    ]);
    assert_eq!(
        check_cross_origin(&cross_site, &hosts).unwrap_err(),
        GuardFailure::FetchSite
    );
    let same_site = headers(&[
        ("host", "127.0.0.1:7681"),
        ("origin", "http://127.0.0.1:7681"),
        ("sec-fetch-site", "same-origin"),
    ]);
    assert!(check_cross_origin(&same_site, &hosts).is_ok());

    let missing_host = headers(&[("origin", "http://127.0.0.1:7681")]);
    assert_eq!(
        check_host(&missing_host, &hosts).unwrap_err(),
        GuardFailure::Host
    );

    let mut duplicate_host = same.clone();
    duplicate_host.append(header::HOST, HeaderValue::from_static("evil.example"));
    assert_eq!(
        check_host(&duplicate_host, &hosts).unwrap_err(),
        GuardFailure::Host
    );

    let mut duplicate_origin = same.clone();
    duplicate_origin.append(
        header::ORIGIN,
        HeaderValue::from_static("http://evil.example"),
    );
    assert_eq!(
        check_cross_origin(&duplicate_origin, &hosts).unwrap_err(),
        GuardFailure::OriginInvalid
    );

    // Configured HTTPS host: http:// and wrong ports are rejected; loopback
    // rewrite with the exact configured origin is accepted.
    let configured = AllowedHosts::new(Some("box.ts.net")).unwrap();
    let preserved = headers(&[("host", "box.ts.net"), ("origin", "https://box.ts.net")]);
    assert!(check_cross_origin(&preserved, &configured).is_ok());
    let rewritten = headers(&[("host", "127.0.0.1:7681"), ("origin", "https://box.ts.net")]);
    assert!(check_cross_origin(&rewritten, &configured).is_ok());
    for (host, bad_origin) in [
        ("box.ts.net", "http://box.ts.net"),
        ("box.ts.net", "https://box.ts.net:8443"),
        ("127.0.0.1:7681", "http://box.ts.net"),
        ("box.ts.net", "http://127.0.0.1:7681"),
    ] {
        let case = headers(&[("host", host), ("origin", bad_origin)]);
        assert_eq!(
            check_cross_origin(&case, &configured).unwrap_err(),
            GuardFailure::CrossOrigin,
            "host {host} origin {bad_origin}"
        );
    }
}
