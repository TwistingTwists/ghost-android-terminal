//! Host-side multi-file offer queue storage under `~/.ghost-link/files/<peer>/`.
//!
//! Layout:
//! - `offers.lock`: short-lived blocking metadata lock (independent of `transfer.lock`)
//! - `offers.json`: JSON array of `Offer`, newest-first (`offers[0]` is newest)
//! - `offers/<hash>`: content-addressed snapshot blob shared across identical digests
//! - `offer.json` + `outgoing`: legacy compatibility view of `offers[0]`
use crate::files::{OFFER_QUEUE_BYTES, OFFER_QUEUE_LIMIT, Offer};
use anyhow::{Result, ensure};
use std::{
    collections::{HashMap, HashSet},
    fs,
    path::{Path, PathBuf},
};

#[derive(Debug, Clone)]
pub struct StagedOffer {
    pub offer: Offer,
    pub temp: PathBuf,
}

#[derive(Debug, PartialEq)]
enum Loaded {
    Empty,
    Legacy(Offer),
    Queue(Vec<Offer>),
}

impl Loaded {
    fn into_vec(self) -> Vec<Offer> {
        match self {
            Self::Empty => Vec::new(),
            Self::Legacy(offer) => vec![offer],
            Self::Queue(offers) => offers,
        }
    }
}

/// Lockless async read for watch streams. Reads `offers.json`, falling back to
/// legacy `offer.json` when `offers.json` does not exist.
pub async fn read_unlocked(root: &Path) -> Result<Vec<Offer>> {
    match tokio::fs::read_to_string(root.join("offers.json")).await {
        Ok(raw) => Offer::parse_list(&raw),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            match tokio::fs::read_to_string(root.join("offer.json")).await {
                Ok(raw) => Ok(vec![Offer::parse(&raw)?]),
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
                Err(err) => Err(err.into()),
            }
        }
        Err(err) => Err(err.into()),
    }
}

/// Read the current offer queue while holding `offers.lock`.
fn load_locked(root: &Path) -> Result<Loaded> {
    match fs::read_to_string(root.join("offers.json")) {
        Ok(raw) => Ok(Loaded::Queue(Offer::parse_list(&raw)?)),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
            match fs::read_to_string(root.join("offer.json")) {
                Ok(raw) => Ok(Loaded::Legacy(Offer::parse(&raw)?)),
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(Loaded::Empty),
                Err(err) => Err(err.into()),
            }
        }
        Err(err) => Err(err.into()),
    }
}

/// The metadata lock and its directory travel together. Drop before streaming.
pub struct Queue<'a> {
    root: &'a Path,
    _lock: fs::File,
}
impl<'a> Queue<'a> {
    pub fn lock(root: &'a Path) -> Result<Self> {
        let lock = std::fs::File::options()
            .write(true)
            .create(true)
            .truncate(false)
            .open(root.join("offers.lock"))?;
        lock.lock()?;
        Ok(Self { root, _lock: lock })
    }

    pub fn list(&self) -> Result<Vec<Offer>> {
        Ok(load_locked(self.root)?.into_vec())
    }
    /// Verify `offer` is currently queued and open its snapshot file while holding `offers.lock`.
    /// Callers should drop `offers.lock` immediately after opening and stream from the open FD.
    pub fn open(&self, offer: &Offer) -> Result<fs::File> {
        let root = self.root;
        offer.check()?;
        let path = match load_locked(root)? {
            Loaded::Queue(offers) => {
                ensure!(offers.contains(offer), "Offer changed");
                root.join("offers").join(&offer.hash)
            }
            Loaded::Legacy(legacy) => {
                ensure!(&legacy == offer, "Offer changed");
                root.join("outgoing")
            }
            Loaded::Empty => anyhow::bail!("Offer changed"),
        };
        Ok(fs::File::open(path)?)
    }
}
fn remove_if_exists(path: &Path) -> Result<()> {
    match fs::remove_file(path) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(err.into()),
    }
}

fn write_atomic(dir: &Path, tmp_name: &str, final_name: &str, bytes: &[u8]) -> Result<()> {
    let tmp = dir.join(tmp_name);
    if let Err(err) = fs::write(&tmp, bytes).and_then(|()| fs::rename(&tmp, dir.join(final_name))) {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }
    Ok(())
}

