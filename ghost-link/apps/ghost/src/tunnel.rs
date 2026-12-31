use crate::sanitize;
use anyhow::{Context, Result, ensure};
use ghost_link::{Reader, Request, Writer, local_socket, request, response, valid_id};
use std::{
    collections::{BTreeMap, HashSet},
    io::{self, BufRead, IsTerminal, Write},
    time::Duration,
};
#[cfg(unix)]
use tokio::signal::unix::{SignalKind, signal};
use tokio::{io::AsyncWriteExt, net::UnixStream};

const ENV_REQUIRED_MSG: &str = "Incomplete Ghost Link shell identity. Specify --session ID";
const BAD_LIST: &str = "Invalid session list from ghostd";

fn read_shell_env(session: Option<String>, generation: Option<String>) -> Result<(String, String)> {
    let session = session.filter(|s| valid_id(s)).context(ENV_REQUIRED_MSG)?;
    let generation = generation
        .filter(|s| !s.is_empty())
        .context(ENV_REQUIRED_MSG)?;
    Ok((session, generation))
}

async fn connect() -> Result<(Reader, Writer)> {
    let (r, w) = UnixStream::connect(local_socket()?)
        .await
        .context("Start ghostd first")?
        .into_split();
    Ok((Box::new(r), Box::new(w)))
}

async fn list_sessions() -> Result<String> {
    let (mut input, mut out) = connect().await?;
    request(&mut out, &Request::List).await?;
    // A daemon error frame may contain the private session list.
    response(&mut input)
        .await
        .map_err(|_| anyhow::anyhow!("Could not list sessions from ghostd"))
}

fn select_session(
    list: &str,
    requested: Option<&str>,
    interactive: bool,
    mut input: impl BufRead,
    mut output: impl Write,
) -> Result<(String, String)> {
    let mut trusted = HashSet::new();
    let mut sessions = BTreeMap::new();
    for line in list.lines() {
        let fields = line.split_ascii_whitespace().collect::<Vec<_>>();
        match fields.as_slice() {
            ["trusted", peer] if valid_id(peer) => {
                trusted.insert(*peer);
            }
            ["session", id, pid, owner, generation] if valid_id(id) => {
                pid.strip_prefix("pid=")
                    .and_then(|p| p.parse::<u32>().ok())
                    .context(BAD_LIST)?;
                let owner = owner
                    .strip_prefix("owner=")
                    .filter(|s| valid_id(s))
                    .context(BAD_LIST)?;
                let generation = generation
                    .strip_prefix("generation=")
                    .filter(|s| !s.is_empty())
                    .context(BAD_LIST)?;
                ensure!(
                    sessions.insert(*id, (owner, generation)).is_none(),
                    BAD_LIST
                );
            }
            ["trusted" | "session", ..] => anyhow::bail!(BAD_LIST),
            _ => {}
        }
    }
    sessions.retain(|_, (owner, _)| *owner != "local" && trusted.contains(*owner));
    let id = if let Some(id) = requested {
        id
    } else {
        ensure!(
            !sessions.is_empty(),
            "No active remote sessions. Open a shell from a paired Ghost Link device first"
        );
        let mut choices = sessions.keys().copied();
        if sessions.len() == 1 {
            choices.next().context(BAD_LIST)?
        } else {
            for (index, (id, (owner, _))) in sessions.iter().enumerate() {
                writeln!(output, "  {}. {id} (device {owner:.8})", index + 1)?;
            }
            ensure!(
                interactive,
                "Multiple remote sessions. Specify --session ID"
            );
            write!(output, "Choose a session number (Enter to cancel): ")?;
            output.flush()?;
            let mut answer = String::new();
            input.read_line(&mut answer)?;
            let answer = answer.trim();
            ensure!(!answer.is_empty() && answer != "q", "Tunnel cancelled");
            answer
                .parse::<usize>()
                .ok()
                .and_then(|n| n.checked_sub(1))
                .and_then(|i| choices.nth(i))
                .context("Invalid session number")?
        }
    };
    let (_, generation) = sessions
        .get(id)
        .context("Session unavailable. Check the ID and open a remote Ghost Link shell")?;
    Ok((id.to_owned(), (*generation).to_owned()))
}

