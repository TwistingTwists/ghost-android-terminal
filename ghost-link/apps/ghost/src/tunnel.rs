use crate::sanitize;
use anyhow::{Context, Result, ensure};
use ghost_link::{Reader, Request, Writer, local_socket, request, response};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::UnixStream,
};

const ENV_REQUIRED_MSG: &str = "Run ghost tunnel <PORT> inside a Ghost Link remote shell";

fn read_shell_env(session: Option<String>, generation: Option<String>) -> Result<(String, String)> {
    let session = session
        .filter(|s| !s.is_empty())
        .context(ENV_REQUIRED_MSG)?;
    let generation = generation
        .filter(|s| !s.is_empty())
        .context(ENV_REQUIRED_MSG)?;
    Ok((session, generation))
}

async fn open_tunnel(
    port: u16,
    session: &str,
    generation: &str,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    let secrets = [generation];
    request(
        out,
        &Request::Tunnel {
            session: session.to_owned(),
            generation: generation.to_owned(),
            port,
        },
    )
    .await
    .map_err(|err| sanitize::sanitize_error("Tunnel request failed", &err, &secrets))?;
    let _ = response(input)
        .await
        .map_err(|err| sanitize::sanitize_error("Tunnel rejected", &err, &secrets))?;
    Ok(())
}

#[cfg(unix)]
async fn shutdown_signal() {
    use tokio::signal::unix::{SignalKind, signal};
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

pub(crate) async fn run(port: u16) -> Result<()> {
    ensure!(port > 0, "Invalid port");
    let (session, generation) = read_shell_env(
        std::env::var("GHOST_LINK_SESSION").ok(),
        std::env::var("GHOST_LINK_GENERATION").ok(),
    )?;
    let sock = local_socket()?;
    let (r, w) = UnixStream::connect(&sock)
        .await
        .context("Start ghostd first")?
        .into_split();
    let mut input: Reader = Box::new(r);
    let mut out: Writer = Box::new(w);

    open_tunnel(port, &session, &generation, &mut input, &mut out).await?;
    println!("Tunneling 127.0.0.1:{port} for session {session} (Ctrl+C to close)");

    tokio::select! {
        biased;
        _ = shutdown_signal() => {
            let _ = out.shutdown().await;
        }
        _ = input.read_u8() => {}
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ghost_link::{ERROR, OK, receive, write};
    use tokio::io::{duplex, split};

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
                    port: 6078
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

        let err = open_tunnel(6078, "work", generation, &mut cr, &mut cw)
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
        open_tunnel(6078, "work", generation, &mut cr, &mut cw).await?;
        server_task.await??;
        Ok(())
    }
}
