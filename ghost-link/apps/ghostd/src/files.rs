use super::State;
use anyhow::{Context, Result, ensure};
use ghost_link::{
    DETACH, OK, PING, PONG, Reader, Writer,
    files::{self, Action, Offer},
    offers, read, write,
};
use std::{
    collections::HashMap,
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
};
use tokio::{
    fs,
    io::AsyncReadExt,
    sync::{oneshot, watch},
    time::{Duration, timeout},
};

const INBOX_FILES: usize = 128;
const INBOX_BYTES: u64 = 4 * files::LIMIT;
const NAME_LIMIT: usize = 120;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct FileStamp {
    dev: u64,
    ino: u64,
    size: u64,
    mtime_sec: i64,
    mtime_nsec: i64,
    ctime_sec: i64,
    ctime_nsec: i64,
}

impl FileStamp {
    fn from_metadata(meta: &std::fs::Metadata) -> Self {
        Self {
            dev: meta.dev(),
            ino: meta.ino(),
            size: meta.len(),
            mtime_sec: meta.mtime(),
            mtime_nsec: meta.mtime_nsec(),
            ctime_sec: meta.ctime(),
            ctime_nsec: meta.ctime_nsec(),
        }
    }

    fn key(self) -> (u64, u64) {
        (self.dev, self.ino)
    }
}

#[derive(Debug, Clone, Copy)]
struct CacheEntry {
    stamp: FileStamp,
    hash: blake3::Hash,
    seq: u64,
}

/// Per-peer stat-validated BLAKE3 hash cache for inbox files, bounded to `INBOX_FILES`.
#[derive(Default)]
pub(crate) struct HashCache {
    entries: HashMap<(u64, u64), CacheEntry>,
    seq: u64,
    #[cfg(test)]
    hashes_computed: usize,
    #[cfg(test)]
    reuse_fast_path: usize,
}

impl HashCache {
    fn get(&mut self, stamp: FileStamp) -> Option<blake3::Hash> {
        let key = stamp.key();
        if let Some(entry) = self.entries.get_mut(&key) {
            if entry.stamp == stamp {
                self.seq = self.seq.wrapping_add(1);
                entry.seq = self.seq;
                return Some(entry.hash);
            }
            self.entries.remove(&key);
        }
        None
    }

    fn insert(&mut self, stamp: FileStamp, hash: blake3::Hash) {
        let key = stamp.key();
        if !self.entries.contains_key(&key)
            && self.entries.len() >= INBOX_FILES
            && let Some((&oldest_key, _)) = self.entries.iter().min_by_key(|(_, e)| e.seq)
        {
            self.entries.remove(&oldest_key);
        }
        self.seq = self.seq.wrapping_add(1);
        self.entries.insert(
            key,
            CacheEntry {
                stamp,
                hash,
                seq: self.seq,
            },
        );
    }

    fn record_hash(&mut self, stamp: FileStamp, hash: blake3::Hash, stable: bool) {
        #[cfg(test)]
        {
            self.hashes_computed += 1;
        }
        if stable {
            self.insert(stamp, hash);
        }
    }

    #[cfg(test)]
    fn record_reuse(&mut self) {
        self.reuse_fast_path += 1;
    }

    #[cfg(test)]
    fn stats(&self) -> (usize, usize, usize) {
        (
            self.entries.len(),
            self.hashes_computed,
            self.reuse_fast_path,
        )
    }

    fn clear(&mut self) {
        self.entries.clear();
    }
}

// "report.pdf" -> "report (1).pdf"; long stems shrink to keep the extension
// and stay inside the protocol's filename bound.
fn candidate_name(name: &str, index: usize) -> String {
    if index == 0 {
        return name.to_owned();
    }
    let suffix = format!(" ({index})");
    let budget = NAME_LIMIT - suffix.len();
    // Offers are ASCII. Treat a suffix that leaves no room for a stem as part of the name.
    let (stem, extension) = name
        .rfind('.')
        .filter(|&i| name.len() - i < budget)
        .map_or((name, ""), |i| name.split_at(i));
    let stem = &stem[..stem.len().min(budget - extension.len())];
    format!("{stem}{suffix}{extension}")
}

async fn same_file(
    state: &State,
    peer: &str,
    path: &Path,
    offer: &Offer,
) -> Result<Option<FileStamp>> {
    let meta = match fs::symlink_metadata(path).await {
        Ok(meta) => meta,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error.into()),
    };
    if !meta.is_file() || meta.len() != offer.size {
        return Ok(None);
    }
    let lstat_stamp = FileStamp::from_metadata(&meta);
    if let Some(cached) = {
        let mut s = state.lock().unwrap();
        s.inbox_hashes
            .get_mut(peer)
            .and_then(|c| c.get(lstat_stamp))
    } {
        return Ok((cached.to_hex().as_str() == offer.hash).then_some(lstat_stamp));
    }
    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path);
    let file = match file {
        Ok(file) => file,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error.into()),
    };
    let mut file = fs::File::from_std(file);
    let pre_meta = file.metadata().await?;
    if !pre_meta.is_file() || pre_meta.len() != offer.size {
        return Ok(None);
    }
    let pre_stamp = FileStamp::from_metadata(&pre_meta);
    let mut digest = blake3::Hasher::new();
    let mut buf = vec![0; 65536];
    loop {
        let n = file.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        digest.update(&buf[..n]);
    }
    let hash = digest.finalize();
    let post_meta = file.metadata().await?;
    let post_stamp = FileStamp::from_metadata(&post_meta);
    let stable = post_meta.is_file() && post_stamp == pre_stamp;
    state
        .lock()
        .unwrap()
        .inbox_hashes
        .entry(peer.to_owned())
        .or_default()
        .record_hash(post_stamp, hash, stable);
    Ok((stable && hash.to_hex().as_str() == offer.hash).then_some(post_stamp))
}

async fn check_quota(inbox: &Path, size: u64, exclude: &[&Path]) -> Result<()> {
    let mut entries = fs::read_dir(inbox).await?;
    let mut remaining = INBOX_BYTES;
    let mut count = 0usize;
    while let Some(entry) = entries.next_entry().await? {
        let path = entry.path();
        if exclude.contains(&path.as_path()) {
            continue;
        }
        let meta = match fs::symlink_metadata(&path).await {
            Ok(meta) => meta,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.into()),
        };
        remaining = remaining.saturating_sub(meta.len());
        count += 1;
    }
    ensure!(count < INBOX_FILES && size <= remaining, "Inbox full");
    Ok(())
}

enum Target {
    Reuse(PathBuf, FileStamp),
    New(PathBuf),
}

