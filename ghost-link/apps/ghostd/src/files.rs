use super::State;
use anyhow::{Context, Result, ensure};
use ghost_link::{
    OK, Reader, Writer,
    files::{self, Action, Offer},
    write,
};
use tokio::{
    fs,
    time::{Duration, timeout},
};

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
                        .any(|s| s.owner == peer && s.activity.recent())
                })
                .await?;
                write(w, OK, b"saved").await?;
            }
            Action::Put(offer) => {
                offer.check()?;
                let part = inbox.join(format!(".{}.part", offer.hash));
                let dest = inbox.join(&offer.name);
                let mut entries = fs::read_dir(&inbox).await?;
                let mut remaining = 4 * files::LIMIT;
                let mut count = 0;
                while let Some(entry) = entries.next_entry().await? {
                    if entry.path() != part && entry.path() != dest {
                        remaining = remaining.saturating_sub(entry.metadata().await?.len());
                        count += 1;
                    }
                }
                ensure!(count < 128 && offer.size <= remaining, "Inbox full");
                files::receive(&part, &dest, &offer, r, w, &mut silent).await?;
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
    use tokio::io::{duplex, split};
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
}
