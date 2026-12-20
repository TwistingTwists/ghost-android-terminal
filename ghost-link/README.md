# Ghost Link

A remote shell for Ghost Terminal. Hosts from 0.23.9 onward support incremental sync and shell discovery. The Android app talks to a Rust host over authenticated Iroh QUIC streams. SSH, tmux and an HTTP server are optional. Existing SSH commands keep their own configuration. See the [host changelog](CHANGELOG.md).

## Working over a phone hotspot

A paired phone can attach to a reachable Mac with mobile data off. Leave the
hotspot on and keep the Mac connected. Open connection details to see the selected
path and latency. A direct private IP is consistent with hotspot traffic, though
VPNs also use private addresses. A relay path needs connectivity to the relay.

Ghost Link 0.24.6 advertises the host endpoint ID and private UDP addresses over
mDNS. Other devices on the local network can see that information. Clients only
listen. Discovery cannot authorize a phone or replace a saved host identity.
Update both sides to recover a stale ticket this way. If multicast is blocked,
use a fresh full invitation while connected to the hotspot. Short codes may need
internet. A network that blocks direct UDP can prevent offline use entirely.

Restarting ghostd ends its running shells. Finish them before upgrading.

## Desktop shells (GT-22)

Use the standalone `ghost` binary on Apple Silicon or Linux x86_64/ARM64.
Download the archive for your client and SHA256SUMS from the
[0.24.8 release](https://github.com/TwistingTwists/ghost-terminal/releases/tag/ghost-link-v0.24.8).
On a Mac, run these commands in a new directory with authenticated GitHub CLI access.

```sh
gh release download ghost-link-v0.24.8 -R TwistingTwists/ghost-terminal -p '*macos-arm64.tar.gz' -p SHA256SUMS
grep 'macos-arm64.tar.gz$' SHA256SUMS | shasum -a 256 -c - &&
  tar xzf ghost-link-0.24.8-macos-arm64.tar.gz ghost
mkdir -p ~/bin
cp -n ghost ~/bin/ghost
~/bin/ghost --version
```

With ~/bin on PATH and ghostd running on Ubuntu (tested with 0.23.22 and 0.23.23), use the server console once to pair.

```text
Mac                                  Ubuntu
                                     ghostctl pair --text   # or --code
ghost pair devbox  <--------------- paste the invitation or enter two-word code
            compare both full IDs    approve with yes
ghost devbox       <==== Iroh ====> ghostd --> persistent shell
```

Use `ghost pair devbox --code` to prompt specifically for a two-word pairing code (or pass a code directly to `ghost pair devbox`, which auto-detects `ghost1.` vs two words). Each code expires after 120 seconds, is strictly single-use, and still requires comparing both full IDs and typing `yes` on the host within 90 seconds.

Approval grants shell access as the account running ghostd. Keep the invitation private.
The client saves its own identity and host tickets in `~/.ghost-link/desktop`
(or under `GHOST_LINK_HOME`). The invitation token is discarded.

- `ghost ls` lists local aliases. `ghost sessions devbox` lists this client's running shells.
- `ghost doctor [--json] [NAME]` checks whether `ghostd` is running, inspects saved desktop hosts read-only, tests reachability and authorization, and reports whether each reachable host uses a `direct` or `relayed` Iroh path with RTT without printing secrets.
- `ghost forward NAME PORT [--local PORT]` (or `LOCAL:REMOTE`) forwards an approved host loopback TCP port to `127.0.0.1` after granting access on the host with `ghostctl forward PORT [DEVICE]` (and stopping with `ghostctl stop-forward PORT`).
- `ghost tunnel PORT [--local PHONE_PORT] [--session ID]` offers the host's loopback port to the device that owns the selected shell. Ctrl+C, shell exit, `ghostctl stop-forward PORT`, or device revocation closes the tunnel.
- `ghost devbox --session work` opens or resumes a second shell. Ctrl+] detaches. Run the same command to return. Use `exit` to end the shell.
- On interruption, the interactive client tries to reattach to the same shell. It never resends keystrokes. Restarting ghostd ends its shells.
- `ghost forget devbox` removes the alias locally. On Ubuntu use `ghostctl list` and `ghostctl revoke DEVICE_ID` to withdraw access.
- Update the desktop client separately from the archive. `ghostd upgrade` updates ghostd and ghostctl.