async fn resolve(state: &State, peer: &str, inbox: &Path, offer: &Offer) -> Result<Target> {
    // Look past holes left by files moved out of the inbox before allocating another copy.
    let mut entries = fs::read_dir(inbox).await?;
    let mut names = std::collections::HashSet::new();
    while let Some(entry) = entries.next_entry().await? {
        names.insert(entry.file_name());
        ensure!(names.len() <= INBOX_FILES + 1, "Inbox full");
    }
    if names.is_empty()
        && let Some(cache) = state.lock().unwrap().inbox_hashes.get_mut(peer)
    {
        cache.clear();
    }
    let mut free = None;
    for index in 0..=INBOX_FILES {
        let name = candidate_name(&offer.name, index);
        let path = inbox.join(&name);
        if !names.contains(std::ffi::OsStr::new(&name)) {
            // Before reserving a name, also check for case-insensitive filesystem aliases.
            if free.is_some() {
                continue;
            }
            match fs::symlink_metadata(&path).await {
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                    free = Some(path);
                    continue;
                }
                Err(error) => return Err(error.into()),
                Ok(_) => {}
            }
        }
        if let Some(verified) = same_file(state, peer, &path, offer).await? {
            return Ok(Target::Reuse(path, verified));
        }
    }
    Ok(Target::New(free.context("Inbox full")?))
}

async fn remove_part(part: &Path) -> Result<()> {
    match fs::remove_file(part).await {
        Ok(()) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(error.into()),
    }
}

async fn publish(
    state: &State,
    peer: &str,
    part: &Path,
    inbox: &Path,
    offer: &Offer,
    mut dest: PathBuf,
) -> Result<()> {
    let part_id = fs::symlink_metadata(part)
        .await
        .ok()
        .filter(|m| m.is_file())
        .map(|m| (m.dev(), m.ino()));
    loop {
        check_quota(inbox, offer.size, &[part]).await?;
        match fs::hard_link(part, &dest).await {
            Ok(()) => {
                remove_part(part).await?;
                // Stat after unlinking `part` so cached `ctime` reflects the final link count.
                if let (Some(expected_id), Ok(hash), Ok(meta)) = (
                    part_id,
                    blake3::Hash::from_hex(&offer.hash),
                    fs::symlink_metadata(&dest).await,
                ) && meta.is_file()
                    && meta.len() == offer.size
                    && (meta.dev(), meta.ino()) == expected_id
                {
                    let mut s = state.lock().unwrap();
                    s.inbox_hashes
                        .entry(peer.to_owned())
                        .or_default()
                        .insert(FileStamp::from_metadata(&meta), hash);
                }
                return Ok(());
            }
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {
                match resolve(state, peer, inbox, offer).await? {
                    Target::Reuse(_, _) => return remove_part(part).await,
                    Target::New(next) => dest = next,
                }
            }
            Err(error) => return Err(error.into()),
        }
    }
}

pub async fn handle(
    state: &State,
    peer: &str,
    action: Action,
    r: &mut Reader,
    w: &mut Writer,
) -> Result<()> {
    let (root, mut revoked) = {
        let s = state.lock().unwrap();
        let guard = s
            .trusted
            .get(peer)
            .context("Device not authorized")?
            .subscribe();
        (s.home.join("files").join(peer), guard)
    };

    let transfer = async {
        fs::create_dir_all(&root).await?;
        let mut silent: Writer = Box::new(tokio::io::sink());
        match action {
            Action::List => {
                let text = {
                    let _offer_slot = files::offer_lock(&root)?;
                    match offers::load_locked(&root)?.into_vec().into_iter().next() {
                        Some(offer) => offer.json()?,
                        None => String::new(),
                    }
                };
                write(w, OK, text.as_bytes()).await?;
            }
            Action::ListAll => {
                let text = {
                    let _offer_slot = files::offer_lock(&root)?;
                    Offer::json_list(&offers::load_locked(&root)?.into_vec())?
                };
                write(w, OK, text.as_bytes()).await?;
            }
            Action::Get(offer) => {
                let _slot = files::lock(&root)?;
                let file = {
                    let _offer_slot = files::offer_lock(&root)?;
                    offers::open_offer_locked(&root, &offer)?
                };
                let file = fs::File::from_std(file);
                files::send_file(file, &offer, r, w, &mut silent, || {
                    state
                        .lock()
                        .unwrap()
                        .sessions
                        .values()
                        .any(|s| s.recently_interactive(peer))
                })
                .await?;
                write(w, OK, b"saved").await?;
            }
            Action::Put(offer) => {
                let inbox = root.join("inbox");
                fs::create_dir_all(&inbox).await?;
                let _slot = files::lock(&root)?;
                offer.check()?;
                let part = inbox.join(format!(".{}.part", offer.hash));
                match resolve(state, peer, &inbox, &offer).await? {
                    Target::Reuse(dest, verified) => {
                        check_quota(&inbox, offer.size, &[part.as_path(), dest.as_path()]).await?;
                        remove_part(&part).await?;
                        let unchanged =
                            fs::symlink_metadata(&dest).await.ok().is_some_and(|meta| {
                                meta.is_file() && FileStamp::from_metadata(&meta) == verified
                            });
                        if unchanged {
                            #[cfg(test)]
                            {
                                state
                                    .lock()
                                    .unwrap()
                                    .inbox_hashes
                                    .entry(peer.to_owned())
                                    .or_default()
                                    .record_reuse();
                            }
                            files::confirm_existing(&offer, r, w, &mut silent).await?;
                        } else {
                            files::receive(&part, &dest, &offer, r, w, &mut silent).await?;
                        }
                    }
                    Target::New(dest) => {
                        check_quota(&inbox, offer.size, &[part.as_path(), dest.as_path()]).await?;
                        files::receive_partial(&part, &offer, r, w, &mut silent).await?;
                        publish(state, peer, &part, &inbox, &offer, dest).await?;
                        write(w, OK, offer.hash.as_bytes()).await?;
                    }
                }
            }
            Action::Decline(offer) => {
                let removed = {
                    let _offer_slot = files::offer_lock(&root)?;
                    offers::remove_offer_locked(&root, &offer)?
                };
                if removed {
                    state.lock().unwrap().notify_offer(peer);
                }
                write(w, OK, b"declined").await?;
            }
            Action::Cancel(offer) => {
                let inbox = root.join("inbox");
                fs::create_dir_all(&inbox).await?;
                let _slot = files::lock(&root)?;
                offer.check()?;
                let part = inbox.join(format!(".{}.part", offer.hash));
                if fs::try_exists(&part).await? {
                    fs::remove_file(part).await?;
                }
                write(w, OK, b"cancelled").await?;
            }
        }
        Ok(())
    };
    tokio::select! {
        biased;
        _ = revoked.changed() => anyhow::bail!("Device access revoked"),
        result = timeout(Duration::from_secs(600), transfer) => result?,
    }
}

struct WatcherGuard {
    state: State,
    peer: String,
    id: u64,
}

impl Drop for WatcherGuard {
    fn drop(&mut self) {
        if let Ok(mut s) = self.state.lock()
            && s.offer_watchers
                .get(&self.peer)
                .is_some_and(|(stored_id, _)| *stored_id == self.id)
        {
            s.offer_watchers.remove(&self.peer);
        }
    }
}

