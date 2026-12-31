use super::*;
use ghost_link::files::{self, Action, Offer};
use std::path::Path;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

const WATCH_DIAL_TIMEOUT: Duration = Duration::from_secs(12);
const WATCH_INITIAL_TIMEOUT: Duration = Duration::from_secs(10);
const WATCH_HEARTBEAT: Duration = Duration::from_secs(30);
const WATCH_PONG_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_WATCH_OFFER_BYTES: usize = 8192;

async fn write_offer_frame<W: AsyncWrite + Unpin>(out: &mut W, bytes: &[u8]) -> Result<()> {
    ensure!(
        bytes.len() <= MAX_WATCH_OFFER_BYTES,
        "Offer frame too large"
    );
    out.write_all(&(bytes.len() as u32).to_be_bytes()).await?;
    if !bytes.is_empty() {
        out.write_all(bytes).await?;
    }
    out.flush().await?;
    Ok(())
}

async fn watch_stream<D: AsyncWrite + Unpin, C: AsyncRead + Unpin>(
    mut r: Reader,
    mut w: Writer,
    all: bool,
    out_data: &mut D,
    cancel: &mut C,
    network: &mut tokio::sync::watch::Receiver<u64>,
) -> Result<()> {
    let req = if all {
        Request::WatchAllOffers
    } else {
        Request::WatchOffers
    };
    let initial = async {
        request(&mut w, &req).await?;
        let (kind, bytes) = timeout(WATCH_INITIAL_TIMEOUT, read(&mut r)).await??;
        match kind {
            OK => write_offer_frame(out_data, &bytes).await,
            ERROR => anyhow::bail!("{}", String::from_utf8_lossy(&bytes)),
            _ => anyhow::bail!("Unexpected watch response"),
        }
    };
    tokio::select! {
        biased;
        _ = cancel.read_u8() => return Ok(()),
        res = initial => res?,
    }

    let mut heartbeat = tokio::time::interval_at(
        tokio::time::Instant::now() + WATCH_HEARTBEAT,
        WATCH_HEARTBEAT,
    );
    heartbeat.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut pending_pong: Option<tokio::time::Instant> = None;
    let mut network_open = true;

    loop {
        // ghost_link::read is not cancel-safe: keep it pinned across heartbeat/network wakeups.
        let frame = read(&mut r);
        tokio::pin!(frame);
        loop {
            tokio::select! {
                biased;
                _ = cancel.read_u8() => return Ok(()),
                res = &mut frame => {
                    let (kind, bytes) = res?;
                    match kind {
                        OK => write_offer_frame(out_data, &bytes).await?,
                        PONG => pending_pong = None,
                        ERROR => anyhow::bail!("{}", String::from_utf8_lossy(&bytes)),
                        _ => anyhow::bail!("Unexpected watch frame"),
                    }
                    break;
                }
                _ = tokio::time::sleep_until(
                    pending_pong.unwrap_or_else(tokio::time::Instant::now)
                ), if pending_pong.is_some() => {
                    anyhow::bail!("Host watch timed out");
                }
                _ = heartbeat.tick() => {
                    if pending_pong.is_none() {
                        write(&mut w, PING, &[]).await?;
                        pending_pong = Some(tokio::time::Instant::now() + WATCH_PONG_TIMEOUT);
                    }
                }
                res = network.changed(), if network_open => {
                    if res.is_err() {
                        network_open = false;
                    } else if pending_pong.is_none() {
                        write(&mut w, PING, &[]).await?;
                        pending_pong = Some(tokio::time::Instant::now() + WATCH_PONG_TIMEOUT);
                    }
                }
            }
        }
    }
}

pub async fn watch(
    node: &transport::Node,
    addr: &str,
    all: bool,
    data: i32,
    ctrl: i32,
    mut network: tokio::sync::watch::Receiver<u64>,
) -> Result<String> {
    let mut out_data = socket(data)?;
    let mut cancel = socket(ctrl)?;
    let link = tokio::select! {
        biased;
        _ = cancel.read_u8() => return Ok(String::new()),
        res = timeout(WATCH_DIAL_TIMEOUT, node.connect(addr, ghost_link::transport::Protocol::Terminal)) => res??,
    };
    let result = async {
        let (r, w) = tokio::select! {
            biased;
            _ = cancel.read_u8() => return Ok(String::new()),
            res = link.outgoing() => res?,
        };
        let r: Reader = Box::new(tokio::io::BufReader::with_capacity(16 * 1024, r));
        watch_stream(r, w, all, &mut out_data, &mut cancel, &mut network).await?;
        Ok(String::new())
    }
    .await;
    link.close();
    result
}

