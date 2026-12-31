<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/svg/hero-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/svg/hero-light.svg" />
  <img src="docs/assets/svg/hero-dark.svg" width="100%" alt="Ghost Terminal: persistent remote shells over encrypted Iroh QUIC, offline dictation, private localhost previews, and on-device Linux guests." />
</picture>

<h1 align="center">Ghost Terminal</h1>

<p align="center"><em>Your terminal shouldn't stop when you step away from your desk.</em></p>

<p align="center">
  Native Kotlin Android terminal powered by <strong>Ghostty VT</strong>. Stay attached to persistent shells on your Mac and Linux machines over encrypted Iroh QUIC — with offline dictation, screenshot-to-agent paste, private localhost previews, and full on-device Alpine and Ubuntu when you're offline.
</p>

<p align="center">
  <a href="https://github.com/TwistingTwists/ghost-android-terminal/releases/latest">Download latest APK</a>
  &nbsp;&middot;&nbsp;
  <a href="ghost-link/README.md">Ghost Link</a>
  &nbsp;&middot;&nbsp;
  <a href="docs/ghost-link-architecture.md">QUIC &amp; P2P Architecture</a>
  &nbsp;&middot;&nbsp;
  <a href="#documentation">Documentation</a>
  &nbsp;&middot;&nbsp;
  <a href="docs/building.md">Build</a>
</p>

</div>

### Get Started

