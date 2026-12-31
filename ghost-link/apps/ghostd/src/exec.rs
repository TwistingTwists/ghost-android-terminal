use super::State;
use anyhow::{Context, Result, ensure};
use ghost_link::{
    exec::{
        CMD, ERR, EXIT, STDERR, STDIN, STDOUT, encode_exit, read_frame, truncate_err, write_frame,
    },
    transport::Link,
};
use std::{
    os::unix::process::ExitStatusExt,
    path::PathBuf,
    process::Stdio,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    process::{Child, Command},
    sync::mpsc,
    time::{Duration, timeout},
};

pub async fn serve(state: &State, link: &Link) -> Result<()> {
    let peer = link.peer();
    let (input, mut out) = timeout(Duration::from_secs(8), link.incoming()).await??;
    let mut input: ghost_link::Reader =
        Box::new(tokio::io::BufReader::with_capacity(16 * 1024, input));
    let in_write = Arc::new(AtomicBool::new(false));
    if let Err(error) = run(state, link, &peer, &mut input, &mut out, &in_write).await {
        // Only write a framed ERR if we did not cancel halfway through an outgoing frame.
        if !in_write.load(Ordering::Acquire) {
            let msg = error.to_string();
            let _ = timeout(
                Duration::from_secs(2),
                write_frame(&mut out, ERR, truncate_err(&msg)),
            )
            .await;
        }
    }
    let _ = out.shutdown().await;
    let _ = timeout(Duration::from_secs(2), link.closed()).await;
    Ok(())
}

async fn kill_process_group(child: &mut Child) {
    if let Some(pid) = child.id()
        && let Ok(pgid) = i32::try_from(pid)
        && pgid > 0
    {
        // SAFETY: the child was spawned with `process_group(0)`, so `-pgid` targets only its group.
        unsafe {
            libc::kill(-pgid, libc::SIGKILL);
        }
    }
    let _ = child.kill().await;
    let _ = child.wait().await;
}