fn link_atomic(src: &Path, dir: &Path, tmp_name: &str, final_name: &str) -> Result<()> {
    let tmp = dir.join(tmp_name);
    let _ = fs::remove_file(&tmp);
    if let Err(err) = fs::hard_link(src, &tmp).and_then(|()| fs::rename(&tmp, dir.join(final_name)))
    {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }
    Ok(())
}

fn blob_matches(path: &Path, size: u64) -> bool {
    matches!(fs::symlink_metadata(path), Ok(meta) if meta.is_file() && meta.len() == size)
}

fn migrate_legacy_blob(outgoing: &Path, offers_dir: &Path, legacy: &Offer) -> Result<()> {
    let target = offers_dir.join(&legacy.hash);
    if blob_matches(&target, legacy.size) {
        return Ok(());
    }
    let tmp = offers_dir.join(".migrate.tmp");
    let _ = fs::remove_file(&tmp);
    let res = fs::hard_link(outgoing, &tmp)
        .or_else(|_| fs::copy(outgoing, &tmp).map(|_| ()))
        .and_then(|()| fs::rename(&tmp, &target));
    if let Err(err) = res {
        let _ = fs::remove_file(&tmp);
        return Err(err.into());
    }
    Ok(())
}

fn sweep_blobs(offers_dir: &Path, keep: &HashSet<&str>) -> Result<()> {
    let entries = match fs::read_dir(offers_dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(err) => return Err(err.into()),
    };
    for entry in entries {
        let entry = entry?;
        let keep_entry = entry
            .file_name()
            .to_str()
            .is_some_and(|name| keep.contains(name));
        if !keep_entry {
            let path = entry.path();
            if entry.file_type()?.is_dir() {
                fs::remove_dir_all(&path)?;
            } else {
                remove_if_exists(&path)?;
            }
        }
    }
    Ok(())
}

fn commit_manifests_locked(
    root: &Path,
    offers: &[Offer],
    offers_json: &str,
    head_json: &str,
) -> Result<()> {
    let offers_dir = root.join("offers");
    // Publish the queue before updating the legacy single-offer view.
    write_atomic(
        root,
        ".offers.json.tmp",
        "offers.json",
        offers_json.as_bytes(),
    )?;
    link_atomic(
        &offers_dir.join(&offers[0].hash),
        root,
        ".outgoing.tmp",
        "outgoing",
    )?;
    write_atomic(root, ".offer.json.tmp", "offer.json", head_json.as_bytes())?;
    // Both views now reference the new blobs, so crash orphans can be reclaimed.
    let live_hashes: HashSet<&str> = offers.iter().map(|o| o.hash.as_str()).collect();
    sweep_blobs(&offers_dir, &live_hashes)?;
    Ok(())
}

fn clear_files_locked(root: &Path, remove_offers_dir: bool) -> Result<()> {
    // Delete manifests FIRST (offer.json before offers.json so lockless watch
    // readers falling back from offers.json to offer.json never resurrect a stale offer).
    remove_if_exists(&root.join("offer.json"))?;
    remove_if_exists(&root.join("offers.json"))?;
    // Then remove outgoing and blobs.
    remove_if_exists(&root.join("outgoing"))?;
    for tmp in [".offer.json.tmp", ".offers.json.tmp", ".outgoing.tmp"] {
        remove_if_exists(&root.join(tmp))?;
    }
    let offers_dir = root.join("offers");
    if remove_offers_dir {
        match fs::remove_dir_all(&offers_dir) {
            Ok(()) => {}
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
            Err(err) => return Err(err.into()),
        }
    } else {
        sweep_blobs(&offers_dir, &HashSet::new())?;
    }
    Ok(())
}

