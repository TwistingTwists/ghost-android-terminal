use super::screen::{HISTORY, overflow_bytes};
use super::*;
use tokio::io::AsyncReadExt;

fn sh_session(script: &str) -> Result<Arc<Session>> {
    let mut cmd = CommandBuilder::new("/bin/sh");
    cmd.arg("-c");
    cmd.arg(script);
    cmd.env("TERM", "xterm-256color");
    Ok(Arc::new(Session::open_command(
        cmd,
        "phone".into(),
        nonce()?,
    )?))
}

#[test]
fn screen_lock_priority_caller_not_starved_under_tight_reader_loop() {
    let lock = Arc::new(ScreenLock::new(Screen::new(PtySize {
        rows: 24,
        cols: 80,
        ..Default::default()
    })));
    let stop = Arc::new(AtomicBool::new(false));
    let reader_iters = Arc::new(AtomicUsize::new(0));
    let started = Arc::new(std::sync::Barrier::new(2));
    let l_reader = lock.clone();
    let s_reader = stop.clone();
    let iters_reader = reader_iters.clone();
    let started_reader = started.clone();
    // Saturate ScreenLock in a tight loop simulating continuous PTY scrolling + VT work
    // so lock_reader actually holds the lock during contention.
    let chunk = "\x1b[1;1H\n".repeat(512).into_bytes();
    let reader = thread::spawn(move || {
        started_reader.wait();
        while !s_reader.load(Ordering::Relaxed) {
            let mut st = l_reader.lock_reader();
            st.process(&chunk);
            iters_reader.fetch_add(1, Ordering::Release);
        }
    });

    started.wait();
    // Ensure reader is actively spinning before contending.
    while reader_iters.load(Ordering::Acquire) == 0 {
        thread::yield_now();
    }
    for _ in 0..20 {
        let before = reader_iters.load(Ordering::Acquire);
        let guard = lock.lock_priority();
        let after = reader_iters.load(Ordering::Acquire);
        let _ = guard.head();
        drop(guard);
        // Reader may finish at most its in-flight iteration (and at most one
        // edge-raced acquire before observing waiters > 0) before yielding.
        assert!(
            after - before <= 2,
            "priority caller starved across {} reader iterations",
            after - before
        );
        // Let reader advance at least one iteration before the next contention check.
        while reader_iters.load(Ordering::Acquire) == after {
            thread::yield_now();
        }
    }
    stop.store(true, Ordering::Relaxed);
    reader.join().unwrap();
}

/// Deterministically pause a test consumer until the PTY has advanced past
/// `target_head` (or exited), forcing >Journal::WINDOW lag without wall-clock sleeps.
async fn wait_for_journal_advance(session: &Session, target_head: u64) {
    loop {
        let notified = session.notify.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if session.journal_head.load(Ordering::Acquire) >= target_head
            || session.ended.load(Ordering::Acquire)
        {
            return;
        }
        notified.await;
    }
}

