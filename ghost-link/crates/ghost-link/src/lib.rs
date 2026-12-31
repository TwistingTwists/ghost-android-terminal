//! Small, versioned terminal wire format. No PTY, JNI, storage or rendering dependencies.
use anyhow::{Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub mod exec;
pub mod files;
pub mod forward;
pub mod offers;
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
pub const PAIR_CODE_ALPN: &[u8] = b"ghost/pair-code/1";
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
    OfferNotify(String),
    WatchOffers,
    WatchAllOffers,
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
const STACK_COALESCE_LIMIT: usize = 512;
const HEAP_COALESCE_LIMIT: usize = 16 * 1024;

async fn write_vectored_frame<W: AsyncWrite + Unpin>(
    out: &mut W,
    header: &[u8; 5],
    bytes: &[u8],
) -> std::io::Result<()> {
    let mut h_off = 0usize;
    let mut b_off = 0usize;
    while h_off < header.len() || b_off < bytes.len() {
        let n = if h_off < header.len() {
            let slices = [
                std::io::IoSlice::new(&header[h_off..]),
                std::io::IoSlice::new(&bytes[b_off..]),
            ];
            out.write_vectored(&slices).await?
        } else {
            out.write(&bytes[b_off..]).await?
        };
        if n == 0 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WriteZero,
                "write zero byte into writer",
            ));
        }
        let h_rem = header.len() - h_off;
        if n < h_rem {
            h_off += n;
        } else {
            h_off = header.len();
            b_off += (n - h_rem).min(bytes.len() - b_off);
        }
    }
    Ok(())
}

pub(crate) async fn write_framed<W: AsyncWrite + Unpin>(
    out: &mut W,
    header: [u8; 5],
    bytes: &[u8],
) -> std::io::Result<()> {
    if bytes.is_empty() {
        out.write_all(&header).await?;
        return out.flush().await;
    }
    if out.is_write_vectored() {
        write_vectored_frame(out, &header, bytes).await?;
        return out.flush().await;
    }
    if bytes.len() <= STACK_COALESCE_LIMIT {
        let mut buf = [0u8; 5 + STACK_COALESCE_LIMIT];
        buf[..5].copy_from_slice(&header);
        buf[5..5 + bytes.len()].copy_from_slice(bytes);
        out.write_all(&buf[..5 + bytes.len()]).await?;
    } else if bytes.len() <= HEAP_COALESCE_LIMIT {
        let mut buf = Vec::with_capacity(5 + bytes.len());
        buf.extend_from_slice(&header);
        buf.extend_from_slice(bytes);
        out.write_all(&buf).await?;
    } else {
        out.write_all(&header).await?;
        out.write_all(bytes).await?;
    }
    out.flush().await
}

