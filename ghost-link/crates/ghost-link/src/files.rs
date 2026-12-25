//! One sequential transfer per stream. The receiver's private partial file is
//! the checkpoint. Revalidate its prefix before skipping any source bytes.
use crate::{DATA, OK, Reader, Writer, read, response, write};
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::path::Path;
use tokio::{
    fs::{self, File},
    io::{AsyncReadExt, AsyncWriteExt},
};

pub fn lock(root: &Path) -> Result<std::fs::File> {
    let lock = std::fs::File::options()
        .write(true)
        .create(true)
        .truncate(false)
        .open(root.join("transfer.lock"))?;
    lock.try_lock().map_err(|_| anyhow::anyhow!("Host busy"))?;
    Ok(lock)
}

pub const LIMIT: u64 = 256 * 1024 * 1024;
#[derive(Debug, Serialize, Deserialize, Clone, PartialEq)]
pub struct Offer {
    pub name: String,
    pub size: u64,
    pub hash: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub enum Action {
    List,
    Put(Offer),
    Get(Offer),
    Cancel(Offer),
    Decline(Offer),
}

impl Offer {
    pub fn check(&self) -> Result<()> {
        ensure!(self.size <= LIMIT, "File exceeds 256 MiB");
        ensure!(
            !self.name.starts_with('.')
                && (1..=120).contains(&self.name.len())
                && self
                    .name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"._- ()".contains(&b)),
            "Invalid filename"
        );
        ensure!(
            blake3::Hash::from_hex(&self.hash)?.to_hex().as_str() == self.hash,
            "Invalid digest"
        );
        Ok(())
    }
    pub fn json(&self) -> Result<String> {
        Ok(serde_json::to_string(self)?)
    }
    pub fn parse(value: &str) -> Result<Self> {
        let offer: Self = serde_json::from_str(value)?;
        offer.check()?;
        Ok(offer)
    }
    pub async fn inspect(path: &Path, name: String) -> Result<Self> {
        let mut file = File::open(path).await?;
        let size = file.metadata().await?.len();
        let hash = prefix(&mut file, size).await?.finalize().to_string();
        let offer = Self { name, size, hash };
        offer.check()?;
        Ok(offer)
    }
}

async fn prefix(file: &mut File, mut size: u64) -> Result<blake3::Hasher> {
    ensure!(size <= LIMIT, "File exceeds 256 MiB");
    let mut digest = blake3::Hasher::new();
    let mut buf = vec![0; 65536];
    while size > 0 {
        let n = size.min(65536) as usize;
        file.read_exact(&mut buf[..n]).await?;
        digest.update(&buf[..n]);
        size -= n as u64;
    }
    Ok(digest)
}

/// A quiet shell never throttles file traffic. A short burst of typing
/// temporarily leaves room for PTY traffic on the same network path.
#[derive(Default)]
pub struct Activity(std::sync::Mutex<Option<std::time::Instant>>);
impl Activity {
    pub fn input(&self) {
        *self.0.lock().unwrap() = Some(std::time::Instant::now());
    }
    pub fn recent(&self) -> bool {
        self.0
            .lock()
            .unwrap()
            .is_some_and(|at| at.elapsed() < std::time::Duration::from_millis(750))
    }
}

pub async fn send(
    path: &Path,
    offer: &Offer,
    r: &mut Reader,
    w: &mut Writer,
    progress: &mut Writer,
    interactive: impl Fn() -> bool,
) -> Result<u64> {
    offer.check()?;
    let checkpoint = response(r).await?;
    let (offset, hash) = checkpoint
        .split_once(':')
        .ok_or_else(|| anyhow::anyhow!("Missing checkpoint"))?;
    let start: u64 = offset.parse()?;
    ensure!(start <= offer.size);
    let mut file = File::open(path).await?;
    ensure!(file.metadata().await?.len() == offer.size, "Source changed");
    let mut digest = prefix(&mut file, start).await?;
    ensure!(
        digest.finalize().to_string() == hash,
        "Partial file changed"
    );
    let mut buf = vec![0; 65536];
    let mut pos = start;
    progress.write_u64(pos).await?;
    while pos < offer.size {
        if interactive() {
            tokio::time::sleep(std::time::Duration::from_millis(12)).await;
        }
        let n = (offer.size - pos).min(65536) as usize;
        file.read_exact(&mut buf[..n]).await?;
        digest.update(&buf[..n]);
        write(w, DATA, &buf[..n]).await?;
        pos += n as u64;
        progress.write_u64(pos).await?;
    }
    ensure!(
        digest.finalize().to_string() == offer.hash,
        "Source changed"
    );
    write(w, OK, offer.hash.as_bytes()).await?;
    ensure!(response(r).await? == offer.hash, "Missing receipt");
    Ok(start)
}