#[tokio::test]
async fn slow_consumer_survives_1mib_and_8mib_bursts_in_sync_and_legacy() -> Result<()> {
    for (size_bytes, label) in [(1024 * 1024usize, "1M"), (8 * 1024 * 1024usize, "8M")] {
        for is_sync in [true, false] {
            let marker = format!("__END_{label}_{is_sync}__");
            // Wait for one client input byte so attach completes before the burst starts.
            let script = format!(
                "dd bs=1 count=1 >/dev/null 2>&1; head -c {size_bytes} /dev/zero | tr '\\0' 'A'; printf '\\n{marker}\\n'"
            );
            let session = sh_session(&script)?;
            let (client_io, server_io) = tokio::io::duplex(16384);
            let (mut cr, mut cw) = tokio::io::split(client_io);
            let (sr, sw) = tokio::io::split(server_io);
            let s2 = session.clone();
            let server = tokio::spawn(async move {
                let mut r: Reader = Box::new(sr);
                let mut w: Writer = Box::new(sw);
                let mode = if is_sync {
                    AttachMode::Sync(None, true)
                } else {
                    AttachMode::Legacy
                };
                s2.attach("phone", &mut r, &mut w, mode).await
            });

            let (k1, _) = read(&mut cr).await?;
            assert_eq!(k1, OK);
            let (k2, initial) = read(&mut cr).await?;
            assert_eq!(k2, if is_sync { FULL } else { SNAPSHOT });
            write(&mut cw, DATA, b"\n").await?;

            let mut vt = vt100::Parser::new(24, 80, HISTORY);
            vt.process(if is_sync {
                &initial[56..]
            } else {
                &initial[4..]
            });

            // On 8 MiB, deterministically stall the consumer until the PTY has pushed
            // >Journal::WINDOW bytes ahead, guaranteeing real mid-stream lag resync.
            if size_bytes > sync::WINDOW {
                wait_for_journal_advance(&session, (sync::WINDOW + 256 * 1024) as u64).await;
            }

            let mut data_frames = 0usize;
            let mut resyncs = 0usize;
            let mut max_data_frame = 0usize;
            let mut total_bytes = 0usize;
            let got_detach = tokio::time::timeout(Duration::from_secs(20), async {
                loop {
                    let (kind, payload) = read(&mut cr).await?;
                    match kind {
                        DATA => {
                            data_frames += 1;
                            max_data_frame = max_data_frame.max(payload.len());
                            total_bytes += payload.len();
                            vt.process(&payload);
                        }
                        FULL => {
                            assert!(is_sync, "Legacy client must never receive FULL");
                            assert_eq!(payload[0] & 1, 1, "mid-stream FULL must set gap bit");
                            resyncs += 1;
                            vt = vt100::Parser::new(24, 80, HISTORY);
                            vt.process(&payload[56..]);
                        }
                        SNAPSHOT => {
                            assert!(!is_sync, "Sync client must not receive SNAPSHOT");
                            resyncs += 1;
                            vt = vt100::Parser::new(24, 80, HISTORY);
                            vt.process(&payload[4..]);
                        }
                        DETACH => break Ok::<_, anyhow::Error>(true),
                        ERROR => panic!(
                            "unexpected ERROR during {label} (sync={is_sync}): {}",
                            String::from_utf8_lossy(&payload)
                        ),
                        other => panic!("unexpected frame {other}"),
                    }
                }
            })
            .await??;
            assert!(got_detach, "expected clean DETACH after {label} burst");
            if size_bytes > sync::WINDOW {
                assert!(
                    resyncs >= 1,
                    "expected at least one seamless resync on stalled 8 MiB burst (sync={is_sync})"
                );
            }
            assert!(
                vt.screen().contents().contains(&marker),
                "final screen missing {marker} for {label} sync={is_sync} (frames={data_frames} bytes={total_bytes} resyncs={resyncs})"
            );
            assert!(max_data_frame <= DATA_CHUNK);
            tokio::time::timeout(Duration::from_secs(2), server).await???;
            let _ = session.terminate();
        }
    }
    Ok(())
}

#[tokio::test]
async fn burst_before_pty_exit_drains_all_bytes_before_detach() -> Result<()> {
    let marker = "__EXACT_512K_TAIL__";
    // Wait for one client input byte so the attach completes before the 512 KiB burst.
    let script = format!(
        "dd bs=1 count=1 >/dev/null 2>&1; head -c 524288 /dev/zero | tr '\\0' 'Z'; printf '{marker}'"
    );
    let session = sh_session(&script)?;
    let (client_io, server_io) = tokio::io::duplex(65536);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);
    write(&mut cw, DATA, b"\n").await?;

    let mut received = Vec::new();
    let mut frames = 0usize;
    tokio::time::timeout(Duration::from_secs(10), async {
        loop {
            let (kind, payload) = read(&mut cr).await?;
            match kind {
                DATA => {
                    frames += 1;
                    received.extend_from_slice(&payload);
                }
                DETACH => break Ok::<_, anyhow::Error>(()),
                other => panic!("unexpected frame {other}"),
            }
        }
    })
    .await??;
    let z_count = received.iter().filter(|&&b| b == b'Z').count();
    assert_eq!(z_count, 524288);
    assert!(received.ends_with(marker.as_bytes()));
    assert!(frames > 0);
    tokio::time::timeout(Duration::from_secs(2), server).await???;
    let _ = session.terminate();
    Ok(())
}