1. **Install the Android app** — download the Ghost Terminal APK from the [latest release](https://github.com/TwistingTwists/ghost-android-terminal/releases/latest) (ARM64, Android 11 or newer).
2. **Pair your Mac or Linux host** — install `ghostd` and `ghostctl` ([Ghost Link setup](ghost-link/README.md#install-on-linux)), run `ghostctl pair --code`, enter the two-word code in **Sessions → Ghost Link → Pair host**, verify both full Ed25519 IDs, and approve with `yes`.
3. **Or start offline right away** — open the sessions drawer (`≡`) and tap **Set up Alpine** or **Set up Ubuntu LTS** for a full on-device Linux environment.

<br />

---

## Walk away from your desk. Never lose the shell.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/svg/story-ghost-link-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/svg/story-ghost-link-light.svg" />
  <img src="docs/assets/svg/story-ghost-link-dark.svg" width="100%" alt="Walking from office Wi-Fi through an elevator dead zone onto 5G while a remote shell keeps running and catches up via delta cursor sync." />
</picture>

<br />

<table>
  <tr>
    <td valign="top">

You kick off a long build or a coding agent on your Mac or Linux box, then step away. Wi-Fi drops in the elevator, your phone switches to 5G, or you tether over a phone hotspot with mobile data turned off. The process on your host keeps running with the same PID.

**Ghost Link** pairs your phone and computer with a single-use, 120-second two-word code (or QR/text invitation) backed by explicit full-ID approval on the host. Traffic rides directly over authenticated **Iroh QUIC**—LAN or hotspot mDNS when local, UDP hole-punching over the internet, and end-to-end encrypted relay fallback when firewalls block UDP.

- **Offline Reader holds your place**: when the link drops, the last frame freezes into an encrypted local Reader snapshot. Scroll up to read logs and Ghost Terminal pins your position with a **New output ↓** pill instead of jumping the viewport when signal returns.
- **Delta catch-up, zero replayed keystrokes**: on reconnect, `ghostd` sends only unseen bytes from its 1 MiB host ring buffer straight into your live Ghostty VT parser. Input pauses during drops and never replays a stale `Enter` onto a changed prompt.
- **Desktop CLI & `rsync` over the same trust**: attach from another laptop with `ghost devbox`, or run remote commands and `rsync -e ghost-rsh` directly from Alpine or Ubuntu on the phone.

```sh
# On your Mac or Linux host: pair in two words
ghostctl pair --code

# From another laptop: attach to a named persistent shell
ghost devbox --session work        # Ctrl+] detaches; process stays alive

# From Alpine/Ubuntu on the phone: 8-bit clean exec & rsync over Iroh
rsync -avz -e ghost-rsh mac:~/project/ ./project/
```

See the [Ghost Link setup & CLI guide](ghost-link/README.md) and [QUIC & P2P architecture](docs/ghost-link-architecture.md).

    </td>
    <td width="310" align="center" valign="top">
      <img src="docs/assets/demos/demo-ghost-link.gif" width="290" alt="Ghost Link live mobile session with connection diagnostics and delta reconnect" />
    </td>
  </tr>
</table>

<br />

---

## Speak commands offline. Paste screenshots straight to your agent.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/svg/story-mobile-input-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/svg/story-mobile-input-light.svg" />
  <img src="docs/assets/svg/story-mobile-input-dark.svg" width="100%" alt="Offline on-device speech dictation with personal aliases and review on demand, plus Share-to-Ghost-Terminal 64 MiB BLAKE3 screenshot upload to a remote agent." />
</picture>

<br />

<table>
  <tr>
    <td width="310" align="center" valign="top">
      <img src="docs/assets/demos/demo-mobile-input.gif" width="290" alt="Offline dictation, personal aliases, screenshot paste, and customizable shortcut bar" />
    </td>
    <td valign="top">

Typing flags on glass is slow, and getting a phone screenshot into a remote CLI agent shouldn't require AirDrop, `scp`, and a temporary filename.

- **On-device offline dictation**: tap the microphone in the shortcut bar to transcribe locally. **Phonon 2.5** (183 MB) supports 25 languages with CPU and experimental Vulkan backends. Choose **Miskal EN-LM** in Dictation settings for built-in English CPU dictation without a download. **TinyASR English** (35.3 MB download) shows live previews and transcribes the whole recording again when you stop.
- **Personal aliases and review on demand**: map spoken phrases like `"cube control"` to `kubectl`. Tap the microphone again and the transcript lands at the cursor, or tap the live transcript to review and edit it first; Ghost Terminal never presses Enter for you. Your latest 500 edits stay in a local database with JSONL export.
- **Screenshot straight to the cursor**: use **Share → Ghost Terminal** from Photos (or keyboard image paste) to stage an image up to 64 MiB. Switch to the target shell and tap **Paste image**—Ghost uploads the bytes over a separate paced QUIC connection with BLAKE3 verification and inserts the host file path right at the cursor so Codex or Claude can read it immediately.
- **Live-reloading shortcut bar**: customize keys, labels, custom command buttons, and fullscreen visibility in `~/.config/ghost-terminal/app/terminal.toml`. Valid edits apply immediately; invalid edits keep the last accepted config.

See [offline dictation](docs/dictation.md), [image paste](docs/image-paste.md), [shortcut bar configuration](docs/config.md), and [terminal workspace](docs/terminal-workspace.md).

    </td>
  </tr>
</table>

<br />

---

## Open your host's `localhost` in phone Chrome. Move artifacts safely.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/svg/story-tunnel-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/svg/story-tunnel-light.svg" />
  <img src="docs/assets/svg/story-tunnel-dark.svg" width="100%" alt="Private host localhost HTTP and WebSocket preview in Android Chrome via isolated per-tunnel origin, alongside resumable 256 MiB BLAKE3 file transfers." />
</picture>

<br />

<table>
  <tr>
    <td valign="top">

Inspect a dev server bound to `127.0.0.1` on your workstation right inside phone Chrome—no ngrok, no VPN, no public URL, and no third-party edge seeing plaintext HTTP.

- **Isolated `<id>.localhost` previews**: run `ghost tunnel 8799` in your host shell, tap the link (or open **Tunnels**), and open the app in Android Chrome. Each preview binds a dedicated local origin with its own 8-digit HTTP Basic Auth password, supports HTTP/1.1 and WebSocket upgrades, and closes the moment you press `Ctrl-C`, disconnect, or lock Ghost Link.
- **Resumable 256 MiB file transfers**: send builds, logs, or screenshots in either direction through **Ghost Link → Files** or `ghostctl offer`. Paused or interrupted transfers revalidate their prefix with **BLAKE3**, transmit only missing chunks, and verify a final digest receipt before publishing.

```sh
# Expose a host loopback server (HTTP/1.1 + WebSockets) to your paired phone
ghost tunnel 8799                      # or --local 9001 for a fixed phone port

# Snapshot a build artifact on the host for your phone to pull with BLAKE3 resume
ghostctl offer PHONE_ID /path/to/artifact.zip
```

See the [host port preview guide](docs/ghost-link-preview.md) and [Ghost Link file transfers](ghost-link/README.md#transfer-a-file).

    </td>
    <td width="310" align="center" valign="top">
      <img src="docs/assets/demos/demo-tunnels-files.gif" width="290" alt="Private localhost preview tunnel card and resumable BLAKE3 file transfer on Android" />
    </td>
  </tr>
</table>

<br />

---

## Under the hood — Iroh QUIC & P2P

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/svg/arch-ghost-link-p2p-dark.svg" />
  <source media="(prefers-color-scheme: light)" srcset="docs/assets/svg/arch-ghost-link-p2p-light.svg" />
  <img src="docs/assets/svg/arch-ghost-link-p2p-dark.svg" width="100%" alt="Ghost Link P2P architecture over Iroh QUIC with direct LAN/hotspot mDNS, UDP hole-punching, encrypted relay fallback, and live path migration." />
</picture>

<br />

Ghost Link runs entirely in user space—no root, no kernel TUN device, no static IP, and no inbound firewall ports:

- **Direct-first P2P with live QUIC migration**: peers mutually authenticate via Ed25519 Iroh Endpoint IDs inside the TLS 1.3 handshake. Connections prefer direct LAN/hotspot mDNS (`DirectPrivate`), punch through NAT over UDP (`Direct`), or fall back to an end-to-end encrypted relay (`Relayed`) while Android network callbacks migrate active paths across Wi-Fi and 5G with 6-second heartbeats.
- **Traffic isolation across dedicated ALPNs**: interactive shells (`ghost/terminal/1`), browser previews & TCP forwards (`ghost/forward/1`), 8-bit clean remote exec (`ghost/exec/1`), and two-word rendezvous pairing (`ghost/pair-code/1`) run on separate protocols and connections. Bulk file and image transfers yield 12 ms per 64 KiB chunk whenever typing occurred in the last 750 ms, keeping shell echo around **~5 ms p95** during a 100 MiB upload.
- **1 MiB host ring buffer & zero-replay invariant**: `ghostd` journals PTY bytes in RAM with a monotonic offset and generation token so reconnects catch up via `DELTA` suffix or clean `FULL` screen (up to 2,000 rows scrollback) without ever replaying queued input.

**Read the full [Ghost Link QUIC & P2P architecture guide](docs/ghost-link-architecture.md)** — including stream multiplexing and delta-recovery diagrams.

<br />

---

## No laptop, no network. Full Linux in your pocket.

<table>
  <tr>
    <td width="310" align="center" valign="top">
      <img src="docs/assets/demos/demo-local-linux.gif" width="290" alt="On-device Alpine and Ubuntu LTS shells rendered with Ghostty VT on Android" />
    </td>
    <td valign="top">

On a flight or away from any remote host, Ghost Terminal runs full **Alpine** and **Ubuntu LTS** environments directly on Android via PRoot.

- **One-tap bootstrapped Linux guests**: tap **Set up Alpine** or **Set up Ubuntu LTS** to install a pinned ARM64 rootfs pre-bootstrapped with **Zsh, mise, Herdr, PiG, OpenSSH, and Codex**. Both distros share one `~/.config/ghost-terminal/shared/ghost-shell.zsh` that survives reinstalls.
- **Ghostty VT & native terminal UX**: 24-bit color rendering with JetBrains Mono and Noto Sans Symbols 2 fallback, pinch-to-zoom, Fullscreen, **Reader** snapshots, and smart split-pane text selection (**Adjust bounds** to clamp columns inside Herdr/tmux panes, **Join lines** to strip wrap breaks before copying).
- **Daemons, phone storage, and incoming SSH**: run persistent background services per guest with `oxmgr enable`, opt into mounting shared phone storage at `/mnt/phone` (**Distros → Mount phone storage**), or expose incoming public-key SSH on port `2222` (Alpine) / `2223` (Ubuntu) with `ghost-ssh`.

See [Linux guests (Alpine and Ubuntu)](docs/linux-guests.md) and [terminal workspace](docs/terminal-workspace.md).

    </td>
  </tr>
</table>

<br />

---

## Script the phone itself.

Automate local sessions, inspect rendered frames, or drive distro installs over ADB without touching the screen. **Control** stays hidden behind Developer Mode by default: open **About** from the sessions drawer (`≡`) and tap the version card **10 times** to reveal **Control**, then enable the loopback listener and copy its revocable token.

```sh
adb forward tcp:4739 tcp:4739
read -rs GHOSTTERM_TOKEN && export GHOSTTERM_TOKEN
./tools/ghostterm ping
./tools/ghostterm session.open '{"environment":"alpine","title":"Alpine work"}'
./tools/ghostterm session.list
```

On Android 11+, you can also enable **Biometric lock** in **Sessions → Ghost Link → Biometric lock** to wrap the phone's Ghost Link pairing key inside Android Keystore strong biometric authentication locally—no biometric data leaves the device, and paired hosts keep trusting the exact same Ed25519 identity.

See the [device-local Control API reference](docs/control-api.md) and [Android tools guest CLI](docs/agent-tools.md).

<br />

---

## Documentation

| Area | Guide | Covers |
| --- | --- | --- |
| **Ghost Link** | [ghost-link/README.md](ghost-link/README.md) | Host install (`ghostd`/`ghostctl`), two-word pairing, desktop `ghost` CLI, `ghost-rsh`, files, biometric lock |
| | [docs/ghost-link-architecture.md](docs/ghost-link-architecture.md) | Iroh QUIC P2P paths, ALPN isolation, pacing, 1 MiB delta-cursor recovery, zero-replay invariants |
| | [docs/ghost-link-preview.md](docs/ghost-link-preview.md) | `ghost tunnel` and `ghostctl preview` private Chrome HTTP/WebSocket previews |
| | [docs/ghost-link-travel.md](docs/ghost-link-travel.md) | Travel, Wi-Fi/5G handoff, and connection-recorder diagnostics |
| **Mobile Input & UI** | [docs/dictation.md](docs/dictation.md) | Offline Phonon 2.5, built-in Miskal EN-LM, optional TinyASR English, personal aliases, correction history ([technical notes](docs/offline-stt-plan.md)) |
| | [docs/image-paste.md](docs/image-paste.md) | 64 MiB Share-to-terminal and clipboard/keyboard image upload state machine |
| | [docs/config.md](docs/config.md) | `terminal.toml` schema for shortcut keys, labels, custom actions, and shared Zsh settings |
| | [docs/terminal-workspace.md](docs/terminal-workspace.md) | Drawer navigation, split-pane selection (**Adjust bounds**, **Join lines**), Reader, fullscreen |
| **On-Device Linux** | [docs/linux-guests.md](docs/linux-guests.md) | Alpine & Ubuntu LTS setup, `/mnt/phone` opt-in mount, `ghost-ssh`, `oxmgr` background services |
| | [docs/agent-tools.md](docs/agent-tools.md) | `ghost-tools` guest CLI for config validation and dictation alias normalization |
| **Automation & Build** | [docs/control-api.md](docs/control-api.md) | Developer Mode loopback JSON API (`127.0.0.1:4739`) and `./tools/ghostterm` methods |
| | [docs/building.md](docs/building.md) | Native Rust/NDK build, Ghostty/Termux preparation, rendering details, release pipeline |
| | [docs/playbooks/code-quality.md](docs/playbooks/code-quality.md) | Kotlin de-slop, Semguard, package boundary checks, and architecture reviews |
| | [docs/playbooks/adb-device-test.md](docs/playbooks/adb-device-test.md) | On-device ADB verification and instrumentation runs |
| **Project** | [docs/features.md](docs/features.md) | Feature index (`GT-1` through `GT-27`) and guest bootstrap acceptance checks |
| | [PRD.md](PRD.md) | Product requirements, release criteria, and roadmap |
| | [CHANGELOG.md](CHANGELOG.md) | Release index and per-version notes |
| | [design.md](design.md) | Obsidian visual design system and typography |

---

## Build from Source & License

Requires stable Rust, JDK 17, Python 3, and Android SDK (platform 36, NDK `28.2.13676358`, CMake `3.22.1`):

```sh
rustup target add aarch64-linux-android
./tools/prepare-native.py
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Full build, rendering, and release steps are in [docs/building.md](docs/building.md).

Licensed under the [Apache License 2.0](LICENSE). Ghost Terminal builds on [Ghostty](https://github.com/ghostty-org/ghostty/tree/b0947378349eff70f7030dda0e6d022fae1e6fbd), [Termux PRoot](https://github.com/termux/proot/tree/v5.1.107.104), [Chuchu's TerminalCanvas](https://github.com/jossephus/chuchu/blob/d224458331894c7741b6e1d8fb3c75d7b6729e94/android/app/src/main/java/com/jossephus/chuchu/ui/terminal/TerminalCanvas.kt), [Iroh](https://github.com/n0-computer/iroh), and [Phonon](https://huggingface.co/eschmidbauer/phonon-2.5-c).
