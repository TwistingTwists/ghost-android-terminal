use ghost_link::{RESIZE, read, write};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let mut frame = Vec::new();
    write(&mut frame, RESIZE, &[0, 96, 0, 32]).await?;
    let (kind, bytes) = read(&mut frame.as_slice()).await?;
    assert_eq!(kind, RESIZE);
    assert_eq!(bytes, [0, 96, 0, 32]);
    Ok(())
}
