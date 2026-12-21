# Ghost Terminal product requirements

## Purpose

Make an Android phone a compute environment I can use directly and control from scripts. Give local Linux sessions the same place in the UI as remote sessions will have later. A session started with an API call should appear in the UI, and a session started in the UI should be available to a script.

See the [feature index](docs/features.md) for stable IDs and status.

## First release

- **GT-1.** The terminal opens directly to an active session. Switch or start local sessions from the sessions drawer, and rename or close the current shell from terminal options. A session stays with the app while its service is alive. Show the exit status if the shell stops.
- **GT-2.** Fullscreen hides Android's system bars and keeps one way back. The sessions drawer stays reachable from the left edge there, carrying the session list and `Exit fullscreen`, so switching sessions never needs an exit first. Reader opens a selectable snapshot of the visible terminal text while preserving the live shell's grid and scroll position.
- **GT-3.** Install Alpine or Ubuntu LTS with one action. Display install progress, support cancellation and retries, then open a shell. Opening a second shell uses the same files and installed packages. Distro files survive an app or phone restart.
- **GT-4, GT-5.** Use Ghostty VT for normal and alternate screens, terminal colors, keyboard encoding, and scrollback. Support hardware and touch Ctrl-C, character-range selection across scrollback, and clipboard paste for text and image file paths.
- **GT-6.** Provide an opt-in device-local API for listing, opening, inspecting, resizing, typing into, and closing sessions, as well as managing distro installs. Supply a small CLI that uses that API. Turning control off closes the listener and revokes its token.
- Start on ARM64 Android. The APK owns the PRoot runtime and distro installs. Android app code is Kotlin, with a JNI bridge to Ghostty and PTY operations. The first implementation manages the two pinned distro images in Kotlin and uses Termux's PRoot binaries.
- **GT-1, GT-7.** Request notification permission when the user starts work that can continue in the background. Store distro files in app-private storage. By default, mount the phone's primary shared storage at `/mnt/phone` in new Alpine sessions once the user grants Android file access. The Alpine card controls the mount for both UI and API sessions. If the user skips permission, Alpine still opens.
- Microphone access and remote services have their own permission or setup flows when those features ship.

Release checks include a fresh install of each distro on Android, running a newly installed package with `apk` and `apt`, reopening the distro with its files intact, and switching between concurrent sessions. Run Herdr in Alpine as the practical full-screen workflow. Verify that the UI and API observe the same session and that disabling control rejects further requests. Test a physical phone in addition to the emulator before calling device support complete.

## Roadmap and original goals

Offline dictation (GT-9), persistent remote shells via Ghost Link (GT-14) and setup for both guests (GT-15) are available. The original SSH proposal below describes a different transport. See [what to ship next](docs/ship-next.md) for current priorities.

| ID | Feature | Intended behavior |
| --- | --- | --- |
| GT-9 | Voice mode | Start and stop dictation from an active session. Preview transcribed shell input before sending it. Request microphone access when the user first starts voice input. See the [offline dictation plan](docs/offline-stt-plan.md). |
| GT-10 | Offline read-aloud | Read selected terminal text aloud with an offline voice. See the [text-to-speech plan](docs/offline-tts-plan.md). |
| GT-11 | Programmatic control | Expand the initial API with event subscriptions and streaming output for automation clients. Define versioning and credentials before exposing additional transports. |
| GT-12 | Scheduled jobs and cron | Define and inspect jobs tied to a distro or remote host. Save schedules and run history. Decide how to report deferred or missed jobs under Android background limits and distinguish phone-side schedules from guest cron. |
| GT-13 | Inline graphics | Evaluate rendering images in the terminal. |
| GT-14 | Persistent remote sessions | Save SSH hosts and reconnect through Mosh or autossh where supported. Use a remote multiplexer such as Herdr or tmux when a shell must survive the client being killed. Verify host identity, store credentials securely, and surface reconnect state in the session list. |
| GT-15 | First-run Alpine setup | Set up Zsh, curl, Git, mise, optional runtimes and Codex CLI, and key-only SSH from the [bundled bootstrap flow](docs/features.md#gt-15-first-run-guest-setup). |
| GT-16 | Private device discovery and remote shells | Find other Ghost Terminal devices enrolled under your identity and open a shell by name. See the [device discovery requirements](#gt-16-private-device-discovery-and-remote-shells). |

### GT-16 Private device discovery and remote shells

**Status.** Deferred, with no target release.

After I enroll two Android devices under the same identity, each appears in the other's sessions drawer. I can select either device by name and open a new shell in its Alpine environment without looking up an IP address or port. This works on the same Wi-Fi and when one device is on mobile data.

Today, `ghost-ssh` accepts SSH connections to Alpine using an authorized key. The client still needs the phone's reachable address or Tailscale name. [Ghost Terminal SSH setup](docs/linux-guests.md#ssh-into-a-guest)

#### Requirements

- Enroll each device once under the user's identity. A sign-in or enrollment token can associate the device with the user's private device group. Each device keeps its entry and display name when its network address changes.
- Populate the sessions drawer automatically with the other devices in the group. Keep unreachable devices visible and distinguish an unreachable device from one that has remote shell access turned off.
- Let the owner opt in to incoming shell access on each device. After setup, **Connect** opens an authenticated SSH shell. Verify the host's identity before opening the shell.
- Limit discovery and new shell connections through the feature to devices enrolled under the same identity. Let the owner remove one device and revoke its access independently.

#### Acceptance checks

- Enroll two physical Android phones under one identity. Confirm each appears by name in the other's sessions drawer. Enable incoming shell access and open an interactive Alpine shell in both directions.
- Move one phone from Wi-Fi to mobile data. Open a new shell from the same device entry without editing connection settings.
- Turn off incoming shell access on one phone. Confirm the other phone shows that access is off. Take the first phone offline and confirm the other phone shows that it is unreachable.
- Confirm that a device under a different identity can neither discover the phones nor connect through this feature. Remove one of the original phones and confirm it loses discovery and new shell access to the group.

#### Setup decision and references

Decide whether users can join an existing tailnet through the Tailscale Android app or need to complete enrollment inside Ghost Terminal. In either case, Ghost Terminal presents the device list and opens the shell.

- Tailscale provides a private network across the devices. Its Android client can also join a network coordinated by Headscale, a self-hosted Tailscale control server. [Tailscale Android setup](https://tailscale.com/docs/install/android), [Tailscale source](https://github.com/tailscale/tailscale), [Headscale overview](https://headscale.net/stable/), [Android with Headscale](https://headscale.net/stable/usage/connect/android/)
- DERP can relay encrypted traffic when the devices cannot connect directly. [Tailscale DERP documentation](https://tailscale.com/docs/reference/derp-servers), [`cmd/derper` source](https://github.com/tailscale/tailscale/tree/main/cmd/derper)

## Code ownership

- The Kotlin core owns session identity and lifecycle. UI and programmatic controls call the same small `Sessions`, `TerminalSession`, and `Distros` interfaces.
- The runtime owns PTYs, Ghostty, guest command lines, and distro file layout. Add another shell provider when remote sessions arrive.
- The Android UI owns permission prompts and clipboard interactions. The listener owns request parsing and authentication. Neither transport defines session behavior.
- Voice and image input should become explicit actions on a session. Scheduling should call the same operations as interactive clients and own its own history.
