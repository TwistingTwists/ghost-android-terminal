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

fn prepare(root: &Path, ext: &str) -> Result<(tempfile::NamedTempFile, PathBuf, u64)> {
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
        let home = tempfile::tempdir()?;
        let dir = home.path().join("devices");
        fs::create_dir(&dir)?;
        fs::write(dir.join("phone"), b"approved")?;
        let mut access = Access {
            dir,
            invite: None,
            pending: None,
            sessions: HashMap::new(),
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