async fn resolve_session(requested: Option<&str>) -> Result<(String, String)> {
    if requested.is_none() {
        let id = std::env::var_os("GHOST_LINK_SESSION");
        let generation = std::env::var_os("GHOST_LINK_GENERATION");
        if id.is_some() || generation.is_some() {
            return read_shell_env(
                id.and_then(|s| s.into_string().ok()),
                generation.and_then(|s| s.into_string().ok()),
            );
        }
    }
    let list = tokio::time::timeout(Duration::from_secs(5), list_sessions())
        .await
        .context("Timed out querying ghostd")??;
    select_session(
        &list,
        requested,
        io::stdin().is_terminal() && io::stderr().is_terminal(),
        io::stdin().lock(),
        io::stderr().lock(),
    )
}

async fn open_tunnel(
    port: u16,
    local: Option<u16>,
    session: &str,
    generation: &str,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    let secrets = [generation];
    let req = match local {
        Some(local) => Request::PhoneTunnel {
            session: session.into(),
            generation: generation.into(),
            port,
            local,
        },
        None => Request::Tunnel {
            session: session.into(),
            generation: generation.into(),
            port,
            reports: true,
        },
    };
    request(out, &req)
        .await
        .map_err(|err| sanitize::sanitize_error("Tunnel request failed", &err, &secrets))?;
    let _ = response(input).await.map_err(|err| {
        sanitize::sanitize_error(
            if local.is_some() {
                "Tunnel rejected (fixed phone ports require an updated ghostd)"
            } else {
                "Tunnel rejected"
            },
            &err,
            &secrets,
        )
    })?;
    Ok(())
}

#[cfg(unix)]
async fn shutdown_signal() {
    let mut sigint = signal(SignalKind::interrupt()).ok();
    let mut sigterm = signal(SignalKind::terminate()).ok();
    tokio::select! {
        _ = async {
            match sigint.as_mut() {
                Some(s) => {
                    s.recv().await;
                }
                None => std::future::pending::<()>().await,
            }
        } => {}
        _ = async {
            match sigterm.as_mut() {
                Some(s) => {
                    s.recv().await;
                }
                None => std::future::pending::<()>().await,
            }
        } => {}
    }
}

#[cfg(not(unix))]
async fn shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
}

async fn phone_reports(input: &mut Reader, local: Option<u16>) -> Result<()> {
    loop {
        let (kind, bytes) = match ghost_link::read(input).await {
            Ok(frame) => frame,
            Err(e)
                if e.downcast_ref::<io::Error>()
                    .is_some_and(|e| e.kind() == io::ErrorKind::UnexpectedEof) =>
            {
                return Ok(());
            }
            Err(e) => return Err(e),
        };
        ensure!(kind == ghost_link::OK, "Unexpected phone report");
        let bound = std::str::from_utf8(&bytes)?.parse::<u16>()?;
        if bound == 0 {
            match local {
                Some(port) => eprintln!(
                    "Phone could not bind port {port}. Free the port and retry the preview, or restart the tunnel without --local."
                ),
                None => eprintln!("Phone could not bind a local port. Retry the preview."),
            }
        } else {
            ensure!(
                bound >= 1024 && local.is_none_or(|p| p == bound),
                "Invalid phone port report"
            );
            println!("Phone listening on 127.0.0.1:{bound}");
        }
    }
}

