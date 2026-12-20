mod client;
mod doctor;
mod pairing;
mod sanitize;
mod store;
mod tunnel;

use anyhow::{Context, Result, ensure};
use ghost_link::forward::{PortForwardSpec, parse_port};
use std::{
    io::{BufRead, IsTerminal, Read},
    process::ExitCode,
    time::Duration,
};

const HELP: &str = "Ghost Link desktop
  ghost pair NAME [--code]        pair from an invitation or two-word code on stdin
  ghost ls                        list saved hosts
  ghost sessions NAME             list your live shells
  ghost doctor [--json] [NAME]    check daemon, pairing, reachability, and path
  ghost forward NAME PORT [--local PORT]
                                  forward an approved host port to 127.0.0.1
  ghost tunnel PORT [--local PHONE_PORT] [--session ID]
                                  offer a host loopback port to a remote shell's client
  ghost NAME [--session ID]       open or resume a shell (default: main)
  ghost forget NAME               remove the local alias only

On the host run ghostctl pair --text or ghostctl pair --code and compare both device IDs.
Ctrl+] detaches. Exit ends the remote shell. Revoke access on the host with ghostctl revoke DEVICE.";

const PAIR_HELP: &str = "Usage: ghost pair NAME [--code]

Pair with a host using an invitation or two-word pairing code from stdin.
  --code    prompt for a two-word pairing code";

const DOCTOR_HELP: &str = "Usage: ghost doctor [--json] [NAME]

Check local ghostd status, saved desktop hosts, reachability, and route type.
  --json    output a structured JSON report";

const FORWARD_HELP: &str = "Usage: ghost forward NAME <PORT | LOCAL:REMOTE> [--local <LOCAL>]

Forward an approved host loopback TCP port to 127.0.0.1.
On the host run: ghostctl forward <PORT> [DEVICE]

  --local <LOCAL>    bind a different local loopback port (use 0 for ephemeral)";

const TUNNEL_HELP: &str = "Usage: ghost tunnel <PORT> [--local PHONE_PORT] [--session ID]

Offer a host loopback TCP port to a remote Ghost Link shell's client.
Uses the current shell or asks local ghostd for live remote sessions.
With multiple matches, choose interactively or specify --session ID.
  --local PHONE_PORT   require a phone port from 1024 to 65535 (default automatic)
  --session ID         target this session even inside another Ghost Link shell";

#[derive(Debug, PartialEq, Eq)]
struct PairArgs {
    code: bool,
    help: bool,
    alias: Option<String>,
}

fn parse_pair_args(args: &[&str]) -> Result<PairArgs> {
    let mut code = false;
    let mut help = false;
    let mut alias: Option<&str> = None;
    for &arg in args {
        match arg {
            "-h" | "--help" => help = true,
            "--code" => code = true,
            _ if arg.starts_with('-') => anyhow::bail!("Unknown option '{arg}'"),
            _ if alias.is_none() => alias = Some(arg),
            _ => anyhow::bail!("Usage: ghost pair NAME [--code]"),
        }
    }
    ensure!(help || alias.is_some(), "Usage: ghost pair NAME [--code]");
    Ok(PairArgs {
        code,
        help,
        alias: alias.map(str::to_owned),
    })
}

#[derive(Debug, PartialEq, Eq)]
struct DoctorArgs {
    json: bool,
    help: bool,
    alias: Option<String>,
}

fn parse_doctor_args(args: &[&str]) -> Result<DoctorArgs> {
    let mut json = false;
    let mut help = false;
    let mut alias: Option<&str> = None;
    for &arg in args {
        match arg {
            "-h" | "--help" => help = true,
            "--json" => json = true,
            _ if arg.starts_with('-') => anyhow::bail!("Unknown option '{arg}'"),
            _ if alias.is_none() => alias = Some(arg),
            _ => anyhow::bail!("Usage: ghost doctor [--json] [NAME]"),
        }
    }
    Ok(DoctorArgs {
        json,
        help,
        alias: alias.map(str::to_owned),
    })
}

#[derive(Debug, PartialEq, Eq)]
struct ForwardArgs {
    help: bool,
    alias: Option<String>,
    spec: Option<PortForwardSpec>,
}

