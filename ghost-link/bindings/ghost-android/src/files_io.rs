use super::*;
use ghost_link::files::{self, Action, Offer};
use std::path::Path;

pub async fn run(
    node: &transport::Node,
    addr: &str,
    op: &str,
    arg: &str,
    data: i32,
    ctrl: i32,
    activity: &files::Activity,
) -> Result<String> {
    let (path, value) = arg.split_once('\n').unwrap_or(("", arg));
    let path = Path::new(path);
    if op == "file-inspect" {
        return Offer::inspect(path, value.into()).await?.json();
    }
    let request_body = if op == "file-image" {
        let (session, json) = value.split_once('\n').context("Missing image offer")?;
        let (id, generation) = session.split_once(':').context("Missing generation")?;
        let file = Offer::parse(json)?;
        Request::ImageFile(
            upload::Offer {
                id: id.into(),
                generation: generation.into(),
                extension: file.name.clone(),
            },
            file,
        )
    } else {
        let action = match op {
            "file-list" => Action::List,
            "file-put" => Action::Put(Offer::parse(value)?),
            "file-get" => Action::Get(Offer::parse(value)?),
            "file-decline" => Action::Decline(Offer::parse(value)?),
            "file-cancel" => Action::Cancel(Offer::parse(value)?),
            _ => anyhow::bail!("Invalid transfer"),
        };
        Request::Files(action)
    };
    let work = async {
        let link = timeout(Duration::from_secs(12), node.dial(addr)).await??;
        let (mut r, mut w) = link.outgoing().await?;
        request(&mut w, &request_body).await?;
        let mut progress: Writer = if data >= 0 {
            Box::new(socket(data)?)
        } else {
            Box::new(tokio::io::sink())
        };
        let result = match &request_body {
            Request::ImageFile(_, offer) => {
                files::send(path, offer, &mut r, &mut w, &mut progress, || {
                    activity.recent()
                })
                .await?;
                response(&mut r).await?
            }
            Request::Files(Action::Put(offer)) => {
                files::send(path, offer, &mut r, &mut w, &mut progress, || {
                    activity.recent()
                })
                .await?;
                "saved".into()
            }
            Request::Files(Action::Get(offer)) => {
                files::receive(
                    &path.with_extension("part"),
                    path,
                    offer,
                    &mut r,
                    &mut w,
                    &mut progress,
                )
                .await?;
                response(&mut r).await?
            }
            _ => response(&mut r).await?,
        };
        link.close();
        Ok(result)
    };
    if ctrl < 0 {
        let seconds = if matches!(op, "file-cancel" | "file-decline") {
            3
        } else {
            20
        };
        return timeout(Duration::from_secs(seconds), work).await?;
    }
    let mut cancel = socket(ctrl)?;
    tokio::select! {
        _ = cancel.read_u8() => anyhow::bail!("Transfer cancelled"),
        result = timeout(Duration::from_secs(600), work) => result?,
    }
}
