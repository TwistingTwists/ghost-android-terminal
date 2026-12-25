//! Storage belongs to the host. Clients supply neither a filename nor a directory.
use super::{Access, State};
use anyhow::{Context, Result, ensure};
use ghost_link::{
    OK, Reader, Writer, nonce,
    upload::{self, Offer},
    write,
};
use std::{
    fs,
    os::unix::fs::{DirBuilderExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::atomic::Ordering,
    time::Duration,
};
use tokio::{sync::Semaphore, time::timeout};

const QUOTA: u64 = 256 * 1024 * 1024;
const MAX_FILES: usize = 256;
// One bounded staging file at a time. Never queue behind the PTY writer.
static SLOT: Semaphore = Semaphore::const_new(1);

fn authorize(state: &Access, peer: &str, offer: &Offer) -> Result<()> {
    ensure!(state.trusted.contains_key(peer), "Device not authorized");
    let shell = state
        .sessions
        .get(&offer.id)
        .context("Session unavailable")?;
    ensure!(
        shell.owner == peer
            && shell.generation == offer.generation
            && !shell.ended.load(Ordering::Acquire),
        "Session unavailable"
    );
    Ok(())
}

fn directory(root: &Path, ext: &str) -> Result<PathBuf> {
    ensure!(
        matches!(
            ext,
            "png"
                | "jpg"
                | "jpeg"
                | "webp"
                | "gif"
                | "avif"
                | "heic"
                | "heif"
                | "bmp"
                | "tif"
                | "tiff"
                | "img"
        ),
        "Invalid image type"
    );
    let dir = root.canonicalize()?.join("pasted-images");
    if !dir.try_exists()? {
        fs::DirBuilder::new().mode(0o700).create(&dir)?;
    }
    let meta = dir.symlink_metadata()?;
    ensure!(
        meta.is_dir() && meta.permissions().mode() & 0o077 == 0,
        "Image folder must be private"
    );
    Ok(dir)
}

fn prepare(root: &Path, ext: &str) -> Result<(tempfile::NamedTempFile, PathBuf, u64)> {
    let dir = directory(root, ext)?;
    let path = dir.join(format!("paste-{}.{}", nonce()?, ext));
    let name = path.to_str().context("Unsupported host path")?;
    ensure!(
        name.len() <= 4096
            && name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"/._-".contains(&b)),
        "Unsupported host path"
    );
    let mut remaining = QUOTA;
    for (i, item) in fs::read_dir(&dir)?.enumerate() {
        ensure!(i < MAX_FILES, "Image folder full");
        remaining = remaining.saturating_sub(item?.metadata()?.len());
    }
    ensure!(remaining > 0, "Image folder full");
    let file = tempfile::Builder::new()
        .prefix(".upload-")
        .tempfile_in(dir)?;
    Ok((file, path, remaining))
}

pub(super) async fn receive(
    state: &State,
    peer: &str,
    offer: Offer,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    let (root, mut revoke) = {
        let state = state.lock().unwrap();
        authorize(&state, peer, &offer)?;
        (
            state.dir.parent().context("Invalid home")?.to_owned(),
            state.trusted[peer].subscribe(),
        )
    };
    let _slot = SLOT.try_acquire().context("Another upload in progress")?;
    let (part, path, remaining) = prepare(&root, &offer.extension)?;
    let (file, temp) = part.into_parts();
    let mut file = tokio::fs::File::from_std(file);
    let copy = async {
        write(out, OK, b"ready").await?;
        let size = upload::receive(input, &mut file).await?;
        ensure!(size <= remaining, "Image folder full");
        file.sync_all().await?;
        Ok::<_, anyhow::Error>(())
    };
    tokio::select! {
        biased;
        _ = revoke.changed() => anyhow::bail!("Device access revoked"),
        result = timeout(Duration::from_secs(180), copy) => result??,
    }
    {
        let state = state.lock().unwrap();
        authorize(&state, peer, &offer)?;
        ensure!(
            !revoke.has_changed().unwrap_or(true),
            "Device access revoked"
        );
        temp.persist_noclobber(&path)
            .context("Cannot publish image")?;
    }
    write(out, OK, path.as_os_str().as_encoded_bytes()).await
}

