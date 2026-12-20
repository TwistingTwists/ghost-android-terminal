// Exercise the real CLI against a disposable local control socket.
use anyhow::Result;
use ghost_link::{ERROR, OK, Reader, Request, receive, write};
use std::{process::Command, time::Duration};
use tokio::{net::UnixListener, time::timeout};

const ONE: &str = "trusted phone
session local-shell pid=10 owner=local generation=local-secret
session work pid=11 owner=phone generation=work-secret
";
const OTHER: &str = "session other pid=12 owner=phone generation=other-secret\n";

async fn exercise(
    args: &[&str],
    env: Option<(&str, &str)>,
    listing: Option<&str>,
    expected: Option<(&str, &str)>,
    reject: bool,
) -> Result<String> {
    let dir = tempfile::tempdir_in("/tmp")?;
    let listener = UnixListener::bind(dir.path().join("control.sock"))?;
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_ghost"));
    cmd.args(["tunnel", "8791"])
        .args(args)
        .env("GHOST_LINK_HOME", dir.path())
        .env_remove("GHOST_LINK_SESSION")
        .env_remove("GHOST_LINK_GENERATION");
    if let Some((id, generation)) = env {
        cmd.env("GHOST_LINK_SESSION", id)
            .env("GHOST_LINK_GENERATION", generation);
    }
    let child = tokio::task::spawn_blocking(move || cmd.output());
    let mut listed = false;
    let mut offered = false;
    let output = timeout(Duration::from_secs(10), async {
        tokio::pin!(child);
        loop {
            tokio::select! {
                result = &mut child => break result.unwrap().unwrap(),
                incoming = listener.accept() => {
                    let (r, mut w) = incoming.unwrap().0.into_split();
                    let mut reader: Reader = Box::new(r);
                    match receive(&mut reader).await.unwrap() {
                        Request::List => {
                            assert!(!listed && !offered);
                            listed = true;
                            write(&mut w, OK, listing.unwrap().as_bytes()).await.unwrap();
                        }
                        Request::PhoneTunnel {session, generation, port:8791, local:9001} => {
                            assert!(!offered && args.contains(&"--local"));
                            offered = true;
                            assert_eq!(Some((session.as_str(), generation.as_str())), expected);
                            if reject {
                                write(&mut w, ERROR, b"unknown variant PhoneTunnel").await.unwrap();
                            } else {
                                write(&mut w, OK, b"ready").await.unwrap();
                                write(&mut w, OK, b"0").await.unwrap();
                                write(&mut w, OK, b"9001").await.unwrap();
                            }
                        }
                        Request::Tunnel { session, generation, port, reports: true } => {
                            assert!(!args.contains(&"--local"), "fixed phone ports must never downgrade");
                            assert!(!offered, "must not retry with a replacement session");
                            offered = true;
                            assert_eq!(port, 8791);
                            assert_eq!(Some((session.as_str(), generation.as_str())), expected);
                            if reject {
                                write(&mut w, ERROR, b"generation mismatch: work-secret").await.unwrap();
                            } else {
                                write(&mut w, OK, b"ready").await.unwrap();
                            }
                        }
                        _ => panic!("unexpected control request"),
                    }
                }
            }
        }
    }).await?;
    let text = format!(
        "{}{}",
        String::from_utf8(output.stdout)?,
        String::from_utf8(output.stderr)?
    );
    assert!(!text.contains("-secret"));
    assert_eq!(listed, listing.is_some(), "{text}");
    assert_eq!(offered, expected.is_some(), "{text}");
    assert_eq!(output.status.success(), offered && !reject, "{text}");
    Ok(text)
}

#[tokio::test]
async fn missing_environment_discovers_only_remote_shell() -> Result<()> {
    exercise(&[], None, Some(ONE), Some(("work", "work-secret")), false).await?;
    Ok(())
}

#[tokio::test]
async fn ambiguous_noninteractive_call_requires_explicit_choice() -> Result<()> {
    let both = format!("{ONE}{OTHER}");
    let message = exercise(&[], None, Some(&both), None, false).await?;
    assert!(message.contains("--session"));
    exercise(
        &["--session", "other"],
        Some(("work", "work-secret")),
        Some(&both),
        Some(("other", "other-secret")),
        false,
    )
    .await?;
    Ok(())
}

#[tokio::test]
async fn stale_generation_never_falls_back_or_retries() -> Result<()> {
    let shell = Some(("work", "work-secret"));
    exercise(&[], shell, None, shell, true).await?;
    exercise(&[], None, Some(ONE), shell, true).await?;
    Ok(())
}

#[tokio::test]
async fn fixed_phone_tunnel_reports_conflict_then_success_and_rejects_old_daemons() -> Result<()> {
    let args = ["--local", "9001", "--session", "work"];
    let shell = Some(("work", "work-secret"));
    let text = exercise(&args, None, Some(ONE), shell, false).await?;
    assert!(text.contains("could not bind port 9001"));
    assert!(text.contains("Phone listening on 127.0.0.1:9001"));
    let text = exercise(&args, None, Some(ONE), shell, true).await?;
    assert!(text.contains("updated ghostd"));
    Ok(())
}
