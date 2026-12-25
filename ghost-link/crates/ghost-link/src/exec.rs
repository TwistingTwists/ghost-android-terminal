//! 8-bit clean framed remote command stream (`ghost/exec/1`), no PTY.
//!
//! Wire format on one bidirectional QUIC stream:
//!   client -> server: CMD(utf8), STDIN(bytes)*, STDIN(empty = EOF)
//!   server -> client: (STDOUT(bytes) | STDERR(bytes))*, EXIT(i32 BE) | ERR(utf8)
use anyhow::{Result, ensure};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite};

pub const ALPN: &[u8] = b"ghost/exec/1";
pub const MAX_CMD: usize = 16 * 1024;
pub const MAX_CHUNK: usize = 64 * 1024;
pub const MAX_ERR: usize = 8 * 1024;

pub const CMD: u8 = 1;
pub const STDIN: u8 = 2;
pub const STDOUT: u8 = 3;
pub const STDERR: u8 = 4;
pub const EXIT: u8 = 5;
pub const ERR: u8 = 6;

pub async fn write_frame<W: AsyncWrite + Unpin>(out: &mut W, kind: u8, bytes: &[u8]) -> Result<()> {
    let limit = max_len(kind)?;
    ensure!(bytes.len() <= limit, "exec frame too large");
    if kind == EXIT {
        ensure!(bytes.len() == 4, "invalid exit frame");
    }
    let mut header = [0u8; 5];
    header[0] = kind;
    header[1..5].copy_from_slice(&(bytes.len() as u32).to_be_bytes());
    crate::write_framed(out, header, bytes).await?;
    Ok(())
}

pub async fn read_frame<R: AsyncRead + Unpin>(input: &mut R) -> Result<(u8, Vec<u8>)> {
    let mut header = [0u8; 5];
    input.read_exact(&mut header).await?;
    let kind = header[0];
    let n = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
    let limit = max_len(kind)?;
    ensure!(n <= limit, "invalid exec frame length");
    if kind == EXIT {
        ensure!(n == 4, "invalid exit frame length");
    }
    let mut bytes = vec![0u8; n];
    if n > 0 {
        input.read_exact(&mut bytes).await?;
    }
    Ok((kind, bytes))
}

pub fn encode_exit(code: i32) -> [u8; 4] {
    code.to_be_bytes()
}

pub fn decode_exit(bytes: &[u8]) -> Result<i32> {
    let arr: [u8; 4] = bytes
        .try_into()
        .map_err(|_| anyhow::anyhow!("invalid exit payload"))?;
    Ok(i32::from_be_bytes(arr))
}

/// Truncates an error message to at most [MAX_ERR] bytes on a valid UTF-8 boundary.
pub fn truncate_err(msg: &str) -> &[u8] {
    &msg.as_bytes()[..msg.floor_char_boundary(MAX_ERR.min(msg.len()))]
}

fn max_len(kind: u8) -> Result<usize> {
    match kind {
        CMD => Ok(MAX_CMD),
        STDIN | STDOUT | STDERR => Ok(MAX_CHUNK),
        EXIT => Ok(4),
        ERR => Ok(MAX_ERR),
        _ => anyhow::bail!("unknown exec frame kind {kind}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn preserves_all_256_byte_values_and_rejects_oversize() {
        let payload: Vec<u8> = (0u8..=255).collect();
        let mut wire = Vec::new();
        write_frame(&mut wire, CMD, b"rsync --server")
            .await
            .unwrap();
        write_frame(&mut wire, STDIN, &payload).await.unwrap();
        write_frame(&mut wire, STDIN, &[]).await.unwrap();
        write_frame(&mut wire, EXIT, &encode_exit(42))
            .await
            .unwrap();

        let mut cursor: &[u8] = &wire;
        assert_eq!(
            read_frame(&mut cursor).await.unwrap(),
            (CMD, b"rsync --server".to_vec())
        );
        assert_eq!(read_frame(&mut cursor).await.unwrap(), (STDIN, payload));
        assert_eq!(read_frame(&mut cursor).await.unwrap(), (STDIN, vec![]));
        let (k, b) = read_frame(&mut cursor).await.unwrap();
        assert_eq!(k, EXIT);
        assert_eq!(decode_exit(&b).unwrap(), 42);

        let huge = [STDIN, 0x00, 0x02, 0x00, 0x00]; // 131072 > MAX_CHUNK
        assert!(read_frame(&mut &huge[..]).await.is_err());
    }

    #[tokio::test]
    async fn write_frame_round_trips_boundary_sizes_and_errors() {
        let (a, b) = tokio::net::UnixStream::pair().unwrap();
        let (ar, mut aw) = a.into_split();
        let (br, _bw) = b.into_split();
        let mut br = tokio::io::BufReader::with_capacity(16 * 1024, br);
        drop(ar);

        let sizes = [0usize, 1, 32, 512, 513, 16 * 1024, 16 * 1024 + 1, MAX_CHUNK];
        let writer = tokio::spawn(async move {
            write_frame(&mut aw, CMD, b"cat").await.unwrap();
            for &sz in &sizes {
                let data: Vec<u8> = (0..sz).map(|i| (i % 251) as u8).collect();
                write_frame(&mut aw, STDOUT, &data).await.unwrap();
            }
            write_frame(&mut aw, EXIT, &encode_exit(7)).await.unwrap();
        });

        assert_eq!(read_frame(&mut br).await.unwrap(), (CMD, b"cat".to_vec()));
        for &sz in &sizes {
            let expected: Vec<u8> = (0..sz).map(|i| (i % 251) as u8).collect();
            assert_eq!(read_frame(&mut br).await.unwrap(), (STDOUT, expected));
        }
        let (kind, exit_bytes) = read_frame(&mut br).await.unwrap();
        assert_eq!(kind, EXIT);
        assert_eq!(decode_exit(&exit_bytes).unwrap(), 7);
        writer.await.unwrap();

        let eof = read_frame(&mut br).await.unwrap_err();
        assert!(eof.downcast_ref::<std::io::Error>().is_some());
        let bad_exit = read_frame(&mut &[EXIT, 0, 0, 0, 2, 1, 2][..])
            .await
            .unwrap_err();
        assert!(bad_exit.downcast_ref::<std::io::Error>().is_none());
    }
}
