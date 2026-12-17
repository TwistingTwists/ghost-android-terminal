//! Desktop operations. Each invocation owns its Iroh endpoint.
//! Shell names live in the device's namespace even on older global-ID hosts.
use crate::{
    pairing, sanitize,
    store::{self, Store},
};
use anyhow::{Context, Result, ensure};
use ghost_link::{
    Reader, Request, Writer,
    forward::{ForwardSession, PortForwardSpec},
    request,
    transport::{self, Link, Node},
    valid_id,
};
use std::{io::IsTerminal, time::Duration};
use tokio::time::{sleep, timeout};

pub fn hosts() -> Result<Vec<String>> {
    Store::open()?.names()
}
pub fn forget(alias: &str) -> Result<()> {
    Store::open()?.forget(alias)
}
pub async fn pair(alias: &str, invitation: &str, force_code: bool) -> Result<()> {
    pairing::pair(&Store::open()?, alias, invitation, force_code).await?;
    println!("Paired. Run ghost {alias}");
    Ok(())
}

struct Host {
    node: Node,
    ticket: String,
    prefix: String,
}
impl Host {
    fn prepare(alias: &str) -> Result<(Store, String, String)> {
        store::validate(alias)?;
        let store = Store::open()?;
        let ticket = store.ticket(alias)?;
        let prefix = format!("cli-{}-", &transport::identity(store.key())[..16]);
        Ok((store, ticket, prefix))
    }
    async fn connect_node(store: &Store, ticket: String, prefix: String) -> Result<Self> {
        Ok(Self {
            node: Node::client(store.key(), &ticket).await?,
            ticket,
            prefix,
        })
    }
    async fn load(alias: &str) -> Result<Self> {
        let (store, ticket, prefix) = Self::prepare(alias)?;
        Self::connect_node(&store, ticket, prefix).await
    }
    async fn names(&self) -> Result<Vec<String>> {
        let names = timeout(Duration::from_secs(15), self.node.discover(&self.ticket))
            .await
            .context("Discovery timed out")??;
        Ok(names
            .lines()
            .filter_map(|id| id.strip_prefix(&self.prefix))
            .filter(|s| valid_id(s))
            .map(str::to_owned)
            .collect())
    }
    // Single-attempt dial: reconnect retries and backoff belong solely to `run_reconnect_loop`.
    async fn dial(&self) -> std::result::Result<Link, OpenError> {
        let dial = timeout(Duration::from_secs(12), self.node.dial(&self.ticket)).await;
        dial.context("Host timed out")
            .and_then(|r| r)
            .map_err(|e| OpenError::Transient(e.context("Cannot reach host")))
    }
}

const NODE_CLOSE_TIMEOUT: Duration = Duration::from_millis(150);

pub(crate) async fn close_node(node: Node) {
    // Flush QUIC close frames without blocking 1s in Iroh's wait_all_draining(),
    // which otherwise keeps background relay actors alive past short CLI exits.
    let _ = timeout(NODE_CLOSE_TIMEOUT, node.close()).await;
}

pub async fn doctor(alias: Option<&str>, json: bool) -> Result<bool> {
    crate::doctor::run(alias, json).await
}

pub async fn sessions(alias: &str) -> Result<Vec<String>> {
    let host = Host::load(alias).await?;
    let result = host.names().await;
    close_node(host.node).await;
    result
}