async fn run(
    state: &State,
    link: &Link,
    peer: &str,
    input: &mut ghost_link::Reader,
    out: &mut ghost_link::Writer,
    in_write: &Arc<AtomicBool>,
) -> Result<()> {
    let mut revoked = {
        let s = state.lock().unwrap();
        s.trusted
            .get(peer)
            .context("Device not authorized")?
            .subscribe()
    };

    let (kind, cmd_bytes) = tokio::select! {
        biased;
        _ = revoked.changed() => anyhow::bail!("Device access revoked"),
        frame = timeout(Duration::from_secs(10), read_frame(input)) => frame??,
    };
    ensure!(kind == CMD && !cmd_bytes.is_empty(), "Expected command");
    let cmd = String::from_utf8(cmd_bytes).context("Command must be UTF-8")?;

    // Re-check revocation immediately before spawning so a peer revoked during handshake never forks.
    ensure!(
        !revoked.has_changed().unwrap_or(true) && *revoked.borrow(),
        "Device access revoked"
    );

    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_dir())
        .unwrap_or_else(|| PathBuf::from("."));

    let mut child = Command::new("/bin/sh")
        .arg("-c")
        .arg(&cmd)
        .current_dir(home)
        .process_group(0)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .context("Could not start command")?;

    let mut child_stdin = child.stdin.take().context("Missing child stdin")?;
    let mut child_stdout = child.stdout.take().context("Missing child stdout")?;
    let mut child_stderr = child.stderr.take().context("Missing child stderr")?;

    let (tx, mut rx) = mpsc::channel::<(u8, Vec<u8>)>(32);
    let tx_out = tx.clone();
    let stdout_task = tokio::spawn(async move {
        let mut buf = vec![0u8; 32 * 1024];
        loop {
            match child_stdout.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if tx_out.send((STDOUT, buf[..n].to_vec())).await.is_err() {
                        break;
                    }
                }
            }
        }
    });
    let stderr_task = tokio::spawn(async move {
        let mut buf = vec![0u8; 16 * 1024];
        loop {
            match child_stderr.read(&mut buf).await {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if tx.send((STDERR, buf[..n].to_vec())).await.is_err() {
                        break;
                    }
                }
            }
        }
    });

    let stdin_pump = async {
        loop {
            match read_frame(input).await {
                Ok((STDIN, data)) if data.is_empty() => break,
                Ok((STDIN, data)) => {
                    if child_stdin.write_all(&data).await.is_err() {
                        break;
                    }
                }
                _ => break,
            }
        }
        let _ = child_stdin.shutdown().await;
        drop(child_stdin);
    };

    let output_result = tokio::select! {
        biased;
        _ = revoked.changed() => Err(anyhow::anyhow!("Device access revoked")),
        _ = link.closed() => Err(anyhow::anyhow!("Client disconnected")),
        res = async {
            let output_pump = async {
                while let Some((frame_kind, data)) = rx.recv().await {
                    in_write.store(true, Ordering::Release);
                    let wrote = write_frame(out, frame_kind, &data).await;
                    in_write.store(false, Ordering::Release);
                    wrote?;
                }
                Ok::<(), anyhow::Error>(())
            };
            // Stop pumping stdin once the child closes stdout/stderr (e.g. `rsync --server`
            // exits before the local client closes stdin).
            tokio::select! {
                res = output_pump => res,
                _ = async {
                    stdin_pump.await;
                    std::future::pending::<()>().await;
                } => unreachable!(),
            }
        } => res,
    };

    // Drop `rx` before any cleanup so blocked reader tasks unblock immediately.
    drop(rx);

    if let Err(err) = output_result {
        stdout_task.abort();
        stderr_task.abort();
        kill_process_group(&mut child).await;
        return Err(err);
    }

    let _ = stdout_task.await;
    let _ = stderr_task.await;
    let status = tokio::select! {
        biased;
        _ = revoked.changed() => {
            kill_process_group(&mut child).await;
            anyhow::bail!("Device access revoked");
        }
        _ = link.closed() => {
            kill_process_group(&mut child).await;
            anyhow::bail!("Client disconnected");
        }
        status = child.wait() => status?,
    };
    let code = status
        .code()
        .or_else(|| status.signal().map(|sig| 128 + sig))
        .unwrap_or(-1);
    in_write.store(true, Ordering::Release);
    let wrote = write_frame(out, EXIT, &encode_exit(code)).await;
    in_write.store(false, Ordering::Release);
    wrote?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ghost_link::{exec::decode_exit, random_key, transport::Node};
    use std::collections::HashMap;
    use std::sync::{Arc, Mutex};
    use tokio::sync::watch;

    async fn setup_pair() -> (Node, String, Node, String, State, watch::Sender<bool>) {
        let host_key = random_key().unwrap();
        let phone_key = random_key().unwrap();
        let host = Node::bind(&host_key, true).await.unwrap();
        let ticket = host.loopback_ticket().unwrap();
        let phone = Node::bind(&phone_key, true).await.unwrap();
        let phone_id = ghost_link::transport::identity(&phone_key);
        let (tx, _rx) = watch::channel(true);
        let mut trusted = HashMap::new();
        trusted.insert(phone_id.clone(), tx.clone());
        let state: State = Arc::new(Mutex::new(super::super::Access {
            home: PathBuf::new(),
            dir: std::env::temp_dir(),
            next_grant_id: 0,
            trusted,
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
            previews: Default::default(),
            sessions: HashMap::new(),
            inbox_hashes: HashMap::new(),
            offer_signals: HashMap::new(),
            offer_watchers: HashMap::new(),
            next_watcher_id: 0,
        }));
        (host, ticket, phone, phone_id, state, tx)
    }

    #[tokio::test]
    async fn binary_stdin_stdout_stderr_and_exit_code() {
        let (host, ticket, phone, _id, state, _tx) = setup_pair().await;
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            assert!(link.protocol() == ghost_link::transport::Protocol::Exec);
            serve(&state, &link).await.unwrap();
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        let payload: Vec<u8> = (0u8..=255).collect();
        write_frame(&mut w, CMD, b"cat; echo err-line >&2; exit 42")
            .await
            .unwrap();
        write_frame(&mut w, STDIN, &payload).await.unwrap();
        write_frame(&mut w, STDIN, &[]).await.unwrap();

        let mut got_out = Vec::new();
        let mut got_err = Vec::new();
        let exit_code = loop {
            let (kind, data) = read_frame(&mut r).await.unwrap();
            match kind {
                STDOUT => got_out.extend_from_slice(&data),
                STDERR => got_err.extend_from_slice(&data),
                EXIT => break decode_exit(&data).unwrap(),
                other => panic!("unexpected frame {other}"),
            }
        };
        assert_eq!(got_out, payload);
        assert_eq!(got_err, b"err-line\n");
        assert_eq!(exit_code, 42);
        link.close();
        phone.close().await;
        server.await.unwrap();
    }

    #[tokio::test]
    async fn unauthorized_peer_is_rejected() {
        let (host, ticket, phone, id, state, _tx) = setup_pair().await;
        state.lock().unwrap().trusted.remove(&id);
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            let _ = serve(&state, &link).await;
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        write_frame(&mut w, CMD, b"echo nope").await.unwrap();
        let (kind, data) = read_frame(&mut r).await.unwrap();
        assert_eq!(kind, ERR);
        assert!(String::from_utf8_lossy(&data).contains("not authorized"));
        link.close();
        phone.close().await;
        server.await.unwrap();
    }

    // The OS reaps the orphan asynchronously after its process group exits.
    async fn wait_for_reaping(pid: i32) {
        timeout(Duration::from_secs(2), async {
            loop {
                // SAFETY: signal zero only queries the child's existence.
                if unsafe { libc::kill(pid, 0) } == -1 {
                    assert_eq!(
                        std::io::Error::last_os_error().raw_os_error(),
                        Some(libc::ESRCH)
                    );
                    break;
                }
                // The orphan is reaped by the OS, so a fixed delay cannot establish exit.
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("Grandchild survived process group cleanup");
    }

    #[tokio::test]
    async fn revoke_kills_running_exec_and_grandchildren() {
        let (host, ticket, phone, _id, state, tx) = setup_pair().await;
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            let _ = serve(&state, &link).await;
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        write_frame(&mut w, CMD, b"sleep 60 & echo $!; wait")
            .await
            .unwrap();
        let (kind, data) = read_frame(&mut r).await.unwrap();
        assert_eq!(kind, STDOUT);
        let grandchild_pid: i32 = String::from_utf8(data).unwrap().trim().parse().unwrap();

        tx.send(false).unwrap();
        let (kind, data) = timeout(Duration::from_secs(3), read_frame(&mut r))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(kind, ERR);
        assert!(String::from_utf8_lossy(&data).contains("revoked"));
        link.close();
        phone.close().await;
        timeout(Duration::from_secs(3), server)
            .await
            .unwrap()
            .unwrap();
        // Grandchild must no longer exist (kill(pid, 0) fails with ESRCH).
        wait_for_reaping(grandchild_pid).await;
    }

    #[tokio::test]
    async fn client_disconnect_mid_output_does_not_deadlock() {
        let (host, ticket, phone, _id, state, _tx) = setup_pair().await;
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            let _ = serve(&state, &link).await;
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        write_frame(&mut w, CMD, b"yes hello-from-exec")
            .await
            .unwrap();
        let (kind, data) = read_frame(&mut r).await.unwrap();
        assert_eq!(kind, STDOUT);
        assert!(!data.is_empty());

        // Drop client connection abruptly while child is still flooding stdout.
        drop(r);
        drop(w);
        link.close();
        phone.close().await;
        timeout(Duration::from_secs(5), server)
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test]
    async fn client_disconnect_during_quiet_command_kills_process_group() {
        let (host, ticket, phone, _id, state, _tx) = setup_pair().await;
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            let _ = serve(&state, &link).await;
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        write_frame(&mut w, CMD, b"sleep 60 & echo $!; wait")
            .await
            .unwrap();
        write_frame(&mut w, STDIN, &[]).await.unwrap();
        let (kind, data) = read_frame(&mut r).await.unwrap();
        assert_eq!(kind, STDOUT);
        let grandchild_pid: i32 = String::from_utf8(data).unwrap().trim().parse().unwrap();

        // Client disconnects while child is completely silent after stdin EOF.
        drop(r);
        drop(w);
        link.close();
        phone.close().await;
        timeout(Duration::from_secs(3), server)
            .await
            .unwrap()
            .unwrap();
        wait_for_reaping(grandchild_pid).await;
    }

    #[tokio::test]
    async fn exits_promptly_when_child_finishes_before_client_closes_stdin() {
        let (host, ticket, phone, _id, state, _tx) = setup_pair().await;
        let server = tokio::spawn(async move {
            let link = host.accept().await.unwrap();
            serve(&state, &link).await.unwrap();
            host.close().await;
        });

        let link = phone
            .connect(&ticket, ghost_link::transport::Protocol::Exec)
            .await
            .unwrap();
        let (mut r, mut w) = link.outgoing().await.unwrap();
        write_frame(&mut w, CMD, b"printf done").await.unwrap();
        let (k1, d1) = timeout(Duration::from_secs(3), read_frame(&mut r))
            .await
            .unwrap()
            .unwrap();
        assert_eq!((k1, d1), (STDOUT, b"done".to_vec()));
        let (k2, d2) = timeout(Duration::from_secs(3), read_frame(&mut r))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(k2, EXIT);
        assert_eq!(decode_exit(&d2).unwrap(), 0);
        link.close();
        phone.close().await;
        server.await.unwrap();
    }
}
