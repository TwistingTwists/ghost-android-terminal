use crate::sanitize::sanitize_error;
use anyhow::{Context, Result, ensure};
use ghost_link::{Reader, Request, Writer, transport};
use std::time::Duration;
use tokio::time::timeout;

const DIAL_TIMEOUT: Duration = Duration::from_secs(15);
const IO_TIMEOUT: Duration = Duration::from_secs(10);
const CLAIM_TIMEOUT: Duration = Duration::from_secs(25);
// Matches ghostd 0.23.22's 90-second approval window with a small transport buffer.
const APPROVAL_TIMEOUT: Duration = Duration::from_secs(95);
const MAX_TOKEN_LEN: usize = 256;

struct Invitation<'a> {
    ticket: &'a str,
    token: &'a str,
    host_id: String,
}

pub(crate) async fn pair(
    store: &crate::store::Store,
    alias: &str,
    input: &str,
    force_code: bool,
) -> Result<()> {
    crate::store::validate(alias)?;
    ensure!(
        !store.names()?.iter().any(|existing| existing == alias) && store.ticket(alias).is_err(),
        "Host '{alias}' already exists"
    );

    let trimmed = input.trim();
    let claimed;
    let invitation = if force_code
        || (!trimmed.starts_with("ghost1.") && ghost_link::pair_code::is_pair_code_shape(trimmed))
    {
        let code = ghost_link::pair_code::normalize(trimmed)
            .map_err(|_| anyhow::anyhow!("Invalid pairing code"))?;
        let secrets = [code.as_str()];
        let node = transport::Node::bind(store.key(), false)
            .await
            .map_err(|err| sanitize_error("Could not start network client", &err, &secrets))?;
        let res = ghost_link::pair_code::claim_by_code(&node, &code, CLAIM_TIMEOUT).await;
        crate::client::close_node(node).await;
        claimed =
            res.map_err(|err| sanitize_error("Could not claim pairing code", &err, &secrets))?;
        claimed.as_str()
    } else {
        trimmed
    };

    let parsed = parse_invitation(invitation)?;
    let client_id = transport::identity(store.key());

    eprintln!("Host ID: {}", parsed.host_id);
    eprintln!("Client ID: {client_id}");
    eprintln!("Compare both full IDs with the host and approve pairing within 90 seconds.");

    let secrets = [parsed.token, parsed.ticket];

    let node = transport::Node::client(store.key(), parsed.ticket)
        .await
        .map_err(|err| sanitize_error("Could not start network client", &err, &secrets))?;

    let result = async {
        let link = timeout(DIAL_TIMEOUT, node.dial(parsed.ticket))
            .await
            .map_err(|_| anyhow::anyhow!("Timed out connecting to host"))?
            .map_err(|err| sanitize_error("Could not connect to host", &err, &secrets))?;
        let outcome = async {
            ensure!(link.peer() == parsed.host_id, "Host identity mismatch");
            let (mut input, mut out) = timeout(IO_TIMEOUT, link.outgoing())
                .await
                .map_err(|_| anyhow::anyhow!("Timed out opening pairing stream"))?
                .map_err(|err| sanitize_error("Could not open pairing stream", &err, &secrets))?;
            exchange_pair(
                &mut input,
                &mut out,
                parsed.token,
                &secrets,
                APPROVAL_TIMEOUT,
            )
            .await
        }
        .await;
        link.close();
        outcome
    }
    .await;

    node.close().await;
    result?;

    store.save(alias, parsed.ticket)?;
    Ok(())
}

fn parse_invitation(invitation: &str) -> Result<Invitation<'_>> {
    let trimmed = invitation.trim();
    let mut parts = trimmed.split('.');
    let prefix = parts.next();
    let ticket = parts.next();
    let token = parts.next();
    ensure!(
        prefix == Some("ghost1") && parts.next().is_none(),
        "Invalid invitation format"
    );
    let ticket = ticket.context("Invalid invitation format")?;
    let token = token.context("Invalid invitation format")?;

    ensure!(
        !ticket.is_empty()
            && ticket
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        "Invalid invitation ticket"
    );
    ensure!(
        (1..=MAX_TOKEN_LEN).contains(&token.len())
            && token
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        "Invalid invitation token"
    );

    let host_id =
        transport::host_id(ticket).map_err(|_| anyhow::anyhow!("Invalid invitation ticket"))?;

    Ok(Invitation {
        ticket,
        token,
        host_id,
    })
}