pub async fn run(
    node: &transport::Node,
    addr: &str,
    op: &str,
    arg: &str,
    data: i32,
    ctrl: i32,
    activity: &files::Activity,
) -> Result<String> {
    let (path, value) = arg.split_once('\n').unwrap_or(("", arg));
    let path = Path::new(path);
    if op == "file-inspect" {
        return Offer::inspect(path, value.into()).await?.json();
    }
    let request_body = if op == "file-image" {
        let (session, json) = value.split_once('\n').context("Missing image offer")?;
        let (id, generation) = session.split_once(':').context("Missing generation")?;
        let file = Offer::parse(json)?;
        Request::ImageFile(
            upload::Offer {
                id: id.into(),
                generation: generation.into(),
                extension: file.name.clone(),
            },
            file,
        )
    } else {
        let action = match op {
            "file-list" => Action::List,
            "file-list-all" => Action::ListAll,
            "file-put" => Action::Put(Offer::parse(value)?),
            "file-get" => Action::Get(Offer::parse(value)?),
            "file-decline" => Action::Decline(Offer::parse(value)?),
            "file-cancel" => Action::Cancel(Offer::parse(value)?),
            _ => anyhow::bail!("Invalid transfer"),
        };
        Request::Files(action)
    };
    let work = async {
        let link = timeout(
            Duration::from_secs(12),
            node.connect(addr, ghost_link::transport::Protocol::Terminal),
        )
        .await??;
        let (mut r, mut w) = link.outgoing().await?;
        request(&mut w, &request_body).await?;
        let mut progress: Writer = if data >= 0 {
            Box::new(socket(data)?)
        } else {
            Box::new(tokio::io::sink())
        };
        let result = match &request_body {
            Request::ImageFile(_, offer) => {
                files::send(path, offer, &mut r, &mut w, &mut progress, || {
                    activity.recent()
                })
                .await?;
                response(&mut r).await?
            }
            Request::Files(Action::Put(offer)) => {
                files::send(path, offer, &mut r, &mut w, &mut progress, || {
                    activity.recent()
                })
                .await?;
                "saved".into()
            }
            Request::Files(Action::Get(offer)) => {
                files::receive(
                    &path.with_extension("part"),
                    path,
                    offer,
                    &mut r,
                    &mut w,
                    &mut progress,
                )
                .await?;
                response(&mut r).await?
            }
            _ => response(&mut r).await?,
        };
        link.close();
        Ok(result)
    };
    if ctrl < 0 {
        let seconds = if matches!(op, "file-cancel" | "file-decline") {
            3
        } else {
            20
        };
        return timeout(Duration::from_secs(seconds), work).await?;
    }
    let mut cancel = socket(ctrl)?;
    tokio::select! {
        _ = cancel.read_u8() => anyhow::bail!("Transfer cancelled"),
        result = timeout(Duration::from_secs(600), work) => result?,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::errors::{Code, classify};
    use tokio::io::{duplex, split};

    async fn read_offer_packet<R: AsyncRead + Unpin>(r: &mut R) -> Result<Vec<u8>> {
        let len = r.read_u32().await? as usize;
        let mut buf = vec![0u8; len];
        if len > 0 {
            r.read_exact(&mut buf).await?;
        }
        Ok(buf)
    }

    #[tokio::test]
    async fn watch_stream_forwards_updates_handles_network_ping_and_cancels_cleanly() -> Result<()>
    {
        let (client_link, server_link) = duplex(8192);
        let (cr, cw) = split(client_link);
        let (sr, sw) = split(server_link);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);

        let (mut data_tx, mut data_rx) = duplex(8192);
        let (cancel_tx, mut cancel_rx) = duplex(64);
        let (net_tx, mut net_rx) = tokio::sync::watch::channel(0u64);

        let task = tokio::spawn(async move {
            let r: Reader = Box::new(tokio::io::BufReader::with_capacity(16 * 1024, cr));
            let w: Writer = Box::new(cw);
            watch_stream(r, w, false, &mut data_tx, &mut cancel_rx, &mut net_rx).await
        });

        // Server receives WatchOffers hello and sends initial empty OK.
        assert!(matches!(receive(&mut sr).await?, Request::WatchOffers));
        write(&mut sw, OK, b"").await?;
        assert_eq!(read_offer_packet(&mut data_rx).await?, b"");

        // Partial OK header from server while network change fires a PING -> cancel-safe read!
        let payload = br#"{"name":"a.txt","size":1,"hash":"abc"}"#;
        let mut frame = Vec::with_capacity(5 + payload.len());
        frame.push(OK);
        frame.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        frame.extend_from_slice(payload);
        sw.write_all(&frame[..2]).await?;
        sw.flush().await?;

        net_tx.send_modify(|v| *v = v.wrapping_add(1));
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut sr)).await??,
            (PING, Vec::new())
        );

        // Complete the partial OK frame and then send PONG.
        sw.write_all(&frame[2..]).await?;
        sw.flush().await?;
        assert_eq!(read_offer_packet(&mut data_rx).await?, payload);
        write(&mut sw, PONG, &[]).await?;

        // Closing cancel exits cleanly with Ok(()).
        drop(cancel_tx);
        timeout(Duration::from_secs(2), task).await???;
        Ok(())
    }

    #[tokio::test]
    async fn watch_stream_maps_legacy_and_revoked_errors() -> Result<()> {
        for (msg, expected) in [
            (
                "unknown variant `WatchOffers`, expected ...",
                Code::Unsupported,
            ),
            ("Device access revoked", Code::Denied),
            ("Device not authorized", Code::Denied),
        ] {
            let (client_link, server_link) = duplex(4096);
            let (cr, cw) = split(client_link);
            let (sr, sw) = split(server_link);
            let mut sr: Reader = Box::new(sr);
            let mut sw: Writer = Box::new(sw);
            let (mut data_tx, _data_rx) = duplex(4096);
            let (_cancel_tx, mut cancel_rx) = duplex(64);
            let (_net_tx, mut net_rx) = tokio::sync::watch::channel(0u64);

            let task = tokio::spawn(async move {
                let r: Reader = Box::new(cr);
                let w: Writer = Box::new(cw);
                watch_stream(r, w, false, &mut data_tx, &mut cancel_rx, &mut net_rx).await
            });
            assert!(matches!(receive(&mut sr).await?, Request::WatchOffers));
            write(&mut sw, ERROR, msg.as_bytes()).await?;
            let err = timeout(Duration::from_secs(2), task).await??.unwrap_err();
            assert_eq!(classify(&err), expected);
        }
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn watch_stream_times_out_when_pong_missing() -> Result<()> {
        let (client_link, server_link) = duplex(4096);
        let (cr, cw) = split(client_link);
        let (sr, sw) = split(server_link);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);
        let (mut data_tx, mut data_rx) = duplex(4096);
        let (_cancel_tx, mut cancel_rx) = duplex(64);
        let (_net_tx, mut net_rx) = tokio::sync::watch::channel(0u64);

        let task = tokio::spawn(async move {
            let r: Reader = Box::new(cr);
            let w: Writer = Box::new(cw);
            watch_stream(r, w, false, &mut data_tx, &mut cancel_rx, &mut net_rx).await
        });

        assert!(matches!(receive(&mut sr).await?, Request::WatchOffers));
        write(&mut sw, OK, b"").await?;
        assert_eq!(read_offer_packet(&mut data_rx).await?, b"");

        // Advance past 30s heartbeat so client sends PING.
        tokio::time::advance(WATCH_HEARTBEAT + Duration::from_millis(10)).await;
        assert_eq!(read(&mut sr).await?, (PING, Vec::new()));

        // Do not reply with PONG; advance past 10s deadline.
        tokio::time::advance(WATCH_PONG_TIMEOUT + Duration::from_millis(10)).await;
        let err = task.await?.unwrap_err();
        assert_eq!(err.to_string(), "Host watch timed out");
        assert_eq!(classify(&err), Code::Timeout);
        Ok(())
    }

    #[tokio::test]
    async fn watch_all_stream_forwards_array_frames_and_maps_unsupported() -> Result<()> {
        let (client_link, server_link) = duplex(8192);
        let (cr, cw) = split(client_link);
        let (sr, sw) = split(server_link);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);

        let (mut data_tx, mut data_rx) = duplex(8192);
        let (cancel_tx, mut cancel_rx) = duplex(64);
        let (_net_tx, mut net_rx) = tokio::sync::watch::channel(0u64);

        let task = tokio::spawn(async move {
            let r: Reader = Box::new(tokio::io::BufReader::with_capacity(16 * 1024, cr));
            let w: Writer = Box::new(cw);
            watch_stream(r, w, true, &mut data_tx, &mut cancel_rx, &mut net_rx).await
        });

        assert!(matches!(receive(&mut sr).await?, Request::WatchAllOffers));
        write(&mut sw, OK, b"[]").await?;
        assert_eq!(read_offer_packet(&mut data_rx).await?, b"[]");

        let array_payload =
            br#"[{"name":"a.txt","size":1,"hash":"abc"},{"name":"b.txt","size":2,"hash":"def"}]"#;
        write(&mut sw, OK, array_payload).await?;
        assert_eq!(read_offer_packet(&mut data_rx).await?, array_payload);

        drop(cancel_tx);
        timeout(Duration::from_secs(2), task).await???;

        // Legacy daemon rejecting WatchAllOffers maps to Code::Unsupported.
        let (client_link, server_link) = duplex(4096);
        let (cr, cw) = split(client_link);
        let (sr, sw) = split(server_link);
        let mut sr: Reader = Box::new(sr);
        let mut sw: Writer = Box::new(sw);
        let (mut data_tx, _data_rx) = duplex(4096);
        let (_cancel_tx, mut cancel_rx) = duplex(64);
        let (_net_tx, mut net_rx) = tokio::sync::watch::channel(0u64);

        let task = tokio::spawn(async move {
            let r: Reader = Box::new(cr);
            let w: Writer = Box::new(cw);
            watch_stream(r, w, true, &mut data_tx, &mut cancel_rx, &mut net_rx).await
        });
        assert!(matches!(receive(&mut sr).await?, Request::WatchAllOffers));
        write(
            &mut sw,
            ERROR,
            b"unknown variant `WatchAllOffers`, expected one of ...",
        )
        .await?;
        let err = timeout(Duration::from_secs(2), task).await??.unwrap_err();
        assert_eq!(classify(&err), Code::Unsupported);
        Ok(())
    }
}