/// Receive and verify the missing suffix into the private partial file. The
/// caller resolves the final destination and sends the receipt after publish.
pub async fn receive_partial(
    part: &Path,
    offer: &Offer,
    r: &mut Reader,
    w: &mut Writer,
    progress: &mut Writer,
) -> Result<()> {
    offer.check()?;
    match fs::symlink_metadata(part).await {
        Ok(meta) => ensure!(meta.is_file(), "Invalid destination"),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
        Err(error) => return Err(error.into()),
    }
    let mut file = File::options()
        .read(true)
        .append(true)
        .create(true)
        .open(part)
        .await?;
    let mut pos = file.metadata().await?.len();
    ensure!(pos <= offer.size, "Destination exists");
    let mut digest = prefix(&mut file, pos).await?;
    write(w, OK, format!("{pos}:{}", digest.finalize()).as_bytes()).await?;
    progress.write_u64(pos).await?;
    while pos < offer.size {
        let (kind, bytes) = read(r).await?;
        ensure!(
            kind == DATA && !bytes.is_empty() && bytes.len() as u64 <= offer.size - pos,
            "Invalid file chunk"
        );
        file.write_all(&bytes).await?;
        digest.update(&bytes);
        pos += bytes.len() as u64;
        progress.write_u64(pos).await?;
    }
    ensure!(
        response(r).await? == offer.hash && digest.finalize().to_string() == offer.hash,
        "File verification failed"
    );
    file.sync_all().await?;
    Ok(())
}

/// Complete the receive handshake for a destination already verified to match `offer`.
pub async fn confirm_existing(
    offer: &Offer,
    r: &mut Reader,
    w: &mut Writer,
    progress: &mut Writer,
) -> Result<()> {
    offer.check()?;
    write(w, OK, format!("{}:{}", offer.size, offer.hash).as_bytes()).await?;
    progress.write_u64(offer.size).await?;
    ensure!(response(r).await? == offer.hash, "File verification failed");
    write(w, OK, offer.hash.as_bytes()).await?;
    Ok(())
}

pub async fn receive(
    part: &Path,
    dest: &Path,
    offer: &Offer,
    r: &mut Reader,
    w: &mut Writer,
    progress: &mut Writer,
) -> Result<()> {
    offer.check()?;
    for path in [part, dest] {
        match fs::symlink_metadata(path).await {
            Ok(meta) => ensure!(meta.is_file(), "Invalid destination"),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
            Err(error) => return Err(error.into()),
        }
    }
    let done = fs::try_exists(dest).await?;
    if done {
        let mut file = File::open(dest).await?;
        let pos = file.metadata().await?.len();
        ensure!(pos == offer.size, "Destination exists");
        let digest = prefix(&mut file, pos).await?;
        write(w, OK, format!("{pos}:{}", digest.finalize()).as_bytes()).await?;
        progress.write_u64(pos).await?;
        ensure!(
            response(r).await? == offer.hash && digest.finalize().to_string() == offer.hash,
            "File verification failed"
        );
    } else {
        receive_partial(part, offer, r, w, progress).await?;
        // SELinux denies hard links on Android. Its destination is a private
        // staging slot, never the user-selected document.
        #[cfg(target_os = "android")]
        fs::rename(part, dest).await?;
        #[cfg(not(target_os = "android"))]
        {
            fs::hard_link(part, dest).await?;
            fs::remove_file(part).await?;
        }
    }
    write(w, OK, offer.hash.as_bytes()).await?;
    Ok(())
}
