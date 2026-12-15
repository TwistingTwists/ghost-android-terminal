mod client;
mod pairing;
mod store;

use anyhow::{Result, ensure};
use std::{
    io::{BufRead, IsTerminal, Read},
    time::Duration,
};

const HELP:&str="Ghost Link desktop
  ghost pair NAME                 read a host invitation from stdin
  ghost ls                        list saved hosts
  ghost sessions NAME             list your live shells
  ghost NAME [--session ID]       open or resume a shell (default: main)
  ghost forget NAME               remove the local alias only

On the host run ghostctl pair --text and compare both device IDs.
Ctrl+] detaches. Exit ends the remote shell. Revoke access on the host with ghostctl revoke DEVICE.";

fn main() -> Result<()> {
    let runtime = tokio::runtime::Runtime::new()?;
    let result = runtime.block_on(run());
    runtime.shutdown_timeout(Duration::from_millis(100));
    result
}

async fn run() -> Result<()> {
    let args = std::env::args().skip(1).collect::<Vec<_>>();
    let args = args.iter().map(String::as_str).collect::<Vec<_>>();
    match args.as_slice() {
        [] | ["-h" | "--help" | "help"] => println!("{HELP}"),
        ["-V" | "--version"] => println!("ghost {}", env!("CARGO_PKG_VERSION")),
        ["pair", alias] => client::pair(alias, &invitation()?).await?,
        ["ls"] => {
            for host in client::hosts()? {
                println!("{host}")
            }
        }
        ["forget", alias] => client::forget(alias)?,
        ["sessions", alias] => {
            for id in client::sessions(alias).await? {
                println!("{id}")
            }
        }
        [alias] => client::shell(alias, "main").await?,
        [alias, "--session", name] => client::shell(alias, name).await?,
        _ => anyhow::bail!("{HELP}"),
    }
    Ok(())
}

// Never take the invitation on argv. Use raw input so an interrupted paste
// cannot leave the terminal in no-echo mode on Ctrl+C.
fn invitation() -> Result<String> {
    let mut text = String::new();
    if std::io::stdin().is_terminal() {
        eprint!("Paste invitation (hidden), then press Enter: ");
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                let _ = crossterm::terminal::disable_raw_mode();
                eprintln!();
            }
        }
        crossterm::terminal::enable_raw_mode()?;
        let _reset = Reset;
        for byte in std::io::stdin().lock().bytes() {
            match byte? {
                b'\r' | b'\n' => break,
                3 | 4 => anyhow::bail!("Pairing cancelled"),
                8 | 127 => {
                    text.pop();
                }
                ch if ch.is_ascii_graphic() => text.push(ch.into()),
                _ => anyhow::bail!("Invalid invitation"),
            }
            ensure!(text.len() <= 8192, "Invitation too long");
        }
    } else {
        std::io::stdin().lock().take(8193).read_line(&mut text)?;
        ensure!(text.len() <= 8192, "Invitation too long");
    }
    Ok(text.trim().to_owned())
}