// Namespace checkpoints by authenticated device and live PTY generation. A
// repeated offer after a lost receipt verifies the already published bytes.
pub(super) async fn resume(
    state: &State,
    peer: &str,
    shell: Offer,
    file: ghost_link::files::Offer,
    input: &mut Reader,
    out: &mut Writer,
) -> Result<()> {
    use ghost_link::files;
    file.check()?;
    ensure!(
        file.name == shell.extension && (1..=upload::LIMIT).contains(&file.size),
        "Invalid image"
    );
    let (root, mut revoked) = {
        let s = state.lock().unwrap();
        authorize(&s, peer, &shell)?;
        (
            s.dir.parent().context("Invalid home")?.to_owned(),
            s.trusted[peer].subscribe(),
        )
    };
    let _slot = SLOT.try_acquire().context("Another upload in progress")?;
    let dir = directory(&root, &shell.extension)?;
    let key = blake3::hash(format!("{peer}:{}:{}", shell.generation, file.hash).as_bytes());
    let dest = dir.join(format!("paste-{key}.{}", shell.extension));
    let name = dest.to_str().context("Unsupported host path")?;
    ensure!(
        name.len() <= 4096
            && name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"/._-".contains(&b)),
        "Unsupported host path"
    );
    let part = dir.join(format!(".{key}.{}.part", shell.extension));
    let verified = part.with_extension("verified");
    let mut remaining = QUOTA;
    let mut count = 0;
    for entry in fs::read_dir(&dir)? {
        let entry = entry?;
        let path = entry.path();
        if path == part || path == verified || path == dest {
            continue;
        }
        count += 1;
        remaining = remaining.saturating_sub(entry.metadata()?.len());
    }
    ensure!(
        count < MAX_FILES && file.size <= remaining,
        "Image folder full"
    );
    let target = if dest.try_exists()? { &dest } else { &verified };
    let mut sink: Writer = Box::new(tokio::io::sink());
    let copy = files::receive(&part, target, &file, input, out, &mut sink);
    tokio::select! {
        biased;
        _ = revoked.changed() => {
            let _ = fs::remove_file(&part);
            let _ = fs::remove_file(&verified);
            anyhow::bail!("Device access revoked")
        },
        result = timeout(Duration::from_secs(180), copy) => result??,
    }
    {
        let s = state.lock().unwrap();
        authorize(&s, peer, &shell)?;
        ensure!(
            !revoked.has_changed().unwrap_or(true),
            "Device access revoked"
        );
        if target == &verified {
            fs::hard_link(&verified, &dest)?;
            fs::remove_file(&verified)?;
        }
    }
    write(out, OK, name.as_bytes()).await
}

