# Ghost Link on mobile

Draft for review · Android and ghostd · Based on local main 323161a (0.23.16)

## Outcome

Start a build on the Mac, send an artifact to the phone, walk out of Wi-Fi range and keep reading the build log. When connectivity returns, the shell should still be the same shell and the transfer should fetch only missing data. After the user leaves Link with no active work, the phone should stop maintaining unused connections.

Keep the native Ghost Link PTY protocol. SSH forwarding is deferred. A VPN, IP tunnelling, fleet management and unattended remote filesystem access are outside this release.

## Transport decision

Keep terminal input, output and session control on the existing reliable, ordered QUIC stream. A terminal escape sequence can span several writes. Losing one byte can change how the terminal interprets everything after it.

Give file data a separate reliable stream. A missing file packet then holds up delivery on that stream while terminal bytes can still arrive. Both streams share bandwidth and congestion limits. Bound file buffers, prioritize interactive writes and throttle file work under contention. QUIC can survive a route change. A dead connection still needs application-level recovery.

Rayfish carries IP packets in datagrams, where an inner protocol such as TCP can recover loss. Ghost owns recovery for two distinct kinds of state. The terminal uses its existing session identity and output cursor. Files use durable verified ranges. Never put file data in PTY history or replay keyboard input.

## 1. Stay attached through network changes

Today [LinkNetwork.kt](../app/src/main/java/dev/local/ghostterm/link/recovery/LinkNetwork.kt) tracks the default network, transport kind and address changes. Extend that observer and share its lifetime across active Link users, including transfers that outlive a screen.

- Compare transport, validation, reachability, addresses, routes, DNS and MTU per network. Ignore signal and bandwidth churn. Coalesce bursts into one path check. Discard callbacks from disposed observers and stale loss events for the previous network.
- Recheck the path even when Android retains the same network handle. Keep a healthy stream open. An Android validation failure alone cannot prove a local peer is unreachable.
- If the stream dies, show Reconnecting and preserve the reading position. Use one retry loop per peer with bounded backoff and jitter. Wake it promptly on a viable route. Respect explicit disconnect and the existing lock and authorization rules.
- Reattach to the same session using existing delta or full refresh rules. If the shell ended, say so. Never silently start another shell. Disable input while disconnected.

**Acceptance** Switch Wi-Fi to cellular and back during numbered output. Verify the same shell ID, no repeated commands and contiguous output within the replay window. Exercise a same-handle route change, a captive portal, a late loss callback and a journal overflow. Confirm the overflow uses full recovery. A hundred signal-only callbacks must trigger zero reconnects.

## 2. Send and receive a file

Proposed first release supports one active file per peer in either direction. Start from a paired host’s Files action on Android. For uploads, use the Android picker and show the host inbox destination. For downloads, let the host user explicitly offer a file through ghostd. Show the verified peer, filename, size and destination before acceptance. A shell attachment alone grants no file access.

| User sees | Required behaviour |
|---|---|
| Offered | Accept or decline before payload transfer. Older peers keep terminal access and see no unsupported file actions. |
| Transferring | Show verified bytes, total size, progress and Cancel. Keep the terminal usable. |
| Waiting for connection | Keep partial data across connection loss and app restart. Recheck pairing and source access before resuming. |
| Verifying | Check complete content against the offered digest. Publish only after verification. |
| Complete | Receiver confirms the saved file. Retry a lost receipt without creating a duplicate. |
| Needs attention | Explain a changed source, revoked permission, low storage or integrity failure. Offer a safe retry or discard. |

Bind each transfer to the authenticated peer, transfer ID, size and content hash. Persist the accepted offer and verified ranges in private storage. Request only missing ranges after reconnect. Reject mismatched content, path traversal and unauthorized destinations. Never overwrite an existing file without consent. Cancel or unpair stops work and clears partial data. If Android loses access to a source, ask the user to reselect it and verify its identity.

Evaluate Rayfish’s iroh-blobs approach against Ghost’s current Iroh version before selecting a library. Require explicit capability negotiation, bounded memory and peer authorization even when the content hash is known.

**Acceptance** Interrupt a 100 MiB file at 40%, restart the app and reconnect. Trace requested ranges to confirm verified chunks were skipped. Compare final digests in both directions. Repeat with a corrupt chunk, changed source, full disk, wrong peer and dropped receipt. No incomplete file may appear as complete.

## 3. Let unused mobile connections sleep

Rayfish suspends mesh links after roughly two minutes without outgoing traffic. A user reading build logs may send nothing for much longer. Track active work explicitly.

| Phone state | Policy |
|---|---|
| Attached reader, even with a silent shell | Keep the attachment eligible to receive output. No idle disconnect based on typing. |
| Active transfer | Keep transport available while execution is allowed. If Android suspends the app, checkpoint and resume when permitted. |
| Offline with pending work | Preserve state, suppress repeated dials while no route exists and wake on connectivity or user action. |
| No reader, transfer or pending user action | After a proposed 120 seconds, stop discovery polling and release unused peer and relay resources. Leave the host PTY running. |
| User returns | Cancel pending sleep, restore transport on demand and reconcile session and file state once. |

**Acceptance** Leave an attached shell untouched for ten minutes, then print a marker on the host. Confirm it appears without a tap. Detach and verify idle release, then reopen and attach to the same shell. Test screen-off, process death and a transfer starting as the idle timer fires. Background execution is best effort.

## Rollout and measurement

1. Ship callback filtering and recovery diagnostics first. Compare handoff recovery time, reconnect count and false reconnects against 0.23.16.
2. Add negotiated file transfers behind a feature flag. Compare median and p95 key-to-echo latency with and without a concurrent transfer on direct and relayed paths. Proposed gate is at most 20% p95 regression under matched conditions.
3. Enable idle release after testing every active-work exemption. Compare wakeups, idle bytes and battery use over matched 30-minute idle runs on the same phone. Require fewer idle wakeups and no lost active readers.

Record timings, byte counts, path type and reason codes only. Exclude terminal content, filenames, paths and keys. Test new Android with old ghostd and old Android with new ghostd before rollout.

## Decisions for review

- Default to prompting before continuing a large transfer on metered data. Choose the threshold after measuring typical artifacts.
- Propose a 24-hour retention window for abandoned partial files. Confirm the storage budget and expiry UX before implementation.
- Decide whether transfers must continue with the app backgrounded in the first release. The baseline promise is safe resume.

## Design references

Rayfish source paths in the local study include `NetworkChangeCallback.kt` for callback filtering, `src/daemon/idle_transport.rs` for idle release and `src/daemon/transfers.rs` for peer-bound transfers and interrupted pulls. Ghost’s implementation starts in [transport.rs](../ghost-link/crates/ghost-link/src/transport.rs) and [session.rs](../ghost-link/apps/ghostd/src/session.rs).