pub async fn forward(alias: &str, spec: PortForwardSpec) -> Result<()> {
    let (store, ticket, _) = Host::prepare(alias)?;
    let secrets = [ticket.as_str()];
    let (cancel_tx, cancel_rx) = tokio::sync::watch::channel(false);
    let signal_task = tokio::spawn(async move {
        if tokio::signal::ctrl_c().await.is_ok() {
            let _ = cancel_tx.send(true);
        }
    });

    let mut startup_cancel = cancel_rx.clone();
    let node = tokio::select! {
        biased;
        _ = startup_cancel.changed() => {
            signal_task.abort();
            anyhow::bail!("Forward cancelled");
        }
        res = Node::client(store.key(), &ticket) => {
            match res {
                Ok(node) => node,
                Err(err) => {
                    signal_task.abort();
                    return Err(sanitize::sanitize_error(
                        "Could not start network client",
                        &err,
                        &secrets,
                    ));
                }
            }
        }
    };

    let result = async {
        let session = tokio::select! {
            biased;
            _ = startup_cancel.changed() => anyhow::bail!("Forward cancelled"),
            res = async {
                let link = timeout(Duration::from_secs(12), node.forward(&ticket))
                    .await
                    .map_err(|_| anyhow::anyhow!("Timed out connecting to host"))?
                    .map_err(|err| {
                        sanitize::sanitize_error("Could not connect to host", &err, &secrets)
                    })?;
                timeout(
                    Duration::from_secs(10),
                    ForwardSession::open(link, spec.remote_port),
                )
                .await
                .map_err(|_| anyhow::anyhow!("Host did not respond"))?
                .map_err(|err| sanitize::sanitize_error("Host refused forward", &err, &secrets))
            } => res?,
        };
        let active = session.bind_loopback(spec.local_port).await?;
        let local_addr = active.local_addr()?;
        println!(
            "Forwarding {local_addr} -> {alias}:127.0.0.1:{} (up to {}s)",
            spec.remote_port,
            active.ttl_secs()
        );
        active.serve(cancel_rx).await
    }
    .await;

    signal_task.abort();
    close_node(node).await;
    result
}

#[derive(Debug)]
enum OpenError {
    Transient(anyhow::Error),
    Fatal(anyhow::Error),
}

async fn open_response(input: &mut Reader) -> std::result::Result<String, OpenError> {
    let (kind, bytes) = match ghost_link::read(input).await {
        Ok(frame) => frame,
        Err(err) if err.downcast_ref::<std::io::Error>().is_some() => {
            return Err(OpenError::Transient(err));
        }
        Err(err) => return Err(OpenError::Fatal(err)),
    };
    let msg = String::from_utf8(bytes).map_err(|err| OpenError::Fatal(err.into()))?;
    match kind {
        ghost_link::OK => Ok(msg),
        ghost_link::ERROR => Err(OpenError::Fatal(anyhow::anyhow!("{msg}"))),
        _ => Err(OpenError::Fatal(anyhow::anyhow!(
            "Unexpected response from host"
        ))),
    }
}

async fn open_exchange(
    mut r: Reader,
    mut w: Writer,
    req: &Request,
    wait: Duration,
) -> std::result::Result<(String, Reader, Writer), OpenError> {
    let exchange = async {
        request(&mut w, req).await.map_err(OpenError::Transient)?;
        let generation = open_response(&mut r).await?;
        Ok((generation, r, w))
    };
    match timeout(wait, exchange).await {
        Ok(result) => result,
        Err(_) => Err(OpenError::Transient(anyhow::anyhow!("Host did not answer"))),
    }
}

async fn open_stream(
    link: &Link,
    req: &Request,
) -> std::result::Result<(String, Reader, Writer), OpenError> {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
    let (r, w) = timeout(Duration::from_secs(10), link.outgoing())
        .await
        .map_err(|_| OpenError::Transient(anyhow::anyhow!("Host did not answer")))?
        .map_err(OpenError::Transient)?;
    let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
    open_exchange(r, w, req, remaining).await
}

trait ReconnectDriver {
    type Session;

    async fn open(
        &mut self,
        req: &Request,
    ) -> std::result::Result<(String, Self::Session), OpenError>;
    async fn attach(&mut self, session: Self::Session, resuming: bool) -> Result<ghost_tty::Exit>;
    fn close(&mut self, session: Self::Session);
    async fn sleep(&mut self, delay: Duration);
}

struct LiveDriver<'a> {
    host: &'a Host,
}

impl ReconnectDriver for LiveDriver<'_> {
    type Session = (Link, Reader, Writer);

    async fn open(
        &mut self,
        req: &Request,
    ) -> std::result::Result<(String, Self::Session), OpenError> {
        let link = self.host.dial().await?;
        match open_stream(&link, req).await {
            Ok((generation, r, w)) => Ok((generation, (link, r, w))),
            Err(err) => {
                link.close();
                Err(err)
            }
        }
    }

    async fn attach(&mut self, session: Self::Session, resuming: bool) -> Result<ghost_tty::Exit> {
        let (link, r, w) = session;
        let outcome = ghost_tty::attach(r, w, resuming).await;
        link.close();
        outcome
    }

    fn close(&mut self, session: Self::Session) {
        session.0.close();
    }

    async fn sleep(&mut self, delay: Duration) {
        sleep(delay).await;
    }
}