fn parse_forward_args(args: &[&str]) -> Result<ForwardArgs> {
    const USAGE: &str = "Usage: ghost forward NAME <PORT | LOCAL:REMOTE> [--local <LOCAL>]";
    let mut help = false;
    let mut alias: Option<&str> = None;
    let mut port_arg: Option<&str> = None;
    let mut local_override: Option<u16> = None;
    let mut iter = args.iter().copied();
    while let Some(arg) = iter.next() {
        match arg {
            "-h" | "--help" => help = true,
            "--local" => {
                ensure!(local_override.is_none(), "Duplicate --local option");
                let value = iter.next().context("Missing port after --local")?;
                local_override = Some(parse_port(value)?);
            }
            _ if arg.starts_with("--local=") => {
                ensure!(local_override.is_none(), "Duplicate --local option");
                let value = &arg["--local=".len()..];
                local_override = Some(parse_port(value)?);
            }
            _ if arg.starts_with('-') => anyhow::bail!("Unknown option '{arg}'"),
            _ if alias.is_none() => alias = Some(arg),
            _ if port_arg.is_none() => port_arg = Some(arg),
            _ => anyhow::bail!("{USAGE}"),
        }
    }
    if help {
        return Ok(ForwardArgs {
            help: true,
            alias: None,
            spec: None,
        });
    }
    let alias = alias.context(USAGE)?;
    let port_arg = port_arg.context(USAGE)?;
    let spec = PortForwardSpec::parse(port_arg, local_override)?;
    Ok(ForwardArgs {
        help: false,
        alias: Some(alias.to_owned()),
        spec: Some(spec),
    })
}

#[derive(Debug, PartialEq, Eq)]
struct TunnelArgs {
    local: Option<u16>,
    session: Option<String>,
    help: bool,
    port: Option<u16>,
}

fn parse_tunnel_args(args: &[&str]) -> Result<TunnelArgs> {
    const USAGE: &str = "Usage: ghost tunnel <PORT> [--local PHONE_PORT] [--session ID]";
    let mut help = false;
    let mut port_arg: Option<&str> = None;
    let mut session = None;
    let mut local = None;
    let mut args = args.iter().copied();
    while let Some(arg) = args.next() {
        match arg {
            "--local" => {
                ensure!(local.is_none(), "Specify --local only once");
                let phone = parse_port(args.next().context(USAGE)?)?;
                ensure!(phone >= 1024, "Phone port must be 1024 through 65535");
                local = Some(phone);
            }
            "--session" => {
                ensure!(session.is_none(), "Specify --session only once");
                let id = args.next().context(USAGE)?;
                ensure!(
                    ghost_link::valid_id(id) && !id.starts_with("--"),
                    "Invalid session ID"
                );
                session = Some(id.to_owned());
            }
            "-h" | "--help" => help = true,
            _ if arg.starts_with('-') => anyhow::bail!("Unknown option '{arg}'"),
            _ if port_arg.is_none() => port_arg = Some(arg),
            _ => anyhow::bail!("{USAGE}"),
        }
    }
    if help {
        return Ok(TunnelArgs {
            local,
            session,
            help: true,
            port: None,
        });
    }
    let port_arg = port_arg.context(USAGE)?;
    let port = parse_port(port_arg)?;
    ensure!(port > 0, "Invalid port");
    Ok(TunnelArgs {
        local,
        session,
        help: false,
        port: Some(port),
    })
}

fn main() -> ExitCode {
    let runtime = match tokio::runtime::Runtime::new() {
        Ok(rt) => rt,
        Err(err) => {
            eprintln!("Error: {err:#}");
            return ExitCode::FAILURE;
        }
    };
    let code = match runtime.block_on(run()) {
        Ok(code) => code,
        Err(err) => {
            eprintln!("Error: {err:#}");
            ExitCode::FAILURE
        }
    };
    runtime.shutdown_timeout(Duration::from_millis(100));
    code
}

