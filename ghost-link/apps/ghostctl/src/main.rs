mod offer;
use anyhow::{Context, Result, ensure};
use ghost_link::*;
use std::{io::IsTerminal, time::Duration};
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
    if matches!(std::env::args().nth(1).as_deref(), Some("--version" | "-V")) {
        println!("{} {}", env!("CARGO_PKG_NAME"), env!("CARGO_PKG_VERSION"));
        return Ok(());
    }
    let rt = tokio::runtime::Runtime::new()?;
    let result = rt.block_on(run());
    // Tokio stdin may still be blocked after a remote exit.
    rt.shutdown_timeout(Duration::from_millis(100));
    result
}

async fn control(req: &Request) -> Result<(String, Reader, Writer)> {
    let (r, w) = tokio::net::UnixStream::connect(local_socket()?)
        .await
        .context("Start ghostd first")?
        .into_split();
    let mut input: Reader = Box::new(r);
    let mut out: Writer = Box::new(w);
    request(&mut out, req).await?;
    Ok((response(&mut input).await?, input, out))
}

async fn confirm_phone() -> Result<()> {
    let pending = async {
        loop {
            let (list, _, _) = control(&Request::List).await?;
            if let Some(id) = list.lines().find_map(|s| s.strip_prefix("pending ")) {
                return Ok::<_, anyhow::Error>(id.to_owned());
            }
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    };
    let id = tokio::time::timeout(Duration::from_secs(121), pending)
        .await
        .context("No request received. Run ghostctl pair again.")??;
    eprintln!("Phone ID: {id}");
    eprintln!(
        "Compare the full ID with ‘This phone’. Type yes within 90 seconds to grant full shell access as your user."
    );
    let mut answer = String::new();
    std::io::stdin().read_line(&mut answer)?;
    ensure!(answer.trim() == "yes", "Pairing cancelled");
    println!("{}", control(&Request::Approve(id)).await?.0);
    Ok(())
}

async fn run() -> Result<()> {
    let args: Vec<_> = std::env::args().skip(1).collect();
    let pair = args.first().is_some_and(|a| a == "pair");
    ensure!(
        !pair || std::io::stdin().is_terminal(),
        "Pairing requires a terminal. Use ssh -t."
    );
    let id = || args.get(1).cloned().context("Missing ID");
    let req = match args.first().map(String::as_str) {
        Some("offer") => {
            return offer::offer(
                id()?,
                std::path::Path::new(args.get(2).context("Missing file")?),
            )
            .await;
        }
        Some("invite" | "pair") => Request::Invite,
        Some("approve") => Request::Approve(id()?),
        Some("revoke") => Request::Revoke(id()?),
        Some("preview") => {
            ensure!(args.len() <= 3, "ghostctl preview PORT [DEVICE]");
            Request::Preview {
                port: id()?.parse()?,
                peer: args.get(2).cloned(),
            }
        }
        Some("stop-preview") => Request::StopPreview(id()?.parse()?),
        Some("list") => Request::List,
        Some("new") => Request::Create(id()?),
        Some("attach") => Request::Attach(id()?),
        Some("terminate") => Request::Terminate(id()?),
        _ => anyhow::bail!(
            "ghostctl preview PORT [DEVICE] | stop-preview PORT | offer DEVICE FILE | pair [--text] | invite [--text] | list | approve DEVICE | revoke DEVICE | new ID | attach ID | terminate ID"
        ),
    };
    let (msg, input, out) = control(&req).await?;
    if matches!(req, Request::Invite) {
        if pair {
            let ticket = msg.split('.').nth(1).context("Invalid invitation")?;
            eprintln!("Host ID: {}", transport::host_id(ticket)?);
            eprintln!(
                "Scan or paste in Ghost Link, compare the host ID and request pairing within 2 minutes."
            );
        }
        if args.iter().any(|s| s == "--text") {
            println!("{msg}");
        } else {
            print_qr(&msg)?;
        }
        return if pair { confirm_phone().await } else { Ok(()) };
    }
    if !matches!(req, Request::Create(_) | Request::Attach(_)) {
        println!("{msg}");
        return Ok(());
    }
    attach(input, out).await
}

fn print_qr(msg: &str) -> Result<()> {
    let qr = qrcode::QrCode::new(msg.as_bytes())?
        .render::<qrcode::render::unicode::Dense1x2>()
        .build();
    // Leave the QR last so the long paste alternative cannot push it off screen.
    println!("{msg}");
    if std::io::stderr().is_terminal() && std::env::var("TERM").as_deref() != Ok("dumb") {
        let width = qr.lines().next().map_or(0, |line| line.chars().count());
        let height = qr.lines().count() + 2;
        if let Ok((cols, rows)) = crossterm::terminal::size()
            && (usize::from(cols) < width || usize::from(rows) < height)
        {
            eprintln!("Zoom out to at least {width} columns and {height} rows to fit the QR code.");
        }
        for line in qr.lines() {
            // Explicit black ink and white quiet zone on both terminal themes.
            eprintln!("\x1b[30;107m{line}\x1b[0m");
        }
    } else {
        eprintln!("{qr}");
    }
    Ok(())
}

async fn attach(mut input: Reader, mut out: Writer) -> Result<()> {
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
