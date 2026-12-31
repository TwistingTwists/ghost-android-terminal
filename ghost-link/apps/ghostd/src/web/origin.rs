//! Host allowlist and same-origin checks for the loopback web listener.
use anyhow::{Context, Result, bail};
use axum::http::{
    HeaderMap, Uri,
    header::{self, HeaderName},
};
use std::collections::HashSet;

pub(crate) const DEFAULT_HOSTS: [&str; 2] = ["127.0.0.1:7681", "localhost:7681"];
const FETCH_SITE: HeaderName = HeaderName::from_static("sec-fetch-site");
pub(crate) const MAX_AUTHORITY: usize = 255;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub(crate) enum Scheme {
    Http,
    Https,
}

impl Scheme {
    fn parse(raw: &str) -> Option<Self> {
        if raw.eq_ignore_ascii_case("http") {
            Some(Self::Http)
        } else if raw.eq_ignore_ascii_case("https") {
            Some(Self::Https)
        } else {
            None
        }
    }

    fn default_port(self) -> u16 {
        match self {
            Self::Http => 80,
            Self::Https => 443,
        }
    }
}

/// A parsed browser authority (lowercase host and exact optional port).
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub(crate) struct Authority {
    host: String,
    port: Option<u16>,
}

impl Authority {
    pub(crate) fn parse(raw: &str) -> Option<Self> {
        let raw = raw.trim();
        if raw.is_empty()
            || raw.len() > MAX_AUTHORITY
            || raw.bytes().any(|b| b <= b' ' || b >= 0x7f)
            || raw.contains(['@', '/', '?', '#'])
        {
            return None;
        }
        let (host, port) = if raw.starts_with('[') {
            let (head, tail) = raw.split_once(']')?;
            let port = match tail {
                "" => None,
                other => Some(parse_port(other.strip_prefix(':')?)?),
            };
            (format!("{}]", head.to_ascii_lowercase()), port)
        } else {
            match raw.split_once(':') {
                Some((host, port)) => {
                    if port.contains(':') {
                        return None;
                    }
                    (host.to_ascii_lowercase(), Some(parse_port(port)?))
                }
                None => (raw.to_ascii_lowercase(), None),
            }
        };
        if !(valid_hostname(&host) || valid_ipv6_literal(&host)) {
            return None;
        }
        Some(Self { host, port })
    }

    fn text(&self) -> String {
        match self.port {
            Some(port) => format!("{}:{port}", self.host),
            None => self.host.clone(),
        }
    }
}

fn parse_port(text: &str) -> Option<u16> {
    if text.is_empty() || text.len() > 5 || !text.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let port: u16 = text.parse().ok()?;
    (port != 0).then_some(port)
}

fn valid_hostname(host: &str) -> bool {
    !host.is_empty()
        && !host.starts_with('.')
        && !host.ends_with('.')
        && host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
}