async fn run() -> Result<ExitCode> {
    let args = std::env::args().skip(1).collect::<Vec<_>>();
    let args = args.iter().map(String::as_str).collect::<Vec<_>>();
    match args.as_slice() {
        [] | ["-h" | "--help" | "help"] => println!("{HELP}"),
        ["-V" | "--version"] => println!("ghost {}", env!("CARGO_PKG_VERSION")),
        ["pair", rest @ ..] => {
            let opts = parse_pair_args(rest)?;
            if opts.help {
                println!("{PAIR_HELP}");
                return Ok(ExitCode::SUCCESS);
            }
            let alias = opts.alias.as_deref().expect("alias checked");
            let token = invitation(opts.code)?;
            pairing::pair(&store::Store::open()?, alias, &token, opts.code).await?;
            println!("Paired. Run ghost {alias}");
        }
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
        ["doctor", rest @ ..] => {
            let opts = parse_doctor_args(rest)?;
            if opts.help {
                println!("{DOCTOR_HELP}");
                return Ok(ExitCode::SUCCESS);
            }
            if doctor::run(opts.alias.as_deref(), opts.json).await? {
                return Ok(ExitCode::FAILURE);
            }
        }
        ["forward", rest @ ..] => {
            let opts = parse_forward_args(rest)?;
            if opts.help {
                println!("{FORWARD_HELP}");
                return Ok(ExitCode::SUCCESS);
            }
            let alias = opts.alias.as_deref().expect("alias checked");
            let spec = opts.spec.expect("spec checked");
            client::forward(alias, spec).await?;
        }
        ["tunnel", rest @ ..] => {
            let opts = parse_tunnel_args(rest)?;
            if opts.help {
                println!("{TUNNEL_HELP}");
                return Ok(ExitCode::SUCCESS);
            }
            let port = opts.port.expect("port checked");
            tunnel::run(port, opts.session.as_deref(), opts.local).await?;
        }
        [alias] => client::shell(alias, "main").await?,
        [alias, "--session", name] => client::shell(alias, name).await?,
        _ => anyhow::bail!("{HELP}"),
    }
    Ok(ExitCode::SUCCESS)
}