async fn wait_before_retry<D: ReconnectDriver>(
    driver: &mut D,
    alias: &str,
    name: &str,
    interactive: bool,
    failures: &mut u32,
) -> Result<()> {
    ensure!(interactive, "Connection lost");
    *failures += 1;
    ensure!(
        *failures <= 5,
        "Repeated disconnects. Run ghost {alias} --session {name} to resume."
    );
    eprintln!("Disconnected. Reattaching {alias}/{name}… Ctrl+C to stop.");
    driver
        .sleep(Duration::from_secs(1 << (*failures - 1)))
        .await;
    Ok(())
}

enum Phase {
    Initial,
    Resuming { generation: String, failures: u32 },
}

/// Desktop shell attach and reconnect state machine:
///
/// ```text
///   Initial (existing? Attach : Create)
///     |-- open Fatal/Transient -----> Err
///     |-- attach Finished ----------> Ok(())
///     |-- attach Interrupted -------> sleep(1s) -> Resuming { generation, failures: 1 }
///
///   Resuming { generation, failures } (always Attach)
///     |-- open Fatal ---------------> Err
///     |-- open Transient -----------> failures += 1; <=5 ? sleep(2^(f-1)) : Err
///     |-- open Ok(new_gen != gen) --> close(session); Err("original shell ended")
///     |-- attach Finished ----------> Ok(())
///     |-- attach Err ---------------> Err
///     |-- attach Interrupted -------> if healthy { failures=0 }; failures += 1; <=5 ? sleep : Err
/// ```
async fn run_reconnect_loop<D: ReconnectDriver>(
    driver: &mut D,
    alias: &str,
    name: &str,
    id: &str,
    existing: bool,
    interactive: bool,
) -> Result<()> {
    let mut phase = Phase::Initial;
    loop {
        match &mut phase {
            Phase::Initial => {
                let req = if existing {
                    Request::Attach(id.to_owned())
                } else {
                    Request::Create(id.to_owned())
                };
                let (generation, session) = match driver.open(&req).await {
                    Ok(opened) => opened,
                    Err(OpenError::Fatal(err) | OpenError::Transient(err)) => return Err(err),
                };
                match driver.attach(session, false).await? {
                    ghost_tty::Exit::Finished => return Ok(()),
                    ghost_tty::Exit::Interrupted { .. } => {
                        let mut failures = 0;
                        wait_before_retry(driver, alias, name, interactive, &mut failures).await?;
                        phase = Phase::Resuming {
                            generation,
                            failures,
                        };
                    }
                }
            }
            Phase::Resuming {
                generation,
                failures,
            } => {
                let req = Request::Attach(id.to_owned());
                let (current, session) = match driver.open(&req).await {
                    Ok(opened) => opened,
                    Err(OpenError::Fatal(err)) => return Err(err),
                    Err(OpenError::Transient(_)) => {
                        wait_before_retry(driver, alias, name, interactive, failures).await?;
                        continue;
                    }
                };
                if current != *generation {
                    driver.close(session);
                    anyhow::bail!("The original shell ended. Reconnect explicitly.");
                }
                match driver.attach(session, true).await? {
                    ghost_tty::Exit::Finished => return Ok(()),
                    ghost_tty::Exit::Interrupted { healthy } => {
                        if healthy {
                            *failures = 0;
                        }
                        wait_before_retry(driver, alias, name, interactive, failures).await?;
                    }
                }
            }
        }
    }
}