## Preview an HTTP port on a paired phone

Run `ghost tunnel 6078` on the host and keep it running. In Ghost Link, select **Tunnels**, enter 6078, and tap **Start tunnel**. Select **Show browser login** and then **Open**. Each host and port has its own card.

Android selects a free phone port when another host or app already uses 6078. The CLI prints the port after the phone connects. Run `ghost tunnel 6078 --local 9001` to require phone port 9001. A fixed port must be in 1024–65535. If it is busy, free it and retry on Android. No existing listener is replaced. Fixed ports and port reports require ghostd 0.24.8 and Ghost Terminal 0.24.13.

The CLI uses the current Ghost Link shell when available. In a persistent Herdr or tmux pane without shell identity, it asks the local daemon for running remote shells. It selects a single shell automatically. With several shells, choose one in the terminal or pass its ID with `ghost tunnel 6078 --session ID`. Scripts must specify the ID when the choice is ambiguous. An explicit ID overrides the shell environment. A running shell can survive a phone disconnect.

If a preview already holds the port, stop it with `ghostctl stop-preview 6078` before starting a tunnel.

Run `ghostctl preview 6078` for a 30-minute grant to the only paired phone. If several devices are trusted, use `ghostctl preview 6078 DEVICE_ID` with the ID from `ghostctl list`. In Ghost Link choose **Tunnels**, enter 6078 and use the displayed credentials in Chrome. The service must listen on IPv4 loopback. Stop access with `ghostctl stop-preview 6078`. See the [preview guide](../docs/ghost-link-preview.md).

## Host updates and image storage in 0.23.20

Version 0.23.20 adds the updater. Earlier versions require a one-time manual install into a fresh directory. Run `ghostctl list` before switching services. Restarting a daemon ends its shells.

For a standalone installation, keep ghostd and ghostctl together in a user-writable directory. Sign in to the private repository with gh. Bash, tar and sha256sum or shasum are required.

- `ghostd upgrade --check` compares the installed version with stable Ghost Link releases.
- `ghostd upgrade` verifies the archive checksum and the versions of both executables before replacing them. It never restarts the daemon. Finish work before manually restarting to activate the new binaries.
- `ghostd upgrade --rollback` swaps the previous pair back. The service configuration, device identity and trusted phones stay in place.
- For an opt-in two-hour check and install on Linux, copy [the service](linux/ghostd-update.service) and [timer](linux/ghostd-update.timer) to `~/.config/systemd/user/` and run `systemctl --user daemon-reload` followed by `systemctl --user enable --now ghostd-update.timer`. This assumes a standalone install in `~/.local/bin`. Disable with `systemctl --user disable --now ghostd-update.timer`.

The repository provides `mise run ghostd-check` and `mise run ghostd-upgrade` for standalone installations on PATH. For mise-managed installs, pin the published tag instead, for example `mise exec github:TwistingTwists/ghost-terminal@ghost-link-v0.24.8 -- ghostd --version`. Advance the pin when a new tag is available. The [release workflow](../.github/workflows/host-release.yml) publishes matching Linux x86_64, Linux ARM64 and Apple Silicon archives on a matching host tag.

Paste the same image into the same live shell to resume. Ghost Link verifies the prefix and returns the same path if the file already arrived. To inspect saved copies and interrupted transfers, run `ghostd images` as the host user. Delete an individual file or checkpoint with `ghostd images --remove NAME`. The directory is shared across sessions, including private shells. Deleting a file invalidates paths already inserted into commands.

## Transfer a file

Use Ghost Terminal and Ghost Link host 0.23.18 or newer. The 0.24.8 installer below supports both Files and resumable image paste. Restarting ghostd ends running shells. Finish them before upgrading.

