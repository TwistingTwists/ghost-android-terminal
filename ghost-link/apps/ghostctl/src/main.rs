mod offer;
use anyhow::{Context, Result, ensure};
use ghost_link::*;
use std::{io::IsTerminal, time::Duration};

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

async fn confirm_device() -> Result<()> {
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
    eprintln!("Device ID: {id}");
    eprintln!(
        "Compare the full ID with the requesting device. Type yes within 90 seconds to grant full shell access as your user."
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
    let text_mode = args.get(1).is_some_and(|s| s == "--text");
    let code_mode = args.get(1).is_some_and(|s| s == "--code");
    let req = match args.first().map(String::as_str) {
        Some("offer") => {
            let peer = id()?;
            ensure!(args.len() >= 3, "Missing file");
            let paths: Vec<std::path::PathBuf> = args[2..].iter().map(Into::into).collect();
            return offer::offer(peer, &paths).await;
        }
        Some("invite" | "pair")
            if args.len() == 1 || (args.len() == 2 && (text_mode || code_mode)) =>
        {
            if code_mode {
                Request::InviteCode
            } else {
                Request::Invite
            }
        }
        Some("approve") => Request::Approve(id()?),
        Some("revoke") => Request::Revoke(id()?),
        Some(cmd @ ("preview" | "forward")) => {
            let port_arg = args.get(1).context("Missing port")?;
            ensure!(args.len() <= 3, "ghostctl {cmd} PORT [DEVICE]");
            Request::Preview {
                port: ghost_link::forward::parse_port(port_arg)?,
                peer: args.get(2).cloned(),
            }
        }
        Some(cmd @ ("stop-preview" | "stop-forward")) => {
            let port_arg = args.get(1).context("Missing port")?;
            ensure!(args.len() == 2, "ghostctl {cmd} PORT");
            Request::StopPreview(ghost_link::forward::parse_port(port_arg)?)
        }
        Some("list") => Request::List,
        Some("new") => Request::Create(id()?),
        Some("attach") => Request::Attach(id()?),
        Some("terminate") => Request::Terminate(id()?),
        _ => anyhow::bail!(
            "ghostctl forward PORT [DEVICE] | stop-forward PORT | preview PORT [DEVICE] | stop-preview PORT | offer DEVICE FILE [FILE ...] | pair [--text | --code] | invite [--text | --code] | list | approve DEVICE | revoke DEVICE | new ID | attach ID | terminate ID"
        ),
    };
    let (msg, input, out) = control(&req).await?;
    if matches!(req, Request::InviteCode) {
        let (code, host_id) = msg
            .split_once('\n')
            .context("Invalid pairing code response")?;
        if pair {
            eprintln!("Host ID: {host_id}");
            println!("Pairing code: {code}");
            eprintln!(
                "Enter this code in Ghost Link, compare the host ID and request pairing within 2 minutes."
            );
            return confirm_device().await;
        }
        println!("{code}");
        return Ok(());
    }
    if matches!(req, Request::Invite) {
        if pair {
            let ticket = msg.split('.').nth(1).context("Invalid invitation")?;
            eprintln!("Host ID: {}", transport::host_id(ticket)?);
            eprintln!(
                "Scan or paste in Ghost Link, compare the host ID and request pairing within 2 minutes."
            );
        }
        if text_mode {
            println!("{msg}");
        } else {
            print_qr(&msg)?;
        }
        return if pair { confirm_device().await } else { Ok(()) };
    }
    if !matches!(req, Request::Create(_) | Request::Attach(_)) {
        println!("{msg}");
        return Ok(());
    }
    ensure!(
        ghost_tty::attach(input, out, false).await? == ghost_tty::Exit::Finished,
        "Session interrupted"
    );
    Ok(())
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
