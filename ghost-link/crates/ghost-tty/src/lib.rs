//! Shared by ghostctl's local socket and the desktop Iroh client.
//! Connect one PTY at a time. Only an interrupted transport is retryable.
use anyhow::{Context, Result, ensure};
use ghost_link::*;
use rustix::termios::{QueueSelector, tcflush};
use std::{
    io::{IsTerminal, Read},
    os::unix::{ffi::OsStrExt, fs::OpenOptionsExt},
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};
use tokio::io::{AsyncReadExt, AsyncWrite, AsyncWriteExt, unix::AsyncFd};

#[derive(PartialEq, Eq, Debug, Clone, Copy)]
pub enum Exit {
    Finished,
    Interrupted { healthy: bool },
}

struct Raw(bool);
impl Drop for Raw {
    fn drop(&mut self) {
        if self.0 {
            let _ = crossterm::terminal::disable_raw_mode();
        }
    }
}

enum Keyboard {
    Terminal(AsyncFd<std::fs::File>),
    Pipe(Reader),
}
impl Keyboard {
    fn is_pipe(&self) -> bool {
        matches!(self, Self::Pipe(_))
    }

    async fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Self::Pipe(stdin) => stdin.read(buf).await,
            Self::Terminal(tty) => loop {
                let mut ready = tty.readable().await?;
                if let Ok(result) = ready.try_io(|fd| fd.get_ref().read(buf)) {
                    return result;
                }
            },
        }
    }
}

async fn recv_winch(winch: &mut Option<tokio::signal::unix::Signal>) {
    match winch {
        Some(signal) => {
            let _ = signal.recv().await;
        }
        None => std::future::pending().await,
    }
}

pub async fn attach(input: Reader, out: Writer, resuming: bool) -> Result<Exit> {
    let interactive = std::io::stdin().is_terminal();
    let keyboard = if interactive {
        // macOS kqueue needs the actual terminal device, not /dev/tty.
        let path = rustix::termios::ttyname(std::io::stdin(), Vec::new())?;
        let tty = std::fs::OpenOptions::new()
            .read(true)
            .custom_flags(rustix::fs::OFlags::NONBLOCK.bits() as i32)
            .open(std::ffi::OsStr::from_bytes(path.as_bytes()))?;
        // SAFETY: AsyncFd exclusively owns this File until drop. No descriptor replacement.
        let fd = unsafe { AsyncFd::register_with_interest(tty, tokio::io::Interest::READABLE) }
            .context("Register tty")?;
        if resuming {
            tcflush(fd.get_ref(), QueueSelector::IFlush)?;
        }
        crossterm::terminal::enable_raw_mode()?;
        Keyboard::Terminal(fd)
    } else {
        Keyboard::Pipe(Box::new(tokio::io::stdin()))
    };
    let _raw = Raw(interactive);
    let winch = Some(tokio::signal::unix::signal(
        tokio::signal::unix::SignalKind::window_change(),
    )?);
    run_session(
        input,
        out,
        keyboard,
        tokio::io::stdout(),
        winch,
        || crossterm::terminal::size().ok(),
        LIVE_TIMING,
    )
    .await
}

#[derive(Clone, Copy)]
struct SessionTiming {
    read_timeout: Duration,
    heartbeat_interval: Duration,
}

const LIVE_TIMING: SessionTiming = SessionTiming {
    read_timeout: Duration::from_secs(32),
    heartbeat_interval: Duration::from_secs(8),
};

