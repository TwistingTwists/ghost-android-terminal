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

pub fn offer_lock(root: &Path) -> Result<std::fs::File> {
    let lock = std::fs::File::options()
        .write(true)
        .create(true)
        .truncate(false)
        .open(root.join("offers.lock"))?;
    lock.lock()?;
    Ok(lock)
}

pub const LIMIT: u64 = 256 * 1024 * 1024;
pub const OFFER_QUEUE_LIMIT: usize = 24;
pub const OFFER_QUEUE_BYTES: u64 = 4 * LIMIT;
pub const MAX_OFFER_LIST_JSON: usize = 8192;
const PROGRESS_INTERVAL: std::time::Duration = std::time::Duration::from_millis(50);
const PROGRESS_BYTES: u64 = 2 * 1024 * 1024;

struct ProgressThrottle {
    total: u64,
    last_bytes: u64,
    last_at: std::time::Instant,
}

impl ProgressThrottle {
    async fn start(progress: &mut Writer, pos: u64, total: u64) -> Result<Self> {
        progress.write_u64(pos).await?;
        Ok(Self {
            total,
            last_bytes: pos,
            last_at: std::time::Instant::now(),
        })
    }

    async fn update(&mut self, progress: &mut Writer, pos: u64) -> Result<()> {
        let final_byte = pos >= self.total && pos > self.last_bytes;
        let enough_bytes = pos.saturating_sub(self.last_bytes) >= PROGRESS_BYTES;
        if final_byte || enough_bytes || self.last_at.elapsed() >= PROGRESS_INTERVAL {
            progress.write_u64(pos).await?;
            self.last_bytes = pos;
            self.last_at = std::time::Instant::now();
        }
        Ok(())
    }
}
#[derive(Debug, Serialize, Deserialize, Clone, PartialEq)]
pub struct Offer {
    pub name: String,
    pub size: u64,
    pub hash: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub enum Action {
    List,
    ListAll,
    Put(Offer),
    Get(Offer),
    Cancel(Offer),
    Decline(Offer),
}

pub fn check_name(name: &str) -> Result<()> {
    ensure!(
        !name.starts_with('.')
            && (1..=120).contains(&name.len())
            && name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._- ()".contains(&b)),
        "Invalid filename"
    );
    Ok(())
}

fn check_list(offers: &[Offer]) -> Result<()> {
    ensure!(offers.len() <= OFFER_QUEUE_LIMIT, "Too many offers");
    let mut seen = std::collections::HashSet::with_capacity(offers.len());
    for offer in offers {
        offer.check()?;
        ensure!(
            seen.insert((offer.name.as_str(), offer.size, offer.hash.as_str())),
            "Duplicate offer"
        );
    }
    Ok(())
}

impl Offer {
    pub fn check(&self) -> Result<()> {
        ensure!(self.size <= LIMIT, "File exceeds 256 MiB");
        check_name(&self.name)?;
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
    pub fn json_list(offers: &[Offer]) -> Result<String> {
        check_list(offers)?;
        let json = serde_json::to_string(offers)?;
        ensure!(json.len() <= MAX_OFFER_LIST_JSON, "Offer list too large");
        Ok(json)
    }
    pub fn parse_list(value: &str) -> Result<Vec<Offer>> {
        let offers: Vec<Offer> = serde_json::from_str(value)?;
        check_list(&offers)?;
        Ok(offers)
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
    send_file(File::open(path).await?, offer, r, w, progress, interactive).await
}

pub async fn send_file(
    mut file: File,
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
    ensure!(file.metadata().await?.len() == offer.size, "Source changed");
    let mut digest = prefix(&mut file, start).await?;
    ensure!(
        digest.finalize().to_string() == hash,
        "Partial file changed"
    );
    let mut buf = vec![0; 65536];
    let mut pos = start;
    let mut throttle = ProgressThrottle::start(progress, pos, offer.size).await?;
    while pos < offer.size {
        if interactive() {
            tokio::time::sleep(std::time::Duration::from_millis(12)).await;
        }
        let n = (offer.size - pos).min(65536) as usize;
        file.read_exact(&mut buf[..n]).await?;
        digest.update(&buf[..n]);
        write(w, DATA, &buf[..n]).await?;
        pos += n as u64;
        throttle.update(progress, pos).await?;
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
    let mut throttle = ProgressThrottle::start(progress, pos, offer.size).await?;
    while pos < offer.size {
        let (kind, bytes) = read(r).await?;
        ensure!(
            kind == DATA && !bytes.is_empty() && bytes.len() as u64 <= offer.size - pos,
            "Invalid file chunk"
        );
        file.write_all(&bytes).await?;
        digest.update(&bytes);
        pos += bytes.len() as u64;
        throttle.update(progress, pos).await?;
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::pin::Pin;
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::task::{Context, Poll};
    use tokio::io::{AsyncReadExt, AsyncWrite, duplex, split};

    struct TempDir(PathBuf);
    impl TempDir {
        fn new(label: &str) -> Self {
            static NEXT: AtomicU64 = AtomicU64::new(0);
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "ghost-link-files-{label}-{}-{id}",
                std::process::id()
            ));
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
        fn path(&self) -> &Path {
            &self.0
        }
    }
    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    struct SlowWriter<W> {
        inner: W,
        delay: std::time::Duration,
        sleep: Option<Pin<Box<tokio::time::Sleep>>>,
    }

    impl<W: AsyncWrite + Unpin> AsyncWrite for SlowWriter<W> {
        fn poll_write(
            mut self: Pin<&mut Self>,
            cx: &mut Context<'_>,
            buf: &[u8],
        ) -> Poll<std::io::Result<usize>> {
            if self.sleep.is_none() && !self.delay.is_zero() {
                self.sleep = Some(Box::pin(tokio::time::sleep(self.delay)));
            }
            if let Some(sleep) = self.sleep.as_mut() {
                match sleep.as_mut().poll(cx) {
                    Poll::Pending => return Poll::Pending,
                    Poll::Ready(()) => self.sleep = None,
                }
            }
            Pin::new(&mut self.inner).poll_write(cx, buf)
        }
        fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
            Pin::new(&mut self.inner).poll_flush(cx)
        }
        fn poll_shutdown(
            mut self: Pin<&mut Self>,
            cx: &mut Context<'_>,
        ) -> Poll<std::io::Result<()>> {
            Pin::new(&mut self.inner).poll_shutdown(cx)
        }
    }

    async fn read_all_u64(mut rx: tokio::io::DuplexStream) -> Vec<u64> {
        let mut out = Vec::new();
        while let Ok(v) = rx.read_u64().await {
            out.push(v);
        }
        out
    }

    async fn exchange_with_progress(
        root: &Path,
        offer: &Offer,
        chunk_delay: std::time::Duration,
    ) -> Result<(u64, Vec<u64>, Vec<u64>)> {
        let (a, b) = duplex(128 * 1024);
        let (ar, aw) = split(a);
        let (br, bw) = split(b);
        let mut ar: Reader = Box::new(ar);
        let mut aw: Writer = if chunk_delay.is_zero() {
            Box::new(aw)
        } else {
            Box::new(SlowWriter {
                inner: aw,
                delay: chunk_delay,
                sleep: None,
            })
        };
        let mut br: Reader = Box::new(br);
        let mut bw: Writer = Box::new(bw);

        let (sp_tx, sp_rx) = duplex(64 * 1024);
        let (rp_tx, rp_rx) = duplex(64 * 1024);
        let mut sp_w: Writer = Box::new(sp_tx);
        let mut rp_w: Writer = Box::new(rp_tx);

        let sp_reader = tokio::spawn(read_all_u64(sp_rx));
        let rp_reader = tokio::spawn(read_all_u64(rp_rx));

        let src = root.join("source");
        let part = root.join("part");
        let dest = root.join("dest");

        let send_fut = async {
            let res = send(&src, offer, &mut ar, &mut aw, &mut sp_w, || false).await;
            drop(sp_w);
            res
        };
        let recv_fut = async {
            let res = receive(&part, &dest, offer, &mut br, &mut bw, &mut rp_w).await;
            drop(rp_w);
            res
        };
        let (start, ()) = tokio::try_join!(send_fut, recv_fut)?;
        let send_ticks = sp_reader.await?;
        let recv_ticks = rp_reader.await?;
        Ok((start, send_ticks, recv_ticks))
    }

    #[tokio::test]
    async fn progress_zero_and_tiny_files_emit_initial_and_final_immediately() -> Result<()> {
        let tmp_zero = TempDir::new("zero");
        fs::write(tmp_zero.path().join("source"), b"").await?;
        let zero_offer =
            Offer::inspect(&tmp_zero.path().join("source"), "empty.bin".into()).await?;
        let (start, send_ticks, recv_ticks) =
            exchange_with_progress(tmp_zero.path(), &zero_offer, std::time::Duration::ZERO).await?;
        assert_eq!(start, 0);
        assert_eq!(send_ticks, vec![0]);
        assert_eq!(recv_ticks, vec![0]);

        let tmp_tiny = TempDir::new("tiny");
        let tiny = vec![42u8; 1000];
        fs::write(tmp_tiny.path().join("source"), &tiny).await?;
        let tiny_offer = Offer::inspect(&tmp_tiny.path().join("source"), "tiny.bin".into()).await?;
        let (start, send_ticks, recv_ticks) =
            exchange_with_progress(tmp_tiny.path(), &tiny_offer, std::time::Duration::ZERO).await?;
        assert_eq!(start, 0);
        assert_eq!(send_ticks, vec![0, 1000]);
        assert_eq!(recv_ticks, vec![0, 1000]);
        assert_eq!(fs::read(tmp_tiny.path().join("dest")).await?, tiny);
        Ok(())
    }

    #[tokio::test]
    async fn progress_large_transfer_throttles_and_guarantees_bounds() -> Result<()> {
        let tmp = TempDir::new("large");
        let size = 16 * 1024 * 1024;
        let bytes: Vec<u8> = (0..size).map(|i| (i % 251) as u8).collect();
        fs::write(tmp.path().join("source"), &bytes).await?;
        let offer = Offer::inspect(&tmp.path().join("source"), "large.bin".into()).await?;

        let (start, send_ticks, recv_ticks) =
            exchange_with_progress(tmp.path(), &offer, std::time::Duration::ZERO).await?;
        assert_eq!(start, 0);
        for ticks in [&send_ticks, &recv_ticks] {
            assert_eq!(ticks.first().copied(), Some(0));
            assert_eq!(ticks.last().copied(), Some(size as u64));
            assert!(ticks.windows(2).all(|w| w[0] < w[1]));
            assert!(
                ticks.len() <= 24,
                "expected throttled ticks <= 24 for 16 MiB, got {}",
                ticks.len()
            );
        }

        // Repeating when dest already exists emits a single completion offset.
        let (repeat_start, repeat_send, repeat_recv) =
            exchange_with_progress(tmp.path(), &offer, std::time::Duration::ZERO).await?;
        assert_eq!(repeat_start, size as u64);
        assert_eq!(repeat_send, vec![size as u64]);
        assert_eq!(repeat_recv, vec![size as u64]);
        Ok(())
    }

    #[tokio::test]
    async fn progress_resumed_transfer_emits_resumed_offset_and_final() -> Result<()> {
        let tmp = TempDir::new("resume");
        let size = 5 * 1024 * 1024;
        let resume_at = 1_234_567;
        let bytes: Vec<u8> = (0..size).map(|i| (i % 241) as u8).collect();
        fs::write(tmp.path().join("source"), &bytes).await?;
        fs::write(tmp.path().join("part"), &bytes[..resume_at]).await?;
        let offer = Offer::inspect(&tmp.path().join("source"), "resume.bin".into()).await?;

        let (start, send_ticks, recv_ticks) =
            exchange_with_progress(tmp.path(), &offer, std::time::Duration::ZERO).await?;
        assert_eq!(start, resume_at as u64);
        for ticks in [&send_ticks, &recv_ticks] {
            assert_eq!(ticks.first().copied(), Some(resume_at as u64));
            assert_eq!(ticks.last().copied(), Some(size as u64));
            assert!(ticks.windows(2).all(|w| w[0] < w[1]));
            assert!(
                ticks.len() <= 10,
                "expected <= 10 ticks, got {}",
                ticks.len()
            );
        }
        assert_eq!(fs::read(tmp.path().join("dest")).await?, bytes);
        Ok(())
    }

    #[tokio::test]
    async fn progress_slow_trickling_transfer_emits_time_throttled_ticks() -> Result<()> {
        let tmp = TempDir::new("slow");
        let size = 256 * 1024; // 4 x 64 KiB chunks (< 2 MiB byte threshold)
        let bytes = vec![7u8; size];
        fs::write(tmp.path().join("source"), &bytes).await?;
        let offer = Offer::inspect(&tmp.path().join("source"), "slow.bin".into()).await?;

        // 30ms per write (~60ms per framed DATA chunk header+payload) exceeds the 50ms interval.
        let (_, send_ticks, recv_ticks) =
            exchange_with_progress(tmp.path(), &offer, std::time::Duration::from_millis(30))
                .await?;
        assert_eq!(send_ticks.first().copied(), Some(0));
        assert_eq!(send_ticks.last().copied(), Some(size as u64));
        assert!(
            send_ticks.len() >= 3,
            "slow transfer should emit intermediate ticks via time gate, got {send_ticks:?}"
        );
        assert_eq!(recv_ticks.first().copied(), Some(0));
        assert_eq!(recv_ticks.last().copied(), Some(size as u64));
        assert!(
            recv_ticks.len() >= 3,
            "slow receiver should emit intermediate ticks via time gate, got {recv_ticks:?}"
        );
        Ok(())
    }

    #[tokio::test]
    async fn progress_mid_transfer_drop_does_not_emit_final() -> Result<()> {
        let tmp = TempDir::new("drop");
        let size = 5 * 1024 * 1024;
        let bytes = vec![9u8; size];
        fs::write(tmp.path().join("source"), &bytes).await?;
        let offer = Offer::inspect(&tmp.path().join("source"), "drop.bin".into()).await?;

        let (a, b) = duplex(16 * 1024);
        let (ar, aw) = split(a);
        let (br, bw) = split(b);
        let mut ar: Reader = Box::new(ar);
        let mut aw: Writer = Box::new(aw);
        let mut br: Reader = Box::new(br);
        let mut bw: Writer = Box::new(bw);

        let (sp_tx, sp_rx) = duplex(64 * 1024);
        let mut sp_w: Writer = Box::new(sp_tx);
        let sp_reader = tokio::spawn(read_all_u64(sp_rx));

        let peer = tokio::spawn(async move {
            let empty_hash = blake3::Hasher::new().finalize().to_string();
            write(&mut bw, OK, format!("0:{empty_hash}").as_bytes()).await?;
            let _ = read(&mut br).await?;
            // Drop peer mid-transfer!
            drop(br);
            drop(bw);
            Ok::<_, anyhow::Error>(())
        });

        let send_res = send(
            &tmp.path().join("source"),
            &offer,
            &mut ar,
            &mut aw,
            &mut sp_w,
            || false,
        )
        .await;
        drop(sp_w);
        peer.await??;
        assert!(send_res.is_err());

        let ticks = sp_reader.await?;
        assert_eq!(ticks.first().copied(), Some(0));
        assert!(
            ticks.last().copied().unwrap_or(0) < size as u64,
            "aborted transfer must never emit final size, got {ticks:?}"
        );
        Ok(())
    }

    #[test]
    fn offer_list_validation_and_worst_case_frame_budget() -> Result<()> {
        let mut offers = Vec::with_capacity(OFFER_QUEUE_LIMIT);
        for i in 0..OFFER_QUEUE_LIMIT {
            let prefix = format!("{i:02}_");
            let name = format!("{prefix}{}", "a".repeat(120 - prefix.len()));
            assert_eq!(name.len(), 120);
            offers.push(Offer {
                name,
                size: LIMIT,
                hash: blake3::hash(&i.to_be_bytes()).to_hex().to_string(),
            });
        }
        let json = Offer::json_list(&offers)?;
        assert!(
            json.len() <= MAX_OFFER_LIST_JSON,
            "24 worst-case offers serialized to {} bytes (> {MAX_OFFER_LIST_JSON})",
            json.len()
        );
        assert_eq!(Offer::parse_list(&json)?, offers);
        assert_eq!(Offer::json_list(&[])?, "[]");
        assert!(Offer::parse_list("[]")?.is_empty());

        // Reject > 24 offers.
        let mut too_many = offers.clone();
        too_many.push(Offer {
            name: "extra.bin".into(),
            size: 1,
            hash: blake3::hash(b"extra").to_hex().to_string(),
        });
        assert!(Offer::json_list(&too_many).is_err());
        assert!(Offer::parse_list(&serde_json::to_string(&too_many)?).is_err());

        // Reject duplicate (name, size, hash).
        let dup = vec![offers[0].clone(), offers[0].clone()];
        assert!(Offer::json_list(&dup).is_err());
        assert!(Offer::parse_list(&serde_json::to_string(&dup)?).is_err());

        // Allow different names with identical hash/size.
        let mut same_hash = offers[0].clone();
        same_hash.name = "alias.bin".into();
        let shared = vec![offers[0].clone(), same_hash];
        assert_eq!(Offer::parse_list(&Offer::json_list(&shared)?)?, shared);

        // Reject invalid offer inside list.
        let bad = vec![Offer {
            name: "../bad".into(),
            size: 1,
            hash: offers[0].hash.clone(),
        }];
        assert!(Offer::json_list(&bad).is_err());
        assert!(Offer::parse_list(&serde_json::to_string(&bad)?).is_err());
        Ok(())
    }
}