pub async fn write<W: AsyncWrite + Unpin>(out: &mut W, kind: u8, bytes: &[u8]) -> Result<()> {
    ensure!(bytes.len() <= MAX_FRAME, "frame too large");
    let mut header = [0u8; 5];
    header[0] = kind;
    header[1..5].copy_from_slice(&(bytes.len() as u32).to_be_bytes());
    write_framed(out, header, bytes).await?;
    Ok(())
}
/// Read one length-prefixed wire frame.
///
/// Transport and EOF failures preserve a `std::io::Error` source (checked by
/// callers to distinguish retryable drops from protocol errors), whereas frame
/// validation errors such as invalid frame lengths do not wrap `std::io::Error`.
pub async fn read<R: AsyncRead + Unpin>(input: &mut R) -> Result<(u8, Vec<u8>)> {
    let mut header = [0u8; 5];
    input.read_exact(&mut header).await?;
    let kind = header[0];
    let n = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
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
    if n > 0 {
        input.read_exact(&mut bytes).await?;
    }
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
    use std::io::IoSlice;
    use std::pin::Pin;
    use std::task::{Context, Poll};

    struct CountingWriter {
        buf: Vec<u8>,
        write_calls: usize,
        vectored: bool,
        max_chunk: usize,
    }

    impl CountingWriter {
        fn new(vectored: bool, max_chunk: usize) -> Self {
            Self {
                buf: Vec::new(),
                write_calls: 0,
                vectored,
                max_chunk,
            }
        }
    }

    impl AsyncWrite for CountingWriter {
        fn poll_write(
            mut self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            buf: &[u8],
        ) -> Poll<std::io::Result<usize>> {
            self.write_calls += 1;
            let n = buf.len().min(self.max_chunk);
            self.buf.extend_from_slice(&buf[..n]);
            Poll::Ready(Ok(n))
        }

        fn poll_write_vectored(
            mut self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            bufs: &[IoSlice<'_>],
        ) -> Poll<std::io::Result<usize>> {
            self.write_calls += 1;
            let mut remaining = self.max_chunk;
            let mut written = 0;
            for slice in bufs {
                if remaining == 0 {
                    break;
                }
                let take = slice.len().min(remaining);
                self.buf.extend_from_slice(&slice[..take]);
                written += take;
                remaining -= take;
            }
            Poll::Ready(Ok(written))
        }

        fn is_write_vectored(&self) -> bool {
            self.vectored
        }

        fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
            Poll::Ready(Ok(()))
        }

        fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    struct ChunkedReader<'a> {
        data: &'a [u8],
        step: usize,
    }

    impl AsyncRead for ChunkedReader<'_> {
        fn poll_read(
            mut self: Pin<&mut Self>,
            _cx: &mut Context<'_>,
            buf: &mut tokio::io::ReadBuf<'_>,
        ) -> Poll<std::io::Result<()>> {
            let n = self.data.len().min(buf.remaining()).min(self.step);
            buf.put_slice(&self.data[..n]);
            self.data = &self.data[n..];
            Poll::Ready(Ok(()))
        }
    }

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
        let truncated_hdr = read(&mut &[DATA, 0, 0][..]).await.unwrap_err();
        assert!(truncated_hdr.downcast_ref::<std::io::Error>().is_some());
        let eof = read(&mut &[][..]).await.unwrap_err();
        assert_eq!(
            eof.downcast_ref::<std::io::Error>().map(|e| e.kind()),
            Some(std::io::ErrorKind::UnexpectedEof)
        );
        assert!(!valid_id("../bad"));
    }

    #[tokio::test]
    async fn write_coalesces_and_round_trips_across_frame_sizes_and_partial_io() {
        let cases: &[(u8, usize, usize)] = &[
            (PING, 0, 1),
            (DATA, 1, 1),
            (DATA, 32, 1),
            (DATA, STACK_COALESCE_LIMIT, 1),
            (DATA, STACK_COALESCE_LIMIT + 1, 1),
            (DATA, HEAP_COALESCE_LIMIT, 1),
            (DATA, HEAP_COALESCE_LIMIT + 1, 2),
            (DATA, 65536, 2),
            (FULL, MAX_FRAME, 2),
        ];

        for &(kind, len, expected_non_vec_writes) in cases {
            let payload: Vec<u8> = (0..len).map(|i| (i % 251) as u8).collect();

            // Non-vectored writer coalesces <= 16 KiB into 1 write, > 16 KiB into 2 writes.
            let mut non_vec = CountingWriter::new(false, usize::MAX);
            write(&mut non_vec, kind, &payload).await.unwrap();
            assert_eq!(
                non_vec.write_calls, expected_non_vec_writes,
                "non-vectored write calls for len={len}"
            );
            let mut cursor: &[u8] = &non_vec.buf;
            assert_eq!(read(&mut cursor).await.unwrap(), (kind, payload.clone()));
            assert!(cursor.is_empty());

            // Vectored writer coalesces ALL sizes (including 2 MiB) into 1 writev call.
            let mut vec_w = CountingWriter::new(true, usize::MAX);
            write(&mut vec_w, kind, &payload).await.unwrap();
            assert_eq!(vec_w.write_calls, 1, "vectored write calls for len={len}");
            assert_eq!(vec_w.buf, non_vec.buf);
        }

        // Stress partial vectored writes (2 bytes at a time across header/payload boundary)
        // and 1-byte partial reads.
        for len in [0usize, 1, 3, 5, 32, 513] {
            let kind = if len == 0 { PING } else { DATA };
            let payload: Vec<u8> = (0..len).map(|i| (i * 7 % 251) as u8).collect();
            let mut partial_w = CountingWriter::new(true, 2);
            write(&mut partial_w, kind, &payload).await.unwrap();
            let mut one_byte_r = ChunkedReader {
                data: &partial_w.buf,
                step: 1,
            };
            assert_eq!(read(&mut one_byte_r).await.unwrap(), (kind, payload));
        }

        // Oversized payload rejected before writing any bytes.
        let mut sink = CountingWriter::new(false, usize::MAX);
        assert!(
            write(&mut sink, FULL, &vec![0u8; MAX_FRAME + 1])
                .await
                .is_err()
        );
        assert_eq!(sink.write_calls, 0);

        // Real UnixStream + BufReader framed round-trip and clean EOF classification.
        let (a, b) = tokio::net::UnixStream::pair().unwrap();
        let (ar, mut aw) = a.into_split();
        let (br, bw) = b.into_split();
        let mut br = tokio::io::BufReader::with_capacity(16 * 1024, br);
        let mut ar = tokio::io::BufReader::with_capacity(16 * 1024, ar);
        for i in 0u8..64 {
            write(&mut aw, DATA, &[i; 32]).await.unwrap();
        }
        write(&mut aw, PING, &[]).await.unwrap();
        drop(aw);
        for i in 0u8..64 {
            assert_eq!(read(&mut br).await.unwrap(), (DATA, vec![i; 32]));
        }
        assert_eq!(read(&mut br).await.unwrap(), (PING, Vec::new()));
        let eof = read(&mut br).await.unwrap_err();
        assert!(eof.downcast_ref::<std::io::Error>().is_some());
        drop(bw);
        assert!(
            read(&mut ar)
                .await
                .unwrap_err()
                .downcast_ref::<std::io::Error>()
                .is_some()
        );
    }
}
