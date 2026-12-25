# Ghost Link host releases

## 0.24.10 · 2026-12-25

- Support multi-file outgoing offer queues (`ghostctl offer DEVICE FILE [FILE ...]` and repeated `ghostctl offer` runs) up to 24 files and 1 GiB unique bytes per peer, backed by content-addressed `offers/<hash>` snapshots and atomic `offers.json`.
- Add `files::Action::ListAll` and `Request::WatchAllOffers` while keeping legacy `Action::List`, `Request::WatchOffers`, `offer.json`, and `outgoing` synced to the newest offer so older Android clients continue working unchanged.
- Split short-lived `offers.lock` from long-lived `transfer.lock` so offering, listing, and declining work concurrently with active downloads, and clear `offers.json` + `offers/` on `ghostctl revoke`. Finish open shells before restarting `ghostd`.

## 0.24.9 · 2026-12-25

- Push incoming `ghostctl offer DEVICE FILE` updates live to connected Android clients over `Request::WatchOffers` and local `Request::OfferNotify`, without blocking `transfer.lock` or active file transfers.
- Deduplicate unchanged offer payloads, supersede stale watchers per peer, and clear watch state immediately on `ghostctl revoke` or `Decline`.
- Older Android clients continue to work unchanged; newer Ghost Terminal 0.26.0 falls back to 30-second foreground polling against older `ghostd`. Finish open shells before restarting `ghostd`.

## 0.24.8 · 2026-12-20

- Run `ghost tunnel PORT` from Herdr or tmux. The CLI can find a single remote shell through the local daemon, prompt when several are running, or target a shell with `--session ID`.
- Ghost Terminal 0.24.13 can open several tunnels at once. The CLI reports the actual port on Android. Use `ghost tunnel 8791 --local 9001` to require port 9001 without displacing another tunnel.
- Finish open shells before restarting ghostd. Existing pairings remain valid. Automatic allocation still works on older daemons.

## 0.24.7 · 2026-12-20

- Keep both files when a phone sends different contents under the same name. The host adds a number before the extension and reuses identical copies on retry.
- Preserve interrupted transfers and check inbox limits before saving a numbered copy.
- This release includes the local network discovery changes from 0.24.6. Finish open shells before restarting ghostd. Pairings survive the restart.

## 0.24.6 · 2026-12-19

- Advertise the host on the local network using mDNS so paired clients can find it when its IP or port changes. Invitations use the current endpoint addresses. The host still checks the paired identity before granting access.
- Finish any open shells before restarting ghostd. Existing pairings remain valid.

## 0.24.4 · 2026-12-17

- Add session-aware port forwarding (GT-26) with `ghost tunnel PORT` inside a remote Ghost Link shell, authenticating the shell's `GHOST_LINK_SESSION` and `GHOST_LINK_GENERATION` locally with `ghostd` and reusing `ghost/forward/1`.
- Couple tunnel grants to the `ghost tunnel` control stream, shell exit, `ghostctl stop-preview` / `stop-forward`, and `ghostctl revoke` with non-clobbering cleanup and zero secret output.

## 0.24.3 · 2026-12-17

- Add generic desktop TCP port forwarding (GT-25) with `ghostctl forward PORT [DEVICE]`, `ghostctl stop-forward PORT`, and `ghost forward NAME PORT [--local PORT]` (or `LOCAL:REMOTE`) over `ghost/forward/1`.
- Bind forwarded ports strictly to `127.0.0.1` after host authorization, enforce bounded stream concurrency (`<= 32`), and tear down listeners and active streams cleanly on `Ctrl+C` or `stop-forward`.

## 0.24.2 · 2026-12-17

- Add two-word pairing codes (GT-24) with `ghostctl pair --code`, `ghostctl invite --code`, `ghost pair NAME [--code]`, and two-word code lookup in Android **Pair host**.
- Exchange the invitation once over an ephemeral, 120-second single-use Iroh rendezvous (`ghost/pair-code/1`) while preserving full host/device ID comparison and explicit 90-second host approval.

## 0.24.1 · 2026-12-17

- Add `ghost doctor [--json] [NAME]` (GT-23) to check local `ghostd` status, read-only desktop pairing state, host reachability and authorization, and direct vs. relayed Iroh path with RTT without printing secrets.
- Add `Link::path_summary()`, `RouteKind`, and `PathSummary` in `ghost-link`, and extract shared secret-redacting error sanitization for desktop pairing and diagnostics.

## 0.24.0 · 2026-12-17

- Harden `ghost` reconnect backoff and failure cap using observed post-attach terminal traffic (`DATA`/`PONG`), and retry transient stream-open failures while resuming while still failing immediately on explicit host rejections.
- Move desktop session lock files into the private `0700` `desktop/locks/` store with symlink checks before starting Iroh networking, and close Iroh nodes cleanly on exit.
- Keep `ghost-tty` draining remote output after piped stdin hits EOF and flush bytes typed before `Ctrl+]` prior to detaching.

## 0.23.23 · 2026-12-15

- Pair a Mac or Linux desktop with an existing host and resume named shells using `ghost`.
- Support remote command execution for `ghost-rsh`.

## 0.23.22 · 2026-12-14

- Grant one paired phone a temporary HTTP preview with `ghostctl preview PORT [DEVICE_ID]`. Review grants with `ghostctl list` and close active connections with `ghostctl stop-preview PORT`.

## 0.23.20 · 2026-12-14

- Resume interrupted image uploads to the same shell by pasting the same image. Check the saved prefix and reuse verified files on retry.
- List host image usage with `ghostd images`. Remove one saved image or checkpoint with `ghostd images --remove NAME`.
- Use `ghostd upgrade --check`, `ghostd upgrade` or `ghostd upgrade --rollback`. Running shells keep their original daemon until manual restart.
- Pace file traffic briefly during terminal input.

## 0.23.18 · 2026-12-13

- Offer one file to a paired phone with `ghostctl offer PHONE_ID FILE`. Receive phone uploads in the per-device inbox.
- Interrupted transfers resume from a checked prefix on a dedicated QUIC stream. Existing terminal clients remain compatible.

## 0.23.15 · 2026-12-13

- Ghost Terminal 0.23.15 can paste images into a paired shell. The host checks the device, shell owner and generation, verifies the transferred bytes and returns the saved path.
- Files stay under ~/.ghost-link/pasted-images by default. Each image can be up to 64 MiB. Remove old files when the folder reaches 256 MiB or 256 files.
- Existing pairings and text paste remain compatible. Restarting ghostd ends its running shells. Finish your work before upgrading.

## 0.23.11 · 2026-12-13

- Linux x86_64 and ARM64 archives include static `ghostd` and `ghostctl` binaries. Both report their version with `--version`.
- The installer selects the CPU, checks the archive SHA-256 digest, and starts a systemd user service. Offline and binaries-only installs are supported.
- `ghostctl pair` shows an invitation and waits for you to verify the phone ID and approve it in the same terminal.

Works with Ghost Terminal for Android 0.23.9. The wire protocol and existing device identities are unchanged.
