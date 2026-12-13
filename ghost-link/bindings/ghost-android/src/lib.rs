use anyhow::{Context, Result, ensure};
use ghost_link::{
    transport::{self, Node},
    *,
};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JString},
    sys::jstring,
};
use std::{
    os::{
        fd::{BorrowedFd, RawFd},
        unix::net::UnixStream,
    },
    time::Duration,
};
use tokio::{io::AsyncReadExt, time::timeout};

fn socket(fd: RawFd) -> Result<tokio::net::UnixStream> {
    ensure!(fd >= 0);
    // SAFETY: the Kotlin worker owns both descriptors until this native call returns.
    let stream = UnixStream::from(unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()?);
    stream.set_nonblocking(true)?;
    Ok(tokio::net::UnixStream::from_std(stream)?)
}
async fn bridge(
    link: &transport::Link,
    mut input: Reader,
    mut out: Writer,
    data: i32,
    ctrl: i32,
) -> Result<()> {
    let mut keys = socket(data)?;
    let (mut ops, mut display) = socket(ctrl)?.into_split();
    let render = async {
        loop {
            let (kind, b) = timeout(Duration::from_secs(27), read(&mut input)).await??;
            match kind {
                PONG => {
                    let (path, ms, up, down) = link.metrics();
                    let mut record = vec![path];
                    for n in [ms, up, down] {
                        record.extend(n.to_be_bytes());
                    }
                    write(&mut display, METRICS, &record).await?;
                }
                ERROR => anyhow::bail!("{}", String::from_utf8_lossy(&b)),
                DETACH => return Ok::<(), anyhow::Error>(()),
                DATA | SNAPSHOT | FULL | DELTA | HEAD => write(&mut display, kind, &b).await?,
                _ => anyhow::bail!("Session ended"),
            }
        }
    };
    let (tx, mut rx) = tokio::sync::mpsc::channel(8);
    let controls = async {
        loop {
            let (kind, b) = read(&mut ops).await?;
            ensure!(matches!(kind, DETACH | RESIZE | REFRESH));
            tx.send((kind, b)).await?;
        }
        #[allow(unreachable_code)]
        Ok::<(), anyhow::Error>(())
    };
    let send = async {
        let mut ping = tokio::time::interval(Duration::from_secs(8));
        let mut buf = [0; 8192];
        loop {
            tokio::select! {
                _=ping.tick()=>write(&mut out,PING,&[]).await?,
                Some((kind,b))=rx.recv()=>{
                    write(&mut out,kind,&b).await?;
                    if kind==DETACH {break}
                }
                n=keys.read(&mut buf)=>{
                    let n=n?;
                    if n==0 {break}
                    write(&mut out,DATA,&buf[..n]).await?;
                }
            }
        }
        Ok::<(), anyhow::Error>(())
    };
    tokio::select! {r=render=>r,r=controls=>r,r=send=>r}
}
async fn run(
    key: &[u8; 32],
    addr: &str,
    op: &str,
    id: &str,
    data: i32,
    ctrl: i32,
) -> Result<String> {
    let (id, cursor) = if matches!(op, "attach" | "create") {
        let mut parts = id.split(':');
        let id = parts.next().unwrap();
        let cursor = if let Some(generation) = parts.next() {
            Some(sync::Cursor {
                generation: generation.to_owned(),
                offset: parts.next().context("Missing revision")?.parse()?,
                cols: parts.next().context("Missing columns")?.parse()?,
                rows: parts.next().context("Missing rows")?.parse()?,
            })
        } else {
            None
        };
        (id, cursor)
    } else {
        (id, None)
    };
    let mut req = match op {
        "pair" => Request::Pair(id.into()),
        "create" | "attach" => Request::Sync {
            id: id.into(),
            create: op == "create",
            cursor,
        },
        "discover" => Request::Discover,
        "terminate" => Request::Terminate(id.into()),
        _ => anyhow::bail!("Invalid operation"),
    };
    let connecting = async {
        loop {
            let node = Node::client(key, addr).await?;
            let link = timeout(Duration::from_secs(15), node.dial(addr))
                .await
                .context("Host unreachable")??;
            let (mut r, mut w) = link.outgoing().await?;
            request(&mut w, &req).await?;
            let wait = if op == "pair" { 95 } else { 15 };
            let reply = timeout(Duration::from_secs(wait), response(&mut r))
                .await
                .context("Host did not respond")?;
            // Only an explicit pre-dispatch rejection by a legacy decoder permits
            // retrying a create. Never repeat a mutation on transport failure.
            if let Err(error) = &reply
                && matches!(req, Request::Sync { .. })
                && error.to_string().starts_with("unknown variant `Sync`")
            {
                link.close();
                node.close().await;
                req = if op == "create" {
                    Request::Create(id.into())
                } else {
                    Request::Attach(id.into())
                };
                continue;
            }
            break Ok::<_, anyhow::Error>((node, link, r, w, reply.context("Host response")?));
        }
    };
    // Kotlin sends no controls until the first snapshot. A closed UI during a
    // dial must cancel it before a stale attach can supersede a newer one.
    let (node, link, r, w, reply) = if ctrl >= 0 {
        let mut control = socket(ctrl)?;
        tokio::select! {
            biased;
            _ = control.read_u8() => anyhow::bail!("Attachment cancelled"),
            result = connecting => result?,
        }
    } else {
        connecting.await?
    };
    let result = async {
        if matches!(op, "create" | "attach") {
            bridge(&link, r, w, data, ctrl).await?
        }
        Ok(reply)
    }
    .await;
    link.close();
    node.close().await;
    result
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_local_ghostterm_link_LinkNative_call(
    mut env: JNIEnv,
    _this: JObject,
    secret: JByteArray,
    addr: JString,
    op: JString,
    id: JString,
    data: i32,
    ctrl: i32,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<_> {
        let key: [u8; 32] = env
            .convert_byte_array(&secret)?
            .try_into()
            .map_err(|_| anyhow::anyhow!("Invalid device key"))?;
        let addr: String = env.get_string(&addr)?.into();
        let op: String = env.get_string(&op)?.into();
        let id: String = env.get_string(&id)?.into();
        let value = match op.as_str() {
            "device" => transport::identity(&key),
            "host" => transport::host_id(&addr)?,
            _ => tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()?
                .block_on(run(&key, &addr, &op, &id, data, ctrl))?,
        };
        Ok(env.new_string(value)?.into_raw())
    }));
    let message = match result {
        Ok(Ok(s)) => return s,
        Ok(Err(e)) => format!("{e:#}"),
        Err(_) => "Ghost Link stopped".into(),
    };
    let _ = env.throw_new("java/io/IOException", message);
    std::ptr::null_mut()
}
