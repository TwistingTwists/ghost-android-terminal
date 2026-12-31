# Ghost Terminal features

[What to ship next](ship-next.md) reconciles the rough notes with released features and lists acceptance checks.

Use the `GT-` ID when referring to a feature in a plan, changelog entry, or commit. Assign the next unused number to new features and keep the ID when the title or status changes.

| ID | Feature | Status |
| --- | --- | --- |
| GT-1 | Local shell sessions and background lifecycle | Available |
| GT-2 | Fullscreen and Reader | Available |
| GT-3 | Alpine and Ubuntu installation | Available |
| GT-4 | Ghostty terminal rendering and keyboard input | Available |
| GT-5 | Scrollback selection and clipboard paste | Available |
| GT-6 | Device-local control API and CLI (behind Developer Mode) | Available |
| GT-7 | Opt-in phone storage mount in Alpine | Available |
| GT-8 | [Incoming public-key SSH for Alpine and Ubuntu](linux-guests.md#ssh-into-a-guest) | Available |
| GT-9 | [Offline dictation into a session](offline-stt-plan.md) | Available |
| GT-10 | [Offline read-aloud for terminal text](offline-tts-plan.md) | Planned |
| GT-11 | Control API events and streaming output | Planned |
| GT-12 | Scheduled jobs and cron | Planned |
| GT-13 | Inline terminal graphics | Planned |
| GT-14 | [Saved hosts and persistent remote shells](../ghost-link/README.md) | Available via Ghost Link |
| GT-15 | [First-run guest setup](#gt-15-first-run-guest-setup) | Available |
| GT-16 | [Private device discovery and remote shells](../PRD.md#gt-16-private-device-discovery-and-remote-shells) | Deferred |
| GT-17 | [Configurable terminal shortcut bar](config.md) | Available |
| GT-18 | [Shared Zsh settings in every guest](#gt-18-shared-zsh-settings) | Available |
| GT-19 | [Guest CLI for config validation and dictation normalization](agent-tools.md) | Implemented |
| GT-20 | [Preview a host’s localhost service on Android](ghost-link-preview.md) | Available |
| GT-21 | [`ghost-rsh` remote exec over Iroh and file-backed `dictation.toml`](config.md#dictation-configuration) | Implemented |
| GT-22 | [Desktop Ghost Link CLI](../ghost-link/README.md#desktop-shells-gt-22) for macOS and Linux. Pair by invitation, save a host alias and resume a named shell with `ghost devbox`. | Implemented |
| GT-23 | Diagnostics CLI. `ghost doctor` checks the daemon, pairing, reachability and direct or relayed path without printing secrets. | Implemented |
| GT-24 | Two-word pairing with a short-lived, single-use code and explicit host approval. Keep QR and text invitations. | Implemented |
| GT-25 | Generic TCP forwarding to an approved host loopback port. Keep GT-20 for authenticated Android browser previews. | Implemented |
| GT-26 | Run `ghost tunnel 6078` in a remote shell or a persistent terminal pane. Choose a running remote shell with `--session ID` and an exact phone port with `--local PHONE_PORT`. The forward closes when the command exits. | Implemented |
| GT-27 | Package the client, daemon and administration commands in one `ghost` binary per platform. | Nice to have |
| GT-28 | Keep your place in terminal scrollback during input and return to live output. | Implemented |
| GT-29 | Glass controls and a sliding transcript keep the latest words visible. | Implemented |
| GT-30 | Run on Android 11 and newer. | Implemented |
| GT-31 | Show the newest dictated words in any script and keep the recording capsule dark glass. | Implemented |
| GT-32 | Insert dictation when recording stops and confirm it on the microphone key. | Implemented |
| GT-33 | Show the launch screen's ring sculpture as the app icon, including the themed icon. | Implemented |
| GT-34 | Hide and reopen the session sidebar in portrait and landscape. | Implemented |
| GT-35 | Give devices local names in local config so paired hosts can be renamed or reset on this phone. | Implemented |
| GT-36 | Choose light or dark terminal colours, or follow Android. | Implemented |
| GT-37 | Keep the shell attached when a Ghost Link path stalls. Warn on a slow reply and refresh Iroh once when traffic stops. | Implemented |

The [product requirements](../PRD.md) describe the terminal features and roadmap. The [changelog](../CHANGELOG.md) indexes shipped versions, with one entry per version in [`changelog/`](../changelog/).

## GT-15 First-run guest setup

One setup path serves Alpine and Ubuntu LTS. A new user taps **Set up** for a distro and the app installs it, runs the bundled bootstrap in the guest, and opens a shell. No separate download or existing dotfiles checkout is needed.

1. [guest-prerequisites.sh](../app/src/main/assets/guest-prerequisites.sh) installs the base packages each guest needs with `apk` or `apt-get`: curl, CA certificates, Git, xz, Zsh, OpenSSH, Python 3, rsync, and flock/jq where the distro has them.
2. [mise-bootstrap.sh](../app/src/main/assets/mise-bootstrap.sh) installs one pinned mise archive: the musl build on Alpine, the glibc build on Ubuntu. It reuses an existing install and verifies `mise --version` and `mise exec -- TOOL --version`.
3. [guest-bootstrap.sh](../app/src/main/assets/guest-bootstrap.sh) installs Herdr, PiG, and Codex through mise and pinned archives, then checks the terminal config helper, the skill, and the shell tools.
4. Each distro writes its own completion marker after those checks pass. A rerun continues in place behind a lock and changes nothing that is already installed.

The [Alpine bootstrap reference](../tools/guest-bootstrap.sh) is the same script the app mounts, distro-agnostic.

### Acceptance checks

- On a fresh Alpine or Ubuntu install, one setup action installs the base tools. A new shell can run `mise --version`, `zsh --version`, `curl --version`, and `git --version`.
- mise runs in both guests, including `mise exec -- pig --version` and `mise exec -- herdr --version`, and `codex --version` succeeds on an ARM64 phone.
- An existing install without a completion marker is set up in place, and the flock keeps a second run from duplicating the work.
- A rerun after success or interruption preserves existing shell settings and authorized keys. It installs only missing components and reports any step that still needs attention.

## GT-18 Shared Zsh settings

Both guests source one configuration file at `~/.config/ghost-terminal/shared/ghost-shell.zsh`, mounted from app storage. It holds the prompt, completion setup, fzf bindings, mise activation, the `SHELL` fix and the Git aliases. Editing it in either guest changes both shells, and it survives a distro reinstall. Startup files stay per-distro: `~/.zshrc` sources the shared file, and an older Alpine install keeps its additions in `~/.config/ghost-terminal/local.zsh`, which loads last. [Configuration reference](config.md)