/// Session I/O state machine shared by `ghostctl` and `ghost`:
///
/// ```text
///   Attaching (healthy=false)
///     |-- SNAPSHOT ------------------> stays Attaching (healthy unchanged)
///     |-- DATA / PONG ---------------> Live (healthy=true)
///     |-- DETACH --------------------> Finished
///     |-- Ctrl+] (0x1d) -------------> [best-effort flush prefix + DETACH] -> Finished
///     |-- Pipe stdin EOF ------------> stays Attaching/Live (stdin_eof=true; keeps draining + PING)
///     |-- Terminal stdin EOF --------> [best-effort DETACH] -> Finished
///     |-- read timeout / I/O error --> Interrupted { healthy }
///     |-- ERROR / bad frame ---------> Err(..)
/// ```
async fn run_session<O, S>(
    input: Reader,
    mut out: Writer,
    mut keyboard: Keyboard,
    mut output: O,
    mut winch: Option<tokio::signal::unix::Signal>,
    get_size: S,
    timing: SessionTiming,
) -> Result<Exit>
where
    O: AsyncWrite + Unpin,
    S: Fn() -> Option<(u16, u16)>,
{
    let mut input = tokio::io::BufReader::with_capacity(16 * 1024, input);
    let healthy = AtomicBool::new(false);
    let display = async {
        loop {
            let (kind, b) = match tokio::time::timeout(timing.read_timeout, read(&mut input)).await
            {
                Ok(Ok(frame)) => frame,
                Ok(Err(e)) if e.downcast_ref::<std::io::Error>().is_none() => return Err(e),
                _ => {
                    return Ok(Exit::Interrupted {
                        healthy: healthy.load(Ordering::Acquire),
                    });
                }
            };
            match kind {
                DATA => {
                    healthy.store(true, Ordering::Release);
                    output.write_all(&b).await?;
                }
                SNAPSHOT => {
                    ensure!(b.len() >= 4);
                    output.write_all(&b[4..]).await?
                }
                DETACH => return Ok(Exit::Finished),
                ERROR => anyhow::bail!(
                    "Host refused session: {}",
                    String::from_utf8_lossy(&b).escape_default()
                ),
                PONG => {
                    healthy.store(true, Ordering::Release);
                    continue;
                }
                _ => anyhow::bail!("Unexpected terminal frame"),
            }
            output.flush().await?;
        }
    };
    let keys = async {
        let mut heartbeat = tokio::time::interval_at(
            tokio::time::Instant::now() + timing.heartbeat_interval,
            timing.heartbeat_interval,
        );
        heartbeat.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut buf = [0; 8192];
        let mut resized = true;
        let mut stdin_eof = false;
        loop {
            if resized {
                if let Some((cols, rows)) = get_size()
                    && cols > 0
                    && rows > 0
                {
                    let size = [
                        cols.clamp(2, 300).to_be_bytes(),
                        rows.clamp(2, 150).to_be_bytes(),
                    ]
                    .concat();
                    if write(&mut out, RESIZE, &size).await.is_err() {
                        return Ok(Exit::Interrupted {
                            healthy: healthy.load(Ordering::Acquire),
                        });
                    }
                }
                resized = false;
            }
            let sent = tokio::select! {
                _ = heartbeat.tick() => write(&mut out, PING, &[]).await,
                _ = recv_winch(&mut winch) => { resized = true; continue; }
                n = keyboard.read(&mut buf), if !stdin_eof => {
                    let n = n.context("Read keyboard")?;
                    if n == 0 {
                        if keyboard.is_pipe() {
                            stdin_eof = true;
                            continue;
                        }
                        let _ = write(&mut out, DETACH, &[]).await;
                        return Ok(Exit::Finished);
                    }
                    if let Some(pos) = buf[..n].iter().position(|&b| b == 29) {
                        if pos == 0 || write(&mut out, DATA, &buf[..pos]).await.is_ok() {
                            let _ = write(&mut out, DETACH, &[]).await;
                        }
                        return Ok(Exit::Finished);
                    }
                    write(&mut out, DATA, &buf[..n]).await
                }
            };
            if sent.is_err() {
                return Ok(Exit::Interrupted {
                    healthy: healthy.load(Ordering::Acquire),
                });
            }
        }
    };
    tokio::select! { r = display => r, r = keys => r }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncWriteExt;

    const TEST_TIMING: SessionTiming = SessionTiming {
        read_timeout: Duration::from_secs(2),
        heartbeat_interval: Duration::from_secs(30),
    };

    fn duplex_pair() -> (Reader, Writer, Reader, Writer) {
        let (client_io, server_io) = tokio::io::duplex(8192);
        let (cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        (Box::new(cr), Box::new(cw), Box::new(sr), Box::new(sw))
    }

    #[tokio::test]
    async fn snapshot_data_pong_and_detach_delivers_output_and_finishes() -> Result<()> {
        let (cr, cw, mut sr, mut sw) = duplex_pair();
        let (stdin_r, stdin_w) = tokio::io::duplex(1024);
        let (out_r, out_w) = tokio::io::duplex(4096);

        let server = tokio::spawn(async move {
            let (kind, payload) = read(&mut sr).await?;
            assert_eq!(kind, RESIZE);
            assert_eq!(payload, [0, 80, 0, 24]);

            let mut snap = Vec::new();
            snap.extend(80u16.to_be_bytes());
            snap.extend(24u16.to_be_bytes());
            snap.extend(b"banner ");
            write(&mut sw, SNAPSHOT, &snap).await?;
            write(&mut sw, PONG, &[]).await?;
            write(&mut sw, DATA, b"hello").await?;
            write(&mut sw, DETACH, &[]).await?;
            Ok::<_, anyhow::Error>(())
        });

        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || Some((80, 24)),
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        drop(stdin_w);
        server.await??;

        let mut captured = Vec::new();
        let mut out_r = out_r;
        out_r.read_to_end(&mut captured).await?;
        assert_eq!(captured, b"banner hello");
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn pipe_eof_drains_remote_output_without_sending_detach() -> Result<()> {
        let (cr, cw, mut sr, mut sw) = duplex_pair();
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (out_r, out_w) = tokio::io::duplex(4096);

        let server = tokio::spawn(async move {
            let (kind, _) = read(&mut sr).await?;
            assert_eq!(kind, RESIZE);
            let (kind, data) = read(&mut sr).await?;
            assert_eq!(kind, DATA);
            assert_eq!(data, b"echo hi\n");

            // Give client time to process stdin EOF before sending output and DETACH.
            tokio::time::sleep(Duration::from_millis(30)).await;
            write(&mut sw, DATA, b"hi\n").await?;
            write(&mut sw, DETACH, &[]).await?;

            // Client must not have sent DETACH on stdin EOF.
            let mut extra = Vec::new();
            while let Ok(frame) = read(&mut sr).await {
                extra.push(frame);
            }
            assert!(
                extra.iter().all(|(k, _)| *k != DETACH),
                "unexpected DETACH on pipe EOF: {extra:?}"
            );
            Ok::<_, anyhow::Error>(())
        });

        stdin_w.write_all(b"echo hi\n").await?;
        stdin_w.shutdown().await?;
        drop(stdin_w);

        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || Some((80, 24)),
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        server.await??;

        let mut captured = Vec::new();
        let mut out_r = out_r;
        out_r.read_to_end(&mut captured).await?;
        assert_eq!(captured, b"hi\n");
        Ok(())
    }

    #[tokio::test]
    async fn ctrl_bracket_flushes_preceding_bytes_before_detach() -> Result<()> {
        let (cr, cw, mut sr, _sw) = duplex_pair();
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);

        let server = tokio::spawn(async move {
            let mut frames = Vec::new();
            while let Ok(frame) = read(&mut sr).await {
                frames.push(frame);
            }
            frames
        });

        stdin_w.write_all(b"echo hi\x1dignored").await?;
        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        drop(stdin_w);

        let frames = server.await?;
        assert_eq!(
            frames,
            vec![(DATA, b"echo hi".to_vec()), (DETACH, Vec::new())]
        );
        Ok(())
    }

    #[tokio::test]
    async fn leading_ctrl_bracket_sends_only_detach() -> Result<()> {
        let (cr, cw, mut sr, _sw) = duplex_pair();
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);

        let server = tokio::spawn(async move {
            let mut frames = Vec::new();
            while let Ok(frame) = read(&mut sr).await {
                frames.push(frame);
            }
            frames
        });

        stdin_w.write_all(b"\x1drest").await?;
        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        drop(stdin_w);

        let frames = server.await?;
        assert_eq!(frames, vec![(DETACH, Vec::new())]);
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn snapshot_only_timeout_reports_unhealthy_interruption() -> Result<()> {
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);

        write(&mut sw, SNAPSHOT, &[0, 80, 0, 24, b'a']).await?;

        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            LIVE_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Interrupted { healthy: false });
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn data_or_pong_before_timeout_reports_healthy_interruption() -> Result<()> {
        for frame in [(DATA, b"live".as_slice()), (PONG, b"".as_slice())] {
            let (cr, cw, _sr, mut sw) = duplex_pair();
            let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
            let (_out_r, out_w) = tokio::io::duplex(1024);

            write(&mut sw, SNAPSHOT, &[0, 80, 0, 24]).await?;
            write(&mut sw, frame.0, frame.1).await?;

            let exit = run_session(
                cr,
                cw,
                Keyboard::Pipe(Box::new(stdin_r)),
                out_w,
                None,
                || None,
                SessionTiming {
                    read_timeout: Duration::from_secs(32),
                    heartbeat_interval: Duration::from_secs(60),
                },
            )
            .await?;
            assert_eq!(exit, Exit::Interrupted { healthy: true });
        }
        Ok(())
    }

    #[tokio::test]
    async fn transport_eof_preserves_health_signal() -> Result<()> {
        // SNAPSHOT only then EOF -> Interrupted { healthy: false }
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, SNAPSHOT, &[0, 80, 0, 24]).await?;
        drop(sw);
        drop(_sr);
        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Interrupted { healthy: false });

        // SNAPSHOT + DATA then EOF -> Interrupted { healthy: true }
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, SNAPSHOT, &[0, 80, 0, 24]).await?;
        write(&mut sw, DATA, b"ok").await?;
        drop(sw);
        drop(_sr);
        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            TEST_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Interrupted { healthy: true });
        Ok(())
    }

    #[tokio::test]
    async fn protocol_and_host_errors_return_err_not_interrupted() -> Result<()> {
        // Host ERROR frame
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, ERROR, b"Session already attached").await?;
        let err = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            TEST_TIMING,
        )
        .await
        .unwrap_err();
        assert!(format!("{err:#}").contains("Session already attached"));

        // Truncated SNAPSHOT
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, SNAPSHOT, &[0, 80]).await?;
        assert!(
            run_session(
                cr,
                cw,
                Keyboard::Pipe(Box::new(stdin_r)),
                out_w,
                None,
                || None,
                TEST_TIMING,
            )
            .await
            .is_err()
        );

        // Unknown frame kind
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, 99, b"bad").await?;
        assert!(
            run_session(
                cr,
                cw,
                Keyboard::Pipe(Box::new(stdin_r)),
                out_w,
                None,
                || None,
                TEST_TIMING,
            )
            .await
            .is_err()
        );

        // Invalid frame length (non-IO error from ghost_link::read)
        let (cr, cw, _sr, mut sw) = duplex_pair();
        let (stdin_r, _stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        sw.write_all(&[DATA, 255, 255, 255, 255]).await?;
        sw.flush().await?;
        assert!(
            run_session(
                cr,
                cw,
                Keyboard::Pipe(Box::new(stdin_r)),
                out_w,
                None,
                || None,
                TEST_TIMING,
            )
            .await
            .is_err()
        );

        Ok(())
    }

    #[tokio::test]
    async fn ctrl_bracket_with_preceding_bytes_still_finishes_on_dead_link() -> Result<()> {
        let (_sw, cr) = tokio::io::duplex(4096);
        let (cw, sr) = tokio::io::duplex(4096);
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        // Drop the outgoing peer so DATA/DETACH writes fail with BrokenPipe immediately.
        drop(sr);

        stdin_w.write_all(b"abc\x1d").await?;
        let exit = run_session(
            Box::new(cr),
            Box::new(cw),
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            SessionTiming {
                read_timeout: Duration::from_secs(30),
                heartbeat_interval: Duration::from_secs(60),
            },
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        Ok(())
    }

    #[tokio::test]
    async fn keys_write_failure_preserves_health_signal() -> Result<()> {
        // Outgoing stream closed before any DATA/PONG -> Interrupted { healthy: false }.
        let (mut _sw, cr) = tokio::io::duplex(4096);
        let (cw, sr) = tokio::io::duplex(4096);
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        drop(sr);
        stdin_w.write_all(b"keystroke").await?;
        let exit = run_session(
            Box::new(cr),
            Box::new(cw),
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            SessionTiming {
                read_timeout: Duration::from_secs(30),
                heartbeat_interval: Duration::from_secs(60),
            },
        )
        .await?;
        assert_eq!(exit, Exit::Interrupted { healthy: false });

        // Outgoing stream closed after DATA -> Interrupted { healthy: true }.
        let (mut sw, cr) = tokio::io::duplex(4096);
        let (cw, sr) = tokio::io::duplex(4096);
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (_out_r, out_w) = tokio::io::duplex(1024);
        write(&mut sw, SNAPSHOT, &[0, 80, 0, 24]).await?;
        write(&mut sw, DATA, b"live").await?;
        drop(sr);
        let (notify_tx, notify_rx) = tokio::sync::oneshot::channel();
        let feeder = tokio::spawn(async move {
            let _ = notify_rx.await;
            stdin_w.write_all(b"keystroke").await?;
            Ok::<_, anyhow::Error>(stdin_w)
        });
        // Yield so `display` consumes DATA before `keys` attempts to write.
        tokio::task::yield_now().await;
        let _ = notify_tx.send(());
        let exit = run_session(
            Box::new(cr),
            Box::new(cw),
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            SessionTiming {
                read_timeout: Duration::from_secs(30),
                heartbeat_interval: Duration::from_secs(60),
            },
        )
        .await?;
        assert_eq!(exit, Exit::Interrupted { healthy: true });
        let _stdin_w = feeder.await??;
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn pipe_eof_keeps_heartbeats_alive_past_read_timeout() -> Result<()> {
        let (cr, cw, mut sr, mut sw) = duplex_pair();
        let (stdin_r, mut stdin_w) = tokio::io::duplex(1024);
        let (out_r, out_w) = tokio::io::duplex(4096);

        let server = tokio::spawn(async move {
            // 5 heartbeats at 8s = 40s > 32s read_timeout.
            for _ in 0..5 {
                let (kind, _) = read(&mut sr).await?;
                assert_eq!(kind, PING);
                write(&mut sw, PONG, &[]).await?;
            }
            write(&mut sw, DATA, b"late\n").await?;
            write(&mut sw, DETACH, &[]).await?;
            Ok::<_, anyhow::Error>(())
        });

        stdin_w.shutdown().await?;
        drop(stdin_w);

        let exit = run_session(
            cr,
            cw,
            Keyboard::Pipe(Box::new(stdin_r)),
            out_w,
            None,
            || None,
            LIVE_TIMING,
        )
        .await?;
        assert_eq!(exit, Exit::Finished);
        server.await??;

        let mut captured = Vec::new();
        let mut out_r = out_r;
        out_r.read_to_end(&mut captured).await?;
        assert_eq!(captured, b"late\n");
        Ok(())
    }
}