#[tokio::test]
async fn ping_resize_refresh_and_attach_stay_responsive_under_continuous_flood() -> Result<()> {
    let session = sh_session("yes '0123456789abcdef0123456789abcdef0123456789abcdef'")?;
    let (client_io, server_io) = tokio::io::duplex(65536);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);

    let (pong_tx, mut pong_rx) = mpsc::unbounded_channel::<u64>();
    let (full_tx, mut full_rx) = mpsc::unbounded_channel::<u64>();
    let (ready_tx, ready_rx) = tokio::sync::oneshot::channel::<()>();
    let reader = tokio::spawn(async move {
        let mut ready_tx = Some(ready_tx);
        let mut seen_data = 0usize;
        let mut last_head = 0u64;
        while let Ok((kind, payload)) = read(&mut cr).await {
            match kind {
                DATA => {
                    seen_data += payload.len();
                    if seen_data >= 32768
                        && let Some(tx) = ready_tx.take()
                    {
                        let _ = tx.send(());
                    }
                }
                HEAD => {
                    last_head = u64::from_be_bytes(payload.try_into().unwrap());
                }
                PONG => {
                    let _ = pong_tx.send(last_head);
                }
                FULL => {
                    let offset = u64::from_be_bytes(payload[1..9].try_into().unwrap());
                    let _ = full_tx.send(offset);
                }
                DETACH => break,
                ERROR => panic!("unexpected ERROR: {}", String::from_utf8_lossy(&payload)),
                _ => {}
            }
        }
    });

    // Wait until flood is confirmed flowing.
    tokio::time::timeout(Duration::from_secs(3), ready_rx).await??;

    // PING must answer with monotonic HEAD + PONG promptly during continuous flood.
    let mut prev_head = 0u64;
    for _ in 0..5 {
        write(&mut cw, PING, &[]).await?;
        let head = tokio::time::timeout(Duration::from_secs(2), pong_rx.recv())
            .await?
            .expect("pong");
        assert!(head >= prev_head && head > 0);
        prev_head = head;
    }

    // RESIZE + PING must complete promptly during continuous flood.
    write(&mut cw, RESIZE, &[0, 100, 0, 30]).await?;
    write(&mut cw, PING, &[]).await?;
    let _ = tokio::time::timeout(Duration::from_secs(2), pong_rx.recv())
        .await?
        .expect("pong after resize");

    // REFRESH must return a FULL frame promptly during continuous flood.
    while full_rx.try_recv().is_ok() {}
    write(&mut cw, REFRESH, &[]).await?;
    let offset = tokio::time::timeout(Duration::from_secs(2), full_rx.recv())
        .await?
        .expect("full after refresh");
    assert!(offset >= prev_head);

    // Superseding attach from same owner must preempt the busy stream cleanly.
    let (c2, s2_io) = tokio::io::duplex(65536);
    let (mut cr2, mut cw2) = tokio::io::split(c2);
    let (sr2, sw2) = tokio::io::split(s2_io);
    let s3 = session.clone();
    let server2 = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr2);
        let mut w: Writer = Box::new(sw2);
        s3.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
            .await??
            .0,
        OK
    );
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
            .await??
            .0,
        FULL
    );

    // First attach must report takeover so a client can stop reconnecting.
    let taken_over = tokio::time::timeout(Duration::from_secs(2), server)
        .await??
        .expect_err("superseded attach must fail with takeover");
    assert_eq!(taken_over.to_string(), "Session taken over");
    reader.abort();

    // Clean client DETACH on the superseding connection.
    write(&mut cw2, DETACH, &[]).await?;
    tokio::time::timeout(Duration::from_secs(2), server2).await???;
    session.terminate()?;
    Ok(())
}