fn existing_offers(root: &Path) -> Result<(Vec<Offer>, Option<Offer>)> {
    Ok(match load_locked(root)? {
        Loaded::Queue(list) => (list, None),
        Loaded::Legacy(legacy) => {
            if blob_matches(&root.join("outgoing"), legacy.size) {
                (vec![legacy.clone()], Some(legacy))
            } else {
                (Vec::new(), None)
            }
        }
        Loaded::Empty => (Vec::new(), None),
    })
}
fn merge(staged: &[StagedOffer], existing: Vec<Offer>) -> Vec<Offer> {
    let mut merged: Vec<Offer> = Vec::with_capacity(staged.len() + existing.len());
    for item in staged {
        if !merged.contains(&item.offer) {
            merged.push(item.offer.clone());
        }
    }
    for old in existing {
        if !merged.contains(&old) {
            merged.push(old);
        }
    }

    merged
}
fn check_quota(merged: &[Offer]) -> Result<()> {
    ensure!(
        merged.len() <= OFFER_QUEUE_LIMIT,
        "Offer queue full (max {OFFER_QUEUE_LIMIT} files)"
    );
    let mut unique_hashes: HashMap<&str, u64> = HashMap::new();
    for offer in merged {
        unique_hashes
            .entry(offer.hash.as_str())
            .or_insert(offer.size);
    }
    let total_bytes: u64 = unique_hashes
        .values()
        .try_fold(0u64, |acc, &sz| acc.checked_add(sz))
        .ok_or_else(|| anyhow::anyhow!("Offer queue exceeds 1 GiB"))?;
    ensure!(
        total_bytes <= OFFER_QUEUE_BYTES,
        "Offer queue exceeds 1 GiB"
    );

    Ok(())
}
fn publish_blobs(
    root: &Path,
    staged: &[StagedOffer],
    legacy_to_migrate: Option<Offer>,
) -> Result<()> {
    let offers_dir = root.join("offers");
    fs::create_dir_all(&offers_dir)?;

    // Every blob must exist before a manifest can reference it.
    if let Some(legacy) = &legacy_to_migrate {
        migrate_legacy_blob(&root.join("outgoing"), &offers_dir, legacy)?;
    }
    for item in staged {
        let target = offers_dir.join(&item.offer.hash);
        if !blob_matches(&target, item.offer.size) {
            fs::rename(&item.temp, &target)?;
        }
    }

    Ok(())
}

