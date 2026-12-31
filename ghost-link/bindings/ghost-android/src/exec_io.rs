use anyhow::{Result, ensure};
use ghost_link::{
    exec::{CMD, ERR, EXIT, STDIN, read_frame, write_frame},
    transport::Node,
};
use std::time::Duration;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, BufReader},
    time::timeout,
};

/// Bridges one local Unix socket speaking `ghost/exec/1` frames directly to a paired host.
///
/// Returns `Ok("ok")` only after forwarding a terminal `EXIT` or `ERR` frame from the remote host.
/// On transport/cancel errors, returns `Err` so the Android socket layer reports one clean error
/// frame back to `ghost-rsh`.
pub async fn run(
    node: &Node,
    addr: &str,
    command: &str,
    local: tokio::net::UnixStream,
) -> Result<String> {
    let (local_r, mut local_w) = local.into_split();
    let mut local_r = BufReader::with_capacity(16 * 1024, local_r);
    ensure!(
        !command.is_empty() && command.len() <= ghost_link::exec::MAX_CMD,
        "Invalid command"
    );
    let link = timeout(
        Duration::from_secs(12),
        node.connect(addr, ghost_link::transport::Protocol::Exec),
    )
    .await??;
    let (remote_r, mut remote_w) = link.outgoing().await?;
    let mut remote_r = BufReader::with_capacity(16 * 1024, remote_r);
    write_frame(&mut remote_w, CMD, command.as_bytes()).await?;

    let up = async {
        loop {
            match read_frame(&mut local_r).await {
                Ok((STDIN, data)) => {
                    let eof = data.is_empty();
                    write_frame(&mut remote_w, STDIN, &data).await?;
                    if eof {
                        // Clean stdin EOF: keep watching `local_r` so a killed `ghost-rsh`
                        // still tears down the remote exec and frees the worker thread.
                        let mut probe = [0u8; 1];
                        let _ = local_r.read(&mut probe).await;
                        anyhow::bail!("Local client disconnected");
                    }
                }
                Ok((other, _)) => anyhow::bail!("Unexpected local frame {other}"),
                Err(err) => return Err(err),
            }
        }
        #[allow(unreachable_code)]
        Ok::<(), anyhow::Error>(())
    };

    let down = async {
        loop {
            let (kind, data) = read_frame(&mut remote_r).await?;
            write_frame(&mut local_w, kind, &data).await?;
            if matches!(kind, EXIT | ERR) {
                break;
            }
        }
        Ok::<(), anyhow::Error>(())
    };

    // Exit as soon as either remote sends EXIT/ERR OR the local client disconnects/aborts.
    let res = tokio::select! {
        res = down => res,
        res = up => res,
    };
    link.close();
    let _ = local_w.shutdown().await;
    res?;
    Ok("ok".into())
}