#[tokio::test]
async fn alt_screen_mid_burst_end_to_end_sync_and_legacy() -> Result<()> {
    for is_sync in [true, false] {
        // Wait for one input byte so attach finishes first, burst >1.5 MiB, then enter alt-screen.
        let script = "dd bs=1 count=1 >/dev/null 2>&1; head -c 1600000 /dev/zero | tr '\\0' 'Q'; printf '\\033[?1049h\\033[3;5HALT_E2E_OK'";
        let session = sh_session(script)?;
        let (client_io, server_io) = tokio::io::duplex(8192);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            let mode = if is_sync {
                AttachMode::Sync(None, true)
            } else {
                AttachMode::Legacy
            };
            s2.attach("phone", &mut r, &mut w, mode).await
        });

        assert_eq!(read(&mut cr).await?.0, OK);
        let (k_init, init) = read(&mut cr).await?;
        assert_eq!(k_init, if is_sync { FULL } else { SNAPSHOT });
        write(&mut cw, DATA, b"\n").await?;
        let mut vt = vt100::Parser::new(24, 80, HISTORY);
        vt.process(if is_sync { &init[56..] } else { &init[4..] });

        // Stall consumer until the PTY has pushed the entire 1.6 MiB + alt-screen past WINDOW.
        wait_for_journal_advance(&session, 1_600_000).await;

        let mut resyncs = 0usize;
        tokio::time::timeout(Duration::from_secs(15), async {
            loop {
                let (kind, payload) = read(&mut cr).await?;
                match kind {
                    DATA => vt.process(&payload),
                    FULL => {
                        assert!(is_sync, "Legacy client must never receive FULL");
                        assert_eq!(payload[0] & 1, 1);
                        resyncs += 1;
                        vt = vt100::Parser::new(24, 80, HISTORY);
                        vt.process(&payload[56..]);
                    }
                    SNAPSHOT => {
                        assert!(!is_sync, "Sync client must not receive SNAPSHOT");
                        resyncs += 1;
                        vt = vt100::Parser::new(24, 80, HISTORY);
                        vt.process(&payload[4..]);
                    }
                    DETACH => break Ok::<_, anyhow::Error>(()),
                    ERROR => panic!("unexpected ERROR: {}", String::from_utf8_lossy(&payload)),
                    other => panic!("unexpected frame {other}"),
                }
            }
        })
        .await??;
        assert!(
            resyncs >= 1,
            "expected mid-stream resync on >1 MiB alt-screen burst (sync={is_sync})"
        );
        assert!(
            vt.screen().alternate_screen(),
            "expected alternate screen restored (sync={is_sync}, resyncs={resyncs})"
        );
        assert!(
            vt.screen().contents().contains("ALT_E2E_OK"),
            "expected alt-screen content (sync={is_sync}, resyncs={resyncs})"
        );
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        let _ = session.terminate();
    }
    Ok(())
}

#[tokio::test]
async fn dropped_transport_mid_backpressured_burst_releases_lock_for_reconnect() -> Result<()> {
    let session = sh_session("yes '0123456789abcdef0123456789abcdef'")?;
    let (client_io, server_io) = tokio::io::duplex(4096);
    let (mut cr, cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    let server1 = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);
    // Read one DATA frame, then abruptly drop the transport while server is backpressured.
    assert_eq!(read(&mut cr).await?.0, DATA);
    drop(cr);
    drop(cw);

    let res1 = tokio::time::timeout(Duration::from_secs(2), server1).await??;
    assert!(res1.is_err(), "dropped transport must exit with IO error");

    // Reconnect immediately and verify writer_lock and ScreenLock are completely healthy.
    let (c2, s2_io) = tokio::io::duplex(65536);
    let (mut cr2, mut cw2) = tokio::io::split(c2);
    let (sr2, sw2) = tokio::io::split(s2_io);
    let s3 = session.clone();
    let server2 = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr2);
        let mut w: Writer = Box::new(sw2);
        s3.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
            .await??
            .0,
        OK
    );
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr2))
            .await??
            .0,
        FULL
    );
    write(&mut cw2, DETACH, &[]).await?;
    tokio::time::timeout(Duration::from_secs(2), server2).await???;
    session.terminate()?;
    Ok(())
}

