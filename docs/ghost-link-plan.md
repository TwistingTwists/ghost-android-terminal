# Ghost Link implementation notes · 0.23.4

This release combines the work originally planned for 0.23.2 through 0.23.4. See [setup and testing](../ghost-link/README.md) and the [short roadmap](ghost-link.md).

## Boundaries

| Module | Responsibility |
| --- | --- |
| `ghost-link/crates/ghost-link` | Bounded frames, request types, stream interfaces, optional Iroh transport and endpoint IDs |
| `ghost-link/apps/ghostd` | Approval, authorized devices, PTYs, headless screen, exclusive writer and process cleanup |
| `ghost-link/apps/ghostctl` | User-local Unix socket administration and interactive desktop client |
| `ghost-link/bindings/ghost-android` | ARM64 JNI adapter, cancellation on socket close, heartbeat and ordered I/O |
| Android app | Pairing, Keystore-wrapped identity, encrypted saved hosts and reader, local rendering and input |

The Rust workspace has a separate lockfile, license, tests and package versions. The shared crate has no Gradle, JNI, rendering or shell dependencies. Keep publication disabled until the API is reviewed, a separate consumer builds the packaged crate, the name is available and dependencies have been audited.

## Snapshot boundary

The host uses one reliable ordered bidirectional stream per attachment with ALPN `ghost/terminal/1`. It captures the screen and subscribes to further PTY output under the same lock. A bounded channel protects host memory. A lagging consumer can disconnect and request a new snapshot. The Android bridge feeds the snapshot into a fresh Ghostty instance, then swaps the displayed frame under a lock. A dropped or incomplete refresh leaves the reader on its existing anchor. The vendored Ghostty library is unchanged.

The phone persists rendered text, title, capture time, row and pixel offset in app-private files encrypted with AES-GCM. Reopening saved history is read-only. Pages have an 8 MiB limit each. Pruning on open and save limits the collection to 24 pages, 32 MiB and seven days since last use. Host shortcuts and the device identity use a separate Keystore key. An ordinary SSH session can use local reading copies. Ghost Link reconnects only to ghostd.

## Verification at 0.23.4

Since this snapshot, automatic reconnect, incremental sync and shell discovery have shipped. See the [current release priorities](ship-next.md).

The API 35 ARM64 emulator and Apple Silicon host exercised the direct probe, real pairing, resize, live input, detach, full refresh, and reattachment to the original shell PID. An airplane-mode test recovered the same visible line after a forced app stop. Host tests cover unauthorized access, expired or reused invitations, revocation, writer ownership and an idle alternate screen with wide characters. Physical phone, Linux runtime, forced relay, network handover and battery tests remain separate. Automatic reconnect, revision deltas, remote session enumeration and tmux or Herdr integration are later milestones.

## Port previews in 0.23.22

[GT-20 · Preview a host’s localhost service on Android](ghost-link-preview.md) covers private browser access over the paired Iroh connection.