impl Queue<'_> {
    /// Merge a batch of staged offers into the peer's queue while holding `offers.lock`.
    ///
    /// Preserves batch order (`[a, b, c, ...older]`), deduplicates identical `(name, size, hash)`
    /// tuples (refreshing re-offered items to the front without counting them twice against quotas),
    /// migrates any legacy `offer.json` + `outgoing`, enforces all quotas before mutating disk,
    /// and commits atomically.
    pub fn commit(&self, staged: &[StagedOffer]) -> Result<Vec<Offer>> {
        let root = self.root;
        ensure!(!staged.is_empty(), "Missing file");
        for item in staged {
            item.offer.check()?;
        }

        let (existing, legacy) = existing_offers(root)?;
        let merged = merge(staged, existing);
        check_quota(&merged)?;
        let offers_json = Offer::json_list(&merged)?;
        let head_json = merged[0].json()?;

        publish_blobs(root, staged, legacy)?;
        commit_manifests_locked(root, &merged, &offers_json, &head_json)?;
        Ok(merged)
    }

    /// Remove a matching offer from the queue while holding `offers.lock`.
    ///
    /// Returns `Ok(true)` if an offer was removed, or `Ok(false)` if it was already absent
    /// (leaving all other queued offers untouched).
    pub fn remove(&self, offer: &Offer) -> Result<bool> {
        let root = self.root;
        offer.check()?;
        match load_locked(root)? {
            Loaded::Empty => Ok(false),
            Loaded::Legacy(legacy) => {
                if &legacy != offer {
                    return Ok(false);
                }
                clear_files_locked(root, false)?;
                Ok(true)
            }
            Loaded::Queue(mut offers) => {
                let Some(pos) = offers.iter().position(|o| o == offer) else {
                    return Ok(false);
                };
                offers.remove(pos);
                if offers.is_empty() {
                    clear_files_locked(root, false)?;
                } else {
                    let offers_json = Offer::json_list(&offers)?;
                    let head_json = offers[0].json()?;
                    commit_manifests_locked(root, &offers, &offers_json, &head_json)?;
                }
                Ok(true)
            }
        }
    }
}
/// Clear all queued offers and blobs for a peer (used on revocation).
/// Acquires `offers.lock` if `root` exists; does not create `root` if absent.
pub fn clear_all(root: &Path) -> Result<()> {
    if !root.exists() {
        return Ok(());
    }
    let _slot = Queue::lock(root)?;
    clear_files_locked(root, true)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::files;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct TempDir(PathBuf);
    impl TempDir {
        fn new(label: &str) -> Self {
            static NEXT: AtomicU64 = AtomicU64::new(0);
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!(
                "ghost-link-offers-{label}-{}-{id}",
                std::process::id()
            ));
            fs::create_dir_all(&path).unwrap();
            Self(path)
        }
        fn path(&self) -> &Path {
            &self.0
        }
    }
    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    async fn stage(root: &Path, name: &str, bytes: &[u8]) -> Result<StagedOffer> {
        let temp = root.join(format!(".stage-{}", crate::nonce()?));
        fs::write(&temp, bytes)?;
        let offer = Offer::inspect(&temp, name.into()).await?;
        Ok(StagedOffer { offer, temp })
    }

    #[tokio::test]
    async fn batch_order_dedup_refresh_and_shared_hash_refcount() -> Result<()> {
        let tmp = TempDir::new("batch");
        let root = tmp.path();

        // Batch [a, b, a_dup] preserves batch order [a, b] and deduplicates within batch.
        let a = stage(root, "a.txt", b"alpha").await?;
        let b = stage(root, "b.txt", b"beta").await?;
        let a_dup = stage(root, "a.txt", b"alpha").await?;
        let queue = Queue::lock(root)?;
        let q = queue.commit(&[a.clone(), b.clone(), a_dup])?;
        assert_eq!(q, vec![a.offer.clone(), b.offer.clone()]);
        assert_eq!(
            Offer::parse(&fs::read_to_string(root.join("offer.json"))?)?,
            a.offer
        );
        assert_eq!(fs::read(root.join("outgoing"))?, b"alpha");

        // Second invocation [c, alias_of_b] prepends above older; alias_of_b shares b's blob.
        let c = stage(root, "c.txt", b"gamma").await?;
        let b_alias = stage(root, "b_copy.txt", b"beta").await?;
        assert_eq!(b_alias.offer.hash, b.offer.hash);
        let q = queue.commit(&[c.clone(), b_alias.clone()])?;
        assert_eq!(
            q,
            vec![
                c.offer.clone(),
                b_alias.offer.clone(),
                a.offer.clone(),
                b.offer.clone()
            ]
        );
        assert_eq!(
            Offer::parse(&fs::read_to_string(root.join("offer.json"))?)?,
            c.offer
        );
        assert_eq!(fs::read(root.join("outgoing"))?, b"gamma");

        // Crash orphan inside offers/ gets swept on next commit.
        let orphan = root.join("offers/orphan_blob");
        fs::write(&orphan, b"junk")?;

        // Re-offering b refreshes it to index 0 without duplicating.
        let b_refresh = stage(root, "b.txt", b"beta").await?;
        let q = queue.commit(&[b_refresh])?;
        assert_eq!(
            q,
            vec![
                b.offer.clone(),
                c.offer.clone(),
                b_alias.offer.clone(),
                a.offer.clone()
            ]
        );
        assert!(!orphan.exists(), "orphan blob must be swept");
        assert_eq!(
            Offer::parse(&fs::read_to_string(root.join("offer.json"))?)?,
            b.offer
        );
        assert_eq!(fs::read(root.join("outgoing"))?, b"beta");

        // Removing b keeps shared blob because b_alias still references b.offer.hash.
        assert!(queue.remove(&b.offer)?);
        assert!(root.join("offers").join(&b.offer.hash).exists());
        assert_eq!(
            Offer::parse(&fs::read_to_string(root.join("offer.json"))?)?,
            c.offer
        );
        assert_eq!(fs::read(root.join("outgoing"))?, b"gamma");

        // Removing b_alias now drops the shared blob.
        assert!(queue.remove(&b_alias.offer)?);
        assert!(!root.join("offers").join(&b.offer.hash).exists());

        // Removing remaining offers empties manifests, outgoing, and blobs cleanly.
        assert!(queue.remove(&c.offer)?);
        assert!(queue.remove(&a.offer)?);
        assert!(!root.join("offers.json").exists());
        assert!(!root.join("offer.json").exists());
        assert!(!root.join("outgoing").exists());
        assert_eq!(fs::read_dir(root.join("offers"))?.count(), 0);
        assert!(read_unlocked(root).await?.is_empty());
        Ok(())
    }

    #[tokio::test]
    async fn legacy_migration_preserves_inflight_offer() -> Result<()> {
        let tmp = TempDir::new("legacy");
        let root = tmp.path();
        fs::write(root.join("outgoing"), b"legacy-payload")?;
        let legacy = Offer::inspect(&root.join("outgoing"), "old.txt".into()).await?;
        fs::write(root.join("offer.json"), legacy.json()?)?;

        assert_eq!(read_unlocked(root).await?, vec![legacy.clone()]);

        let new_item = stage(root, "new.txt", b"fresh-payload").await?;
        let queue = Queue::lock(root)?;
        let q = queue.commit(std::slice::from_ref(&new_item))?;
        assert_eq!(q, vec![new_item.offer.clone(), legacy.clone()]);
        assert_eq!(
            fs::read(root.join("offers").join(&legacy.hash))?,
            b"legacy-payload"
        );
        assert_eq!(
            fs::read(root.join("offers").join(&new_item.offer.hash))?,
            b"fresh-payload"
        );
        assert_eq!(fs::read(root.join("outgoing"))?, b"fresh-payload");
        assert_eq!(
            Offer::parse(&fs::read_to_string(root.join("offer.json"))?)?,
            new_item.offer
        );
        Ok(())
    }

    #[tokio::test]
    async fn quota_enforces_count_and_unique_bytes_while_allowing_refresh() -> Result<()> {
        let tmp = TempDir::new("quota");
        let root = tmp.path();
        let queue = Queue::lock(root)?;

        // Fill queue to exact OFFER_QUEUE_LIMIT (24).
        let mut batch = Vec::new();
        for i in 0..OFFER_QUEUE_LIMIT {
            batch.push(stage(root, &format!("f{i:02}.bin"), &i.to_be_bytes()).await?);
        }
        let q = queue.commit(&batch)?;
        assert_eq!(q.len(), OFFER_QUEUE_LIMIT);

        // Adding a 25th distinct offer fails without touching existing queue.
        let extra = stage(root, "f24.bin", b"overflow").await?;
        assert!(queue.commit(&[extra]).is_err());
        assert_eq!(queue.list()?.len(), OFFER_QUEUE_LIMIT);

        // Re-offering an already-queued offer at cap succeeds and moves it to index 0!
        let refresh = stage(
            root,
            &format!("f{:02}.bin", OFFER_QUEUE_LIMIT - 1),
            &(OFFER_QUEUE_LIMIT - 1).to_be_bytes(),
        )
        .await?;
        let q = queue.commit(std::slice::from_ref(&refresh))?;
        assert_eq!(q.len(), OFFER_QUEUE_LIMIT);
        assert_eq!(q[0], refresh.offer);

        // Byte quota: 4 unique 256 MiB entries (= 1 GiB) allowed, 5th rejected,
        // while a 5th entry sharing an existing hash (0 additional unique bytes) is allowed!
        let bytes_tmp = TempDir::new("bytes");
        let broot = bytes_tmp.path();
        fs::create_dir_all(broot.join("offers"))?;
        let mut four = Vec::new();
        for i in 0u8..4 {
            let hash = blake3::hash(&[i]).to_hex().to_string();
            let blob = broot.join("offers").join(&hash);
            fs::File::create(&blob)?.set_len(files::LIMIT)?;
            four.push(Offer {
                name: format!("big{i}.bin"),
                size: files::LIMIT,
                hash,
            });
        }
        fs::write(broot.join("offers.json"), Offer::json_list(&four)?)?;

        // 1 extra unique byte exceeds 1 GiB.
        let one_more = stage(broot, "tiny.bin", b"x").await?;
        let err = Queue::lock(broot)?.commit(&[one_more]).unwrap_err();
        assert!(err.to_string().contains("1 GiB"));

        // Alias with same hash as big0.bin adds 0 unique bytes -> allowed!
        let alias = StagedOffer {
            offer: Offer {
                name: "big0_alias.bin".into(),
                size: files::LIMIT,
                hash: four[0].hash.clone(),
            },
            temp: broot.join(".unused"),
        };
        let q = Queue::lock(broot)?.commit(std::slice::from_ref(&alias))?;
        assert_eq!(q.len(), 5);
        assert_eq!(q[0], alias.offer);
        Ok(())
    }
}