fn inject_pty_bytes(session: &Session, bytes: &[u8]) {
    {
        let mut state = session.screen.lock_reader();
        state.process(bytes);
        session.journal_head.store(state.head(), Ordering::Release);
    }
    session.notify.notify_waiters();
}

#[tokio::test]
async fn interactive_single_keystroke_sends_immediately_without_coalesce_delay() -> Result<()> {
    let session = sh_session("exec cat >/dev/null")?;
    let (client_io, server_io) = tokio::io::duplex(16384);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    // Use a large coalesce window (500 ms) so any unintended wait is unmistakably visible.
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.interact_with_coalesce(
            &mut r,
            &mut w,
            AttachMode::Sync(None, true),
            Duration::from_millis(500),
        )
        .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);

    // First output after attach (idle) must send immediately without waiting 500 ms.
    inject_pty_bytes(&session, b"a");
    let (kind, payload) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(kind, DATA);
    assert_eq!(payload, b"a");

    // Sending client input (DATA) also clears any active coalesce window so an immediate
    // keystroke echo does not wait for the 500 ms follow-up window.
    write(&mut cw, DATA, b"b").await?;
    let (kind2, payload2) =
        tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(kind2, DATA);
    assert_eq!(payload2, b"b");

    write(&mut cw, DETACH, &[]).await?;
    tokio::time::timeout(Duration::from_secs(2), server).await???;
    session.terminate()?;
    Ok(())
}

#[tokio::test(start_paused = true)]
async fn small_write_burst_coalesces_wire_frames_and_screen_locks() -> Result<()> {
    let session = sh_session("exec cat >/dev/null")?;
    let (client_io, server_io) = tokio::io::duplex(262144);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);

    let locks_before = session.screen.priority_locks.load(Ordering::Relaxed);
    let writes = 2_000usize;
    let chunk_len = 64usize;
    let total_expected = writes * chunk_len;

    // Feed 2,000 x 64 B writes (128 KiB) paced across several coalesce windows while the client drains.
    let producer_session = session.clone();
    let producer = tokio::spawn(async move {
        let payload = vec![b'x'; chunk_len];
        for i in 0..writes {
            inject_pty_bytes(&producer_session, &payload);
            if i % 250 == 249 {
                tokio::time::advance(Duration::from_millis(1)).await;
            } else {
                tokio::task::yield_now().await;
            }
        }
    });

    let mut data_frames = 0usize;
    let mut received = 0usize;
    tokio::time::timeout(Duration::from_secs(5), async {
        while received < total_expected {
            let (kind, payload) = read(&mut cr).await?;
            assert_eq!(kind, DATA);
            data_frames += 1;
            received += payload.len();
        }
        Ok::<_, anyhow::Error>(())
    })
    .await??;
    producer.await?;

    let locks_used = session.screen.priority_locks.load(Ordering::Relaxed) - locks_before;
    assert_eq!(received, total_expected);
    // 2,000 tiny writes should coalesce into dramatically fewer wire frames & locks (>30x reduction).
    assert!(
        data_frames <= 60,
        "expected <= 60 coalesced wire DATA frames for 2,000 x 64 B writes, got {data_frames}"
    );
    assert!(
        locks_used <= 65,
        "expected <= 65 priority ScreenLock acquisitions, got {locks_used}"
    );

    write(&mut cw, DETACH, &[]).await?;
    tokio::time::timeout(Duration::from_secs(2), server).await???;
    session.terminate()?;
    Ok(())
}