async fn read_watch_payload(root: &Path, all: bool) -> Result<String> {
    let list = offers::read_unlocked(root).await?;
    if all {
        Offer::json_list(&list)
    } else {
        match list.first() {
            Some(offer) => offer.json(),
            None => Ok(String::new()),
        }
    }
}

pub async fn watch(
    state: &State,
    peer: &str,
    all: bool,
    r: &mut Reader,
    w: &mut Writer,
) -> Result<()> {
    let (root, mut revoked, mut signal, mut superseded, _guard) = {
        let mut s = state.lock().unwrap();
        let revoked = s
            .trusted
            .get(peer)
            .context("Device not authorized")?
            .subscribe();
        let mut signal = s
            .offer_signals
            .entry(peer.to_owned())
            .or_insert_with(|| watch::channel(0).0)
            .subscribe();
        signal.borrow_and_update();
        s.next_watcher_id = s.next_watcher_id.wrapping_add(1);
        let watcher_id = s.next_watcher_id;
        let (cancel_tx, cancel_rx) = oneshot::channel();
        if let Some((_, old_tx)) = s
            .offer_watchers
            .insert(peer.to_owned(), (watcher_id, cancel_tx))
        {
            let _ = old_tx.send(());
        }
        let root = s.home.join("files").join(peer);
        let guard = WatcherGuard {
            state: state.clone(),
            peer: peer.to_owned(),
            id: watcher_id,
        };
        (root, revoked, signal, cancel_rx, guard)
    };

    let mut last_sent = read_watch_payload(&root, all).await?;
    write(w, OK, last_sent.as_bytes()).await?;

    loop {
        // ghost_link::read is not cancel-safe: pin across signal wakeups so partial headers are preserved.
        let incoming = read(r);
        tokio::pin!(incoming);
        loop {
            tokio::select! {
                biased;
                _ = revoked.changed() => anyhow::bail!("Device access revoked"),
                res = &mut superseded => {
                    match res {
                        Ok(()) => return Ok(()),
                        Err(_) => {
                            if revoked.has_changed().is_err() {
                                anyhow::bail!("Device access revoked");
                            }
                            let _ = revoked.changed().await;
                            anyhow::bail!("Device access revoked");
                        }
                    }
                }
                changed = signal.changed() => {
                    if changed.is_err() {
                        anyhow::bail!("Device access revoked");
                    }
                    let next = read_watch_payload(&root, all).await?;
                    if next != last_sent {
                        write(w, OK, next.as_bytes()).await?;
                        last_sent = next;
                    }
                }
                frame = &mut incoming => {
                    match frame {
                        Ok((PING, _)) => {
                            write(w, PONG, &[]).await?;
                        }
                        Ok((DETACH, _)) => return Ok(()),
                        Err(e)
                            if e.downcast_ref::<std::io::Error>()
                                .is_some_and(|io| io.kind() == std::io::ErrorKind::UnexpectedEof) =>
                        {
                            return Ok(());
                        }
                        Ok(_) => anyhow::bail!("Invalid watch frame"),
                        Err(e) => return Err(e),
                    }
                    break;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Access;
    use ghost_link::{DATA, read};
    use std::{
        collections::HashMap,
        sync::{Arc, Mutex},
    };
    use tokio::{
        io::{duplex, split},
        sync::watch,
    };

    fn test_state(root: &Path) -> State {
        let dir = root.join("devices");
        std::fs::create_dir_all(&dir).unwrap();
        Arc::new(Mutex::new(Access {
            home: root.to_path_buf(),
            dir,
            next_grant_id: 0,
            invite: None,
            invite_seq: 0,
            rendezvous: None,
            pending: None,
            previews: Default::default(),
            sessions: HashMap::new(),
            inbox_hashes: HashMap::new(),
            offer_signals: HashMap::new(),
            offer_watchers: HashMap::new(),
            next_watcher_id: 0,
            trusted: HashMap::from([("phone".into(), watch::channel(true).0)]),
        }))
    }

    fn inbox_path(root: &Path) -> PathBuf {
        root.join("files").join("phone").join("inbox")
    }

    async fn put(state: &State, source: &Path, offer: &Offer) -> Result<u64> {
        let (a, b) = duplex(65536);
        let (ar, aw) = split(a);
        let (br, bw) = split(b);
        let mut ar: Reader = Box::new(ar);
        let mut aw: Writer = Box::new(aw);
        let mut br: Reader = Box::new(br);
        let mut bw: Writer = Box::new(bw);
        let mut progress: Writer = Box::new(tokio::io::sink());
        let client = files::send(source, offer, &mut ar, &mut aw, &mut progress, || false);
        let server = handle(state, "phone", Action::Put(offer.clone()), &mut br, &mut bw);
        let (sent, ()) = tokio::try_join!(client, server)?;
        Ok(sent)
    }

    async fn put_racing(
        state: &State,
        offer: &Offer,
        bytes: &[u8],
        race_path: &Path,
        race_bytes: &[u8],
    ) -> Result<()> {
        let (a, b) = duplex(65536);
        let (ar, aw) = split(a);
        let (br, bw) = split(b);
        let mut ar: Reader = Box::new(ar);
        let mut aw: Writer = Box::new(aw);
        let mut br: Reader = Box::new(br);
        let mut bw: Writer = Box::new(bw);
        let client = async {
            let (kind, _) = read(&mut ar).await?;
            assert_eq!(kind, OK);
            fs::write(race_path, race_bytes).await?;
            for chunk in bytes.chunks(65536) {
                write(&mut aw, DATA, chunk).await?;
            }
            write(&mut aw, OK, offer.hash.as_bytes()).await?;
            let (kind, receipt) = read(&mut ar).await?;
            assert_eq!((kind, receipt), (OK, offer.hash.as_bytes().to_vec()));
            Ok::<_, anyhow::Error>(())
        };
        let server = handle(state, "phone", Action::Put(offer.clone()), &mut br, &mut bw);
        tokio::try_join!(client, server)?;
        Ok(())
    }

    async fn names(inbox: &Path) -> Result<Vec<String>> {
        let mut entries = fs::read_dir(inbox).await?;
        let mut names = Vec::new();
        while let Some(entry) = entries.next_entry().await? {
            names.push(entry.file_name().to_string_lossy().into_owned());
        }
        names.sort();
        Ok(names)
    }

    async fn exchange(root: &std::path::Path, offer: &Offer) -> Result<u64> {
        let (a, b) = duplex(8192);
        let (ar, aw) = split(a);
        let (br, bw) = split(b);
        let mut ar: Reader = Box::new(ar);
        let mut aw: Writer = Box::new(aw);
        let mut br: Reader = Box::new(br);
        let mut bw: Writer = Box::new(bw);
        let mut ap: Writer = Box::new(tokio::io::sink());
        let mut bp: Writer = Box::new(tokio::io::sink());
        let src = root.join("source");
        let part = root.join("part");
        let dest = root.join("dest");
        let (start, ()) = tokio::try_join!(
            files::send(&src, offer, &mut ar, &mut aw, &mut ap, || false),
            files::receive(&part, &dest, offer, &mut br, &mut bw, &mut bp)
        )?;
        Ok(start)
    }

    #[tokio::test]
    async fn decline_only_removes_matching_outgoing_offer() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let state = test_state(tmp.path());
        let dir = tmp.path().join("files/phone");
        fs::create_dir_all(dir.join("inbox")).await?;
        let file = dir.join("outgoing");
        fs::write(&file, b"data").await?;
        let offer = Offer::inspect(&file, "log.txt".into()).await?;
        let partial = dir.join(format!("inbox/.{}.part", offer.hash));
        fs::write(&partial, b"d").await?;
        fs::write(dir.join("offer.json"), offer.json()?).await?;
        let mut r: Reader = Box::new(tokio::io::empty());
        let mut w: Writer = Box::new(tokio::io::sink());
        let mut stale = offer.clone();
        stale.name = "previous".into();
        // Declining a non-matching offer is idempotent and must NEVER remove the queued offer.
        handle(&state, "phone", Action::Decline(stale), &mut r, &mut w).await?;
        assert!(file.exists() && dir.join("offer.json").exists());
        for _ in 0..2 {
            handle(
                &state,
                "phone",
                Action::Decline(offer.clone()),
                &mut r,
                &mut w,
            )
            .await?;
        }
        assert!(!file.exists() && !dir.join("offer.json").exists());
        assert!(partial.exists());
        Ok(())
    }

    #[tokio::test]
    async fn resume_and_repeat_after_lost_receipt() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path();
        let bytes: Vec<u8> = (0..1048576).map(|x| (x % 251) as u8).collect();
        fs::write(root.join("source"), &bytes).await?;
        let offer = Offer::inspect(&root.join("source"), "log.txt".into()).await?;
        fs::write(root.join("part"), &bytes[..400001]).await?;
        assert_eq!(exchange(root, &offer).await?, 400001);
        assert_eq!(exchange(root, &offer).await?, offer.size);
        assert_eq!(fs::read(root.join("dest")).await?, bytes);
        assert!(!root.join("part").exists());
        Ok(())
    }

    #[tokio::test]
    async fn rejects_corruption_traversal_and_overwrite() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path();
        fs::write(root.join("source"), b"abc").await?;
        assert!(
            Offer::inspect(&root.join("source"), "../log".into())
                .await
                .is_err()
        );
        let offer = Offer::inspect(&root.join("source"), "log".into()).await?;
        fs::write(root.join("part"), b"x").await?;
        assert!(exchange(root, &offer).await.is_err());
        assert!(!root.join("dest").exists());
        fs::write(root.join("dest"), b"xyz").await?;
        assert!(exchange(root, &offer).await.is_err());
        assert_eq!(fs::read(root.join("dest")).await?, b"xyz");
        Ok(())
    }

    #[tokio::test]
    async fn same_name_collisions_keep_extension_and_reuse_verified_hash() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");

        fs::write(&source, b"abc").await?;
        let first = Offer::inspect(&source, "note.txt".into()).await?;
        assert_eq!(put(&state, &source, &first).await?, 0);
        assert_eq!(put(&state, &source, &first).await?, first.size);
        assert_eq!(names(&inbox).await?, ["note.txt"]);
        assert_eq!(fs::read(inbox.join("note.txt")).await?, b"abc");

        fs::write(&source, b"xyz").await?;
        let second = Offer::inspect(&source, "note.txt".into()).await?;
        assert_eq!(second.size, first.size);
        assert_ne!(second.hash, first.hash);
        assert_eq!(put(&state, &source, &second).await?, 0);
        assert_eq!(names(&inbox).await?, ["note (1).txt", "note.txt"]);
        assert_eq!(fs::read(inbox.join("note.txt")).await?, b"abc");
        assert_eq!(fs::read(inbox.join("note (1).txt")).await?, b"xyz");

        // Retry the second content without duplicating it.
        assert_eq!(put(&state, &source, &second).await?, second.size);
        assert_eq!(names(&inbox).await?.len(), 2);

        fs::write(&source, b"123").await?;
        let third = Offer::inspect(&source, "note.txt".into()).await?;
        assert_eq!(put(&state, &source, &third).await?, 0);
        assert_eq!(
            names(&inbox).await?,
            ["note (1).txt", "note (2).txt", "note.txt"]
        );
        assert_eq!(fs::read(inbox.join("note (2).txt")).await?, b"123");
        fs::remove_file(inbox.join("note.txt")).await?;
        assert_eq!(put(&state, &source, &third).await?, third.size);
        assert!(!inbox.join("note.txt").exists());
        Ok(())
    }

    #[tokio::test]
    async fn collision_upload_resumes_partial_and_removes_checkpoint() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");
        let bytes: Vec<u8> = (0..300000).map(|x| (x % 251) as u8).collect();
        fs::write(&source, &bytes).await?;
        let offer = Offer::inspect(&source, "report.txt".into()).await?;
        fs::create_dir_all(&inbox).await?;
        fs::write(inbox.join("report.txt"), b"existing").await?;
        let part = inbox.join(format!(".{}.part", offer.hash));
        fs::write(&part, &bytes[..123456]).await?;

        assert_eq!(put(&state, &source, &offer).await?, 123456);
        assert_eq!(names(&inbox).await?, ["report (1).txt", "report.txt"]);
        assert_eq!(fs::read(inbox.join("report.txt")).await?, b"existing");
        assert_eq!(fs::read(inbox.join("report (1).txt")).await?, bytes);
        assert!(!part.exists());
        Ok(())
    }

    #[tokio::test]
    async fn racing_creates_never_overwrite_and_suffix_or_reuse_by_hash() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");

        fs::write(&source, b"fresh").await?;
        let offer = Offer::inspect(&source, "race.txt".into()).await?;
        put_racing(&state, &offer, b"fresh", &inbox.join("race.txt"), b"other").await?;
        assert_eq!(fs::read(inbox.join("race.txt")).await?, b"other");
        assert_eq!(fs::read(inbox.join("race (1).txt")).await?, b"fresh");
        assert_eq!(names(&inbox).await?, ["race (1).txt", "race.txt"]);

        fs::write(&source, b"same").await?;
        let offer = Offer::inspect(&source, "same.txt".into()).await?;
        put_racing(&state, &offer, b"same", &inbox.join("same.txt"), b"same").await?;
        assert_eq!(fs::read(inbox.join("same.txt")).await?, b"same");
        assert!(!inbox.join("same (1).txt").exists());
        Ok(())
    }

    #[tokio::test]
    async fn symlink_collision_is_preserved_and_suffixed() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");
        let outside = root.join("outside.txt");
        fs::create_dir_all(&inbox).await?;
        fs::write(&outside, b"abc").await?;
        std::os::unix::fs::symlink(&outside, inbox.join("note.txt"))?;

        fs::write(&source, b"abc").await?;
        let offer = Offer::inspect(&source, "note.txt".into()).await?;
        assert_eq!(put(&state, &source, &offer).await?, 0);
        assert!(
            fs::symlink_metadata(inbox.join("note.txt"))
                .await?
                .is_symlink()
        );
        assert_eq!(fs::read(&outside).await?, b"abc");
        assert_eq!(fs::read(inbox.join("note (1).txt")).await?, b"abc");
        assert_eq!(put(&state, &source, &offer).await?, offer.size);
        assert_eq!(names(&inbox).await?, ["note (1).txt", "note.txt"]);
        Ok(())
    }

    #[tokio::test]
    async fn collision_quota_entry_and_byte_limits_preserve_existing() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");
        fs::create_dir_all(&inbox).await?;
        for i in 0..INBOX_FILES {
            fs::write(inbox.join(format!("f{i:03}")), b"same").await?;
        }
        fs::write(&source, b"new!").await?;
        let offer = Offer::inspect(&source, "new.txt".into()).await?;
        let error = put(&state, &source, &offer).await.unwrap_err();
        assert!(format!("{error:#}").contains("Inbox full"));
        assert_eq!(names(&inbox).await?.len(), INBOX_FILES);

        // Reusing an existing identical file adds no entry or bytes.
        fs::write(&source, b"same").await?;
        let reuse = Offer::inspect(&source, "f000".into()).await?;
        assert_eq!(put(&state, &source, &reuse).await?, reuse.size);
        assert_eq!(names(&inbox).await?.len(), INBOX_FILES);

        // A colliding different file needs a new entry and is rejected at cap.
        fs::write(&source, b"diff").await?;
        let collision = Offer::inspect(&source, "f000".into()).await?;
        let error = put(&state, &source, &collision).await.unwrap_err();
        assert!(format!("{error:#}").contains("Inbox full"));
        assert_eq!(fs::read(inbox.join("f000")).await?, b"same");
        assert!(!inbox.join("f000 (1)").exists());

        // Byte quota rejects new data but still accepts an identical retry.
        let bytes_root = root.join("bytes");
        fs::create_dir_all(&bytes_root).await?;
        let bytes_state = test_state(&bytes_root);
        let bytes_inbox = inbox_path(&bytes_root);
        fs::create_dir_all(&bytes_inbox).await?;
        for i in 0..3 {
            let file = fs::File::create(bytes_inbox.join(format!("big{i}"))).await?;
            file.set_len(files::LIMIT).await?;
        }
        let almost = fs::File::create(bytes_inbox.join("big3")).await?;
        almost.set_len(files::LIMIT - 1).await?;
        fs::write(bytes_inbox.join("small.txt"), b"x").await?;

        fs::write(&source, b"y").await?;
        let other = Offer::inspect(&source, "other.txt".into()).await?;
        let error = put(&bytes_state, &source, &other).await.unwrap_err();
        assert!(format!("{error:#}").contains("Inbox full"));
        assert!(!bytes_inbox.join("other.txt").exists());

        fs::write(&source, b"x").await?;
        let existing = Offer::inspect(&source, "small.txt".into()).await?;
        assert_eq!(put(&bytes_state, &source, &existing).await?, 1);
        assert_eq!(fs::read(bytes_inbox.join("small.txt")).await?, b"x");
        Ok(())
    }

    #[tokio::test]
    async fn collision_names_keep_extension_within_bounds() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");
        let long = format!("{}.txt", "a".repeat(116));
        assert_eq!(long.len(), NAME_LIMIT);
        fs::write(&source, b"one").await?;
        let huge_extension = candidate_name(&format!("a.{}", "x".repeat(118)), 1);
        assert_eq!(huge_extension.len(), NAME_LIMIT);
        assert!(huge_extension.ends_with(" (1)"));
        let first = Offer::inspect(&source, long.clone()).await?;
        assert_eq!(put(&state, &source, &first).await?, 0);
        fs::write(&source, b"two").await?;
        let second = Offer::inspect(&source, long.clone()).await?;
        assert_eq!(put(&state, &source, &second).await?, 0);
        let saved = names(&inbox).await?;
        assert_eq!(saved.len(), 2);
        let suffixed = saved.iter().find(|name| *name != &long).unwrap();
        assert!(suffixed.len() <= NAME_LIMIT);
        assert!(suffixed.ends_with(".txt"));
        assert!(suffixed.contains(" (1)"));
        Offer {
            name: suffixed.clone(),
            size: second.size,
            hash: second.hash.clone(),
        }
        .check()?;
        assert_eq!(fs::read(inbox.join(suffixed)).await?, b"two");
        assert_eq!(put(&state, &source, &second).await?, second.size);
        assert_eq!(names(&inbox).await?.len(), 2);

        fs::write(&source, b"tar1").await?;
        let tar = Offer::inspect(&source, "archive.tar.gz".into()).await?;
        assert_eq!(put(&state, &source, &tar).await?, 0);
        fs::write(&source, b"tar2").await?;
        let tar2 = Offer::inspect(&source, "archive.tar.gz".into()).await?;
        assert_eq!(put(&state, &source, &tar2).await?, 0);
        assert_eq!(fs::read(inbox.join("archive.tar (1).gz")).await?, b"tar2");

        fs::write(&source, b"read").await?;
        let readme = Offer::inspect(&source, "README".into()).await?;
        assert_eq!(put(&state, &source, &readme).await?, 0);
        fs::write(&source, b"read2").await?;
        let readme2 = Offer::inspect(&source, "README".into()).await?;
        assert_eq!(put(&state, &source, &readme2).await?, 0);
        assert_eq!(fs::read(inbox.join("README (1)")).await?, b"read2");
        Ok(())
    }

    fn cache_stats(state: &State, peer: &str) -> (usize, usize, usize) {
        let s = state.lock().unwrap();
        s.inbox_hashes.get(peer).map_or((0, 0, 0), HashCache::stats)
    }

    #[tokio::test]
    async fn hash_cache_hits_on_publish_and_reuse_without_double_hash() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");

        // Upload 16 distinct colliding same-name, same-size files.
        // Each publish() populates the cache, so resolve() never hashes any of them from disk.
        let mut last_offer = None;
        for i in 0u8..16 {
            let payload = vec![i; 128 * 1024];
            fs::write(&source, &payload).await?;
            let offer = Offer::inspect(&source, "clip.bin".into()).await?;
            assert_eq!(put(&state, &source, &offer).await?, 0);
            last_offer = Some(offer);
        }
        let (entries, hashes, fast_reuses) = cache_stats(&state, "phone");
        assert_eq!(entries, 16);
        assert_eq!(
            hashes, 0,
            "publish() should populate cache without re-hashing"
        );
        assert_eq!(fast_reuses, 0);

        // Retrying the last upload hits the cache in resolve() AND takes Target::Reuse fast path
        // (zero bytes read from disk on the server side).
        let offer = last_offer.unwrap();
        assert_eq!(put(&state, &source, &offer).await?, offer.size);
        let (entries, hashes, fast_reuses) = cache_stats(&state, "phone");
        assert_eq!(entries, 16);
        assert_eq!(hashes, 0, "retry should not hash from disk");
        assert_eq!(
            fast_reuses, 1,
            "Target::Reuse should use confirm_existing fast path"
        );
        assert_eq!(names(&inbox).await?.len(), 16);
        Ok(())
    }

    #[tokio::test]
    async fn hash_cache_invalidates_on_mutation_replacement_symlink_and_revoke() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let inbox = inbox_path(&root);
        let source = root.join("source");
        fs::create_dir_all(&inbox).await?;

        // Pre-existing file not uploaded via publish(): cold miss hashes once and caches.
        let initial = inbox.join("data.bin");
        fs::write(&initial, b"aaaa").await?;
        fs::write(&source, b"bbbb").await?;
        let offer_b = Offer::inspect(&source, "data.bin".into()).await?;
        assert_eq!(put(&state, &source, &offer_b).await?, 0);
        assert_eq!(cache_stats(&state, "phone").1, 1);

        // Next colliding upload hits cache for both data.bin and data (1).bin -> 0 new hashes.
        fs::write(&source, b"cccc").await?;
        let offer_c = Offer::inspect(&source, "data.bin".into()).await?;
        assert_eq!(put(&state, &source, &offer_c).await?, 0);
        assert_eq!(cache_stats(&state, "phone").1, 1);

        // External in-place mutation of data.bin with same size (changes mtime/ctime).
        let previous = fs::metadata(&initial).await?.modified()?;
        fs::write(&initial, b"dddd").await?;
        // Force a distinct stamp even on filesystems with coarse timestamp resolution.
        std::fs::File::options()
            .write(true)
            .open(&initial)?
            .set_modified(previous + Duration::from_secs(10))?;
        fs::write(&source, b"dddd").await?;
        let offer_d = Offer::inspect(&source, "data.bin".into()).await?;
        assert_eq!(put(&state, &source, &offer_d).await?, offer_d.size);
        assert_eq!(
            cache_stats(&state, "phone").1,
            2,
            "in-place mutation must invalidate cached stamp and re-hash"
        );
        assert_eq!(names(&inbox).await?.len(), 3);

        // External atomic replacement (different inode, same size).
        let replacement = root.join("replacement");
        fs::write(&replacement, b"eeee").await?;
        fs::rename(&replacement, &initial).await?;
        fs::write(&source, b"eeee").await?;
        let offer_e = Offer::inspect(&source, "data.bin".into()).await?;
        assert_eq!(put(&state, &source, &offer_e).await?, offer_e.size);
        assert_eq!(
            cache_stats(&state, "phone").1,
            3,
            "atomic replacement (new inode) must miss and re-hash"
        );

        // Replace with a symlink to an outside file with matching content:
        // symlink must be rejected before cache lookup and never reused.
        let outside = root.join("outside.bin");
        fs::write(&outside, b"ffff").await?;
        fs::remove_file(&initial).await?;
        std::os::unix::fs::symlink(&outside, &initial)?;
        fs::write(&source, b"ffff").await?;
        let offer_f = Offer::inspect(&source, "data.bin".into()).await?;
        assert_eq!(put(&state, &source, &offer_f).await?, 0);
        assert!(fs::symlink_metadata(&initial).await?.is_symlink());
        assert_eq!(fs::read(inbox.join("data (3).bin")).await?, b"ffff");

        // Revoking peer clears its inbox hash cache.
        fs::write(root.join("devices/phone"), b"approved").await?;
        crate::local(
            &mut state.lock().unwrap(),
            &ghost_link::Request::Revoke("phone".into()),
            "",
        )?;
        assert!(!state.lock().unwrap().inbox_hashes.contains_key("phone"));
        Ok(())
    }

    #[test]
    fn hash_cache_is_strictly_bounded_to_inbox_files() {
        let mut cache = HashCache::default();
        for i in 0..(INBOX_FILES as u64 + 64) {
            let stamp = FileStamp {
                dev: 1,
                ino: i,
                size: 1024,
                mtime_sec: 100,
                mtime_nsec: 0,
                ctime_sec: 100,
                ctime_nsec: 0,
            };
            cache.insert(stamp, blake3::hash(&i.to_be_bytes()));
            assert!(cache.entries.len() <= INBOX_FILES);
        }
        assert_eq!(cache.entries.len(), INBOX_FILES);
        // Oldest entries were evicted; most recent entries remain cached.
        let oldest = FileStamp {
            dev: 1,
            ino: 0,
            size: 1024,
            mtime_sec: 100,
            mtime_nsec: 0,
            ctime_sec: 100,
            ctime_nsec: 0,
        };
        let newest = FileStamp {
            dev: 1,
            ino: INBOX_FILES as u64 + 63,
            size: 1024,
            mtime_sec: 100,
            mtime_nsec: 0,
            ctime_sec: 100,
            ctime_nsec: 0,
        };
        assert!(cache.get(oldest).is_none());
        assert_eq!(
            cache.get(newest),
            Some(blake3::hash(&(INBOX_FILES as u64 + 63).to_be_bytes()))
        );
    }

    async fn stage_offer(dir: &Path, name: &str, bytes: &[u8]) -> Result<Offer> {
        fs::create_dir_all(dir).await?;
        let outgoing = dir.join("outgoing");
        fs::write(&outgoing, bytes).await?;
        let offer = Offer::inspect(&outgoing, name.into()).await?;
        fs::write(dir.join("offer.json"), offer.json()?).await?;
        Ok(offer)
    }

    #[tokio::test]
    async fn watch_pushes_initial_updates_dedups_declines_and_handles_ping_detach() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let peer_dir = root.join("files/phone");
        fs::create_dir_all(&peer_dir).await?;

        // Hold transfer.lock across the entire watch startup and updates to prove watch never acquires it.
        let _held_lock = files::lock(&peer_dir)?;

        let (client, server) = duplex(8192);
        let (mut cr, mut cw) = split(client);
        let (sr, sw) = split(server);
        let state_task = state.clone();
        let watcher = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            watch(&state_task, "phone", false, &mut r, &mut w).await
        });

        // Initial absent offer -> empty OK frame.
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Vec::new())
        );

        // Stage offer 1 and notify -> receives offer 1 JSON.
        let offer1 = stage_offer(&peer_dir, "first.txt", b"hello").await?;
        crate::local(
            &mut state.lock().unwrap(),
            &ghost_link::Request::OfferNotify("phone".into()),
            "",
        )?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, offer1.json()?.into_bytes())
        );

        // Duplicate notify without changing offer.json must NOT emit another OK frame.
        crate::local(
            &mut state.lock().unwrap(),
            &ghost_link::Request::OfferNotify("phone".into()),
            "",
        )?;
        // Send a PING; if a duplicate OK had been sent, we would read OK before PONG.
        write(&mut cw, PING, &[]).await?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (PONG, Vec::new())
        );

        // Cancel-safety check: write first 2 bytes of a PING header, trigger an OfferNotify
        // that pushes offer 2, then finish writing the remaining 3 header bytes and expect PONG.
        use tokio::io::AsyncWriteExt;
        cw.write_all(&[PING, 0]).await?;
        cw.flush().await?;
        let offer2 = stage_offer(&peer_dir, "second.txt", b"world!").await?;
        crate::local(
            &mut state.lock().unwrap(),
            &ghost_link::Request::OfferNotify("phone".into()),
            "",
        )?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, offer2.json()?.into_bytes())
        );
        cw.write_all(&[0, 0, 0]).await?;
        cw.flush().await?;
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (PONG, Vec::new())
        );

        // Action::Decline runs even while transfer.lock is STILL held, and pushes empty "".
        let mut empty_r: Reader = Box::new(tokio::io::empty());
        let mut sink_w: Writer = Box::new(tokio::io::sink());
        handle(
            &state,
            "phone",
            Action::Decline(offer2.clone()),
            &mut empty_r,
            &mut sink_w,
        )
        .await?;
        drop(_held_lock);
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Vec::new())
        );

        // DETACH exits cleanly and removes watcher entry.
        write(&mut cw, DETACH, &[]).await?;
        timeout(Duration::from_secs(2), watcher).await???;
        assert!(!state.lock().unwrap().offer_watchers.contains_key("phone"));

        // Also test initial offer PRESENT on connect + clean EOF exit.
        let offer3 = stage_offer(&peer_dir, "third.txt", b"present").await?;
        let (client2, server2) = duplex(8192);
        let (mut cr2, mut cw2) = split(client2);
        let (sr2, sw2) = split(server2);
        let state_task2 = state.clone();
        let watcher2 = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr2);
            let mut w: Writer = Box::new(sw2);
            watch(&state_task2, "phone", false, &mut r, &mut w).await
        });
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr2)).await??,
            (OK, offer3.json()?.into_bytes())
        );
        cw2.shutdown().await?;
        timeout(Duration::from_secs(2), watcher2).await???;
        assert!(!state.lock().unwrap().offer_watchers.contains_key("phone"));
        Ok(())
    }

    #[tokio::test]
    async fn watch_supersede_exits_old_cleanly_without_removing_new_watcher() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let peer_dir = root.join("files/phone");

        let (c1, s1) = duplex(8192);
        let (mut c1r, _c1w) = split(c1);
        let (s1r, s1w) = split(s1);
        let st1 = state.clone();
        let w1 = tokio::spawn(async move {
            let mut r: Reader = Box::new(s1r);
            let mut w: Writer = Box::new(s1w);
            watch(&st1, "phone", false, &mut r, &mut w).await
        });
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut c1r)).await??,
            (OK, Vec::new())
        );
        let first_id = state.lock().unwrap().offer_watchers["phone"].0;

        let (c2, s2) = duplex(8192);
        let (mut c2r, mut c2w) = split(c2);
        let (s2r, s2w) = split(s2);
        let st2 = state.clone();
        let w2 = tokio::spawn(async move {
            let mut r: Reader = Box::new(s2r);
            let mut w: Writer = Box::new(s2w);
            watch(&st2, "phone", false, &mut r, &mut w).await
        });
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut c2r)).await??,
            (OK, Vec::new())
        );

        // Old watcher exits Ok(()) cleanly on supersede.
        timeout(Duration::from_secs(2), w1).await???;

        // New watcher must still be registered under its own ID.
        let second_id = state
            .lock()
            .unwrap()
            .offer_watchers
            .get("phone")
            .map(|(id, _)| *id);
        assert!(second_id.is_some() && second_id != Some(first_id));

        // New watcher continues to receive updates.
        let offer = stage_offer(&peer_dir, "after.txt", b"new").await?;
        state.lock().unwrap().notify_offer("phone");
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut c2r)).await??,
            (OK, offer.json()?.into_bytes())
        );

        write(&mut c2w, DETACH, &[]).await?;
        timeout(Duration::from_secs(2), w2).await???;
        assert!(!state.lock().unwrap().offer_watchers.contains_key("phone"));
        Ok(())
    }

    #[tokio::test]
    async fn watch_revocation_and_untrusted_peer_fail_with_access_errors() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        fs::write(root.join("devices/phone"), b"approved").await?;

        // Untrusted peer is rejected immediately.
        let mut empty_r: Reader = Box::new(tokio::io::empty());
        let mut sink_w: Writer = Box::new(tokio::io::sink());
        let err = watch(&state, "unknown", false, &mut empty_r, &mut sink_w)
            .await
            .unwrap_err();
        assert_eq!(err.to_string(), "Device not authorized");

        // Active watcher fails with "Device access revoked" when Revoke runs.
        let (client, server) = duplex(8192);
        let (mut cr, _cw) = split(client);
        let (sr, sw) = split(server);
        let st = state.clone();
        let watcher = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            watch(&st, "phone", false, &mut r, &mut w).await
        });
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Vec::new())
        );

        crate::local(
            &mut state.lock().unwrap(),
            &ghost_link::Request::Revoke("phone".into()),
            "",
        )?;
        let err = timeout(Duration::from_secs(2), watcher)
            .await??
            .unwrap_err();
        assert_eq!(err.to_string(), "Device access revoked");
        assert!(!state.lock().unwrap().offer_signals.contains_key("phone"));
        assert!(!state.lock().unwrap().offer_watchers.contains_key("phone"));
        Ok(())
    }

    async fn stage_queued(dir: &Path, items: &[(&str, &[u8])]) -> Result<Vec<Offer>> {
        fs::create_dir_all(dir).await?;
        let mut staged = Vec::with_capacity(items.len());
        for &(name, bytes) in items {
            let temp = dir.join(format!(".stage-{}", ghost_link::nonce()?));
            fs::write(&temp, bytes).await?;
            let offer = Offer::inspect(&temp, name.into()).await?;
            staged.push(offers::StagedOffer { offer, temp });
        }
        let _lock = files::offer_lock(dir)?;
        offers::commit_batch_locked(dir, &staged)
    }

    async fn call_action(state: &State, action: Action) -> Result<Vec<u8>> {
        let (mut client_rx, server_tx) = duplex(16 * 1024);
        let mut r: Reader = Box::new(tokio::io::empty());
        let mut w: Writer = Box::new(server_tx);
        handle(state, "phone", action, &mut r, &mut w).await?;
        drop(w);
        let (kind, bytes) = read(&mut client_rx).await?;
        assert_eq!(kind, OK);
        Ok(bytes)
    }

    #[tokio::test]
    async fn list_all_and_legacy_list_and_watch_all_offers() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let peer_dir = root.join("files/phone");

        // Empty queue: List -> "", ListAll -> "[]".
        assert_eq!(call_action(&state, Action::List).await?, b"");
        assert_eq!(call_action(&state, Action::ListAll).await?, b"[]");

        // Start WatchAllOffers watcher -> initial "[]".
        let (client, server) = duplex(16 * 1024);
        let (mut cr, mut cw) = split(client);
        let (sr, sw) = split(server);
        let state_task = state.clone();
        let watcher = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            watch(&state_task, "phone", true, &mut r, &mut w).await
        });
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, b"[]".to_vec())
        );

        // Legacy offer.json -> List returns single offer, ListAll returns [legacy].
        let legacy = stage_offer(&peer_dir, "legacy.txt", b"old").await?;
        assert_eq!(
            call_action(&state, Action::List).await?,
            legacy.json()?.into_bytes()
        );
        assert_eq!(
            call_action(&state, Action::ListAll).await?,
            Offer::json_list(std::slice::from_ref(&legacy))?.into_bytes()
        );
        state.lock().unwrap().notify_offer("phone");
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (
                OK,
                Offer::json_list(std::slice::from_ref(&legacy))?.into_bytes()
            )
        );

        // Multi-file batch migrates legacy and prepends [a, b] -> [a, b, legacy].
        let queue = stage_queued(&peer_dir, &[("a.txt", b"aaa"), ("b.txt", b"bbb")]).await?;
        assert_eq!(queue.len(), 3);
        assert_eq!(queue[0].name, "a.txt");
        assert_eq!(queue[1].name, "b.txt");
        assert_eq!(queue[2], legacy);

        // List returns newest (a.txt), ListAll returns full array.
        assert_eq!(
            call_action(&state, Action::List).await?,
            queue[0].json()?.into_bytes()
        );
        assert_eq!(
            call_action(&state, Action::ListAll).await?,
            Offer::json_list(&queue)?.into_bytes()
        );
        state.lock().unwrap().notify_offer("phone");
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Offer::json_list(&queue)?.into_bytes())
        );

        // Decline head (a.txt) -> watcher receives [b, legacy], List returns b.txt.
        assert_eq!(
            call_action(&state, Action::Decline(queue[0].clone())).await?,
            b"declined"
        );
        let remaining = vec![queue[1].clone(), queue[2].clone()];
        assert_eq!(
            timeout(Duration::from_secs(2), read(&mut cr)).await??,
            (OK, Offer::json_list(&remaining)?.into_bytes())
        );
        assert_eq!(
            call_action(&state, Action::List).await?,
            queue[1].json()?.into_bytes()
        );

        write(&mut cw, DETACH, &[]).await?;
        timeout(Duration::from_secs(2), watcher).await???;
        Ok(())
    }

    #[tokio::test]
    async fn get_streams_any_queued_offer_while_offers_lock_remains_free() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let peer_dir = root.join("files/phone");

        let payload_b = vec![42u8; 256 * 1024];
        let queue = stage_queued(
            &peer_dir,
            &[("first.bin", b"first"), ("second.bin", &payload_b)],
        )
        .await?;
        let target = queue[1].clone(); // non-head offer!

        // Start Get(target) on a duplex stream so we can pause mid-transfer and verify concurrency.
        let (client, server) = duplex(16 * 1024);
        let (mut cr, mut cw) = split(client);
        let (sr, sw) = split(server);
        let st_get = state.clone();
        let target_get = target.clone();
        let get_task = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            handle(&st_get, "phone", Action::Get(target_get), &mut r, &mut w).await
        });

        // Send checkpoint 0 and read first DATA chunk so Get has acquired transfer.lock,
        // opened target's snapshot FD, dropped offers.lock, and is actively streaming.
        let empty_hash = blake3::Hasher::new().finalize().to_string();
        write(&mut cw, OK, format!("0:{empty_hash}").as_bytes()).await?;
        let (kind, first_chunk) = read(&mut cr).await?;
        assert_eq!(kind, DATA);
        assert!(!first_chunk.is_empty());

        // While Get is actively streaming (transfer.lock held):
        // 1. Action::ListAll succeeds without "Host busy".
        let listed = Offer::parse_list(&String::from_utf8(
            call_action(&state, Action::ListAll).await?,
        )?)?;
        assert_eq!(listed, queue);

        // 2. Offering a new file succeeds without "Host busy".
        let updated = stage_queued(&peer_dir, &[("third.bin", b"third")]).await?;
        assert_eq!(updated.len(), 3);
        assert_eq!(updated[0].name, "third.bin");

        // 3. Declining the CURRENTLY-STREAMING offer succeeds without "Host busy",
        //    unlinking its path while the open FD keeps the in-flight Get working!
        assert_eq!(
            call_action(&state, Action::Decline(target.clone())).await?,
            b"declined"
        );
        assert!(!peer_dir.join("offers").join(&target.hash).exists());

        // 4. Finish reading the remaining DATA chunks of the in-flight Get and verify full payload!
        let mut received = first_chunk;
        while (received.len() as u64) < target.size {
            let (k, chunk) = read(&mut cr).await?;
            assert_eq!(k, DATA);
            received.extend_from_slice(&chunk);
        }
        assert_eq!(received, payload_b);
        assert_eq!(read(&mut cr).await?, (OK, target.hash.as_bytes().to_vec()));
        write(&mut cw, OK, target.hash.as_bytes()).await?;
        assert_eq!(read(&mut cr).await?, (OK, b"saved".to_vec()));
        timeout(Duration::from_secs(2), get_task).await???;
        Ok(())
    }

    #[tokio::test]
    async fn decline_preserves_shared_hash_blob_until_last_reference_removed() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let root = tmp.path().canonicalize()?;
        let state = test_state(&root);
        let peer_dir = root.join("files/phone");

        let queue = stage_queued(
            &peer_dir,
            &[
                ("one.txt", b"shared-content"),
                ("two.txt", b"shared-content"),
            ],
        )
        .await?;
        assert_eq!(queue.len(), 2);
        assert_eq!(queue[0].hash, queue[1].hash);
        let blob = peer_dir.join("offers").join(&queue[0].hash);
        assert!(blob.exists());

        // Declining one.txt removes only one.txt and keeps the shared blob for two.txt.
        call_action(&state, Action::Decline(queue[0].clone())).await?;
        assert!(blob.exists());
        let remaining = Offer::parse_list(&String::from_utf8(
            call_action(&state, Action::ListAll).await?,
        )?)?;
        assert_eq!(remaining, vec![queue[1].clone()]);

        // Idempotent retry of declining one.txt leaves two.txt and its blob untouched.
        call_action(&state, Action::Decline(queue[0].clone())).await?;
        assert!(blob.exists());
        assert_eq!(
            Offer::parse_list(&String::from_utf8(
                call_action(&state, Action::ListAll).await?,
            )?)?,
            vec![queue[1].clone()]
        );

        // Declining two.txt removes the last reference and deletes the blob + manifests.
        call_action(&state, Action::Decline(queue[1].clone())).await?;
        assert!(!blob.exists());
        assert!(!peer_dir.join("offers.json").exists());
        assert!(!peer_dir.join("offer.json").exists());
        assert!(!peer_dir.join("outgoing").exists());
        Ok(())
    }
}
