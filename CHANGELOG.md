# Ghost Terminal changelog

Each release has one entry in [`changelog/`](changelog/) with its date, Android version code, feature
IDs, and notes. This file is only the index; write the entry before you release that version.

<!-- changelog:index:start -->
| Version | Released | Code | Notes |
| --- | --- | --- | --- |
| [0.30.7](changelog/0.30.7.md) | 2027-01-01 | 116 | Network changes now force a rebind; the gate-off path keeps 0.30.4's warnings. |
| [0.30.6](changelog/0.30.6.md) | 2026-12-31 | 115 | TinyASR English is now an optional offline dictation engine. |
| [0.30.5](changelog/0.30.5.md) | 2026-12-31 | 114 | Ghost Link stalls now force an Iroh transport rebind via a vendored patch. |
| [0.30.4](changelog/0.30.4.md) | 2026-12-31 | 113 | Ghost Link warns on a stalled path and refreshes without dropping the shell. |
| [0.30.3](changelog/0.30.3.md) | 2026-12-31 | 112 | Dictate in English offline with the built-in Miskal EN-LM model. |
| [0.30.2](changelog/0.30.2.md) | 2026-12-31 | 111 | Phonon 2.5 is now the only dictation engine. |
| [0.30.1](changelog/0.30.1.md) | 2026-12-31 | 110 | Ghost Link keeps active file transfers when a paired host refreshes its ticket. |
| [0.30.0](changelog/0.30.0.md) | 2026-12-31 | 109 | Major performance wins across rendering, Vault, Ghost Link, and dictation. |
| [0.29.12](changelog/0.29.12.md) | 2026-12-30 | 108 | Holding Backspace now keeps deleting until you release it. |
| [0.29.11](changelog/0.29.11.md) | 2026-12-30 | 107 | Yellow, green and other pale text is now readable in Light. |
| [0.29.10](changelog/0.29.10.md) | 2026-12-30 | 106 | Choose light or dark terminal colours, or follow Android. |
| [0.29.9](changelog/0.29.9.md) | 2026-12-30 | 105 | Rename devices locally, default connection details on, and toggle the sidebar. |
| [0.29.8](changelog/0.29.8.md) | 2026-12-29 | 104 | Hide the sidebar in portrait or landscape to give the terminal more room. |
| [0.29.7](changelog/0.29.7.md) | 2026-12-29 | 103 | Ghost Terminal runs on Android 11 and 12 again. |
| [0.29.6](changelog/0.29.6.md) | 2026-12-28 | 102 | The app icon is now the ring sculpture from the launch screen. |
| [0.29.5](changelog/0.29.5.md) | 2026-12-28 | 101 | Dictation inserts as soon as you stop: tap the mic, speak, tap again. |
| [0.29.4](changelog/0.29.4.md) | 2026-12-27 | 100 | Hardware keyboard focus returns reliably after closing the sessions drawer. |
| [0.29.3](changelog/0.29.3.md) | 2026-12-27 | 99 | Graphite simplifies the launcher, session drawer and terminal controls. |
| [0.29.1](changelog/0.29.1.md) | 2026-12-27 | 98 | Fix glass reflections, dictation text direction and the recording capsule. |
| [0.29.0](changelog/0.29.0.md) | 2026-12-27 | 97 | Glass controls and a sliding transcript keep the latest words visible. |
| [0.28.0](changelog/0.28.0.md) | 2026-12-27 | 96 | Ghost Terminal now requires Android 13 or newer. |
| [0.27.0](changelog/0.27.0.md) | 2026-12-26 | 95 | Choose C++ or experimental Zig/Vulkan in Phonon dictation settings. |
| [0.26.5](changelog/0.26.5.md) | 2026-12-26 | 94 | Harden docked dictation transitions, engine identity, and setup prompts. |
| [0.26.4](changelog/0.26.4.md) | 2026-12-25 | 93 | Docked dictation bar opens instantly on Stop with dotted armed insert. |
| [0.26.3](changelog/0.26.3.md) | 2026-12-25 | 92 | Multi-file `ghostctl offer` queues, full-page Files inbox, and top-row image up… |
| [0.26.2](changelog/0.26.2.md) | 2026-12-25 | 91 | Speed up Cohere Nano Redux offline dictation encoding by 5.1x on 35 s clips. |
| [0.26.1](changelog/0.26.1.md) | 2026-12-25 | 90 | Verify releases with headless `apksim` smoke and 15-class UI instrumentation. |
| [0.26.0](changelog/0.26.0.md) | 2026-12-25 | 89 | Live incoming Ghost Link upload notifications with one-tap Accept. |
| [0.25.0](changelog/0.25.0.md) | 2026-12-25 | 88 | Major runtime speedup across terminal rendering, shells, and Ghost Link. |
| [0.24.19](changelog/0.24.19.md) | 2026-12-23 | 87 | Live output shrinks to a small down arrow after three seconds. |
| [0.24.18](changelog/0.24.18.md) | 2026-12-23 | 86 | Keep your place in scrollback while typing or pasting into a live terminal. |
| [0.24.17](changelog/0.24.17.md) | 2026-12-21 | 85 | Remove Android bridge, opt-in phone storage, and Developer Mode Control. |
| [0.24.16](changelog/0.24.16.md) | 2026-12-20 | 84 | Keep cancelled discards, downloads, and fullscreen overlays consistent. |
| [0.24.15](changelog/0.24.15.md) | 2026-12-20 | 83 | Select on the first hold after a repaint and preview the text Apply keeps. |
| [0.24.14](changelog/0.24.14.md) | 2026-12-20 | 82 | Keep selected text visible when the copy controls appear. |
| [0.24.13](changelog/0.24.13.md) | 2026-12-20 | 81 | Open the same port on several Ghost Link hosts at once. |
| [0.24.12](changelog/0.24.12.md) | 2026-12-20 | 80 | Copy text inside a terminal pane without picking up neighboring panes. |
| [0.24.11](changelog/0.24.11.md) | 2026-12-20 | 79 | Keep scrolling smoothly while live output trims older terminal history. |
| [0.24.10](changelog/0.24.10.md) | 2026-12-20 | 78 | Touch moving scrollback to stop it without a jump under your finger. |
| [0.24.9](changelog/0.24.9.md) | 2026-12-20 | 77 | Drag through terminal history smoothly and flick to keep scrolling. |
| [0.24.8](changelog/0.24.8.md) | 2026-12-20 | 76 | Meet Obsidian, with warm dark surfaces and champagne accents. |
| [0.24.7](changelog/0.24.7.md) | 2026-12-19 | 75 | Unified terminal notifications into overlay chips without resizing the PTY. |
| [0.24.6](changelog/0.24.6.md) | 2026-12-19 | 74 | Keep using a paired shell over your hotspot with mobile data off. |
| [0.24.5](changelog/0.24.5.md) | 2026-12-18 | 73 | Fix a crash when tapping the microphone with Phonon installed. |
| [0.24.4](changelog/0.24.4.md) | 2026-12-17 | 72 | Add session-aware port forwarding with ghost tunnel from a remote shell. |
| [0.24.3](changelog/0.24.3.md) | 2026-12-17 | 71 | Add generic TCP forwarding over Ghost Link with ghost forward and ghostctl. |
| [0.24.2](changelog/0.24.2.md) | 2026-12-17 | 70 | Add two-word pairing across Ghost Link and Android with explicit host approval. |
| [0.24.1](changelog/0.24.1.md) | 2026-12-17 | 69 | Add ghost doctor diagnostics CLI for Ghost Link hosts without printing secrets. |
| [0.24.0](changelog/0.24.0.md) | 2026-12-17 | 68 | Harden Ghost Link desktop reconnects, session locking, and terminal I/O. |
| [0.23.33](changelog/0.23.33.md) | 2026-12-16 | 67 | Ghost Link file and image transfers release sockets on cancellation or failed s… |
| [0.23.32](changelog/0.23.32.md) | 2026-12-16 | 66 | Reader freezes the terminal in place with a light gray tint. |
| [0.23.31](changelog/0.23.31.md) | 2026-12-16 | 65 | Fewer idle wakeups. |
| [0.23.30](changelog/0.23.30.md) | 2026-12-16 | 64 | Core reliability primitives. |
| [0.23.29](changelog/0.23.29.md) | 2026-12-15 | 63 | Edge-to-edge scrolling and thread-safe state updates. |
| [0.23.28](changelog/0.23.28.md) | 2026-12-15 | 62 | Landscape layout fixes. |
| [0.23.27](changelog/0.23.27.md) | 2026-12-15 | 61 | Hardened terminal lifecycles. |
| [0.23.26](changelog/0.23.26.md) | 2026-12-15 | 60 | Session continuity. |
| [0.23.25](changelog/0.23.25.md) | 2026-12-15 | 59 | Keep the same Ghost Link connection and retry timer when Android rebuilds the t… |
| [0.23.24](changelog/0.23.24.md) | 2026-12-15 | 58 | Rotate your phone between portrait and landscape while using Ghost Link. |
| [0.23.23](changelog/0.23.23.md) | 2026-12-15 | 57 | Choose English or automatic language detection for Phonon dictation. |
| [0.23.22](changelog/0.23.22.md) | 2026-12-14 | 56 | Preview a Mac or Linux HTTP server on your paired phone. |
| [0.23.21](changelog/0.23.21.md) | 2026-12-14 | 55 | Open a new Alpine or Ubuntu session and run `ghost-tools list --json` to discov… |
| [0.23.20](changelog/0.23.20.md) | 2026-12-14 | 54 | Share a screenshot to Ghost Terminal, switch to the right shell and tap Paste i… |
| [0.23.19](changelog/0.23.19.md) | 2026-12-13 | 53 | Open the sidebar in fullscreen with the new button or swipe in from the middle… |
| [0.23.18](changelog/0.23.18.md) | 2026-12-13 | 52 | Open Files on a paired host to send or receive a file up to 256 MiB. |
| [0.23.17](changelog/0.23.17.md) | 2026-12-13 | 51 | Ghost Link releases unused connections after two minutes. |
| [0.23.16](changelog/0.23.16.md) | 2026-12-13 | 50 | Open the same sidebar in local and Ghost Link shells. |
| [0.23.15](changelog/0.23.15.md) | 2026-12-13 | 49 | Paste a screenshot into a Ghost Link shell from the clipboard or a compatible k… |
| [0.23.14](changelog/0.23.14.md) | 2026-12-13 | 48 | Ghost Link adds an optional connection recorder for diagnosing interruptions. |
| [0.23.13](changelog/0.23.13.md) | 2026-12-13 | 47 | Ghost Link keeps your shell open through slow replies and network changes. |
| [0.23.12](changelog/0.23.12.md) | 2026-12-13 | 46 | Home has a direct Terminal config shortcut and a sidebar for sessions, Ghost Li… |
| [0.23.10](changelog/0.23.10.md) | 2026-12-13 | 45 | Exited and killed shells now disappear from the switcher automatically. |
| [0.23.9](changelog/0.23.9.md) | 2026-12-13 | 44 | Ghost Link catches up on missed output after a disconnect. |
| [0.23.8](changelog/0.23.8.md) | 2026-12-13 | 43 | Ghost Link reconnects to the same running shell after a network interruption. |
| [0.23.7](changelog/0.23.7.md) | 2026-12-13 | 42 | Ghost Link shells now use the same header and shortcut bar as Alpine. |
| [0.23.6](changelog/0.23.6.md) | 2026-12-12 | 41 | Ghost Link and optional Cohere Nano Redux dictation are together on main. |
| [0.23.5](changelog/0.23.5.md) | 2026-12-12 | 40 | Try Cohere Nano Redux for offline dictation on supported ARM64 phones. |
| [0.23.4](changelog/0.23.4.md) | 2026-12-12 | 39 | Pair your phone with a Mac or Linux host and return to a running shell. |
| [0.23.1](changelog/0.23.1.md) | 2026-12-12 | 38 | Read local scrollback and keep your place while a connection recovers. |
| [0.20.8](changelog/0.20.8.md) | 2026-12-12 | 37 | Tap the session count to switch shells or close several in a row. |
| [0.20.7](changelog/0.20.7.md) | 2026-12-12 | 36 | The launcher icon now fits a round mask instead of being cropped. |
| [0.20.6](changelog/0.20.6.md) | 2026-12-12 | 35 | Keep the last screen and drop input while a session reconnects. |
| [0.20.5](changelog/0.20.5.md) | 2026-12-10 | 34 | Choose Whistle for offline dictation in Settings. |
| [0.20.4](changelog/0.20.4.md) | 2026-12-10 | 33 | Ubuntu now gets the same one-tap setup as Alpine, with its own SSH on 2223. |
| [0.20.3](changelog/0.20.3.md) | 2026-12-10 | 32 | Close the sessions drawer with one tap on the terminal, without opening the key… |
| [0.20.2](changelog/0.20.2.md) | 2026-12-10 | 31 | Restore Alpine Zsh startup after upgrading to 0.20.1. |
| [0.20.1](changelog/0.20.1.md) | 2026-12-10 | 30 | Customize the terminal shortcut bar in `terminal.toml`, including key order, la… |
| [0.20.0](changelog/0.20.0.md) | 2026-12-09 | 29 | Replace the connections sheet and home session list with one sessions drawer. |
| [0.19.0](changelog/0.19.0.md) | 2026-12-09 | 28 | Keeps dictation takes and available audio on the device, including discards. |
| [0.18.4](changelog/0.18.4.md) | 2026-12-09 | 27 | Device test build of 0.18.3, so the phone receives the deep-module refactor as… |
| [0.18.3](changelog/0.18.3.md) | 2026-12-09 | 26 | Keep the same shells, dictation flow and Alpine setup, with session, distro, no… |
| [0.18.2](changelog/0.18.2.md) | 2026-12-09 | 25 | Keep Esc, Ctrl and Tab pinned only when the rail keeps 88 dp. |
| [0.18.1](changelog/0.18.1.md) | 2026-12-09 | 24 | Open a second row of arrows, PgUp and PgDn when the keyboard is down. |
| [0.18.0](changelog/0.18.0.md) | 2026-12-09 | 23 | Show live subtitles above the terminal shortcuts as you dictate. |
| [0.17.1](changelog/0.17.1.md) | 2026-12-09 | 22 | Show live subtitles above the terminal shortcuts as you dictate. |
| [0.17.0](changelog/0.17.0.md) | 2026-12-09 | 21 | Save edited dictation locally with what Phonon heard, what the review showed, a… |
| [0.16.3](changelog/0.16.3.md) | 2026-12-09 | 20 | Phonon 2.5 uses a faster encoder on supported ARM CPUs. |
| [0.16.2](changelog/0.16.2.md) | 2026-12-08 | 19 | Phonon 2.5 keeps downloading when Ghost Terminal goes to the background. |
| [0.16.1](changelog/0.16.1.md) | 2026-12-08 | 18 | Dictate into a terminal with Phonon 2.5. |
| [0.16.0](changelog/0.16.0.md) | 2026-12-08 | 17 | Start an Amazon Shopping or Blinkit session from Control and use PiG's `search_… |
| [0.1.15](changelog/0.1.15.md) | 2026-12-07 | 16 | Open the keyboard automatically when you start a new Alpine shell so you can ty… |
| [0.1.14](changelog/0.1.14.md) | 2026-12-07 | 15 | Redesigned the terminal header with a graphite session picker, a live status in… |
| [0.1.13](changelog/0.1.13.md) | 2026-12-05 | 14 | Tap web links to open them in the phone’s browser. |
| [0.1.12](changelog/0.1.12.md) | 2026-12-05 | 13 | Set up Alpine in one tap. |
| [0.1.11](changelog/0.1.11.md) | 2026-12-05 | 12 | Run `ghost-ssh` or `ghost-ssh --background` without an IP address. |
| [0.1.10](changelog/0.1.10.md) | 2026-12-05 | 11 | Fullscreen extends the terminal to the screen edges and keeps the Esc, Ctrl, Ta… |
| [0.1.9](changelog/0.1.9.md) | 2026-12-05 | 10 | Enable Oxmgr in Alpine with `oxmgr enable`. |
| [0.1.8](changelog/0.1.8.md) | 2026-12-05 | 9 | Fullscreen keeps the terminal clear of the camera notch and fills the cutout ar… |
| [0.1.7](changelog/0.1.7.md) | 2026-12-05 | 8 | Run `ghost-ssh PHONE_IP` from Alpine to accept public-key SSH logins on port 22… |
| [0.1.6](changelog/0.1.6.md) | 2026-12-05 | 7 | Long-press a shell command to select it across wrapped rows and recognized cont… |
| [0.1.5](changelog/0.1.5.md) | 2026-12-05 | 6 | Paste an image from the clipboard or keyboard as a file path in Android, Alpine… |
| [0.1.4](changelog/0.1.4.md) | 2026-12-05 | 5 | Switch sessions from the Connections sheet, use terminal shortcuts with the key… |
| [0.1.3](changelog/0.1.3.md) | 2026-12-05 | 4 | Mount shared phone storage at `/mnt/phone` in Alpine after granting file access. |
| [0.1.2](changelog/0.1.2.md) | 2026-12-05 | 3 | Show a blinking vertical cursor by default and honor applications’ requests for… |
| [0.1.1](changelog/0.1.1.md) | 2026-12-05 | 2 | Added the Chuchu-based terminal renderer, pinch-to-zoom, and text-size controls. |
| [0.1.0](changelog/0.1.0.md) | 2026-12-05 | 1 | Open Android shells, install Alpine or Ubuntu, and control local Ghostty sessio… |
<!-- changelog:index:end -->

## Release steps

1. Describe the shipped change in `changelog/<version>.md`. The version is the current patch version
   plus one, and the entry's version code is the current code plus one.
2. Run `tools/check-release --write-index` to refresh the table above, then `tools/check-release` to
   confirm the entries, version codes, index, and tags agree.
3. Run `tools/release` for a full release, `--build-only` for a device test, or `--publish-current`
   to retry a failed upload. The Slack post uses the entry's notes.
4. Commit the release, then tag it with `git tag v<version>`.

`tools/check-release` fails when a version file is malformed or out of order, when the index is
stale, when `app/build.gradle.kts` disagrees with the newest entry, when the version being released
has no entry, or when a shipped version has no `v*` tag.

Before releasing a config change, run `just test` to check the fixtures for shipped config schemas.
