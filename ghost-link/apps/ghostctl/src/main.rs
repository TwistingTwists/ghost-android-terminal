use anyhow::{Context, Result, ensure};
use ghost_link::*;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
struct Raw(bool);
impl Drop for Raw {
    fn drop(&mut self) {
        if self.0 {
            let _ = crossterm::terminal::disable_raw_mode();
        }
    }
}

fn main() -> Result<()> {
    let rt = tokio::runtime::Runtime::new()?;
    let result = rt.block_on(run());
    // Tokio stdin may still be blocked after a remote exit.
    rt.shutdown_timeout(Duration::from_millis(100));
    result
}

async fn run() -> Result<()> {
    let args: Vec<_> = std::env::args().skip(1).collect();
    let id = || args.get(1).cloned().context("Missing ID");
    let req = match args.first().map(String::as_str) {
        Some("invite") => Request::Invite,
        Some("approve") => Request::Approve(id()?),
        Some("revoke") => Request::Revoke(id()?),
        Some("list") => Request::List,
        Some("new") => Request::Create(id()?),
        Some("attach") => Request::Attach(id()?),
        Some("terminate") => Request::Terminate(id()?),
        _ => anyhow::bail!(
            "ghostctl invite [--text] | list | approve DEVICE | revoke DEVICE | new ID | attach ID | terminate ID"
        ),
    };
    let (r, w) = tokio::net::UnixStream::connect(local_socket()?)
        .await
        .context("Start ghostd first")?
        .into_split();
    let mut input: Reader = Box::new(r);
    let mut out: Writer = Box::new(w);
    request(&mut out, &req).await?;
    let msg = response(&mut input).await?;
    if matches!(req, Request::Invite) && !args.iter().any(|s| s == "--text") {
        eprintln!(
            "{}",
            qrcode::QrCode::new(msg.as_bytes())?
                .render::<qrcode::render::unicode::Dense1x2>()
                .build()
        );
    }
    if !matches!(req, Request::Create(_) | Request::Attach(_)) {
        println!("{msg}");
        return Ok(());
    }
    let tty = crossterm::terminal::enable_raw_mode().is_ok();
    let _raw = Raw(tty);
    let display = async {
        let mut output = tokio::io::stdout();
        loop {
            let (kind, b) = read(&mut input).await?;
            match kind {
                DATA => output.write_all(&b).await?,
                SNAPSHOT => {
                    ensure!(b.len() >= 4);
                    output.write_all(&b[4..]).await?
                }
                DETACH => break,
                PONG => continue,
                _ => anyhow::bail!("Session interrupted"),
            }
            output.flush().await?;
        }
        Ok::<(), anyhow::Error>(())
    };
    let keys = async {
        let mut stdin = tokio::io::stdin();
        let mut heartbeat = tokio::time::interval(Duration::from_secs(8));
        let mut winch =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::window_change())?;
        let mut buf = [0; 8192];
        let mut resized = true;
        loop {
            if resized {
                if let Ok((cols, rows)) = crossterm::terminal::size() {
                    write(
                        &mut out,
                        RESIZE,
                        &[
                            cols.clamp(2, 300).to_be_bytes(),
                            rows.clamp(2, 150).to_be_bytes(),
                        ]
                        .concat(),
                    )
                    .await?;
                }
                resized = false;
            }
            tokio::select! {
                _=heartbeat.tick()=>write(&mut out,PING,&[]).await?,
                _=winch.recv()=>resized=true,
                n=stdin.read(&mut buf)=>{
                    let n=n?;
                    if n==0||buf[..n].contains(&29){write(&mut out,DETACH,&[]).await?;break;}
                    write(&mut out,DATA,&buf[..n]).await?;
                }
            }
        }
        Ok::<(), anyhow::Error>(())
    };
    tokio::select! {r=keys=>r,r=display=>r}
}