pub(crate) async fn run(port: u16, requested: Option<&str>, local: Option<u16>) -> Result<()> {
    ensure!(port > 0, "Invalid port");
    let (session, generation) = resolve_session(requested).await?;
    let (mut input, mut out) = connect().await?;
    open_tunnel(port, local, &session, &generation, &mut input, &mut out).await?;
    println!("Tunneling 127.0.0.1:{port} for session {session} (Ctrl+C to close)");

    tokio::select! {
        biased;
        _ = shutdown_signal() => {
            let _ = out.shutdown().await;
        }
        result = phone_reports(&mut input, local) => result?,
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ghost_link::{ERROR, OK, receive, write};
    use tokio::io::{duplex, split};

    const ONE: &str = "session local-shell pid=1 owner=local generation=private-local\n\
                       session old pid=2 owner=revoked generation=private-old\n\
                       session work pid=3 owner=phone generation=private-work\n\
                       trusted phone\n";
    const EXTRA: &str = "session dev pid=4 owner=phone generation=private-dev\n";

    #[test]
    fn auto_selects_only_trusted_remote_and_honors_exact_target() -> Result<()> {
        let mut output = Vec::new();
        assert_eq!(
            select_session(ONE, None, false, io::empty(), &mut output)?,
            ("work".into(), "private-work".into())
        );
        let list = format!("{ONE}{EXTRA}");
        assert_eq!(
            select_session(&list, Some("dev"), false, io::empty(), &mut output)?,
            ("dev".into(), "private-dev".into())
        );
        for id in ["missing", "local-shell", "old"] {
            assert!(select_session(ONE, Some(id), true, io::empty(), &mut output).is_err());
        }
        assert!(output.is_empty());
        Ok(())
    }

    #[test]
    fn prompt_uses_stable_order_and_never_prints_generations() -> Result<()> {
        let list = format!("{ONE}{EXTRA}");
        let mut output = Vec::new();
        assert_eq!(
            select_session(&list, None, true, "2\n".as_bytes(), &mut output)?,
            ("work".into(), "private-work".into())
        );
        let prompt = String::from_utf8(output)?;
        assert!(prompt.contains("1. dev") && prompt.contains("2. work"));
        assert!(!prompt.contains("private"));
        for answer in ["", "\n", "q\n", "0\n", "3\n", "abc\n"] {
            assert!(select_session(&list, None, true, answer.as_bytes(), io::sink()).is_err());
        }
        let err = select_session(&list, None, false, "1\n".as_bytes(), io::sink()).unwrap_err();
        assert!(err.to_string().contains("--session"));
        Ok(())
    }

    #[test]
    fn empty_malformed_and_duplicate_lists_fail_closed() {
        for list in [
            String::new(),
            EXTRA.to_owned(),
            format!("{ONE}{ONE}"),
            format!("{ONE}session dev pid=2 owner=phone"),
            format!("{ONE}session bad/id pid=2 owner=phone generation=private"),
        ] {
            let err = select_session(&list, None, false, io::empty(), io::sink()).unwrap_err();
            assert!(!err.to_string().contains("private"));
        }
    }

    #[test]
    fn read_shell_env_requires_non_empty_session_and_generation() {
        assert!(read_shell_env(None, Some("gen".into())).is_err());
        assert!(read_shell_env(Some("work".into()), None).is_err());
        assert!(read_shell_env(Some(String::new()), Some("gen".into())).is_err());
        assert!(read_shell_env(Some("work".into()), Some(String::new())).is_err());
        assert_eq!(
            read_shell_env(Some("work".into()), Some("gen123".into())).unwrap(),
            ("work".to_owned(), "gen123".to_owned())
        );
    }

    #[tokio::test]
    async fn open_tunnel_sends_request_and_sanitizes_generation_on_error() -> Result<()> {
        let (client, server) = duplex(4096);
        let (cr, cw) = split(client);
        let (sr, sw) = split(server);
        let mut cr: Reader = Box::new(cr);
        let mut cw: Writer = Box::new(cw);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);

        let generation = "SECRET_GEN_VALUE";
        let server_task = tokio::spawn(async move {
            let req = receive(&mut sr).await?;
            assert!(matches!(
                req,
                Request::Tunnel {
                    ref session,
                    ref generation,
                    port: 6078, reports:true
                } if session == "work" && generation == "SECRET_GEN_VALUE"
            ));
            write(
                &mut sw,
                ERROR,
                format!("bad generation {generation}").as_bytes(),
            )
            .await?;
            Ok::<_, anyhow::Error>(())
        });

        let err = open_tunnel(6078, None, "work", generation, &mut cr, &mut cw)
            .await
            .unwrap_err();
        assert_eq!(err.to_string(), "Tunnel rejected");
        assert!(!err.to_string().contains(generation));
        server_task.await??;

        let (client, server) = duplex(4096);
        let (cr, cw) = split(client);
        let (sr, sw) = split(server);
        let mut cr: Reader = Box::new(cr);
        let mut cw: Writer = Box::new(cw);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);
        let server_task = tokio::spawn(async move {
            let _ = receive(&mut sr).await?;
            write(&mut sw, OK, b"Tunneling 127.0.0.1:6078 for peer123").await?;
            Ok::<_, anyhow::Error>(())
        });
        open_tunnel(6078, None, "work", generation, &mut cr, &mut cw).await?;
        server_task.await??;
        Ok(())
    }
}
