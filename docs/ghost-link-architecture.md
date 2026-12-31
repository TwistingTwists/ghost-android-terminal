# Ghost Link Architecture

Ghost Link is Ghost Terminal's native remote-shell and tunneling layer, built directly on **Iroh QUIC** (`presets::N0`) in Rust (`ghostd`, `ghostctl`, `ghost`, and the Android JNI binding `ghost-android`). Every peer—Android phone, desktop CLI, or Mac/Linux host—authenticates with an **Ed25519 Iroh Endpoint ID** before a PTY, forwarded socket, file transfer, or remote command can start.

## Why Iroh QUIC + P2P Instead of SSH+tmux, VPNs, or Public Tunnels

Mobile networks break assumptions that traditional remote tools rely on: IP addresses change mid-command, NATs drop idle UDP/TCP mappings, and opening inbound ports on a laptop or devbox is either impossible or fragile.

| Approach | Connectivity & NAT | Mobile Handoff (Wi-Fi ⇄ 5G) | Bulk Traffic Isolation | Recovery Semantics |
| --- | --- | --- | --- | --- |
| **SSH + tmux** | Needs reachable IP/port or bastion | TCP connection dies; manual/Mosh retry | Single TCP stream (HoL blocking) | Redraws screen; no native file/preview multiplexing |
| **Mesh VPN + SSH** | Requires VPN daemon, routes, kernel TUN | Depends on overlay keepalives | Separate TCP flows over TUN | Still requires SSH + tmux + separate copy/preview tools |
| **Public Tunnel (ngrok)** | Reaches public edge; terminates TLS/HTTP | Reconnects through edge | Edge-dependent | Third party sees plaintext HTTP; needs DNS/certs |
| **Ghost Link (Iroh QUIC)** | Direct LAN/hotspot, UDP hole-punch, or E2E encrypted relay | Live QUIC path migration + 6 s heartbeats | Distinct ALPNs & paced QUIC streams | 1 MiB host ring buffer `DELTA`/`FULL` sync + **zero keystroke replay** |

Ghost Link runs completely in user space without root privileges, kernel TUN devices, static IPs, open inbound ports, or plaintext-terminating edge servers.

---

## 1. P2P Connectivity & Live QUIC Path Migration

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/svg/arch-ghost-link-p2p-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="assets/svg/arch-ghost-link-p2p-light.svg">
  <img alt="Ghost Link P2P connectivity and live QUIC path migration across LAN hotspot direct UDP, internet UDP hole-punching, and encrypted relay fallback." src="assets/svg/arch-ghost-link-p2p-light.svg">
</picture>

### Peer Identity & Authorization

- **Mutual Ed25519 authentication**: Every peer generates a 32-byte Ed25519 secret key (`SecretKey::from_bytes`). Iroh authenticates the remote peer inside the QUIC TLS 1.3 handshake (`conn.remote_id() == id`), and `ghostd` checks its local trust store (`~/.ghost-link`, or `GHOST_LINK_HOME`) before authorizing any shell, file transfer, preview grant, or remote exec.
- **Optional Android Keystore Biometric Lock**: On Android 11+, enabling biometric lock wraps the phone's pairing key in Android Keystore strong biometric authentication locally. The host continues authenticating the exact same Ed25519 `EndpointId`; no biometric material leaves the phone.
- **Host daemon (`ghostd`) & local admin (`ghostctl`)**: `ghostd` manages up to **24 concurrent persistent PTYs** in user space, enforces a single-writer lock per shell, and exposes a local Unix domain socket (`control.sock`) for `ghostctl` administrative operations (`pair`, `approve`, `revoke`, `offer`, `preview`, `tunnel`, `list`). Revoking a device immediately terminates its active shells, exec process groups, file offers, and preview grants.

### Three Live Transport Paths (`RouteKind`)

Ghost Link selects the best available path and upgrades or migrates seamlessly without dropping the QUIC connection:

1. **LAN / Phone Hotspot Direct (`DirectPrivate`)**: `ghostd` advertises private IPv4 and IPv6 ULA UDP candidates over local mDNS (`MdnsAddressLookup`, wrapped in `LanLookup` in `transport/lan.rs`). Clients listen only and strictly filter advertisements so an unauthenticated LAN packet can never inject a relay URL or override a paired identity. A paired phone can stay attached to a Mac over a phone hotspot **completely offline with mobile data turned off**.
2. **Internet Direct P2P (`Direct`)**: Over the internet, Iroh performs UDP hole-punching directly between peers with end-to-end TLS 1.3 encryption. Once verified, the client caches the working direct IP in an in-memory `MemoryLookup` hint alongside the saved ticket.
3. **Encrypted Relay Fallback (`Relayed`)**: When symmetric NAT or a strict firewall blocks direct UDP, traffic automatically falls back to an end-to-end encrypted Iroh relay while continuously probing for a direct UDP upgrade.

### Live Migration, Heartbeats & 0-RTT Policy

- Android network callbacks notify `endpoint.network_change()` so active QUIC connections migrate smoothly across Wi-Fi, 5G, and relay paths while filtering out signal-strength churn.
- **6-second heartbeats** (`PING`/`PONG` frames, one probe in flight at a time) plus `PathEventStream` drive live connection diagnostics (`RouteKind`, RTT, direct/relay path counts, cumulative QUIC packet loss).
- **Strict QUIC 0-RTT boundary**: Early data is permitted *only* for the fixed, read-only `Request::Discover` probe. Session creation, attachment, and user keystrokes are never sent in 0-RTT.

---

## 2. Multiplexed Protocols & Traffic Isolation

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/svg/arch-ghost-link-streams-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="assets/svg/arch-ghost-link-streams-light.svg">
  <img alt="Ghost Link multiplexed ALPNs and stream isolation over Iroh QUIC: interactive terminal, paced BLAKE3 file and image transfers, ghost/forward/1 preview and TCP forwarding, ghost/exec/1 remote execution, and ghost/pair-code/1 ephemeral pairing." src="assets/svg/arch-ghost-link-streams-light.svg">
</picture>

Instead of stuffing interactive typing, file uploads, port forwarding, and remote commands through one TCP pipe, Ghost Link separates workloads by **ALPN**, **connection**, and **QUIC stream**:

| ALPN / Lane | Stream Model | Payload & Verification | Isolation & Hard Limits |
| --- | --- | --- | --- |
| **`ghost/terminal/1`** *(Interactive)* | Ordered reliable bidirectional QUIC stream | Length-prefixed frames (`MAX_FRAME = 2 MiB`, `DATA` ≤ 64 KiB): PTY I/O, `RESIZE`, `DELTA`/`FULL`, `PING`/`PONG`, `METRICS` | Priority interactive path; escape sequences arrive strictly in order |
| **`ghost/terminal/1`** *(Bulk Transfers)* | Separate authenticated connection (`Request::Files`, `ImageFile`, `Upload`) | **Files ≤ 256 MiB**, **Images ≤ 64 MiB**; 64 KiB chunks; BLAKE3 prefix revalidation on resume + final digest receipt before publish | `files::Activity` yields **12 ms** per chunk whenever typing occurred in the last **750 ms** — keeping shell echo **p95 ~5 ms** even during a 100 MiB upload; 1 active file/peer; inbox cap 1 GiB / 128 files; image folder cap 256 MiB / 256 files |
| **`ghost/forward/1`** | Dedicated preview connection, one bidirectional QUIC stream per socket | `<id>.localhost` Chrome HTTP/1.1 & WebSocket preview (`ghost tunnel`, `ghostctl preview`) and TCP forwarding (`ghost forward`) | Origin-scoped HTTP Basic Auth (8 bad tries lock); separate admission cap of **4 concurrent connections × 32 streams**; never replays HTTP requests |
| **`ghost/exec/1`** | Single 8-bit clean framed bidirectional stream (no PTY) | `CMD` (≤ 16 KiB), `STDIN`/`STDOUT`/`STDERR` (≤ 64 KiB), `EXIT` (`i32` BE), `ERR` (≤ 8 KiB) for `ghost-rsh` & `rsync` | Phone guest connects via `/run/ghost-terminal-exec/socket` with kernel **`SO_PEERCRED` UID enforcement**; host spawns `/bin/sh -c <cmd>` in `process_group(0)` and sends `SIGKILL` to `-pgid` immediately on disconnect or revoke |
| **`ghost/pair-code/1`** | Ephemeral Iroh rendezvous endpoint | Two-word code (`1,024 × 1,024` wordlist) → BLAKE3-derived rendezvous key per 300 s bucket + `ClaimRequest` code hash | **120 s single-use TTL**, shuts down after **8 mismatched attempts**, followed by a separate **90 s explicit full-ID approval** (`ghostctl approve`) on the host |