pub(super) fn manage(root: &Path, args: &[String]) -> Result<()> {
    let dir = directory(root, "png")?;
    let mut used = 0;
    let mut count = 0;
    let mut removed = false;
    ensure!(
        args.is_empty() || (args.len() == 2 && args[0] == "--remove"),
        "Usage: ghostd images [--remove NAME]"
    );
    for entry in fs::read_dir(&dir)? {
        let item = entry?;
        if !item.file_type()?.is_file() {
            continue;
        }
        let name = item.file_name();
        let name = name.to_string_lossy();
        let size = item.metadata()?.len();
        if args.get(1).is_some_and(|arg| arg == &name) {
            ensure!(
                name.starts_with("paste-")
                    || name.ends_with(".part")
                    || name.ends_with(".verified"),
                "Not a saved image"
            );
            fs::remove_file(item.path())?;
            removed = true;
            continue;
        }
        used += size;
        count += 1;
        println!("{size:>10}  {name:?}");
    }
    ensure!(args.is_empty() || removed, "No such image");
    println!(
        "{count}/{MAX_FILES} files, {used}/{QUOTA} bytes in {}",
        dir.display()
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Request, local, reserve};
    use std::{
        collections::HashMap,
        sync::{Arc, Mutex},
    };
    use tokio::{
        io::{duplex, split},
        sync::watch,
    };

    static TEST_UPLOAD: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    #[tokio::test]
    async fn resumed_image_checks_generation_skips_prefix_and_reuses_receipt() -> Result<()> {
        use ghost_link::{DATA, files, response};
        let _guard = TEST_UPLOAD.lock().await;
        let home = tempfile::tempdir()?;
        let root = home.path().canonicalize()?;
        let mut access = Access {
            home: PathBuf::new(),
            dir: root.join("devices"),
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
        };
        let shell = reserve(&mut access, "phone", &Request::Create("image".into()))?.unwrap();
        let state = Arc::new(Mutex::new(access));
        let source = root.join("source");
        let bytes = vec![43; 20 * 1024 * 1024];
        fs::write(&source, &bytes)?;
        let file = files::Offer::inspect(&source, "png".into()).await?;
        let offer = || Offer {
            id: "image".into(),
            generation: shell.generation.clone(),
            extension: "png".into(),
        };
        let mut saved = String::new();
        for attempt in 0..3 {
            let (a, b) = duplex(65536);
            let (ar, aw) = split(a);
            let (br, bw) = split(b);
            let mut ar: Reader = Box::new(ar);
            let mut aw: Writer = Box::new(aw);
            let mut br: Reader = Box::new(br);
            let mut bw: Writer = Box::new(bw);
            let client = async {
                if attempt == 0 {
                    assert!(response(&mut ar).await?.starts_with("0:"));
                    for chunk in bytes[..bytes.len() / 2].chunks(65536) {
                        write(&mut aw, DATA, chunk).await?;
                    }
                    tokio::io::AsyncWriteExt::shutdown(&mut aw).await?;
                } else {
                    let mut sink: Writer = Box::new(tokio::io::sink());
                    let start =
                        files::send(&source, &file, &mut ar, &mut aw, &mut sink, || false).await?;
                    assert_eq!(
                        start,
                        if attempt == 1 {
                            file.size / 2
                        } else {
                            file.size
                        }
                    );
                    if attempt == 2 {
                        saved = response(&mut ar).await?;
                    }
                }
                Ok::<_, anyhow::Error>(())
            };
            let (client, result) = tokio::join!(
                client,
                resume(&state, "phone", offer(), file.clone(), &mut br, &mut bw)
            );
            client?;
            if attempt == 0 {
                assert!(result.is_err());
            } else {
                result?;
            }
        }
        assert_eq!(fs::read(&saved)?, bytes);
        assert_eq!(fs::read_dir(root.join("pasted-images"))?.count(), 1);
        assert!(manage(&root, &["--remove".into(), "../source".into()]).is_err());
        manage(
            &root,
            &[
                "--remove".into(),
                Path::new(&saved)
                    .file_name()
                    .unwrap()
                    .to_string_lossy()
                    .into_owned(),
            ],
        )?;
        assert!(!Path::new(&saved).exists());
        assert!(source.exists());
        shell.terminate()?;
        Ok(())
    }

    #[test]
    fn private_paths_and_retention() -> Result<()> {
        let home = tempfile::tempdir()?;
        assert!(prepare(home.path(), "../jpg").is_err());
        let (part, path, free) = prepare(home.path(), "png")?;
        assert_eq!(free, QUOTA);
        assert_eq!(path.extension().unwrap(), "png");
        part.as_file().set_len(QUOTA)?;
        part.persist(&path)?;
        assert!(prepare(home.path(), "jpg").is_err());
        assert_eq!(path.metadata()?.len(), QUOTA);
        Ok(())
    }

    #[tokio::test]
    async fn only_current_owner_can_upload_and_revocation_removes_partial() -> Result<()> {
        let _guard = TEST_UPLOAD.lock().await;
        let home = tempfile::tempdir()?;
        let dir = home.path().join("devices");
        fs::create_dir(&dir)?;
        fs::write(dir.join("phone"), b"approved")?;
        let mut access = Access {
            home: PathBuf::new(),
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
            trusted: HashMap::from([
                ("phone".into(), watch::channel(true).0),
                ("other".into(), watch::channel(true).0),
            ]),
        };
        let shell = reserve(&mut access, "phone", &Request::Create("test".into()))?.unwrap();
        let mut offer = Offer {
            id: "test".into(),
            generation: "stale".into(),
            extension: "png".into(),
        };
        assert!(authorize(&access, "phone", &offer).is_err());
        offer.generation = shell.generation.clone();
        assert!(authorize(&access, "other", &offer).is_err());
        assert!(authorize(&access, "removed", &offer).is_err());
        let state = Arc::new(Mutex::new(access));
        let (mut client, server) = duplex(1024);
        let (r, w) = split(server);
        let mut r: Reader = Box::new(r);
        let mut w: Writer = Box::new(w);
        let revoke = async {
            assert_eq!(
                ghost_link::read(&mut client).await?,
                (OK, b"ready".to_vec())
            );
            write(&mut client, upload::CHUNK, b"partial").await?;
            local(
                &mut state.lock().unwrap(),
                &Request::Revoke("phone".into()),
                "",
            )?;
            Ok::<_, anyhow::Error>(())
        };
        let (result, revoked) =
            tokio::join!(receive(&state, "phone", offer, &mut r, &mut w), revoke);
        shell.terminate()?;
        revoked?;
        assert!(result.unwrap_err().to_string().contains("revoked"));
        assert_eq!(fs::read_dir(home.path().join("pasted-images"))?.count(), 0);
        Ok(())
    }
}
