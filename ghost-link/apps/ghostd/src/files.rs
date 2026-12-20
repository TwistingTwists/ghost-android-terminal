use super::State;
use anyhow::{Context, Result, ensure};
use ghost_link::{
    OK, Reader, Writer,
    files::{self, Action, Offer},
    write,
};
use std::{
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};
use tokio::{
    fs,
    io::AsyncReadExt,
    time::{Duration, timeout},
};

const INBOX_FILES: usize = 128;
const INBOX_BYTES: u64 = 4 * files::LIMIT;
const NAME_LIMIT: usize = 120;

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

async fn same_file(path: &Path, offer: &Offer) -> Result<bool> {
    let meta = match fs::symlink_metadata(path).await {
        Ok(meta) => meta,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(error.into()),
    };
    if !meta.is_file() || meta.len() != offer.size {
        return Ok(false);
    }
    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path);
    let file = match file {
        Ok(file) => file,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(error.into()),
    };
    let mut file = fs::File::from_std(file);
    let meta = file.metadata().await?;
    if !meta.is_file() || meta.len() != offer.size {
        return Ok(false);
    }
    let mut digest = blake3::Hasher::new();
    let mut buf = vec![0; 65536];
    loop {
        let n = file.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        digest.update(&buf[..n]);
    }
    Ok(digest.finalize().to_string() == offer.hash)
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
    Reuse(PathBuf),
    New(PathBuf),
}

async fn resolve(inbox: &Path, offer: &Offer) -> Result<Target> {
    // Look past holes left by files moved out of the inbox before allocating another copy.
    let mut entries = fs::read_dir(inbox).await?;
    let mut names = std::collections::HashSet::new();
    while let Some(entry) = entries.next_entry().await? {
        names.insert(entry.file_name());
        ensure!(names.len() <= INBOX_FILES + 1, "Inbox full");
    }
    let mut free = None;
    for index in 0..=INBOX_FILES {
        let path = inbox.join(candidate_name(&offer.name, index));
        if !names.contains(path.file_name().unwrap()) {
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
        if same_file(&path, offer).await? {
            return Ok(Target::Reuse(path));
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

async fn publish(part: &Path, inbox: &Path, offer: &Offer, mut dest: PathBuf) -> Result<()> {
    loop {
        check_quota(inbox, offer.size, &[part]).await?;
        match fs::hard_link(part, &dest).await {
            Ok(()) => return remove_part(part).await,
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {
                match resolve(inbox, offer).await? {
                    Target::Reuse(_) => return remove_part(part).await,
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
        (
            s.dir
                .parent()
                .context("Invalid home")?
                .join("files")
                .join(peer),
            guard,
        )
    };

    let transfer = async {
        let inbox = root.join("inbox");
        fs::create_dir_all(&inbox).await?;
        let _slot = files::lock(&root)?;
        let offered = root.join("offer.json");
        let mut silent: Writer = Box::new(tokio::io::sink());
        match action {
            Action::List => {
                let text = if fs::try_exists(&offered).await? {
                    Offer::parse(&fs::read_to_string(offered).await?)?.json()?
                } else {
                    String::new()
                };
                write(w, OK, text.as_bytes()).await?;
            }
            Action::Get(offer) => {
                ensure!(
                    Offer::parse(&fs::read_to_string(&offered).await?)? == offer,
                    "Offer changed"
                );
                files::send(&root.join("outgoing"), &offer, r, w, &mut silent, || {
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
                offer.check()?;
                let part = inbox.join(format!(".{}.part", offer.hash));
                match resolve(&inbox, &offer).await? {
                    Target::Reuse(dest) => {
                        check_quota(&inbox, offer.size, &[part.as_path(), dest.as_path()]).await?;
                        remove_part(&part).await?;
                        files::receive(&part, &dest, &offer, r, w, &mut silent).await?;
                    }
                    Target::New(dest) => {
                        check_quota(&inbox, offer.size, &[part.as_path(), dest.as_path()]).await?;
                        files::receive_partial(&part, &offer, r, w, &mut silent).await?;
                        publish(&part, &inbox, &offer, dest).await?;
                        write(w, OK, offer.hash.as_bytes()).await?;
                    }
                }
            }
            Action::Decline(offer) => {
                // The offer publisher takes the same per-peer lock. Never remove a replacement.
                if fs::try_exists(&offered).await? {
                    ensure!(
                        Offer::parse(&fs::read_to_string(&offered).await?)? == offer,
                        "Offer changed"
                    );
                    fs::remove_file(&offered).await?;
                    remove_part(&root.join("outgoing")).await?;
                }
                write(w, OK, b"declined").await?;
            }
            Action::Cancel(offer) => {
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
        assert!(
            handle(&state, "phone", Action::Decline(stale), &mut r, &mut w)
                .await
                .is_err()
        );
        assert!(file.exists());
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
}