pub async fn shell(alias: &str, name: &str) -> Result<()> {
    ensure!(
        valid_id(name) && name.len() <= 43,
        "Use 1–43 ASCII letters, digits, _ or - for the session name"
    );
    let (store, ticket, prefix) = Host::prepare(alias)?;
    let id = format!("{prefix}{name}");
    // Two clients with the same key can supersede each other forever if
    // both automatically reconnect. Serialize only this host/session pair
    // before initializing networking.
    let key = transport::host_id(&ticket)?;
    let _lock = store.lock_session(&key, &id)?;
    let host = Host::connect_node(&store, ticket, prefix).await?;
    let result = async {
        let existing = host.names().await?.iter().any(|n| n == name);
        let mut driver = LiveDriver { host: &host };
        run_reconnect_loop(
            &mut driver,
            alias,
            name,
            &id,
            existing,
            std::io::stdin().is_terminal(),
        )
        .await
    }
    .await;
    close_node(host.node).await;
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::VecDeque;
    use tokio::io::AsyncWriteExt;

    #[derive(Debug, PartialEq, Eq)]
    enum RecordedRequest {
        Create(String),
        Attach(String),
    }

    type OpenOutcome = std::result::Result<(String, usize), fn() -> OpenError>;

    struct FakeDriver {
        opens: VecDeque<OpenOutcome>,
        attaches: VecDeque<Result<ghost_tty::Exit>>,
        requests: Vec<RecordedRequest>,
        attached_sessions: Vec<(usize, bool)>,
        closed_sessions: Vec<usize>,
        sleeps: Vec<Duration>,
    }

    impl FakeDriver {
        fn new() -> Self {
            Self {
                opens: VecDeque::new(),
                attaches: VecDeque::new(),
                requests: Vec::new(),
                attached_sessions: Vec::new(),
                closed_sessions: Vec::new(),
                sleeps: Vec::new(),
            }
        }

        fn push_open_ok(&mut self, generation: &str, session_id: usize) {
            self.opens
                .push_back(Ok((generation.to_owned(), session_id)));
        }

        fn push_open_err(&mut self, builder: fn() -> OpenError) {
            self.opens.push_back(Err(builder));
        }

        fn push_attach(&mut self, exit: Result<ghost_tty::Exit>) {
            self.attaches.push_back(exit);
        }
    }

    impl ReconnectDriver for FakeDriver {
        type Session = usize;

        async fn open(
            &mut self,
            req: &Request,
        ) -> std::result::Result<(String, Self::Session), OpenError> {
            let recorded = match req {
                Request::Create(id) => RecordedRequest::Create(id.clone()),
                Request::Attach(id) => RecordedRequest::Attach(id.clone()),
                other => panic!("unexpected request: {other:?}"),
            };
            self.requests.push(recorded);
            match self.opens.pop_front().expect("unexpected open call") {
                Ok(opened) => Ok(opened),
                Err(make_err) => Err(make_err()),
            }
        }

        async fn attach(
            &mut self,
            session: Self::Session,
            resuming: bool,
        ) -> Result<ghost_tty::Exit> {
            self.attached_sessions.push((session, resuming));
            self.attaches.pop_front().expect("unexpected attach call")
        }

        fn close(&mut self, session: Self::Session) {
            self.closed_sessions.push(session);
        }

        async fn sleep(&mut self, delay: Duration) {
            self.sleeps.push(delay);
        }
    }

    #[tokio::test]
    async fn open_response_classifies_ok_error_unexpected_and_io_failures() -> Result<()> {
        // OK returns generation string
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, _cw) = tokio::io::split(client_io);
        let (_sr, mut sw) = tokio::io::split(server_io);
        ghost_link::write(&mut sw, ghost_link::OK, b"gen-1").await?;
        let mut reader: Reader = Box::new(cr);
        assert_eq!(open_response(&mut reader).await.unwrap(), "gen-1");

        // Explicit host ERROR is Fatal with message
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, _cw) = tokio::io::split(client_io);
        let (_sr, mut sw) = tokio::io::split(server_io);
        ghost_link::write(&mut sw, ghost_link::ERROR, b"Session unavailable").await?;
        let mut reader: Reader = Box::new(cr);
        match open_response(&mut reader).await {
            Err(OpenError::Fatal(err)) => {
                assert!(format!("{err:#}").contains("Session unavailable"));
            }
            other => panic!("expected fatal error, got {other:?}"),
        }

        // Unexpected frame kind is Fatal
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, _cw) = tokio::io::split(client_io);
        let (_sr, mut sw) = tokio::io::split(server_io);
        ghost_link::write(&mut sw, ghost_link::DATA, b"unexpected").await?;
        let mut reader: Reader = Box::new(cr);
        assert!(matches!(
            open_response(&mut reader).await,
            Err(OpenError::Fatal(_))
        ));

        // Invalid frame length (non-IO protocol error) is Fatal
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, _cw) = tokio::io::split(client_io);
        let (_sr, mut sw) = tokio::io::split(server_io);
        sw.write_all(&[ghost_link::OK, 255, 255, 255, 255]).await?;
        sw.flush().await?;
        let mut reader: Reader = Box::new(cr);
        assert!(matches!(
            open_response(&mut reader).await,
            Err(OpenError::Fatal(_))
        ));

        // Stream EOF / IO error is Transient
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, _cw) = tokio::io::split(client_io);
        drop(server_io);
        let mut reader: Reader = Box::new(cr);
        assert!(matches!(
            open_response(&mut reader).await,
            Err(OpenError::Transient(_))
        ));

        Ok(())
    }

    #[tokio::test]
    async fn repeated_unhealthy_disconnects_backoff_and_stop_at_five_failures() {
        let mut driver = FakeDriver::new();
        for i in 1..=6 {
            driver.push_open_ok("gen-1", i);
            driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: false }));
        }

        let err = run_reconnect_loop(&mut driver, "prod", "work", "cli-1-work", false, true)
            .await
            .unwrap_err();
        assert!(
            format!("{err:#}")
                .contains("Repeated disconnects. Run ghost prod --session work to resume.")
        );
        assert_eq!(
            driver.sleeps,
            vec![
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(4),
                Duration::from_secs(8),
                Duration::from_secs(16),
            ]
        );
        assert_eq!(
            driver.requests,
            vec![
                RecordedRequest::Create("cli-1-work".to_owned()),
                RecordedRequest::Attach("cli-1-work".to_owned()),
                RecordedRequest::Attach("cli-1-work".to_owned()),
                RecordedRequest::Attach("cli-1-work".to_owned()),
                RecordedRequest::Attach("cli-1-work".to_owned()),
                RecordedRequest::Attach("cli-1-work".to_owned()),
            ]
        );
        assert_eq!(
            driver.attached_sessions,
            vec![
                (1, false),
                (2, true),
                (3, true),
                (4, true),
                (5, true),
                (6, true),
            ]
        );
    }

    #[tokio::test]
    async fn healthy_traffic_resets_failure_budget() -> Result<()> {
        let mut driver = FakeDriver::new();
        // 3 unhealthy disconnects (failures 1, 2, 3 -> sleeps 1s, 2s, 4s)
        for i in 1..=3 {
            driver.push_open_ok("gen-1", i);
            driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: false }));
        }
        // 4th attempt sees healthy traffic before dropping -> resets failures to 0, then +1 (1s)
        driver.push_open_ok("gen-1", 4);
        driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));
        // 5th attempt finishes cleanly
        driver.push_open_ok("gen-1", 5);
        driver.push_attach(Ok(ghost_tty::Exit::Finished));

        run_reconnect_loop(&mut driver, "prod", "work", "cli-1-work", true, true).await?;
        assert_eq!(
            driver.sleeps,
            vec![
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(4),
                Duration::from_secs(1),
            ]
        );
        assert_eq!(
            driver.requests[0],
            RecordedRequest::Attach("cli-1-work".to_owned())
        );
        Ok(())
    }

    #[tokio::test]
    async fn generation_mismatch_aborts_and_closes_new_session() {
        let mut driver = FakeDriver::new();
        driver.push_open_ok("gen-1", 10);
        driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));
        driver.push_open_ok("gen-2", 20);

        let err = run_reconnect_loop(&mut driver, "prod", "main", "cli-1-main", false, true)
            .await
            .unwrap_err();
        assert!(format!("{err:#}").contains("The original shell ended. Reconnect explicitly."));
        assert_eq!(driver.attached_sessions, vec![(10, false)]);
        assert_eq!(driver.closed_sessions, vec![20]);
    }

    #[tokio::test]
    async fn transient_open_retries_when_resuming_and_aborts_on_initial_attempt() -> Result<()> {
        fn transient_err() -> OpenError {
            OpenError::Transient(anyhow::anyhow!("Host did not answer"))
        }

        // Initial attempt fails immediately without sleeping.
        let mut initial_driver = FakeDriver::new();
        initial_driver.push_open_err(transient_err);
        let err = run_reconnect_loop(
            &mut initial_driver,
            "prod",
            "main",
            "cli-1-main",
            false,
            true,
        )
        .await
        .unwrap_err();
        assert!(format!("{err:#}").contains("Host did not answer"));
        assert!(initial_driver.sleeps.is_empty());

        // Resuming retries transient open errors and succeeds when host returns.
        let mut resume_driver = FakeDriver::new();
        resume_driver.push_open_ok("gen-1", 1);
        resume_driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));
        resume_driver.push_open_err(transient_err);
        resume_driver.push_open_err(transient_err);
        resume_driver.push_open_ok("gen-1", 2);
        resume_driver.push_attach(Ok(ghost_tty::Exit::Finished));

        run_reconnect_loop(
            &mut resume_driver,
            "prod",
            "main",
            "cli-1-main",
            false,
            true,
        )
        .await?;
        assert_eq!(
            resume_driver.sleeps,
            vec![
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(4),
            ]
        );
        Ok(())
    }

    #[tokio::test]
    async fn fatal_open_error_while_resuming_exits_immediately() {
        fn fatal_err() -> OpenError {
            OpenError::Fatal(anyhow::anyhow!("Session unavailable"))
        }

        let mut driver = FakeDriver::new();
        driver.push_open_ok("gen-1", 1);
        driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));
        driver.push_open_err(fatal_err);

        let err = run_reconnect_loop(&mut driver, "prod", "main", "cli-1-main", false, true)
            .await
            .unwrap_err();
        assert!(format!("{err:#}").contains("Session unavailable"));
        assert_eq!(driver.sleeps, vec![Duration::from_secs(1)]);
    }

    #[tokio::test]
    async fn non_interactive_disconnect_fails_without_retrying() {
        let mut driver = FakeDriver::new();
        driver.push_open_ok("gen-1", 1);
        driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));

        let err = run_reconnect_loop(&mut driver, "prod", "main", "cli-1-main", false, false)
            .await
            .unwrap_err();
        assert!(format!("{err:#}").contains("Connection lost"));
        assert!(driver.sleeps.is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn open_exchange_timeout_is_transient() -> Result<()> {
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let _keep_open = sw;

        let server = tokio::spawn(async move {
            let mut input: Reader = Box::new(sr);
            let _ = ghost_link::receive(&mut input).await?;
            tokio::time::sleep(Duration::from_secs(30)).await;
            Ok::<_, anyhow::Error>(())
        });

        let req = Request::Attach("cli-1-main".to_owned());
        let err = open_exchange(Box::new(cr), Box::new(cw), &req, Duration::from_secs(10))
            .await
            .err()
            .expect("silent host must time out");
        match err {
            OpenError::Transient(inner) => {
                assert!(format!("{inner:#}").contains("Host did not answer"));
            }
            OpenError::Fatal(inner) => panic!("expected transient timeout, got fatal: {inner:#}"),
        }
        server.abort();
        Ok(())
    }

    #[tokio::test]
    async fn transient_open_exhausts_five_failure_budget_while_resuming() {
        fn transient_err() -> OpenError {
            OpenError::Transient(anyhow::anyhow!("Cannot reach host"))
        }

        let mut driver = FakeDriver::new();
        driver.push_open_ok("gen-1", 1);
        driver.push_attach(Ok(ghost_tty::Exit::Interrupted { healthy: true }));
        for _ in 0..5 {
            driver.push_open_err(transient_err);
        }

        let err = run_reconnect_loop(&mut driver, "prod", "work", "cli-1-work", false, true)
            .await
            .unwrap_err();
        assert!(
            format!("{err:#}")
                .contains("Repeated disconnects. Run ghost prod --session work to resume.")
        );
        assert_eq!(
            driver.sleeps,
            vec![
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(4),
                Duration::from_secs(8),
                Duration::from_secs(16),
            ]
        );
    }

    #[tokio::test]
    async fn fatal_attach_error_exits_immediately_without_retrying() {
        let mut driver = FakeDriver::new();
        driver.push_open_ok("gen-1", 1);
        driver.push_attach(Err(anyhow::anyhow!("Host refused session: revoked")));

        let err = run_reconnect_loop(&mut driver, "prod", "main", "cli-1-main", false, true)
            .await
            .unwrap_err();
        assert!(format!("{err:#}").contains("Host refused session: revoked"));
        assert!(driver.sleeps.is_empty());
    }
}