---

## 3. Delta-Cursor Reconnect & Zero-Replay Guarantee

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/svg/arch-ghost-link-recovery-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="assets/svg/arch-ghost-link-recovery-light.svg">
  <img alt="Ghost Link delta-cursor reconnect and zero-replay guarantee: host 1 MiB RAM ring buffer sends either a DELTA suffix into Android's live Ghostty VT parser or a FULL screen with up to 2,000 rows scrollback, while pausing input and never replaying keystrokes." src="assets/svg/arch-ghost-link-recovery-light.svg">
</picture>

### Host Journal vs. Client Parser

For each running shell, `ghostd` holds a `vt100::Parser` and a **1 MiB RAM ring buffer** (`sync::Journal`, `WINDOW = 1024 * 1024`) under a single mutex alongside the broadcast subscriber. Every byte of PTY output advances a monotonic `head` offset, and each shell instance carries a 43-byte `generation` token. Entering or exiting the alternate screen sets a `barrier` at `head` so incremental byte deltas never replay across a full-screen TUI boundary.

When a mobile stream fails, Android keeps the last frame visible, freezes an **AES-GCM encrypted offline Reader** snapshot (disabled for Private shells), and runs a foreground retry loop (**immediate retry**, then **1, 2, 4, 8, 16, 30 s** backoff; fast retry resets after **15 s** of healthy service). On reconnect, the client sends `Request::Sync` with its last `(generation, offset, cols, rows)` cursor:

1. **Case 1 — `DELTA` Suffix Catch-Up (Frame `12`)**: If the shell `generation` matches, geometry (`cols × rows`) is unchanged, the shell is on the primary screen, and `offset` is still within the 1 MiB ring buffer and at or after `barrier`, `ghostd` sends *only* the unseen `Δ suffix` bytes. Android feeds those bytes straight into its existing **Ghostty VT parser** with terminal replies muted until catch-up finishes—preserving the exact scrollback, shell PID, and cursor state.
2. **Case 2 — Clean `FULL` Screen Resync (Frame `11`)**: If the shell is running an alternate-screen TUI (`vim`, `htop`, `tmux`), the terminal rotated/resized, the app restarted fresh, or output overflowed 1 MiB, `ghostd` sends a clean formatted visible screen plus up to **2,000 rows** of scrollback (`HISTORY = 2000`, capped at 1 MiB) with explicit gap (`bit 1`) and truncation (`bit 2`) warning flags.

If you scrolled up in the offline Reader during the drop, Ghost Terminal pins your reading position and shows a **New output ↓** button instead of yanking your viewport away when connectivity returns.

### The Zero Keystroke Replay Invariant

Output is journaled and recovered automatically; **input is never journaled, queued across drops, or replayed on reconnect**:

- The moment a stream disconnects, interactive keyboard input pauses.
- A delayed `Enter`, multiline paste, or image path insertion is never re-sent onto a new attachment where the foreground process or prompt may have changed.
- While offline, **Draft Command** lets you compose and edit a single command in memory. When the shell catches up, you inspect the live prompt and explicitly tap **Insert** (and press **Enter** yourself).

---

## Related Documentation

- [Ghost Web](ghost-web.md) covers the v1 browser terminal over loopback and Tailscale Serve, using WebSocket and libghostty WASM.
- [Ghost Link setup, desktop CLI, file transfers & `ghost-rsh`](../ghost-link/README.md)
- [HTTP & WebSocket port previews on Android (`ghost/forward/1`)](ghost-link-preview.md)
- [Travel, handoff & connection-recorder regression tests](ghost-link-travel.md)
- [Resumable image paste state machine & verification](image-paste.md)
