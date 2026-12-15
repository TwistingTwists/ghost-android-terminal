//! Shared by ghostctl's local socket and the desktop Iroh client.
//! Connect one PTY at a time. Only an interrupted transport is retryable.
use anyhow::{Context, Result, ensure};
use ghost_link::*;
use rustix::termios::{QueueSelector, tcflush};
use std::{
    io::{IsTerminal, Read},
    os::unix::{ffi::OsStrExt, fs::OpenOptionsExt},
    time::Duration,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt, unix::AsyncFd};

#[derive(PartialEq, Eq, Debug)]
pub enum Exit {
    Finished,
    Interrupted,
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
    Pipe(tokio::io::Stdin),
}
impl Keyboard {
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

pub async fn attach(mut input: Reader, mut out: Writer, resuming: bool) -> Result<Exit> {
    let interactive = std::io::stdin().is_terminal();
    let mut keyboard = if interactive {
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
        Keyboard::Pipe(tokio::io::stdin())
    };
    let _raw = Raw(interactive);
    let display = async {
        let mut output = tokio::io::stdout();
        loop {
            let (kind, b) =
                match tokio::time::timeout(Duration::from_secs(32), read(&mut input)).await {
                    Ok(Ok(frame)) => frame,
                    Ok(Err(e)) if e.downcast_ref::<std::io::Error>().is_none() => return Err(e),
                    _ => return Ok(Exit::Interrupted),
                };
            match kind {
                DATA => output.write_all(&b).await?,
                SNAPSHOT => {
                    ensure!(b.len() >= 4);
                    output.write_all(&b[4..]).await?
                }
                DETACH => return Ok(Exit::Finished),
                ERROR => anyhow::bail!(
                    "Host refused session: {}",
                    String::from_utf8_lossy(&b).escape_default()
                ),
                PONG => continue,
                _ => anyhow::bail!("Unexpected terminal frame"),
            }
            output.flush().await?;
        }
    };
    let keys = async {
        let mut heartbeat = tokio::time::interval(Duration::from_secs(8));
        let mut winch =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::window_change())?;
        let mut buf = [0; 8192];
        let mut resized = true;
        loop {
            if resized {
                if let Ok((cols, rows)) = crossterm::terminal::size()
                    && cols > 0
                    && rows > 0
                {
                    let size = [
                        cols.clamp(2, 300).to_be_bytes(),
                        rows.clamp(2, 150).to_be_bytes(),
                    ]
                    .concat();
                    if write(&mut out, RESIZE, &size).await.is_err() {
                        return Ok(Exit::Interrupted);
                    }
                }
                resized = false;
            }
            let sent = tokio::select! {
                _=heartbeat.tick()=>write(&mut out,PING,&[]).await,
                _=winch.recv()=>{resized=true; continue;}
                n=keyboard.read(&mut buf)=>{
                    let n=n.context("Read keyboard")?;
                    if n==0||buf[..n].contains(&29){
                        let _=write(&mut out,DETACH,&[]).await;
                        return Ok(Exit::Finished);
                    }
                    write(&mut out,DATA,&buf[..n]).await
                }
            };
            if sent.is_err() {
                return Ok(Exit::Interrupted);
            }
        }
    };
    tokio::select! { r=display=>r,r=keys=>r }
}