#[tokio::test]
async fn coalesce_wait_interrupted_immediately_by_control_chunk_and_session_end() -> Result<()> {
    let session = sh_session("exec cat >/dev/null")?;
    let (client_io, server_io) = tokio::io::duplex(262144);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    // Large 500 ms window makes any un-interrupted sleep immediately fail the 100 ms timeouts.
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.interact_with_coalesce(
            &mut r,
            &mut w,
            AttachMode::Sync(None, true),
            Duration::from_millis(500),
        )
        .await
    });

    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);

    // 1. Prime last_data_send with an immediate idle write, then enqueue a small follow-up
    //    that enters the 500 ms coalesce wait.
    inject_pty_bytes(&session, b"first");
    assert_eq!(read(&mut cr).await?, (DATA, b"first".to_vec()));
    inject_pty_bytes(&session, b"pending-1");
    tokio::task::yield_now().await;

    // 2. PING must interrupt the 500 ms coalesce wait immediately and reply with HEAD + PONG.
    write(&mut cw, PING, &[]).await?;
    let (k_head, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    let (k_pong, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(k_head, HEAD);
    assert_eq!(k_pong, PONG);

    // 3. REFRESH must interrupt the 500 ms coalesce wait immediately and reply with FULL.
    write(&mut cw, REFRESH, &[]).await?;
    let (k_full, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(k_full, FULL);

    // 4. Re-enter the 500 ms coalesce wait, then push >= DATA_CHUNK (64 KiB): must flush immediately.
    inject_pty_bytes(&session, b"prime-chunk");
    assert_eq!(read(&mut cr).await?, (DATA, b"prime-chunk".to_vec()));
    inject_pty_bytes(&session, b"small");
    tokio::task::yield_now().await;
    inject_pty_bytes(&session, &vec![b'B'; DATA_CHUNK]);
    let (k_big, big_payload) =
        tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(k_big, DATA);
    assert_eq!(big_payload.len(), DATA_CHUNK);

    // 5. Remaining 5 bytes ("B"*5) are now inside the 500 ms coalesce wait; RESIZE must interrupt
    //    and flush immediately.
    write(&mut cw, RESIZE, &[0, 90, 0, 30]).await?;
    let (k_tail, tail_payload) =
        tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
    assert_eq!(k_tail, DATA);
    assert_eq!(tail_payload, b"BBBBB");

    // 6. Re-enter the 500 ms coalesce wait, then terminate the session: must interrupt immediately,
    //    drain the pending tail bytes, and send DETACH.
    inject_pty_bytes(&session, b"prime-end");
    assert_eq!(read(&mut cr).await?, (DATA, b"prime-end".to_vec()));
    inject_pty_bytes(&session, b"final-tail");
    tokio::task::yield_now().await;
    session.terminate()?;

    let mut tail_after_end = Vec::new();
    tokio::time::timeout(Duration::from_millis(150), async {
        loop {
            let (kind, payload) = read(&mut cr).await?;
            match kind {
                DATA => tail_after_end.extend_from_slice(&payload),
                DETACH => break Ok::<_, anyhow::Error>(()),
                other => anyhow::bail!("unexpected frame {other}"),
            }
        }
    })
    .await??;
    assert_eq!(tail_after_end, b"final-tail");
    tokio::time::timeout(Duration::from_secs(2), server).await???;
    Ok(())
}

#[tokio::test]

async fn explicit_refresh_restores_full_history_after_live_overflow() -> Result<()> {
    let flood = overflow_bytes();
    let session = sh_session("exec cat >/dev/null")?;
    let (client_io, server_io) = tokio::io::duplex(512 * 1024);
    let (mut cr, mut cw) = tokio::io::split(client_io);
    let (sr, sw) = tokio::io::split(server_io);
    let s2 = session.clone();
    let server = tokio::spawn(async move {
        let mut r: Reader = Box::new(sr);
        let mut w: Writer = Box::new(sw);
        s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
            .await
    });
    assert_eq!(read(&mut cr).await?.0, OK);
    assert_eq!(read(&mut cr).await?.0, FULL);

    // Inject > Journal::WINDOW with >2,000 lines in one shot so the stream overflows immediately.
    inject_pty_bytes(&session, &flood);
    inject_pty_bytes(&session, &flood);
    let (k_ovf, ovf_payload) =
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr)).await??;
    assert_eq!(k_ovf, FULL);
    assert_eq!(ovf_payload[0] & 1, 1);
    assert!(
        ovf_payload.len() < 12_000,
        "expected visible-only overflow FULL < 12 KiB, got {} B",
        ovf_payload.len()
    );

    // Request explicit REFRESH and confirm it restores the full 2,000-row scrollback.
    write(&mut cw, REFRESH, &[]).await?;
    let (k_ref, ref_payload) =
        tokio::time::timeout(Duration::from_secs(2), read(&mut cr)).await??;
    assert_eq!(k_ref, FULL);
    assert_eq!(
        ref_payload[0] & 1,
        0,
        "explicit REFRESH must not set cursor_lost"
    );
    assert_eq!(
        ref_payload[0] & 2,
        2,
        "explicit REFRESH must report truncated 2,000-row history"
    );
    assert!(
        ref_payload.len() > 100_000,
        "expected explicit REFRESH FULL > 100 KiB, got {} B",
        ref_payload.len()
    );
    let mut ref_vt = vt100::Parser::new(24, 80, HISTORY);
    ref_vt.process(&ref_payload[56..]);
    ref_vt.screen_mut().set_scrollback(HISTORY);
    assert_eq!(ref_vt.screen().scrollback(), HISTORY);

    write(&mut cw, DETACH, &[]).await?;
    tokio::time::timeout(Duration::from_secs(2), server).await???;
    session.terminate()?;
    Ok(())
}

