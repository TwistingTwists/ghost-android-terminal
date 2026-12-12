use anyhow::{Context, Result, ensure};
use ghost_link::*;
use portable_pty::{ChildKiller, CommandBuilder, MasterPty, PtySize, native_pty_system};
use std::{
    io::{Read, Write},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};
use tokio::sync::{broadcast, mpsc};

struct Screen {
    parser: vt100::Parser,
    changes: broadcast::Sender<Vec<u8>>,
    size: PtySize,
}
impl Screen {
    // Take the snapshot and subscribe under the same lock as process() + send().
    fn snapshot(&self) -> (Vec<u8>, broadcast::Receiver<Vec<u8>>) {
        let screen = self.parser.screen();
        let mut buf = Vec::new();
        buf.extend(self.size.cols.to_be_bytes());
        buf.extend(self.size.rows.to_be_bytes());
        buf.extend(b"\x1bc");
        if screen.alternate_screen() {
            buf.extend(b"\x1b[?1049h");
        }
        buf.extend(screen.state_formatted());
        (buf, self.changes.subscribe())
    }
}
pub struct Session {
    pub owner: String,
    pub pid: u32,
    pub generation: String,
    pub ended: Arc<AtomicBool>,
    writer_lock: tokio::sync::Mutex<()>,
    active_phone: Mutex<Option<tokio::sync::oneshot::Sender<()>>>,
    master: Mutex<Box<dyn MasterPty + Send>>,
    writer: mpsc::Sender<Vec<u8>>,
    killer: Mutex<Box<dyn ChildKiller + Send + Sync>>,
    screen: Arc<Mutex<Screen>>,
}
impl Session {
    pub fn open(owner: String) -> Result<Self> {
        let size = PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        };
        let pair = native_pty_system().openpty(size)?;
        let mut reader = pair.master.try_clone_reader()?;
        let mut sink = pair.master.take_writer()?;
        let mut cmd = CommandBuilder::new_default_prog();
        cmd.env("TERM", "xterm-256color");
        let mut child = pair.slave.spawn_command(cmd)?;
        drop(pair.slave);
        let pid = child.process_id().context("no PID")?;
        let killer = Mutex::new(child.clone_killer());
        let ended = Arc::new(AtomicBool::new(false));
        let done = ended.clone();
        let screen = Arc::new(Mutex::new(Screen {
            parser: vt100::Parser::new(24, 80, 0),
            changes: broadcast::channel(128).0,
            size,
        }));
        let output = screen.clone();
        thread::spawn(move || {
            let mut buf = [0; 8192];
            while let Ok(n) = reader.read(&mut buf) {
                if n == 0 {
                    break;
                }
                let mut state = output.lock().unwrap();
                state.parser.process(&buf[..n]);
                let _ = state.changes.send(buf[..n].to_vec());
            }
            done.store(true, Ordering::Release);
            let _ = output.lock().unwrap().changes.send(Vec::new());
        });
        thread::spawn(move || {
            let _ = child.wait();
        });
        let (writer, mut rx) = mpsc::channel::<Vec<u8>>(16);
        thread::spawn(move || {
            while let Some(bytes) = rx.blocking_recv() {
                if sink.write_all(&bytes).is_err() {
                    break;
                }
            }
        });
        Ok(Self {
            owner,
            pid,
            generation: nonce()?,
            ended,
            writer_lock: tokio::sync::Mutex::new(()),
            active_phone: Mutex::new(None),
            master: Mutex::new(pair.master),
            writer,
            killer,
            screen,
        })
    }
    pub fn terminate(&self) -> Result<()> {
        if !self.ended.load(Ordering::Acquire) {
            self.killer.lock().unwrap().kill()?;
        }
        self.ended.store(true, Ordering::Release);
        let _ = self.screen.lock().unwrap().changes.send(Vec::new());
        Ok(())
    }
    fn resize(&self, b: &[u8]) -> Result<()> {
        ensure!(b.len() == 4, "invalid resize");
        let cols = u16::from_be_bytes([b[0], b[1]]);
        let rows = u16::from_be_bytes([b[2], b[3]]);
        ensure!(
            (2..=300).contains(&cols) && (2..=150).contains(&rows),
            "invalid dimensions"
        );
        let mut state = self.screen.lock().unwrap();
        let size = PtySize {
            rows,
            cols,
            pixel_width: 0,
            pixel_height: 0,
        };
        self.master.lock().unwrap().resize(size)?;
        state.parser.screen_mut().set_size(rows, cols);
        state.size = size;
        Ok(())
    }
    pub async fn attach(&self, peer: &str, input: &mut Reader, out: &mut Writer) -> Result<()> {
        if peer == "local" {
            let Ok(_writer) = self.writer_lock.try_lock() else {
                return write(out, ERROR, b"Session already attached").await;
            };
            return self.interact(input, out).await;
        }
        ensure!(peer == self.owner, "Session unavailable");
        // Only the same authorized phone may supersede its previous connection.
        // Dropping its sender cancels the old task even during a blocked write.
        let (cancel, superseded) = tokio::sync::oneshot::channel();
        *self.active_phone.lock().unwrap() = Some(cancel);
        tokio::select! {
            biased;
            _ = superseded => Ok(()),
            result = async {
                let Ok(_writer) = tokio::time::timeout(Duration::from_secs(2), self.writer_lock.lock()).await else {
                    return write(out, ERROR, b"Session already attached").await;
                };
                self.interact(input, out).await
            } => result,
        }
    }

    async fn interact(&self, input: &mut Reader, out: &mut Writer) -> Result<()> {
        ensure!(!self.ended.load(Ordering::Acquire), "Session ended");
        let (snapshot, mut changes) = self.screen.lock().unwrap().snapshot();
        write(out, OK, self.generation.as_bytes()).await?;
        write(out, SNAPSHOT, &snapshot).await?;
        let (actions, mut events) = mpsc::channel(8);
        // Never cancel a partially read length prefix when terminal output arrives.
        let incoming = async {
            loop {
                let (kind, b) =
                    tokio::time::timeout(Duration::from_secs(40), read(input)).await??;
                match kind {
                    DATA => self.writer.send(b).await?,
                    RESIZE => self.resize(&b)?,
                    REFRESH | PING => actions.send(kind).await?,
                    DETACH => return Ok::<(), anyhow::Error>(()),
                    _ => anyhow::bail!("invalid input"),
                }
            }
        };
        let outgoing = async {
            loop {
                tokio::select! {
                    Some(kind)=events.recv()=>if kind==PING {write(out,PONG,&[]).await?}
                    else {
                        let (snapshot,next)=self.screen.lock().unwrap().snapshot();
                        changes=next;
                        write(out,SNAPSHOT,&snapshot).await?;
                    },
                    bytes=changes.recv()=> {
                        let bytes=bytes?;
                        if bytes.is_empty(){write(out,DETACH,&[]).await?; return Ok::<(),anyhow::Error>(())}
                        write(out,DATA,&bytes).await?;
                    }
                }
            }
        };
        tokio::select! {result=incoming=>result,result=outgoing=>result}
    }
}

#[test]
fn idle_alternate_screen_restores_cursor_style_and_wide_cells() {
    let mut screen = Screen {
        parser: vt100::Parser::new(24, 80, 0),
        changes: broadcast::channel(2).0,
        size: PtySize {
            rows: 24,
            cols: 80,
            pixel_width: 0,
            pixel_height: 0,
        },
    };
    screen
        .parser
        .process("\x1b[?1049h\x1b[5;8H\x1b[32m界TUI\x1b[?25l".as_bytes());
    let (bytes, mut changes) = screen.snapshot();
    let mut next = vt100::Parser::new(24, 80, 0);
    next.process(&bytes[4..]);
    assert!(next.screen().alternate_screen());
    assert!(next.screen().hide_cursor());
    assert_eq!(
        screen.parser.screen().cursor_position(),
        next.screen().cursor_position()
    );
    assert_eq!(screen.parser.screen().contents(), next.screen().contents());
    assert_eq!(screen.parser.screen().fgcolor(), next.screen().fgcolor());
    screen.changes.send(vec![1]).unwrap();
    assert_eq!(changes.try_recv().unwrap(), vec![1]);
}