// Never take the invitation on argv. Use raw input so an interrupted paste
// cannot leave the terminal in no-echo mode on Ctrl+C.
fn invitation(code_mode: bool) -> Result<String> {
    let mut text = String::new();
    if std::io::stdin().is_terminal() {
        if code_mode {
            eprint!("Enter pairing code (hidden), then press Enter: ");
        } else {
            eprint!("Paste invitation (hidden), then press Enter: ");
        }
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
                ch if ch.is_ascii_graphic() || ch == b' ' => text.push(ch.into()),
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_doctor_args_handles_flags_in_either_order_and_rejects_unknown_flags() {
        assert_eq!(
            parse_doctor_args(&[]).unwrap(),
            DoctorArgs {
                json: false,
                help: false,
                alias: None,
            }
        );
        assert_eq!(
            parse_doctor_args(&["--json", "prod"]).unwrap(),
            DoctorArgs {
                json: true,
                help: false,
                alias: Some("prod".to_owned()),
            }
        );
        assert_eq!(
            parse_doctor_args(&["prod", "--json"]).unwrap(),
            DoctorArgs {
                json: true,
                help: false,
                alias: Some("prod".to_owned()),
            }
        );
        assert!(parse_doctor_args(&["-h"]).unwrap().help);
        assert!(parse_doctor_args(&["--help"]).unwrap().help);
        assert!(parse_doctor_args(&["--bogus"]).is_err());
        assert!(parse_doctor_args(&["-x"]).is_err());
        assert!(parse_doctor_args(&["prod", "extra"]).is_err());
    }

    #[test]
    fn parse_pair_args_supports_code_and_help_flags_in_either_order() {
        assert_eq!(
            parse_pair_args(&["prod"]).unwrap(),
            PairArgs {
                code: false,
                help: false,
                alias: Some("prod".to_owned()),
            }
        );
        assert_eq!(
            parse_pair_args(&["prod", "--code"]).unwrap(),
            PairArgs {
                code: true,
                help: false,
                alias: Some("prod".to_owned()),
            }
        );
        assert_eq!(
            parse_pair_args(&["--code", "prod"]).unwrap(),
            PairArgs {
                code: true,
                help: false,
                alias: Some("prod".to_owned()),
            }
        );
        assert!(parse_pair_args(&["-h"]).unwrap().help);
        assert!(parse_pair_args(&["--help"]).unwrap().help);
        assert!(parse_pair_args(&[]).is_err());
        assert!(parse_pair_args(&["--bogus", "prod"]).is_err());
        assert!(parse_pair_args(&["prod", "extra"]).is_err());
    }

    #[test]
    fn parse_forward_args_handles_spec_and_local_flag_in_any_order() {
        assert_eq!(
            parse_forward_args(&["prod", "5432"]).unwrap(),
            ForwardArgs {
                help: false,
                alias: Some("prod".to_owned()),
                spec: Some(PortForwardSpec {
                    local_port: 5432,
                    remote_port: 5432,
                }),
            }
        );
        assert_eq!(
            parse_forward_args(&["prod", "15432:5432"]).unwrap(),
            ForwardArgs {
                help: false,
                alias: Some("prod".to_owned()),
                spec: Some(PortForwardSpec {
                    local_port: 15432,
                    remote_port: 5432,
                }),
            }
        );
        for args in [
            &["--local", "0", "prod", "5432"][..],
            &["prod", "--local", "0", "5432"][..],
            &["prod", "5432", "--local", "0"][..],
            &["prod", "5432", "--local=0"][..],
        ] {
            assert_eq!(
                parse_forward_args(args).unwrap(),
                ForwardArgs {
                    help: false,
                    alias: Some("prod".to_owned()),
                    spec: Some(PortForwardSpec {
                        local_port: 0,
                        remote_port: 5432,
                    }),
                }
            );
        }
        assert!(parse_forward_args(&["-h"]).unwrap().help);
        assert!(parse_forward_args(&["prod", "--help"]).unwrap().help);
        assert!(parse_forward_args(&[]).is_err());
        assert!(parse_forward_args(&["prod"]).is_err());
        assert!(parse_forward_args(&["prod", "5432", "extra"]).is_err());
        assert!(parse_forward_args(&["prod", "5432", "--bogus"]).is_err());
        assert!(parse_forward_args(&["prod", "5432", "--local"]).is_err());
        assert!(parse_forward_args(&["prod", "5432", "--local", "+80"]).is_err());
        assert!(parse_forward_args(&["prod", "15432:5432", "--local", "9000"]).is_err());
        assert!(parse_forward_args(&["prod", "5432", "--local", "0", "--local", "1"]).is_err());
        assert!(parse_forward_args(&["prod", "0"]).is_err());
        assert!(parse_forward_args(&["prod", "+8080"]).is_err());
    }

    #[test]
    fn parse_tunnel_args_validates_port_and_flags() {
        for port in ["1024", "65535"] {
            let args = parse_tunnel_args(&["6078", "--local", port, "--session", "work"]).unwrap();
            assert_eq!(args.local, Some(port.parse().unwrap()));
            assert_eq!(args.session.as_deref(), Some("work"));
        }
        for port in ["0", "1023", "65536", "+9001", "phone"] {
            assert!(parse_tunnel_args(&["6078", "--local", port]).is_err());
        }
        assert!(parse_tunnel_args(&["6078", "--local"]).is_err());
        assert!(parse_tunnel_args(&["6078", "--local", "9001", "--local", "9002"]).is_err());
        assert_eq!(
            parse_tunnel_args(&["6078"]).unwrap(),
            TunnelArgs {
                local: None,
                session: None,
                help: false,
                port: Some(6078),
            }
        );
        assert_eq!(
            parse_tunnel_args(&["6078", "--session", "work"])
                .unwrap()
                .session
                .as_deref(),
            Some("work")
        );
        assert!(parse_tunnel_args(&["6078", "--session"]).is_err());
        assert!(parse_tunnel_args(&["6078", "--session", "bad/id"]).is_err());
        assert!(parse_tunnel_args(&["6078", "--session", "a", "--session", "b"]).is_err());
        assert!(parse_tunnel_args(&["-h"]).unwrap().help);
        assert!(parse_tunnel_args(&["--help"]).unwrap().help);
        assert!(parse_tunnel_args(&["6078", "--help"]).unwrap().help);
        assert!(parse_tunnel_args(&[]).is_err());
        assert!(parse_tunnel_args(&["0"]).is_err());
        assert!(parse_tunnel_args(&["+6078"]).is_err());
        assert!(parse_tunnel_args(&["6078", "extra"]).is_err());
        assert!(parse_tunnel_args(&["--bogus"]).is_err());
        assert!(parse_tunnel_args(&["-x", "6078"]).is_err());
    }
}