#[tokio::test]
async fn sustained_flood_paces_overflow_resyncs_and_control_events_interrupt_immediately()
-> Result<()> {
    let mut flood = Vec::with_capacity(sync::WINDOW + 65536);
    let line = b"flood-row-0123456789abcdef0123456789abcdef0123456789abcdef0123456789\r\n";
    while flood.len() < sync::WINDOW + 65536 {
        flood.extend_from_slice(line);
    }

    // Part A: Sustained overflow flood with default 16 ms resync pacing caps consecutive FULL rate.
    {
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(262144);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.attach("phone", &mut r, &mut w, AttachMode::Sync(None, true))
                .await
        });
        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        tokio::time::pause();
        inject_pty_bytes(&session, &flood);
        let (kind, first) = tokio::time::timeout(Duration::from_millis(5), read(&mut cr)).await??;
        assert_eq!(kind, FULL);
        assert_eq!(first[0] & 1, 1);
        assert!(first.len() < 12_000);

        // Nine more overflows must collapse into a single frame at the 16 ms deadline.
        for _ in 0..9 {
            inject_pty_bytes(&session, &flood);
            tokio::task::yield_now().await;
        }
        inject_pty_bytes(&session, b"PACED-FINAL-MARKER\r\n");
        assert!(
            tokio::time::timeout(Duration::from_millis(14), cr.read_u8())
                .await
                .is_err()
        );
        let (kind, full) = tokio::time::timeout(Duration::from_millis(4), read(&mut cr)).await??;
        assert_eq!(kind, FULL);
        assert_eq!(full[0] & 1, 1);
        assert!(full.len() < 12_000);
        let mut last_vt = vt100::Parser::new(24, 80, HISTORY);
        last_vt.process(&full[56..]);
        assert!(last_vt.screen().contents().contains("PACED-FINAL-MARKER"));
        tokio::time::resume();
        write(&mut cw, DETACH, &[]).await?;
        tokio::time::timeout(Duration::from_secs(2), server).await???;
        session.terminate()?;
    }

    // Part B: Large 400 ms resync pace window proves PING, REFRESH, RESIZE, and terminate()
    // interrupt the overflow pacing wait immediately (<100 ms).
    {
        let session = sh_session("exec cat >/dev/null")?;
        let (client_io, server_io) = tokio::io::duplex(262144);
        let (mut cr, mut cw) = tokio::io::split(client_io);
        let (sr, sw) = tokio::io::split(server_io);
        let s2 = session.clone();
        let server = tokio::spawn(async move {
            let mut r: Reader = Box::new(sr);
            let mut w: Writer = Box::new(sw);
            s2.interact_with_windows(
                &mut r,
                &mut w,
                AttachMode::Sync(None, true),
                Duration::ZERO,
                Duration::from_millis(400),
            )
            .await
        });
        assert_eq!(read(&mut cr).await?.0, OK);
        assert_eq!(read(&mut cr).await?.0, FULL);

        // 1. First overflow sends immediately and arms the 400 ms resync pacing window.
        inject_pty_bytes(&session, &flood);
        let (k1, p1) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k1, FULL);
        assert_eq!(p1[0] & 1, 1);

        // 2. Second overflow enters the 400 ms pacing wait.
        inject_pty_bytes(&session, &flood);
        tokio::task::yield_now().await;

        // 3. PING must interrupt the 400 ms wait immediately with HEAD + PONG.
        write(&mut cw, PING, &[]).await?;
        let (k_head, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        let (k_pong, _) = tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_head, HEAD);
        assert_eq!(k_pong, PONG);

        // 4. REFRESH must interrupt the 400 ms wait immediately with a full-history FULL (gap bit 0).
        write(&mut cw, REFRESH, &[]).await?;
        let (k_ref, p_ref) =
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_ref, FULL);
        assert_eq!(p_ref[0] & 1, 0);

        // 5. Re-arm the 400 ms pacing window and verify client DATA keystroke interrupts
        //    the pacing wait immediately (< 100 ms) and flushes the pending overflow FULL.
        inject_pty_bytes(&session, &flood);
        assert_eq!(
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr))
                .await??
                .0,
            FULL
        );
        inject_pty_bytes(&session, &flood);
        inject_pty_bytes(&session, b"AFTER-KEYSTROKE-INTERRUPT\r\n");
        tokio::task::yield_now().await;
        write(&mut cw, DATA, b"k").await?;
        let (k_key, p_key) =
            tokio::time::timeout(Duration::from_millis(100), read(&mut cr)).await??;
        assert_eq!(k_key, FULL);
        assert_eq!(p_key[0] & 1, 1);
        let mut key_vt = vt100::Parser::new(24, 80, HISTORY);
        key_vt.process(&p_key[56..]);
        assert!(
            key_vt
                .screen()
                .contents()
                .contains("AFTER-KEYSTROKE-INTERRUPT")
        );

        // 6. Re-enter the 400 ms pacing window (last_resync was just armed by k_key),
        //    push another overflow, and verify RESIZE interrupts immediately with updated geometry.
        inject_pty_bytes(&session, &flood);
        tokio::task::yield_now().await;
        write(&mut cw, RESIZE, &[0, 96, 0, 30]).await?;
        let p_rsz = tokio::time::timeout(Duration::from_millis(100), async {
            loop {
                let (kind, payload) = read(&mut cr).await?;
                if kind == FULL {
                    return Ok::<_, anyhow::Error>(payload);
                }
                assert_eq!(kind, DATA);
            }
        })
        .await??;
        assert_eq!(u16::from_be_bytes([p_rsz[52], p_rsz[53]]), 96);
        assert_eq!(u16::from_be_bytes([p_rsz[54], p_rsz[55]]), 30);

        // 7. Re-enter the 400 ms pacing window (last_resync was just armed by k_rsz),
        //    push another overflow + tail marker, then terminate(): must interrupt immediately,
        //    deliver the final FULL frame, and send DETACH.
        inject_pty_bytes(&session, &flood);
        inject_pty_bytes(&session, b"EOF-INTERRUPT-MARKER\r\n");
        tokio::task::yield_now().await;
        session.terminate()?;

        let mut final_vt = vt100::Parser::new(30, 96, HISTORY);
        tokio::time::timeout(Duration::from_millis(150), async {
            loop {
                let (kind, payload) = read(&mut cr).await?;
                match kind {
                    FULL => {
                        final_vt = vt100::Parser::new(30, 96, HISTORY);
                        final_vt.process(&payload[56..]);
                    }
                    DATA => final_vt.process(&payload),
                    DETACH => break Ok::<_, anyhow::Error>(()),
                    other => anyhow::bail!("unexpected frame {other}"),
                }
            }
        })
        .await??;
        assert!(
            final_vt
                .screen()
                .contents()
                .contains("EOF-INTERRUPT-MARKER")
        );
        tokio::time::timeout(Duration::from_secs(2), server).await???;
    }
    Ok(())
}