fn valid_ipv6_literal(host: &str) -> bool {
    let Some(inner) = host
        .strip_prefix('[')
        .and_then(|rest| rest.strip_suffix(']'))
    else {
        return false;
    };
    !inner.is_empty()
        && inner
            .bytes()
            .all(|b| b.is_ascii_hexdigit() || matches!(b, b':' | b'.'))
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Origin {
    pub(crate) scheme: Scheme,
    pub(crate) authority: Authority,
}

impl Origin {
    fn effective_port(&self) -> u16 {
        self.authority
            .port
            .unwrap_or_else(|| self.scheme.default_port())
    }

    fn matches_configured(&self, configured: &Authority) -> bool {
        self.scheme == Scheme::Https
            && self.authority.host == configured.host
            && self.effective_port() == configured.port.unwrap_or(443)
    }
}

#[derive(Clone, Debug)]
pub(crate) struct AllowedHosts {
    entries: HashSet<Authority>,
    loopback: Vec<Authority>,
    configured: Vec<Authority>,
}

impl AllowedHosts {
    pub(crate) fn new(web_host: Option<&str>) -> Result<Self> {
        let mut entries = HashSet::new();
        let mut loopback = Vec::new();
        for raw in DEFAULT_HOSTS {
            let authority = Authority::parse(raw).context("invalid default Ghost Web host")?;
            entries.insert(authority.clone());
            loopback.push(authority);
        }
        let mut configured = Vec::new();
        if let Some(raw) = web_host {
            let Some(authority) = Authority::parse(raw) else {
                bail!(
                    "Invalid --web-host '{raw}': expected a host or host:port without a scheme or path"
                );
            };
            entries.insert(authority.clone());
            configured.push(authority);
        }
        Ok(Self {
            entries,
            loopback,
            configured,
        })
    }

    pub(crate) fn allows(&self, authority: &Authority) -> bool {
        self.entries.contains(authority)
    }

    /// Host is checked against the exact allowlist. Origin must be the same
    /// loopback origin (http on the exact default port), a configured HTTPS
    /// origin (wss/HTTPS authority, default port 443), or the configured origin
    /// paired with a loopback Host after Tailscale Serve rewrites Host.
    pub(crate) fn accepts_origin(&self, host: &Authority, origin: &Origin) -> bool {
        if self.loopback.contains(host) {
            let preserved = origin.scheme == Scheme::Http && origin.authority == *host;
            let tailscale_rewrite = self
                .configured
                .iter()
                .any(|configured| origin.matches_configured(configured));
            return preserved || tailscale_rewrite;
        }
        self.configured
            .iter()
            .any(|configured| configured == host && origin.matches_configured(configured))
    }

    /// Exact same-origin WebSocket sources for CSP connect-src.
    pub(crate) fn websocket_sources(&self) -> Vec<String> {
        let mut sources = Vec::new();
        for authority in &self.loopback {
            sources.push(format!("ws://{}", authority.text()));
        }
        for authority in &self.configured {
            let text = authority.text();
            sources.push(format!("wss://{text}"));
            sources.push(format!("ws://{text}"));
        }
        sources
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum GuardFailure {
    Host,
    OriginMissing,
    OriginInvalid,
    CrossOrigin,
    FetchSite,
}

impl GuardFailure {
    pub(crate) fn message(self) -> &'static str {
        match self {
            Self::Host => "Invalid Host",
            Self::OriginMissing => "Missing Origin",
            Self::OriginInvalid => "Invalid Origin",
            Self::CrossOrigin => "Cross-origin request rejected",
            Self::FetchSite => "Cross-site request rejected",
        }
    }
}

pub(crate) fn request_host(headers: &HeaderMap) -> Option<Authority> {
    let mut values = headers.get_all(header::HOST).iter();
    let value = values.next()?;
    if values.next().is_some() {
        return None;
    }
    Authority::parse(value.to_str().ok()?)
}

pub(crate) fn parse_origin(raw: &str) -> Option<Origin> {
    let raw = raw.trim();
    let (scheme, rest) = raw.split_once("://")?;
    let scheme = Scheme::parse(scheme)?;
    let authority = rest.strip_suffix('/').unwrap_or(rest);
    if authority.contains(['/', '?', '#']) {
        return None;
    }
    Some(Origin {
        scheme,
        authority: Authority::parse(authority)?,
    })
}

fn request_origin(headers: &HeaderMap) -> Result<Origin, GuardFailure> {
    let mut values = headers.get_all(header::ORIGIN).iter();
    let value = values.next().ok_or(GuardFailure::OriginMissing)?;
    if values.next().is_some() {
        return Err(GuardFailure::OriginInvalid);
    }
    value
        .to_str()
        .ok()
        .and_then(parse_origin)
        .ok_or(GuardFailure::OriginInvalid)
}

pub(crate) fn check_host(
    headers: &HeaderMap,
    hosts: &AllowedHosts,
) -> Result<Authority, GuardFailure> {
    let host = request_host(headers).ok_or(GuardFailure::Host)?;
    if !hosts.allows(&host) {
        return Err(GuardFailure::Host);
    }
    Ok(host)
}

pub(crate) fn check_cross_origin(
    headers: &HeaderMap,
    hosts: &AllowedHosts,
) -> Result<(), GuardFailure> {
    let cross_site = headers.get_all(&FETCH_SITE).iter().any(|value| {
        value
            .to_str()
            .is_ok_and(|text| text.trim().eq_ignore_ascii_case("cross-site"))
    });
    if cross_site {
        return Err(GuardFailure::FetchSite);
    }
    let host = check_host(headers, hosts)?;
    let origin = request_origin(headers)?;
    if !hosts.accepts_origin(&host, &origin) {
        return Err(GuardFailure::CrossOrigin);
    }
    Ok(())
}

pub(crate) fn request_scheme_is_https(uri: &Uri) -> bool {
    uri.scheme_str()
        .is_some_and(|scheme| scheme.eq_ignore_ascii_case("https"))
}
