//! Desktop operations. Each invocation owns its Iroh endpoint.
//! Shell names live in the device's namespace even on older global-ID hosts.
use crate::{
    pairing,
    store::{self, Store},
};
use anyhow::{Context, Result, ensure};
use ghost_link::{
    Reader, Request, Writer, request, response,
    transport::{self, Link, Node},
    valid_id,
};
use std::{fs::OpenOptions, io::IsTerminal, os::unix::fs::OpenOptionsExt, time::Duration};
use tokio::time::{sleep, timeout};

pub fn hosts() -> Result<Vec<String>> {
    Store::open()?.names()
}
pub fn forget(alias: &str) -> Result<()> {
    Store::open()?.forget(alias)
}
pub async fn pair(alias: &str, invitation: &str) -> Result<()> {
    pairing::pair(&Store::open()?, alias, invitation).await?;
    println!("Paired. Run ghost {alias}");
    Ok(())
}

struct Host {
    node: Node,
    ticket: String,
    prefix: String,
}
impl Host {
    async fn load(alias: &str) -> Result<Self> {
        store::validate(alias)?;
        let store = Store::open()?;
        let ticket = store.ticket(alias)?;
        let prefix = format!("cli-{}-", &transport::identity(store.key())[..16]);
        Ok(Self {
            node: Node::client(store.key(), &ticket).await?,
            ticket,
            prefix,
        })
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
    // Only retry failures to establish a route. Requests that change host
    // state are sent once and an explicit rejection always ends the command.
    async fn connect(&self, resuming: bool) -> Result<Link> {
        let mut delay = 1;
        for attempt in 0..5 {
            let dial = timeout(Duration::from_secs(12), self.node.dial(&self.ticket)).await;
            match dial.context("Host timed out").and_then(|r| r) {
                Ok(link) => return Ok(link),
                Err(e) if !resuming || attempt == 4 => return Err(e.context("Cannot reach host")),
                Err(_) => {
                    eprintln!("Retrying in {delay}s…");
                    sleep(Duration::from_secs(delay)).await;
                    delay *= 2;
                }
            }
        }
        unreachable!()
    }
}

pub async fn sessions(alias: &str) -> Result<Vec<String>> {
    Host::load(alias).await?.names().await
}

async fn open(link: &Link, req: &Request) -> Result<(String, Reader, Writer)> {
    let (mut r, mut w) = link.outgoing().await?;
    request(&mut w, req).await?;
    let generation = response(&mut r).await?;
    Ok((generation, r, w))
}

pub async fn shell(alias: &str, name: &str) -> Result<()> {
    ensure!(
        valid_id(name) && name.len() <= 43,
        "Use 1–43 ASCII letters, digits, _ or - for the session name"
    );
    let host = Host::load(alias).await?;
    let id = format!("{}{name}", host.prefix);
    // Two clients with the same key can supersede each other forever if
    // both automatically reconnect. Serialize only this host/session pair.
    let key = transport::host_id(&host.ticket)?;
    let lock = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .mode(0o600)
        .open(ghost_link::local_socket()?.with_file_name(format!("desktop-{key}-{id}.lock")))?;
    lock.try_lock()
        .context("This session is already open on this machine")?;
    let existing = host.names().await?.iter().any(|n| n == name);
    let mut generation = None;
    let mut failures = 0;
    loop {
        let resuming = generation.is_some();
        let link = host.connect(resuming).await?;
        let req = if existing || resuming {
            Request::Attach(id.clone())
        } else {
            Request::Create(id.clone())
        };
        let (current, r, w) = timeout(Duration::from_secs(10), open(&link, &req))
            .await
            .context("Host did not answer")??;
        ensure!(
            generation.as_ref().is_none_or(|g| g == &current),
            "The original shell ended. Reconnect explicitly."
        );
        generation = Some(current);
        let start = std::time::Instant::now();
        let result = ghost_tty::attach(r, w, resuming).await?;
        link.close();
        if result == ghost_tty::Exit::Finished {
            return Ok(());
        }
        ensure!(std::io::stdin().is_terminal(), "Connection lost");
        if start.elapsed() >= Duration::from_secs(30) {
            failures = 0
        }
        failures += 1;
        ensure!(
            failures <= 5,
            "Repeated disconnects. Run ghost {alias} --session {name} to resume."
        );
        eprintln!("Disconnected. Reattaching {alias}/{name}… Ctrl+C to stop.");
        sleep(Duration::from_secs(1 << (failures - 1))).await;
    }
}
