//! A one-shot push on a separate authenticated connection. Android content
//! providers need not support seeking or report a length. EOF is never commit.
use crate::{ERROR, OK, Reader, Request, Writer, read, request, write};
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const SUPPORTED: u8 = 4; // negotiated sync header flag
pub const RESUMABLE: u8 = 8;
pub const CHUNK: u8 = 16;
pub const FINISH: u8 = 17;
pub const LIMIT: u64 = 64 * 1024 * 1024;

#[derive(Debug, Serialize, Deserialize)]
pub struct Offer {
    pub id: String,
    pub generation: String,
    pub extension: String,
}

#[derive(Default)]
struct Digest {
    size: u64,
    hash: blake3::Hasher,
}

impl Digest {
    fn append(&mut self, bytes: &[u8]) -> Result<()> {
        self.size += bytes.len() as u64;
        ensure!(
            !bytes.is_empty() && self.size <= LIMIT,
            "Invalid image length"
        );
        self.hash.update(bytes);
        Ok(())
    }
    fn finish(self) -> Result<[u8; 40]> {
        ensure!(self.size > 0, "Empty image");
        let mut trailer = [0; 40];
        trailer[..8].copy_from_slice(&self.size.to_be_bytes());
        trailer[8..].copy_from_slice(self.hash.finalize().as_bytes());
        Ok(trailer)
    }
}

/// Local socket carries length-prefixed chunks. Only a deliberate zero length
/// means the source completed. A cancelled or failed provider closes the socket.
pub async fn send(
    source: &mut (impl AsyncRead + Unpin),
    input: &mut Reader,
    out: &mut Writer,
    offer: Offer,
) -> Result<String> {
    request(out, &Request::Upload(offer)).await?;
    let (kind, reply) = read(input).await?;
    if kind == ERROR {
        return Ok(rejection(&reply));
    }
    ensure!(kind == OK && reply == b"ready", "Upload rejected");
    let mut digest = Digest::default();
    let mut buf = vec![0; 65536];
    loop {
        let len = source.read_u32().await? as usize;
        if len == 0 {
            break;
        }
        ensure!(len <= buf.len(), "Invalid image chunk");
        source.read_exact(&mut buf[..len]).await?;
        digest.append(&buf[..len])?;
        write(out, CHUNK, &buf[..len]).await?;
    }
    write(out, FINISH, &digest.finish()?).await?;
    let (kind, reply) = read(input).await?;
    // Never surface arbitrary host text to the clipboard UI.
    match kind {
        OK => Ok(String::from_utf8(reply)?),
        ERROR => Ok(rejection(&reply)),
        _ => anyhow::bail!("Invalid upload response"),
    }
}

// Stable, non-path JNI results. Never forward free-form host errors to Android.
fn rejection(reply: &[u8]) -> String {
    if reply == b"Image folder full" {
        "full"
    } else {
        "rejected"
    }
    .into()
}

pub async fn receive(input: &mut Reader, file: &mut (impl AsyncWrite + Unpin)) -> Result<u64> {
    let mut digest = Digest::default();
    loop {
        let (kind, bytes) = read(input).await?;
        match kind {
            CHUNK => {
                digest.append(&bytes)?;
                file.write_all(&bytes).await?;
            }
            FINISH => {
                let size = digest.size;
                ensure!(bytes == digest.finish()?, "Image verification failed");
                file.flush().await?;
                return Ok(size);
            }
            _ => anyhow::bail!("Invalid upload frame"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{duplex, split};

    fn offer() -> Offer {
        Offer {
            id: "shell".into(),
            generation: "gen".into(),
            extension: "png".into(),
        }
    }

    #[tokio::test]
    async fn verify_before_commit_and_fail_closed_on_lost_ack() -> Result<()> {
        let (client, server) = duplex(1024);
        let (r, w) = split(client);
        let (mut input, mut output): (Reader, Writer) = (Box::new(r), Box::new(w));
        let host = async {
            let (r, mut w) = split(server);
            let mut r: Reader = Box::new(r);
            assert!(matches!(crate::receive(&mut r).await?, Request::Upload(_)));
            write(&mut w, OK, b"ready").await?;
            let mut file = Vec::new();
            assert_eq!(receive(&mut r, &mut file).await?, 3);
            assert_eq!(file, b"abc");
            w.shutdown().await?;
            Ok::<_, anyhow::Error>(())
        };
        let mut source = &b"\0\0\0\x01a\0\0\0\x02bc\0\0\0\0"[..];
        let (result, host_result) =
            tokio::join!(send(&mut source, &mut input, &mut output, offer()), host);
        host_result?;
        assert!(result.is_err());
        Ok(())
    }

    #[tokio::test]
    async fn rejects_truncated_corrupt_empty_and_oversized_streams() -> Result<()> {
        for end in [
            None,
            Some((FINISH, vec![0; 40])),
            Some((CHUNK, vec![])),
            Some((crate::DATA, vec![1])),
        ] {
            let mut bytes = vec![];
            write(&mut bytes, CHUNK, b"image").await?;
            if let Some((kind, b)) = end {
                write(&mut bytes, kind, &b).await?;
            }
            let mut input: Reader = Box::new(std::io::Cursor::new(bytes));
            assert!(receive(&mut input, &mut tokio::io::sink()).await.is_err());
        }
        let mut digest = Digest {
            size: LIMIT - 1,
            ..Default::default()
        };
        digest.append(b"x")?;
        assert!(digest.append(b"x").is_err());
        assert!(Digest::default().finish().is_err());
        Ok(())
    }

    #[test]
    fn old_sync_does_not_opt_into_image_flags() -> Result<()> {
        let old: Request =
            serde_json::from_str(r#"{"Sync":{"id":"x","create":false,"cursor":null}}"#)?;
        assert!(matches!(old, Request::Sync { images: false, .. }));
        Ok(())
    }
}
