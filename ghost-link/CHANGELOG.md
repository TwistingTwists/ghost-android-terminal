# Ghost Link host releases

## 0.23.11 · 2026-12-13

- Linux x86_64 and ARM64 archives include static `ghostd` and `ghostctl` binaries. Both report their version with `--version`.
- The installer selects the CPU, checks the archive SHA-256 digest, and starts a systemd user service. Offline and binaries-only installs are supported.
- `ghostctl pair` shows an invitation and waits for you to verify the phone ID and approve it in the same terminal.

Works with Ghost Terminal for Android 0.23.9. The wire protocol and existing device identities are unchanged.
