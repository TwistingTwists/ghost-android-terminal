use crate::{
    client::close_node,
    sanitize::{sanitize_detail, sanitize_message},
    store::{self, Store},
};
use anyhow::Result;
use ghost_link::{
    Reader, Request, Writer,
    transport::{self, PathSummary},
};
use serde::Serialize;
use std::{future::Future, io, sync::Arc, time::Duration};
use tokio::{task::JoinSet, time::timeout};

const DAEMON_TIMEOUT: Duration = Duration::from_secs(2);
const HOST_DIAL_TIMEOUT: Duration = Duration::from_secs(10);
const HOST_IO_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum DaemonStatus {
    Running {
        trusted: usize,
        pending: usize,
        sessions: usize,
        previews: usize,
    },
    NotRunning,
    Error {
        detail: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub(crate) struct HostReport {
    pub alias: String,
    #[serde(flatten)]
    pub status: HostStatus,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum HostStatus {
    Authorized {
        path: PathSummary,
        live_sessions: usize,
    },
    Unauthorized {
        path: PathSummary,
        detail: String,
    },
    Unreachable {
        detail: String,
    },
    InvalidEntry {
        detail: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct DoctorReport {
    pub daemon: DaemonStatus,
    pub store_error: Option<String>,
    pub hosts: Vec<HostReport>,
}

#[derive(Serialize)]
struct DoctorJson<'a> {
    ok: bool,
    daemon: &'a DaemonStatus,
    #[serde(skip_serializing_if = "Option::is_none")]
    store_error: Option<&'a str>,
    hosts: &'a [HostReport],
}

impl DoctorReport {
    pub(crate) fn has_failures(&self) -> bool {
        let daemon_error = matches!(self.daemon, DaemonStatus::Error { .. });
        let daemon_running = matches!(self.daemon, DaemonStatus::Running { .. });
        let any_host_failed = self
            .hosts
            .iter()
            .any(|host| !matches!(host.status, HostStatus::Authorized { .. }));
        let authorized_hosts = self
            .hosts
            .iter()
            .filter(|host| matches!(host.status, HostStatus::Authorized { .. }))
            .count();

        self.store_error.is_some()
            || daemon_error
            || any_host_failed
            || (!daemon_running && authorized_hosts == 0)
    }

    pub(crate) fn render_text(&self) -> String {
        let mut lines = Vec::new();
        match &self.daemon {
            DaemonStatus::Running {
                trusted,
                pending,
                sessions,
                previews,
            } => lines.push(format!(
                "daemon: running (trusted: {trusted}, pending: {pending}, sessions: {sessions}, previews: {previews})"
            )),
            DaemonStatus::NotRunning => lines.push("daemon: not running".to_owned()),
            DaemonStatus::Error { detail } => lines.push(format!("daemon: error ({detail})")),
        }

        if let Some(detail) = &self.store_error {
            lines.push(format!("store: error ({detail})"));
        }

        if self.hosts.is_empty() && self.store_error.is_none() {
            lines.push("hosts: none".to_owned());
        } else {
            for host in &self.hosts {
                let line = match &host.status {
                    HostStatus::Authorized {
                        path,
                        live_sessions,
                    } => format!(
                        "host {}: ok (authorized, path: {}, live sessions: {live_sessions})",
                        host.alias,
                        format_path(path)
                    ),
                    HostStatus::Unauthorized { path, detail } => format!(
                        "host {}: unauthorized (path: {}, {detail})",
                        host.alias,
                        format_path(path)
                    ),
                    HostStatus::Unreachable { detail } => {
                        format!("host {}: unreachable ({detail})", host.alias)
                    }
                    HostStatus::InvalidEntry { detail } => {
                        format!("host {}: invalid ({detail})", host.alias)
                    }
                };
                lines.push(line);
            }
        }
        lines.join("\n")
    }

    pub(crate) fn render_json(&self) -> Result<String> {
        let payload = DoctorJson {
            ok: !self.has_failures(),
            daemon: &self.daemon,
            store_error: self.store_error.as_deref(),
            hosts: &self.hosts,
        };
        Ok(serde_json::to_string_pretty(&payload)?)
    }
}

fn format_path(path: &PathSummary) -> String {
    let rtt = match path.rtt_ms {
        Some(ms) => format!("{ms}ms"),
        None => "n/a".to_owned(),
    };
    format!(
        "{}, rtt {rtt}, {} direct / {} relay",
        path.route.as_str(),
        path.direct_paths,
        path.relay_paths
    )
}

trait DaemonProbe: Send + Sync {
    fn probe(&self) -> impl Future<Output = DaemonStatus> + Send;
}

trait HostProbe: Send + Sync {
    fn probe(
        &self,
        key: [u8; 32],
        alias: String,
        ticket: String,
    ) -> impl Future<Output = HostStatus> + Send;
}

struct LocalDaemonProbe {
    secrets: Vec<String>,
}

impl LocalDaemonProbe {
    fn new(secrets: Vec<String>) -> Self {
        Self { secrets }
    }
}

impl DaemonProbe for LocalDaemonProbe {
    async fn probe(&self) -> DaemonStatus {
        let secret_refs: Vec<&str> = self.secrets.iter().map(String::as_str).collect();
        let socket = match ghost_link::local_socket() {
            Ok(path) => path,
            Err(err) => {
                return DaemonStatus::Error {
                    detail: sanitize_message(
                        "Could not locate daemon socket",
                        &err.to_string(),
                        &secret_refs,
                    ),
                };
            }
        };

        let exchange = async {
            let stream = match tokio::net::UnixStream::connect(&socket).await {
                Ok(stream) => stream,
                Err(err)
                    if matches!(
                        err.kind(),
                        io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
                    ) =>
                {
                    return Ok(DaemonStatus::NotRunning);
                }
                Err(err) => {
                    return Err(anyhow::Error::from(err).context("Could not connect to daemon"));
                }
            };
            let (r, w) = stream.into_split();
            let mut input: Reader = Box::new(r);
            let mut out: Writer = Box::new(w);
            ghost_link::request(&mut out, &Request::List).await?;
            let body = ghost_link::response(&mut input).await?;
            Ok(parse_daemon_list(&body))
        };

        match timeout(DAEMON_TIMEOUT, exchange).await {
            Ok(Ok(status)) => status,
            Ok(Err(err)) => DaemonStatus::Error {
                detail: sanitize_message("Daemon check failed", &err.to_string(), &secret_refs),
            },
            Err(_) => DaemonStatus::Error {
                detail: "Timed out querying daemon".to_owned(),
            },
        }
    }
}

struct LiveHostProbe {
    secrets: Vec<String>,
}

impl LiveHostProbe {
    fn new(secrets: Vec<String>) -> Self {
        Self { secrets }
    }
}

impl HostProbe for LiveHostProbe {
    async fn probe(&self, key: [u8; 32], _alias: String, ticket: String) -> HostStatus {
        let mut secret_refs: Vec<&str> = Vec::with_capacity(self.secrets.len() + 1);
        secret_refs.push(&ticket);
        secret_refs.extend(self.secrets.iter().map(String::as_str));

        let expected_host_id = match transport::host_id(&ticket) {
            Ok(id) => id,
            Err(err) => {
                return HostStatus::InvalidEntry {
                    detail: sanitize_message("Invalid host ticket", &err.to_string(), &secret_refs),
                };
            }
        };

        let node = match transport::Node::client(&key, &ticket).await {
            Ok(node) => node,
            Err(err) => {
                return HostStatus::Unreachable {
                    detail: sanitize_message(
                        "Could not start network client",
                        &err.to_string(),
                        &secret_refs,
                    ),
                };
            }
        };

        let dial = timeout(
            HOST_DIAL_TIMEOUT,
            node.connect(&ticket, ghost_link::transport::Protocol::Terminal),
        )
        .await;
        let link = match dial {
            Ok(Ok(link)) => link,
            Ok(Err(err)) => {
                close_node(node).await;
                return HostStatus::Unreachable {
                    detail: sanitize_message(
                        "Could not connect to host",
                        &err.to_string(),
                        &secret_refs,
                    ),
                };
            }
            Err(_) => {
                close_node(node).await;
                return HostStatus::Unreachable {
                    detail: "Timed out connecting to host".to_owned(),
                };
            }
        };

        if link.peer() != expected_host_id {
            link.close();
            close_node(node).await;
            return HostStatus::Unreachable {
                detail: "Host identity mismatch".to_owned(),
            };
        }

        let exchange = timeout(HOST_IO_TIMEOUT, async {
            let (mut input, mut out) = link.outgoing().await?;
            ghost_link::request(&mut out, &Request::Discover).await?;
            let frame = ghost_link::read(&mut input).await?;
            Ok::<_, anyhow::Error>(frame)
        })
        .await;

        let path = link.path_summary();
        link.close();
        close_node(node).await;

        match exchange {
            Ok(Ok((ghost_link::OK, bytes))) => match String::from_utf8(bytes) {
                Ok(msg) => HostStatus::Authorized {
                    path,
                    live_sessions: msg.lines().filter(|line| !line.trim().is_empty()).count(),
                },
                Err(_) => HostStatus::Unreachable {
                    detail: "Invalid response from host".to_owned(),
                },
            },
            Ok(Ok((ghost_link::ERROR, bytes))) => {
                let raw = String::from_utf8_lossy(&bytes);
                let detail = sanitize_detail(&raw, &secret_refs)
                    .unwrap_or_else(|| "Rejected by host".to_owned());
                HostStatus::Unauthorized { path, detail }
            }
            Ok(Ok(_)) => HostStatus::Unreachable {
                detail: "Unexpected response from host".to_owned(),
            },
            Ok(Err(err)) => HostStatus::Unreachable {
                detail: sanitize_message("Discovery failed", &err.to_string(), &secret_refs),
            },
            Err(_) => HostStatus::Unreachable {
                detail: "Timed out waiting for host response".to_owned(),
            },
        }
    }
}

fn parse_daemon_list(body: &str) -> DaemonStatus {
    let mut trusted = 0usize;
    let mut pending = 0usize;
    let mut sessions = 0usize;
    let mut previews = 0usize;

    for line in body.lines() {
        if line.starts_with("trusted ") {
            trusted += 1;
        } else if line.starts_with("pending ") {
            pending += 1;
        } else if line.starts_with("session ") {
            sessions += 1;
        } else if line.starts_with("preview ") || line.starts_with("tunnel ") {
            previews += 1;
        }
    }

    DaemonStatus::Running {
        trusted,
        pending,
        sessions,
        previews,
    }
}

fn path_secrets() -> Vec<String> {
    let mut secrets = Vec::new();
    if let Ok(socket) = ghost_link::local_socket() {
        if let Some(parent) = socket.parent() {
            let parent_str = parent.to_string_lossy();
            if !parent_str.is_empty() {
                secrets.push(parent_str.into_owned());
            }
        }
        let sock_str = socket.to_string_lossy();
        if !sock_str.is_empty() {
            secrets.push(sock_str.into_owned());
        }
    }
    for var in ["GHOST_LINK_HOME", "HOME"] {
        if let Ok(val) = std::env::var(var)
            && !val.is_empty()
        {
            secrets.push(val);
        }
    }
    secrets
}

fn sanitize_alias_for_display(alias: &str, secrets: &[&str]) -> String {
    sanitize_detail(alias, secrets).unwrap_or_else(|| "<invalid>".to_owned())
}

async fn diagnose_with<D: DaemonProbe, H: HostProbe + 'static>(
    store_result: Result<Option<Store>>,
    alias: Option<&str>,
    daemon_probe: &D,
    host_probe: Arc<H>,
    secrets: &[&str],
) -> DoctorReport {
    let daemon_fut = daemon_probe.probe();
    let hosts_fut = probe_hosts(store_result, alias, host_probe, secrets);
    let (daemon, (store_error, hosts)) = tokio::join!(daemon_fut, hosts_fut);
    DoctorReport {
        daemon,
        store_error,
        hosts,
    }
}

async fn probe_hosts<H: HostProbe + 'static>(
    store_result: Result<Option<Store>>,
    alias: Option<&str>,
    host_probe: Arc<H>,
    secrets: &[&str],
) -> (Option<String>, Vec<HostReport>) {
    if let Some(requested) = alias
        && let Err(err) = store::validate(requested)
    {
        return (
            None,
            vec![HostReport {
                alias: sanitize_alias_for_display(requested, secrets),
                status: HostStatus::InvalidEntry {
                    detail: sanitize_detail(&err.to_string(), secrets)
                        .unwrap_or_else(|| "Invalid host alias".to_owned()),
                },
            }],
        );
    }

    let store = match store_result {
        Ok(Some(store)) => store,
        Ok(None) => {
            let hosts = match alias {
                Some(requested) => vec![HostReport {
                    alias: requested.to_owned(),
                    status: HostStatus::InvalidEntry {
                        detail: format!("Unknown host '{requested}'"),
                    },
                }],
                None => Vec::new(),
            };
            return (None, hosts);
        }
        Err(err) => {
            return (
                Some(sanitize_message(
                    "Could not inspect desktop store",
                    &err.to_string(),
                    secrets,
                )),
                Vec::new(),
            );
        }
    };

    let aliases = match alias {
        Some(requested) => vec![requested.to_owned()],
        None => match store.names() {
            Ok(names) => names,
            Err(err) => {
                return (
                    Some(sanitize_message(
                        "Could not list saved hosts",
                        &err.to_string(),
                        secrets,
                    )),
                    Vec::new(),
                );
            }
        },
    };

    let key = *store.key();
    let mut results: Vec<Option<HostReport>> = vec![None; aliases.len()];
    let mut set: JoinSet<(usize, HostReport)> = JoinSet::new();

    for (idx, host_alias) in aliases.into_iter().enumerate() {
        match store.ticket(&host_alias) {
            Ok(ticket) => {
                let probe = Arc::clone(&host_probe);
                set.spawn(async move {
                    let status = probe.probe(key, host_alias.clone(), ticket).await;
                    (
                        idx,
                        HostReport {
                            alias: host_alias,
                            status,
                        },
                    )
                });
            }
            Err(err) => {
                results[idx] = Some(HostReport {
                    alias: host_alias,
                    status: HostStatus::InvalidEntry {
                        detail: sanitize_detail(&err.to_string(), secrets)
                            .unwrap_or_else(|| "Invalid host entry".to_owned()),
                    },
                });
            }
        }
    }

    while let Some(joined) = set.join_next().await {
        if let Ok((idx, report)) = joined {
            results[idx] = Some(report);
        }
    }

    let hosts = results.into_iter().flatten().collect();
    (None, hosts)
}

pub(crate) async fn run(alias: Option<&str>, json: bool) -> Result<bool> {
    let secrets = path_secrets();
    let secret_refs: Vec<&str> = secrets.iter().map(String::as_str).collect();
    let daemon_probe = LocalDaemonProbe::new(secrets.clone());
    let host_probe = Arc::new(LiveHostProbe::new(secrets.clone()));
    let report = diagnose_with(
        Store::inspect(),
        alias,
        &daemon_probe,
        host_probe,
        &secret_refs,
    )
    .await;

    if json {
        println!("{}", report.render_json()?);
    } else {
        println!("{}", report.render_text());
    }
    Ok(report.has_failures())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ghost_link::transport::RouteKind;
    use std::{collections::HashMap, fs};

    struct FakeDaemonProbe {
        status: DaemonStatus,
    }

    impl DaemonProbe for FakeDaemonProbe {
        async fn probe(&self) -> DaemonStatus {
            self.status.clone()
        }
    }

    struct FakeHostProbe {
        outcomes: HashMap<String, HostStatus>,
    }

    impl HostProbe for FakeHostProbe {
        async fn probe(&self, _key: [u8; 32], alias: String, _ticket: String) -> HostStatus {
            self.outcomes
                .get(&alias)
                .cloned()
                .unwrap_or_else(|| HostStatus::Unreachable {
                    detail: "Unexpected host".to_owned(),
                })
        }
    }

    async fn sample_ticket() -> Result<(String, [u8; 32])> {
        let key = ghost_link::random_key()?;
        let node = transport::Node::bind(&key, true).await?;
        let ticket = node.loopback_ticket()?;
        node.close().await;
        Ok((ticket, key))
    }

    fn direct_path() -> PathSummary {
        PathSummary {
            route: RouteKind::Direct,
            rtt_ms: Some(3),
            direct_paths: 1,
            relay_paths: 0,
        }
    }

    #[tokio::test]
    async fn daemon_running_and_healthy_hosts_pass() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let (t1, _) = sample_ticket().await?;
        let (t2, _) = sample_ticket().await?;
        store.save("alpha", &t1)?;
        store.save("beta", &t2)?;

        let daemon = FakeDaemonProbe {
            status: DaemonStatus::Running {
                trusted: 1,
                pending: 0,
                sessions: 2,
                previews: 1,
            },
        };
        let mut outcomes = HashMap::new();
        outcomes.insert(
            "alpha".to_owned(),
            HostStatus::Authorized {
                path: direct_path(),
                live_sessions: 2,
            },
        );
        outcomes.insert(
            "beta".to_owned(),
            HostStatus::Authorized {
                path: PathSummary {
                    route: RouteKind::Relayed,
                    rtt_ms: Some(45),
                    direct_paths: 0,
                    relay_paths: 1,
                },
                live_sessions: 0,
            },
        );

        let report = diagnose_with(
            Ok(Some(store)),
            None,
            &daemon,
            Arc::new(FakeHostProbe { outcomes }),
            &[],
        )
        .await;

        assert!(!report.has_failures());
        assert_eq!(report.hosts.len(), 2);
        assert_eq!(report.hosts[0].alias, "alpha");
        assert_eq!(report.hosts[1].alias, "beta");

        let text = report.render_text();
        assert!(
            text.contains("daemon: running (trusted: 1, pending: 0, sessions: 2, previews: 1)")
        );
        assert!(text.contains("host alpha: ok (authorized, path: direct, rtt 3ms"));
        assert!(text.contains("host beta: ok (authorized, path: relayed, rtt 45ms"));

        let json = report.render_json()?;
        let parsed: serde_json::Value = serde_json::from_str(&json)?;
        assert_eq!(parsed["ok"], true);
        assert_eq!(parsed["daemon"]["status"], "running");
        assert_eq!(parsed["hosts"][0]["status"], "authorized");
        assert_eq!(parsed["hosts"][0]["path"]["route"], "direct");
        assert_eq!(parsed["hosts"][1]["path"]["route"], "relayed");
        Ok(())
    }

    #[tokio::test]
    async fn client_only_machine_passes_with_healthy_host_and_fails_when_empty() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let (ticket, _) = sample_ticket().await?;
        store.save("prod", &ticket)?;

        let daemon = FakeDaemonProbe {
            status: DaemonStatus::NotRunning,
        };
        let mut outcomes = HashMap::new();
        outcomes.insert(
            "prod".to_owned(),
            HostStatus::Authorized {
                path: direct_path(),
                live_sessions: 1,
            },
        );

        let healthy = diagnose_with(
            Ok(Some(store)),
            None,
            &daemon,
            Arc::new(FakeHostProbe { outcomes }),
            &[],
        )
        .await;
        assert!(!healthy.has_failures());
        assert!(healthy.render_text().contains("daemon: not running"));

        let empty = diagnose_with(
            Ok(None),
            None,
            &daemon,
            Arc::new(FakeHostProbe {
                outcomes: HashMap::new(),
            }),
            &[],
        )
        .await;
        assert!(empty.has_failures());
        assert!(empty.render_text().contains("hosts: none"));

        let empty_json: serde_json::Value = serde_json::from_str(&empty.render_json()?)?;
        assert_eq!(empty_json["ok"], false);
        Ok(())
    }

    #[tokio::test]
    async fn unknown_and_invalid_aliases_fail_cleanly() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let daemon = FakeDaemonProbe {
            status: DaemonStatus::Running {
                trusted: 0,
                pending: 0,
                sessions: 0,
                previews: 0,
            },
        };
        let probe = Arc::new(FakeHostProbe {
            outcomes: HashMap::new(),
        });

        let unknown =
            diagnose_with(Ok(Some(store)), Some("nope"), &daemon, probe.clone(), &[]).await;
        assert!(unknown.has_failures());
        assert!(matches!(
            unknown.hosts.as_slice(),
            [HostReport {
                alias,
                status: HostStatus::InvalidEntry { detail }
            }] if alias == "nope" && detail.contains("Unknown host 'nope'")
        ));

        let traversal = diagnose_with(Ok(None), Some("../bad"), &daemon, probe.clone(), &[]).await;
        assert!(traversal.has_failures());
        assert!(matches!(
            traversal.hosts.as_slice(),
            [HostReport {
                status: HostStatus::InvalidEntry { .. },
                ..
            }]
        ));

        let secret_alias = "\x1b[31mghost1.ticket.secret";
        let hostile = diagnose_with(Ok(None), Some(secret_alias), &daemon, probe, &[]).await;
        assert!(hostile.has_failures());
        let text = hostile.render_text();
        let json = hostile.render_json()?;
        for rendered in [&text, &json] {
            assert!(!rendered.contains("ghost1."));
            assert!(!rendered.contains('\x1b'));
            assert!(!rendered.contains("secret"));
        }
        Ok(())
    }

    #[tokio::test]
    async fn corrupted_ticket_isolates_failure_per_host() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let (ticket, _) = sample_ticket().await?;
        store.save("good", &ticket)?;
        fs::write(
            tmp.path().join("desktop").join("hosts").join("broken"),
            "ghost1.not-a-ticket.SuperSecretInviteToken",
        )?;

        let daemon = FakeDaemonProbe {
            status: DaemonStatus::Running {
                trusted: 0,
                pending: 0,
                sessions: 0,
                previews: 0,
            },
        };
        let mut outcomes = HashMap::new();
        outcomes.insert(
            "good".to_owned(),
            HostStatus::Authorized {
                path: direct_path(),
                live_sessions: 1,
            },
        );

        let report = diagnose_with(
            Ok(Some(store)),
            None,
            &daemon,
            Arc::new(FakeHostProbe { outcomes }),
            &[],
        )
        .await;

        assert!(report.has_failures());
        assert_eq!(report.hosts.len(), 2);
        assert_eq!(report.hosts[0].alias, "broken");
        assert!(matches!(
            report.hosts[0].status,
            HostStatus::InvalidEntry { .. }
        ));
        assert_eq!(report.hosts[1].alias, "good");
        assert!(matches!(
            report.hosts[1].status,
            HostStatus::Authorized { .. }
        ));

        let text = report.render_text();
        let json = report.render_json()?;
        for out in [&text, &json] {
            assert!(!out.contains("SuperSecretInviteToken"));
            assert!(!out.contains("ghost1."));
            assert!(!out.contains(&ticket));
        }
        Ok(())
    }

    #[tokio::test]
    async fn unauthorized_and_unreachable_hosts_report_status_and_redact_secrets() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let (t1, _) = sample_ticket().await?;
        let (t2, _) = sample_ticket().await?;
        store.save("revoked", &t1)?;
        store.save("offline", &t2)?;

        let secret_home = tmp.path().to_string_lossy().into_owned();
        let daemon = FakeDaemonProbe {
            status: DaemonStatus::Error {
                detail: sanitize_message(
                    "Daemon check failed",
                    &format!("bad path {secret_home}/control.sock \x1b[31mGHOST1.abc.def"),
                    &[&secret_home],
                ),
            },
        };
        let mut outcomes = HashMap::new();
        outcomes.insert(
            "revoked".to_owned(),
            HostStatus::Unauthorized {
                path: direct_path(),
                detail: "Device not authorized".to_owned(),
            },
        );
        outcomes.insert(
            "offline".to_owned(),
            HostStatus::Unreachable {
                detail: sanitize_message(
                    "Could not connect to host",
                    &format!("failed with {t2} and \x1b[31mansi"),
                    &[&t2],
                ),
            },
        );

        let report = diagnose_with(
            Ok(Some(store)),
            None,
            &daemon,
            Arc::new(FakeHostProbe { outcomes }),
            &[&secret_home],
        )
        .await;

        assert!(report.has_failures());
        let text = report.render_text();
        let json = report.render_json()?;
        assert!(text.contains("host revoked: unauthorized (path: direct, rtt 3ms"));
        assert!(text.contains("Device not authorized"));
        assert!(text.contains("host offline: unreachable (Could not connect to host)"));

        for rendered in [&text, &json] {
            assert!(!rendered.contains(&t1));
            assert!(!rendered.contains(&t2));
            assert!(!rendered.contains(&secret_home));
            assert!(!rendered.contains("GHOST1."));
            assert!(!rendered.contains("ghost1."));
            assert!(!rendered.contains('\x1b'));
        }
        Ok(())
    }

    #[test]
    fn parse_daemon_list_uses_singular_prefixes() {
        let body = "\
preview 6078 peer1 1800s
tunnel 8080 peer1 session=work
trusted peer1
trusted peer2
pending peer3
session cli-1-main pid=100 owner=peer1 generation=gen1
trusted_ignored_without_space
sessions_ignored
ignored line
";
        assert_eq!(
            parse_daemon_list(body),
            DaemonStatus::Running {
                trusted: 2,
                pending: 1,
                sessions: 1,
                previews: 2,
            }
        );
    }

    #[tokio::test]
    async fn inspect_and_diagnose_do_not_mutate_fresh_home() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let fresh_home = tmp.path().join("fresh-ghost-home");
        let daemon = FakeDaemonProbe {
            status: DaemonStatus::NotRunning,
        };
        let report = diagnose_with(
            Store::inspect_in(fresh_home.clone()),
            None,
            &daemon,
            Arc::new(FakeHostProbe {
                outcomes: HashMap::new(),
            }),
            &[],
        )
        .await;
        assert!(report.has_failures());
        assert!(!fresh_home.exists());
        Ok(())
    }

    #[tokio::test]
    async fn live_host_probe_verifies_loopback_authorized_and_unauthorized_without_leaking_secrets()
    -> Result<()> {
        let host_key = ghost_link::random_key()?;
        let client_key = ghost_link::random_key()?;
        let client_id = transport::identity(&client_key);
        let host_node = transport::Node::bind(&host_key, true).await?;
        let ticket = host_node.loopback_ticket()?;
        let leaked_session_id = "cli-secret-session-name-987654";

        // Authorized case: host responds with OK and two session IDs.
        let accept_authorized = tokio::spawn({
            let client_id = client_id.clone();
            async move {
                let link = host_node.accept().await?;
                anyhow::ensure!(link.peer() == client_id);
                let (mut input, mut out) = link.incoming().await?;
                let req = ghost_link::receive(&mut input).await?;
                anyhow::ensure!(matches!(req, Request::Discover));
                let payload = format!("{leaked_session_id}\nsecond-session");
                ghost_link::write(&mut out, ghost_link::OK, payload.as_bytes()).await?;
                let _ = timeout(Duration::from_secs(2), link.closed()).await;
                link.close();
                Ok::<_, anyhow::Error>(host_node)
            }
        });

        let probe = LiveHostProbe::new(Vec::new());
        let authorized = probe
            .probe(client_key, "loopback".to_owned(), ticket.clone())
            .await;
        let host_node = accept_authorized.await??;

        match &authorized {
            HostStatus::Authorized {
                path,
                live_sessions,
            } => {
                assert_eq!(path.route, RouteKind::Direct);
                assert!(path.rtt_ms.is_some());
                assert!(path.direct_paths >= 1);
                assert_eq!(*live_sessions, 2);
            }
            other => panic!("expected Authorized, got {other:?}"),
        }

        let report = DoctorReport {
            daemon: DaemonStatus::NotRunning,
            store_error: None,
            hosts: vec![HostReport {
                alias: "loopback".to_owned(),
                status: authorized,
            }],
        };
        assert!(!report.has_failures());
        let text = report.render_text();
        let json = report.render_json()?;
        for rendered in [&text, &json] {
            assert!(!rendered.contains(leaked_session_id));
            assert!(!rendered.contains(&ticket));
            assert!(!rendered.contains("ghost1."));
        }

        // Unauthorized case: host returns ERROR frame "Device not authorized".
        let accept_unauthorized = tokio::spawn(async move {
            let link = host_node.accept().await?;
            let (mut input, mut out) = link.incoming().await?;
            let req = ghost_link::receive(&mut input).await?;
            anyhow::ensure!(matches!(req, Request::Discover));
            ghost_link::write(&mut out, ghost_link::ERROR, b"Device not authorized").await?;
            let _ = timeout(Duration::from_secs(2), link.closed()).await;
            link.close();
            host_node.close().await;
            Ok::<_, anyhow::Error>(())
        });

        let unauthorized = probe
            .probe(client_key, "loopback".to_owned(), ticket.clone())
            .await;
        accept_unauthorized.await??;

        match unauthorized {
            HostStatus::Unauthorized { path, detail } => {
                assert_eq!(path.route, RouteKind::Direct);
                assert_eq!(detail, "Device not authorized");
            }
            other => panic!("expected Unauthorized, got {other:?}"),
        }
        Ok(())
    }
}