Open **Ghost Link → Files** on the paired host card. Choose a file, check the name and size, then tap **Send**. The host stores uploads under `~/.ghost-link/files/PHONE_ID/inbox/`. If you set `GHOST_LINK_HOME`, use that directory in place of `~/.ghost-link`. If the name is taken, an updated host reuses an identical file or saves different contents under a numbered name such as `report (1).pdf`. Older hosts may still ask you to rename the source.

To send from the computer, run `ghostctl list` and copy the trusted phone ID. Run `ghostctl offer PHONE_ID /path/to/artifact.zip`. This snapshots one file for that phone. Open Files again, select **Receive**, then **Save as** to export the verified copy. Declining skips the current download. The host retains the snapshot until the next offer replaces it. Use simple filenames of up to 120 ASCII letters, digits, spaces, underscores, hyphens and dots, without a leading dot.

Transfers support up to 256 MiB per file and one active transfer per peer. The host inbox has a 1 GiB limit and a maximum of 128 entries including partial uploads. Leave enough storage for staging on both ends. Use **Pause**, then reopen Files and confirm the transfer to resume. The receiver retains a private partial file and both sides hash its prefix before sending the remaining bytes. A final BLAKE3 digest and receipt confirm delivery to private storage. Export to an Android document provider is a separate step. Resume is manual and may use mobile data. Discard unwanted partial files before forgetting a host.

## Install on Linux

On x86_64 or ARM64 Linux with a systemd user manager, run this as the account that will own the shells. Use an authenticated GitHub CLI with access to this private repository.

```sh
installer=$(gh release download ghost-link-v0.24.8 -R TwistingTwists/ghost-terminal -p install.sh -O -) && sh -c "$installer"
```

The installer checks the archive against its embedded SHA-256 digest, installs ghost, ghostctl and ghostd in `~/.local/bin` and enables `ghostd.service` for your user. Repeating the same install leaves the daemon and `~/.ghost-link` intact. If different files are already installed, review them before moving them aside. Stopping or restarting the daemon ends its shells.

To pair, run `~/.local/bin/ghostctl pair` in a terminal or `ssh -t HOST '~/.local/bin/ghostctl pair'` from another machine. Add `--text` for a paste-only invitation or `--code` for a short-lived, single-use two-word code (120 s TTL). In **Sessions → Ghost Link & saved history → Pair host**, scan, paste an invitation, or enter the two-word code and tap **Look up host**, check the full host ID and tap **Request pairing**. Compare the full phone ID in the terminal with **This phone** before typing `yes`. This grants shell access as your Linux user. Select **New shell** on Android.

For an offline install, download `install.sh` and the matching archive from the [Linux release](https://github.com/TwistingTwists/ghost-terminal/releases/tag/ghost-link-v0.24.8) on a trusted machine. Copy both to one directory on the host and run `sh install.sh --from .` there. Use `--no-service` on systems without systemd, then run `~/.local/bin/ghostd` under your own supervisor.

Check `systemctl --user status ghostd` and `journalctl --user -u ghostd`. For service across logouts and reboots, check `loginctl show-user "$USER" -p Linger`. If needed, enable it with `loginctl enable-linger "$USER"` where permitted. To stop automatic startup and end all sessions, use `systemctl --user disable --now ghostd`.

### Build the Linux release

With Rust, Zig 0.14.1, Bash, tar and shasum available, run these commands from this directory on macOS or Linux.

```sh
rustup target add x86_64-unknown-linux-musl aarch64-unknown-linux-musl
./linux/build.sh
./linux/package.sh
./linux/test.sh
```

Packaging prints the release directory under Cargo's target directory. The smoke test requires Docker with support for both Linux architectures.

## Start on a Mac or Linux machine

From this directory, use a recent stable Rust toolchain and a C compiler. Prebuilt macOS ARM64 bundles can skip the build and use the two executables directly.

```sh
export CARGO_TARGET_DIR="$PWD/target"
cargo build --locked --release -p ghostd -p ghostctl
cd target/release
./ghostd
```

Keep this process running as your regular user. In a second terminal in the same binary directory run `./ghostctl invite`. Use `./ghostctl invite --text` for just the invitation or `./ghostctl invite --code` for a two-word code. On the phone open **Sessions → Ghost Link & saved history → Pair host**. Scan or paste the invitation—or enter the two-word code and tap **Look up host**—and compare the full host ID with the one printed by ghostd. Tap **Request pairing**.

Run `./ghostctl list` on the host. Compare the pending ID with **This phone**. Only when the complete IDs match, run `./ghostctl approve PHONE_ID`. An approved phone gets a shell with your user's privileges. Keep invitations and pairing codes private. Each invitation or two-word code expires after two minutes (120 s) and is single-use. Approval has a separate 90-second window. A new invitation or code replaces any pending one.

Choose **New shell** on the phone. **Detach** leaves the process running, **Attach** reconnects, and **More → Terminate shell** ends it. **Remove shortcut** and **Forget host** only remove local records. To withdraw access use `./ghostctl revoke PHONE_ID` on the host. Revocation disconnects the device. Review any shells it left running using `./ghostctl list` and `./ghostctl terminate ID`.

The host stores its private identity, authorized device IDs and control socket in `~/.ghost-link`. To isolate a test set `GHOST_LINK_HOME` to a dedicated private directory in both terminals. The desktop CLI can also run `./ghostctl new ID` or `./ghostctl attach ID`. Press Ctrl+] to detach. Only one writer can attach at a time. The phone can access its own sessions by saved ID. The local host user can manage all sessions. Up to 24 shells can run until they exit or ghostd stops.

