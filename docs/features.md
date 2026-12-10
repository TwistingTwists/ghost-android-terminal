# Ghost Terminal features

Use the `GT-` ID when referring to a feature in a plan, changelog entry, or commit. Assign the next unused number to new features and keep the ID when the title or status changes.

| ID | Feature | Status |
| --- | --- | --- |
| GT-1 | Local shell sessions and background lifecycle | Available |
| GT-2 | Fullscreen and Reader | Available |
| GT-3 | Alpine and Ubuntu installation | Available |
| GT-4 | Ghostty terminal rendering and keyboard input | Available |
| GT-5 | Scrollback selection and clipboard paste | Available |
| GT-6 | Device-local control API and CLI | Available |
| GT-7 | Phone storage mount in Alpine | Available |
| GT-8 | [Incoming public-key SSH for Alpine](../README.md#ssh-into-alpine) | Available |
| GT-9 | [Offline dictation into a session](offline-stt-plan.md) | Available |
| GT-10 | [Offline read-aloud for terminal text](offline-tts-plan.md) | Planned |
| GT-11 | Control API events and streaming output | Planned |
| GT-12 | Scheduled jobs and cron | Planned |
| GT-13 | Inline terminal graphics | Planned |
| GT-14 | Saved remote hosts and persistent connections | Planned |
| GT-15 | [First-run Alpine setup](#gt-15-first-run-alpine-setup) | Planned |
| GT-16 | [Private device discovery and remote shells](../PRD.md#gt-16-private-device-discovery-and-remote-shells) | Deferred |
| GT-17 | [Configurable terminal shortcut bar](config.md) | Implemented locally |

The [product requirements](../PRD.md) describe the terminal features and roadmap. The [changelog](../CHANGELOG.md) indexes shipped versions, with one entry per version in [`changelog/`](../changelog/).

## GT-15 First-run Alpine setup

A new user can open a fresh Alpine session and run a bundled bootstrap script. It guides them from a clean install to a shell with their tools and optional key-only SSH, without a separate download or an existing dotfiles checkout.

1. Install Zsh, curl, and Git using Alpine packages. Install mise and configure Zsh to find and activate it. Preserve an existing `.zshrc` on rerun.
2. Let the user select Node.js with npm, Python, and Codex CLI. Use mise for the selected runtimes and verify the Codex installation path on ARM64 Alpine under Ghost Terminal's PRoot.
3. Offer SSH setup. Let the user paste a client public key or reuse a key already authorized in Alpine. Show the connection command and host key fingerprint. Let the user skip SSH and return to it later. Reuse the [existing SSH helper](../app/src/main/assets/ghost-ssh).

The [current Alpine bootstrap](../tools/alpine-bootstrap.sh) provides a reference for mise installation and Zsh activation.

### Acceptance checks

- On a fresh Alpine install, one bootstrap command installs the base tools. A new shell can run `mise --version`, `zsh --version`, `curl --version`, and `git --version`.
- When selected, `node --version`, `npm --version`, `python --version`, and `codex --version` succeed on a physical ARM64 phone.
- With SSH enabled, a client with the authorized key can open an interactive shell in the same Alpine home. Password authentication is disabled.
- A rerun after success or interruption preserves existing shell settings and authorized keys. It installs only missing selected components and reports any step that still needs attention.
