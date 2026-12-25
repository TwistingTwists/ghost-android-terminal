use super::*;
use std::path::PathBuf;
use tokio::fs;

struct TempCleanup(Vec<PathBuf>);

impl Drop for TempCleanup {
    fn drop(&mut self) {
        for path in &self.0 {
            let _ = std::fs::remove_file(path);
        }
    }
}

pub async fn offer(peer: String, paths: &[PathBuf]) -> Result<()> {
    ensure!(!paths.is_empty(), "Missing file");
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

    // Validate all input paths upfront before copying any bytes.
    let mut validated = Vec::with_capacity(paths.len());
    for path in paths {
        let meta = fs::metadata(path)
            .await
            .with_context(|| format!("Cannot read {}", path.display()))?;
        ensure!(
            meta.is_file() && meta.len() <= files::LIMIT,
            "Choose a regular file up to 256 MiB: {}",
            path.display()
        );
        let name = path
            .file_name()
            .context("Missing filename")?
            .to_string_lossy()
            .to_string();
        files::check_name(&name)
            .with_context(|| format!("Invalid filename: {}", path.display()))?;
        validated.push((path, name));
    }

    let home = local_socket()?
        .parent()
        .context("Missing home")?
        .to_path_buf();
    let dir = home.join("files").join(&peer);
    fs::create_dir_all(&dir).await?;

    let mut cleanup = TempCleanup(Vec::with_capacity(validated.len()));
    let mut staged = Vec::with_capacity(validated.len());
    for (path, name) in validated {
        let temp = dir.join(format!(".stage-{}", nonce()?));
        cleanup.0.push(temp.clone());
        fs::copy(path, &temp).await?;
        let offer = files::Offer::inspect(&temp, name).await?;
        staged.push(offers::StagedOffer { offer, temp });
    }

    let queue = {
        let _slot = files::offer_lock(&dir)?;
        ensure!(
            home.join("devices").join(&peer).is_file(),
            "Device revoked"
        );
        offers::commit_batch_locked(&dir, &staged)?
    };
    drop(cleanup);

    if let Err(err) = control(&Request::OfferNotify(peer.clone())).await {
        let msg = format!("{err:#}");
        if !msg.contains("unknown variant") {
            eprintln!("Warning: could not notify ghostd: {msg}");
        }
    }

    if staged.len() == 1 {
        let offer = &staged[0].offer;
        if queue.len() > 1 {
            println!(
                "Offered {} ({} bytes) to {peer} ({} queued)",
                offer.name,
                offer.size,
                queue.len()
            );
        } else {
            println!("Offered {} ({} bytes) to {peer}", offer.name, offer.size);
        }
    } else {
        for item in &staged {
            println!(
                "Offered {} ({} bytes) to {peer}",
                item.offer.name, item.offer.size
            );
        }
        println!("Queued {} offer(s) for {peer}", queue.len());
    }
    Ok(())
}