async fn exchange_pair(
    input: &mut Reader,
    out: &mut Writer,
    token: &str,
    secrets: &[&str],
    wait: Duration,
) -> Result<()> {
    timeout(
        IO_TIMEOUT,
        ghost_link::request(out, &Request::Pair(token.to_owned())),
    )
    .await
    .map_err(|_| anyhow::anyhow!("Timed out sending pairing request"))?
    .map_err(|err| sanitize_error("Could not send pairing request", &err, secrets))?;

    let reply = timeout(wait, ghost_link::response(input))
        .await
        .map_err(|_| anyhow::anyhow!("Timed out waiting for host approval"))?
        .map_err(|err| sanitize_error("Host rejected pairing", &err, secrets))?;

    ensure!(reply == "paired", "Unexpected pairing response from host");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::Store;

    async fn sample_host() -> Result<(String, String)> {
        let key = ghost_link::random_key()?;
        let host_id = transport::identity(&key);
        let node = transport::Node::bind(&key, true).await?;
        let ticket = node.loopback_ticket()?;
        node.close().await;
        Ok((ticket, host_id))
    }

    #[tokio::test]
    async fn parse_invitation_validates_format_and_never_leaks_secret() -> Result<()> {
        let (ticket, host_id) = sample_host().await?;
        let secret = "TopSecretTokenValue_0123456789abcdef";

        let valid = format!("  ghost1.{ticket}.{secret}\r\n");
        let parsed = parse_invitation(&valid)?;
        assert_eq!(parsed.ticket, ticket);
        assert_eq!(parsed.token, secret);
        assert_eq!(parsed.host_id, host_id);

        for malformed in [
            format!("ghost2.{ticket}.{secret}"),
            format!("ghost1.{ticket}"),
            format!("ghost1.{ticket}.{secret}.extra"),
            format!("ghost1..{secret}"),
            format!("ghost1.{ticket}."),
            format!("ghost1.not_a_valid_ticket.{secret}"),
            format!("ghost1.{ticket}.bad token"),
            secret.to_string(),
            String::new(),
        ] {
            let err = parse_invitation(&malformed)
                .err()
                .expect("malformed invitation must fail");
            let text = format!("{err:#}");
            assert!(!text.contains(secret), "secret leaked in error: {text}");
        }
        Ok(())
    }

    #[tokio::test]
    async fn exchange_pair_requires_exact_paired_ok() -> Result<()> {
        let secret = "PairTokenSecret_987654321";

        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);

        let server = tokio::spawn(async move {
            let mut input: Reader = Box::new(sr);
            let mut out: Writer = Box::new(sw);
            let req = ghost_link::receive(&mut input).await?;
            match req {
                Request::Pair(tok) => ensure!(tok == secret),
                other => anyhow::bail!("unexpected request: {other:?}"),
            }
            ghost_link::write(&mut out, ghost_link::OK, b"paired").await?;
            Ok::<_, anyhow::Error>(())
        });

        let mut input: Reader = Box::new(cr);
        let mut out: Writer = Box::new(cw);
        exchange_pair(
            &mut input,
            &mut out,
            secret,
            &[secret],
            Duration::from_secs(2),
        )
        .await?;
        server.await??;

        for bad_ok in [b"".as_slice(), b"ok".as_slice(), b"approved".as_slice()] {
            let (client_io, server_io) = tokio::io::duplex(4096);
            let (cr, cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let payload = bad_ok.to_vec();
            let srv = tokio::spawn(async move {
                let mut input: Reader = Box::new(sr);
                let mut out: Writer = Box::new(sw);
                let _ = ghost_link::receive(&mut input).await?;
                ghost_link::write(&mut out, ghost_link::OK, &payload).await?;
                Ok::<_, anyhow::Error>(())
            });

            let mut input: Reader = Box::new(cr);
            let mut out: Writer = Box::new(cw);
            assert!(
                exchange_pair(
                    &mut input,
                    &mut out,
                    secret,
                    &[secret],
                    Duration::from_secs(2)
                )
                .await
                .is_err()
            );
            srv.await??;
        }
        Ok(())
    }

    #[tokio::test]
    async fn exchange_pair_sanitizes_host_errors_and_enforces_timeout() -> Result<()> {
        let secret = "VerySecretPairToken_abcdef";

        // Safe error detail from ghostd is preserved.
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let srv = tokio::spawn(async move {
            let mut input: Reader = Box::new(sr);
            let mut out: Writer = Box::new(sw);
            let _ = ghost_link::receive(&mut input).await?;
            ghost_link::write(
                &mut out,
                ghost_link::ERROR,
                b"Invalid or expired invitation",
            )
            .await?;
            Ok::<_, anyhow::Error>(())
        });
        let mut input: Reader = Box::new(cr);
        let mut out: Writer = Box::new(cw);
        let err = exchange_pair(
            &mut input,
            &mut out,
            secret,
            &[secret],
            Duration::from_secs(2),
        )
        .await
        .unwrap_err();
        assert!(format!("{err:#}").contains("Invalid or expired invitation"));
        srv.await??;

        // Host echoing secret or control bytes must be redacted.
        for hostile in [
            format!("bad token {secret}"),
            "\x1b[31mspoofed\x1b[0m".to_string(),
        ] {
            let (client_io, server_io) = tokio::io::duplex(4096);
            let (cr, cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let srv = tokio::spawn(async move {
                let mut input: Reader = Box::new(sr);
                let mut out: Writer = Box::new(sw);
                let _ = ghost_link::receive(&mut input).await?;
                ghost_link::write(&mut out, ghost_link::ERROR, hostile.as_bytes()).await?;
                Ok::<_, anyhow::Error>(())
            });
            let mut input: Reader = Box::new(cr);
            let mut out: Writer = Box::new(cw);
            let err = exchange_pair(
                &mut input,
                &mut out,
                secret,
                &[secret],
                Duration::from_secs(2),
            )
            .await
            .unwrap_err();
            let text = format!("{err:#}");
            assert!(!text.contains(secret));
            assert!(!text.contains('\x1b'));
            srv.await??;
        }

        // Bounded wait times out cleanly when host never approves.
        let (client_io, server_io) = tokio::io::duplex(4096);
        let (cr, cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let srv = tokio::spawn(async move {
            let _keep_open = sw;
            let mut input: Reader = Box::new(sr);
            let _ = ghost_link::receive(&mut input).await?;
            tokio::time::sleep(Duration::from_secs(2)).await;
            Ok::<_, anyhow::Error>(())
        });
        let mut input: Reader = Box::new(cr);
        let mut out: Writer = Box::new(cw);
        let err = exchange_pair(
            &mut input,
            &mut out,
            secret,
            &[secret],
            Duration::from_millis(50),
        )
        .await
        .unwrap_err();
        assert!(format!("{err:#}").contains("Timed out waiting for host approval"));
        srv.abort();
        Ok(())
    }

    #[tokio::test]
    async fn pair_fails_before_saving_on_duplicate_or_invalid_input() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let (ticket, _) = sample_host().await?;
        let secret = "DoNotLeakThisSecretToken123";
        let invite = format!("ghost1.{ticket}.{secret}");

        store.save("prod", &ticket)?;

        // Existing alias must be refused before dialing or modifying store.
        let dup = pair(&store, "prod", &invite, false).await.unwrap_err();
        assert!(!format!("{dup:#}").contains(secret));
        assert_eq!(store.ticket("prod")?, ticket);

        // Reserved alias must be rejected.
        assert!(pair(&store, "pair", &invite, false).await.is_err());

        // Malformed invitation must not save anything and must not leak secret.
        let bad = pair(&store, "fresh", &format!("ghost1.invalid.{secret}"), false)
            .await
            .unwrap_err();
        assert!(!format!("{bad:#}").contains(secret));
        assert!(store.ticket("fresh").is_err());

        // Malformed two-word code must be rejected without echoing input or dialing.
        let bad_code = "BogusWord-SecondBad";
        let code_err = pair(&store, "fresh", bad_code, false).await.unwrap_err();
        assert!(!format!("{code_err:#}").contains(bad_code));
        assert!(pair(&store, "fresh", &invite, true).await.is_err());
        assert_eq!(store.names()?, vec!["prod".to_string()]);
        Ok(())
    }
}
