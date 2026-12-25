use super::*;
use std::path::Path;
use tokio::fs;

pub async fn offer(peer: String, path: &Path) -> Result<()> {
    ensure!(
        peer.len() == 64 && peer.bytes().all(|c| c.is_ascii_hexdigit()),
        "Invalid device"
    );
    ensure!(
        control(&Request::List)
            .await?
            .0
            .lines()
            .any(|line| line == format!("trusted {peer}")),
        "Pair phone first"
    );
    let dir = local_socket()?
        .parent()
        .context("Missing home")?
        .join("files")
        .join(&peer);
    fs::create_dir_all(&dir).await?;
    let meta = fs::metadata(path).await?;
    ensure!(
        meta.is_file() && meta.len() <= files::LIMIT,
        "Choose a regular file up to 256 MiB"
    );
    let name = path
        .file_name()
        .context("Missing filename")?
        .to_string_lossy()
        .to_string();
    let tmp = dir.join(nonce()?);
    let result = async {
        fs::copy(path, &tmp).await?;
        let offer = files::Offer::inspect(&tmp, name).await?;
        let json = offer.json()?;
        let _slot = files::lock(&dir)?;
        ensure!(
            local_socket()?
                .parent()
                .context("Invalid home")?
                .join("devices")
                .join(&peer)
                .is_file(),
            "Device revoked"
        );
        let manifest = dir.join("offer.json");
        if manifest.exists() {
            fs::remove_file(&manifest).await?;
        }
        fs::rename(&tmp, dir.join("outgoing")).await?;
        fs::write(&tmp, json).await?;
        fs::rename(&tmp, manifest).await?;
        drop(_slot);
        if let Err(err) = control(&Request::OfferNotify(peer.clone())).await {
            let msg = format!("{err:#}");
            if !msg.contains("unknown variant") {
                eprintln!("Warning: could not notify ghostd: {msg}");
            }
        }
        println!("Offered {} ({} bytes) to {peer}", offer.name, offer.size);
        Ok(())
    }
    .await;
    let _ = fs::remove_file(tmp).await;
    result
}
