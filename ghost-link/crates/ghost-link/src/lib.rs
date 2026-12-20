//! Small, versioned terminal wire format. No PTY, JNI, storage or rendering dependencies.
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub mod exec;
pub mod files;
pub mod forward;
pub mod pair_code;
pub mod sync;
#[cfg(feature = "iroh")]
pub mod transport;
pub mod upload;

// A sync frame begins with flags, output offset, 43-byte generation, columns and rows.
pub const FULL: u8 = 11;
pub const DELTA: u8 = 12;
pub const METRICS: u8 = 13;
pub const HEAD: u8 = 14;

pub const ALPN: &[u8] = b"ghost/terminal/1";
pub const MAX_FRAME: usize = 2 * 1024 * 1024;
pub const HELLO: u8 = 1;
pub const DATA: u8 = 2;
pub const RESIZE: u8 = 3;
pub const SNAPSHOT: u8 = 4;
pub const OK: u8 = 5;
pub const ERROR: u8 = 6;
pub const DETACH: u8 = 7;
pub const REFRESH: u8 = 8;
pub const PING: u8 = 9;
pub const PONG: u8 = 10;

pub type Reader = Box<dyn AsyncRead + Send + Unpin>;
pub type Writer = Box<dyn AsyncWrite + Send + Unpin>;
pub fn local_socket() -> Result<PathBuf> {
    let dir = if let Some(p) = std::env::var_os("GHOST_LINK_HOME") {
        PathBuf::from(p)
    } else {
        PathBuf::from(std::env::var_os("HOME").ok_or_else(|| anyhow::anyhow!("Missing HOME"))?)
            .join(".ghost-link")
    };
    Ok(dir.join("control.sock"))
}

pub fn random_key() -> Result<[u8; 32]> {
    let mut key = [0u8; 32];
    getrandom::fill(&mut key).map_err(|e| anyhow::anyhow!("{e}"))?;
    Ok(key)
}
pub fn nonce() -> Result<String> {
    use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
    Ok(URL_SAFE_NO_PAD.encode(random_key()?))
}
#[derive(Serialize, Deserialize, Debug)]
pub enum Request {
    Pair(String),
    Create(String),
    Attach(String),
    Terminate(String),
    Invite,
    InviteCode,
    Approve(String),
    Revoke(String),
    Preview {
        port: u16,
        peer: Option<String>,
    },
    StopPreview(u16),
    Tunnel {
        session: String,
        generation: String,
        port: u16,
        #[serde(default)]
        reports: bool,
    },
    // A distinct variant prevents old daemons from silently ignoring a fixed phone port.
    PhoneTunnel {
        session: String,
        generation: String,
        port: u16,
        local: u16,
    },
    List,
    Discover,
    Upload(upload::Offer),
    ImageFile(upload::Offer, files::Offer),
    Files(files::Action),
    Sync {
        id: String,
        create: bool,
        cursor: Option<sync::Cursor>,
        #[serde(default)]
        images: bool,
    },
}
pub fn valid_id(s: &str) -> bool {
    (1..=64).contains(&s.len())
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}
pub async fn write<W: AsyncWrite + Unpin>(out: &mut W, kind: u8, bytes: &[u8]) -> Result<()> {
    ensure!(bytes.len() <= MAX_FRAME, "frame too large");
    out.write_u8(kind).await?;
    out.write_u32(bytes.len() as u32).await?;
    out.write_all(bytes).await?;
    out.flush().await?;
    Ok(())
}
/// Read one length-prefixed wire frame.
///
/// Transport and EOF failures preserve a `std::io::Error` source (checked by
/// callers to distinguish retryable drops from protocol errors), whereas frame
/// validation errors such as invalid frame lengths do not wrap `std::io::Error`.
pub async fn read<R: AsyncRead + Unpin>(input: &mut R) -> Result<(u8, Vec<u8>)> {
    let kind = input.read_u8().await?;
    let n = input.read_u32().await? as usize;
    let limit = match kind {
        SNAPSHOT | FULL | DELTA => MAX_FRAME,
        DATA | upload::CHUNK => 65536,
        upload::FINISH => 40,
        RESIZE => 4,
        PING | PONG | DETACH | REFRESH => 0,
        _ => 8192,
    };
    ensure!(n <= limit, "invalid frame length");
    let mut bytes = vec![0; n];
    input.read_exact(&mut bytes).await?;
    Ok((kind, bytes))
}
pub async fn request(out: &mut Writer, req: &Request) -> Result<()> {
    write(out, HELLO, &serde_json::to_vec(req)?).await
}
pub async fn receive(input: &mut Reader) -> Result<Request> {
    let (kind, bytes) = read(input).await?;
    ensure!(kind == HELLO, "expected hello");
    Ok(serde_json::from_slice(&bytes)?)
}
pub async fn response(input: &mut Reader) -> Result<String> {
    let (kind, bytes) = read(input).await?;
    let msg = String::from_utf8(bytes)?;
    ensure!(kind == OK, "{msg}");
    Ok(msg)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn wire_compatibility() {
        let mut out = Vec::new();
        write(&mut out, RESIZE, &[0, 96, 0, 32]).await.unwrap();
        assert_eq!(out, [3, 0, 0, 0, 4, 0, 96, 0, 32]);
        let invalid_len = read(&mut &[DATA, 255, 255, 255, 255][..])
            .await
            .unwrap_err();
        assert!(invalid_len.downcast_ref::<std::io::Error>().is_none());
        let truncated = read(&mut &[DATA, 0, 0, 0, 2, 1][..]).await.unwrap_err();
        assert!(truncated.downcast_ref::<std::io::Error>().is_some());
        assert!(!valid_id("../bad"));
    }
}