## Attached shells

Tap the session count to switch saved shells or swipe the header to move between shells on the same host. Tap the title to rename the shortcut, **+** to create a shell on this host or the fullscreen icon to hide the header. Use **Terminal options → Detach** to leave the shell running. The app shares shortcut settings, text paste and dictation with local terminals. To paste an image from the clipboard or keyboard, use a host with [image upload support](../docs/image-paste.md). The phone sends the original bytes to that paired computer and inserts the confirmed file path without pressing Enter. Older hosts remain text-only. Files persist under `~/.ghost-link/pasted-images` by default, including for private shells. Each image can be up to 64 MiB. Remove old files manually when the folder reaches 256 MiB or 256 files.

## Recording a connection

Choose **Connection recorder → Start recording** in Ghost Link or Terminal options. Reopen it to stop, review, copy or clear the report before leaving Ghost Link. It starts off, runs in memory and adds no network probes. Only an explicit copy puts a report on the clipboard. See [what the measurements mean](../docs/ghost-link-travel.md#recording-a-problematic-connection).

## Reconnection and restoration

Ghost Link keeps the Iroh endpoint open while the phone identity is unlocked. Android network changes tell Iroh to check its routes. The existing connection can migrate between Wi-Fi, mobile data and a relay. A missing route or a delayed reply on its own does not interrupt typing.

Heartbeats run every six seconds and on route changes, with one outstanding probe at a time. **Show connection details** reports a delayed reply after six seconds. Input pauses when the stream disconnects. While the stream is live, keys can arrive late on that same stream.

Automatic reconnect starts when the stream fails. Ghost retries once immediately, then waits 1, 2, 4, 8, 16 and finally 30 seconds between attempts. Retries wait for the foreground even when Android reports no default network. The fast retry resets after 15 seconds of uninterrupted healthy service. Use **Terminal options → Reconnect** for an immediate manual attempt.

The last frame stays visible during retries. Status appears in the header or a small fullscreen label. Scroll to pin the local copy. Choose **Terminal options → Draft command** to edit a single command locally. It lives in memory for this shell view. Check the prompt before using **Insert**, then press Enter to run. Ghost never automatically replays keystrokes, pasted commands or shell creation. Only the read-only discovery request can use QUIC early data.

**Terminal options → Enable typing preview** enables tentative green characters on the current attachment. Ghost waits for a matching server echo at a recognized primary-screen shell prompt. A control key, a mismatch, a stall or an alternate screen cancels the prediction. The preview never enters the terminal parser, clipboard or saved reading copy.

Ghost Terminal remembers the last attached shell on this phone. Opening the app after process death reattaches if the shell is still running. **Detach** clears the automatic return. The host must stay running. A private shell can reconnect by ID but has no saved reading copy after a restart.

## Catching up and finding shells

The host keeps the most recent 1 MiB of PTY output per running shell in RAM. An uninterrupted Android process can reuse its terminal parser after a drop. The host checks the shell generation, byte offset and size before sending the suffix. The client feeds the suffix into the existing parser with terminal replies disabled until catch-up completes. There is no replay of user input.

A fresh attachment, alternate-screen program, incompatible geometry or expired cursor triggers a full screen. For ordinary shells the host can also restore up to 2,000 rows of unformatted scrollback, capped at 1 MiB. A warning indicates possible truncation. History lives as long as the shell. **Private** controls saved reading copies on the phone. It does not disable the host’s in-memory buffer.

Ghost Link checks saved shortcuts when you open the host list or switcher and every 30 seconds while the list stays visible. It removes shortcuts for shells the host confirms are gone. Saved reading copies keep their normal expiry. If the host is unreachable or lacks discovery support, its shortcuts stay until an attachment confirms a shell has ended.

Use **Find running shells** on a host card to list running shells owned by this phone. **Save shortcut** restores a missing shortcut with private history enabled. Labels are local, so a recovered shortcut starts with a shortened ID. The desktop administrator can still use `ghostctl list`.

**Terminal options → Show connection details** adds an expandable strip under the header. It shows the selected Iroh path, RTT and transfer counts for this connection. Expand for open direct and relay path counts, switches between path types, local output offset, sampled host offset, last sync, retry count and recovery duration. The host sample can trail the local offset between heartbeats. Hide it from the same menu. The switch writes `[link]` / `debug` in `terminal.toml`.

## Biometric lock

On Android 11 and newer, enroll a strong biometric in Android settings and enable **Sessions → Ghost Link & saved history → Biometric lock**. This is optional and keeps the same paired phone ID. The Android Keystore requires biometric approval to unlock the phone’s pairing key locally. The host still authenticates the same Iroh identity. No biometric data goes to the host.

Unlock when entering Ghost Link or returning after the app stops. Protected attachments close when the app stops, leaving the host process alive. Network retries within that visit reuse the unlocked identity. Turning off the lock requires another biometric approval. Local terminals still open normally.

Before changing your enrolled biometrics, turn off the lock and enable it again afterwards. If Android invalidates the key, **Reset Ghost Link** on the locked screen offers to erase the identity, host shortcuts and all saved reading copies on this phone. Revoke the old phone ID on each host and pair again.

## Reading offline

**Terminal options → Local history** freezes text and lets you scroll, select and copy locally. Loss of the connection also opens the reader. Scroll or select text there to keep your place when the network returns. When more output arrives, tap **New output ↓** to return to live output. If you leave the reader untouched during a drop, the shell resumes automatically. **Refresh from server** waits for a complete screen before returning to the live shell. Check the prompt after a disconnect before repeating a command. Input is never replayed on a new connection. Refresh can replace scrollback. The host sends the current visible screen, including an idle TUI, with best-effort terminal modes. A detached session does not retain a full output log.

Reading copies are encrypted on the phone. They can include secrets visible in terminal output. Choose private history before using a sensitive shell. Use **Clear all** in saved history to delete copies. Pairing and shell shortcuts live in the app, separate from Alpine and Ubuntu. A phone backup excludes the identity and saved pages. Losing that identity requires new approval.

Iroh can use direct paths or public relays. The same authorized phone can reclaim a stale connection immediately. A desktop client must detach before a phone can take over. A host restart ends PTYs. If the host address changes and becomes unreachable, issue a new invitation for the same identity.

## Remote commands and `rsync` (`ghost-rsh`)

Ghost Link exposes an 8-bit clean remote exec stream (`ghost/exec/1`, no PTY) over the same paired Iroh identity. Inside Alpine or Ubuntu on the phone, `/usr/local/bin/ghost-rsh` connects to Ghost Terminal's private per-launch abstract Unix socket (published at `/run/ghost-terminal-exec/socket` with kernel `SO_PEERCRED` UID enforcement):

```sh
ghost-rsh --hosts
ghost-rsh mac 'uname -a'
rsync -avz -e ghost-rsh mac:~/ghost-config/ ~/.config/ghost-terminal/app/
```

- `ghostd` checks peer trust before spawning `/bin/sh -c <cmd>` in its own process group under `$HOME`, and kills the entire process group immediately on disconnect or `ghostctl revoke`.
- When biometric lock is enabled on the phone, `ghost-rsh` requires Ghost Link to be unlocked first.

## Development

See the [travel and regression test plan](../docs/ghost-link-travel.md).

The library in `crates/ghost-link` owns the versioned wire format and optional Iroh adapter. The host in `apps/ghostd` owns PTYs, authorization and terminal state. The Android adapter in `bindings/ghost-android` translates between JNI sockets and QUIC. All packages are private. To run the isolated checks use `cargo test --locked --workspace`, `cargo clippy --locked --workspace --all-targets -- -D warnings` and `cargo fmt --all --check`. Android builds use `rustup target add aarch64-linux-android` and the Android NDK.

For the Android integration test start an isolated `ghostd --emulator` on the Mac. Run `just check-device` from the app repo to install the debug and test APKs. Pass an invitation from that host to the test runner. Compare the LinkTest device ID in logcat to the pending ID and approve it in the isolated test home.

```sh
adb shell am instrument -w -e class dev.local.ghostterm.link.LinkTest \
    -e invite "$(ghostctl invite --text)" \
    dev.local.ghostterm.test/androidx.test.runner.AndroidJUnitRunner
```

## Direct Iroh round trip

Run the desktop tests from this directory with `cargo test --workspace --locked`. They exercise a real loopback Iroh connection with tiny in-memory buffers and a reader that closes early.

From the Android project root, run the complete experiment with a booted ARM64 emulator. Use the existing Android build setup, Rust with the `aarch64-linux-android` target, and the Android NDK version in `app/build.gradle.kts`.

```sh
ANDROID_SERIAL=emulator-5556 just probe-iroh
```

The recipe builds a separate minified app with the suffix `.probe` and an instrumentation APK. Only the opt-in build loads the separate probe library. The test host listens on a random UDP port on IPv4 loopback, accepts one connection and exits. ADB passes its fresh endpoint ID and port to the test. The emulator reaches that socket via 10.0.2.2. No shell is started and no relay, saved identity or pairing service is required.

1. The host sends ANSI truecolor text, a fresh marker from its endpoint ID and UTF-8 characters.
2. Android Rust reads a bounded frame and writes small chunks to a Unix socket pair. The Ghostty engine reads the nonblocking peer through its existing pump. Ghost's frame decoder and renderer draw to an offscreen Android bitmap.
3. The test checks the marker, Unicode, foreground color and rendered pixels. It returns the **decoded** marker through the engine's input path.
4. A socket cannot deliver a PTY window-size change. The test reads back the resized grid and sends its dimensions via a separate local control socket. Rust forwards them over the same Iroh stream. The host must verify the marker and 96×32 dimensions before acknowledging.

A passing run prints the Android test verdict, the pixel count, and a matching desktop marker and resize receipt. The test has no WAN, network handover, persistent shell, full-screen synchronization or latency coverage.

## Evidence from 2026-12-12

Three consecutive runs passed on the API 35 ARM64 emulator against a macOS ARM64 host using Iroh 1.7.0. Each desktop verified its own marker and received the grid change from 80×24 to 96×32.

| Marker | Android pixels differing from the background | Desktop receipt |
| --- | ---: | --- |
| `c5eb4d5a5b45` | 5,317 | 96×32 |
| `39f7d3cd19ae` | 5,266 | 96×32 |
| `14a0f11dfedb` | 5,229 | 96×32 |

The closed-reader test initially timed out. Explicitly closing the QUIC connection on local I/O failure made the host finish promptly. Keep this failure path when introducing real sessions.
