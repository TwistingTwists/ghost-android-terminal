# Ghost Terminal

Native Kotlin Android terminal manager with Ghostty VT, interactive PTYs, Alpine and Ubuntu LTS, and a device-local control API. See [the PRD](PRD.md) for the release criteria and roadmap.

For persistent remote shells and saved history see the [Ghost Link setup guide](ghost-link/README.md).

## Build

Use stable Rust, JDK 17, Python 3, and the Android SDK with platform 36, NDK 28.2.13676358, and CMake 3.22.1.

```sh
rustup target add aarch64-linux-android
./tools/prepare-native.py
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK targets ARM64. The preparation script checks the hashes of the Ghostty static library and Termux runtime packages. Runtime sources are [Ghostty at the packaged revision](https://github.com/ghostty-org/ghostty/tree/b0947378349eff70f7030dda0e6d022fae1e6fbd), [Termux PRoot](https://github.com/termux/proot/tree/v5.1.107.104), [Termux package recipes](https://github.com/termux/termux-packages/tree/master/packages), [talloc](https://talloc.samba.org/), and [libandroid-shmem](https://github.com/termux/libandroid-shmem). The distro importer uses pinned official ARM64 root filesystem archives and packages Termux's PRoot plus its loader. It implements the two-distro install workflow in Kotlin.

See the [code quality playbook](docs/playbooks/code-quality.md) for Kotlin de-slop, Semguard, package dependency checks and architecture reviews.

## Customize the shortcut bar

Open **Terminal options → Terminal config** to find `terminal.toml`, check the active
settings, and export or import a copy. You can change the keys, their order and labels,
or add a key that types a command. Use this setting to hide the bar in fullscreen until
you tap the terminal and open the keyboard.

```toml
version = 1

[bar]
fullscreen = "keyboard"
reveal_on_tap = true
```

From a new Alpine shell, you or your agent can edit
`~/.config/ghost-terminal/app/terminal.toml`. The app applies valid edits while it is running
and keeps the last accepted settings if an edit fails validation.
[Terminal configuration reference](docs/config.md)

## Dictate into a terminal

Tap the microphone in the terminal shortcut bar. On first use, download Phonon 2.5 (183 MB), then tap the microphone again and grant microphone access. Phonon is the default and runs offline in 25 languages.

To try Whistle, open **Terminal options → Dictation settings** and choose Whistle. Its weights download separately. Use the same mic button with any model and switch back to Phonon in settings. Whistle supports English, German, French, Spanish, Italian, Dutch, and Polish. [Whistle model](https://www.cactuscompute.com/blog/whistle)

On ARM64 devices with dot-product instructions, open **Terminal options → Dictation settings → Cohere Nano Redux**. Tap **Download 175 MB**, wait for **Installed**, then select the engine. For offline setup, choose **Install from file** and select the [pinned model](https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit/resolve/2631330c1dadf86fe153a32ca801e7b550dda504/cohere-nano-redux.bin). The app checks the file size and SHA-256. You can switch back to Phonon at any time.

Redux is experimental. It detects the language on each chunk and can mishear names and short commands. Check the draft before inserting it. The app uses its own CPU runtime for the [Redux weights](https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit), derived from [Cohere Transcribe 2 Nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano).

For manual Phonon setup, save the model archive to your phone. Tap the microphone, choose **Install from file**, and select the archive. The app verifies the archive before installation. [Phonon 2.5 model archive](https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz)

Speak and watch for subtitles above the shortcuts. Tap **Stop dictation** to review the full transcript. Edit it if needed, then tap **Insert** to paste it at the terminal cursor. Press Enter separately to submit a shell command. [Dictation details and attribution](docs/offline-stt-plan.md)

Open **Terminal options → Dictation settings** to add or edit personal aliases. A spoken phrase such as “cube control” appears as `kubectl` in the review draft.

When you edit a draft and tap **Insert**, Ghost Terminal saves the latest 500 corrections in a local database. Use **Export JSONL** to save a copy through Android’s file picker or **Clear dictation history** to remove the saved corrections. Microphone recordings stay in memory for transcription.

## Release to Slack

Add an entry to `changelog/<version>.md` with its release date, Android version code, feature IDs, and notes, then run `./tools/check-release --write-index` to refresh the [index](CHANGELOG.md). Run `./tools/release` to bump the patch version and Android version code, build and verify the ARM64 APK, and upload it to `your-release-channel`. The release runs `./tools/check-release` first and refuses to build a version that has no entry. The Slack post uses that entry’s notes by default. Pass `--notes` to override the post text. The script uses the local Android SDK, JDK, and authenticated `slackcli`. The versioned APK and Slack receipt are under `app/build/outputs/apk/release/`.

Use `./tools/release --build-only` to build the bumped version for device testing, then `./tools/release --publish-current` to upload that exact APK. Use `--publish-current` to retry if an upload fails after the APK builds. Tag the release after committing it: `git tag v<version>`.

## Set up Alpine or Ubuntu

Tap **Set up Alpine** or **Set up Ubuntu LTS** to install the distro and its shell tools, including Zsh, mise, Herdr, PiG, OpenSSH, and Codex. The first setup needs internet access. If interrupted, tap the same action or **Retry setup** to continue in the same distro; the setup holds a lock, so a second run waits instead of duplicating work. For an existing install, the setup adds tools in place and keeps your files and SSH keys. An Ubuntu image installed by an older version gets the same setup on its next start.

Open the sessions drawer (≡) and choose **SSH** for Alpine or **Ubuntu SSH** for Ubuntu to pair a public key or reuse the existing keys. Ghost Terminal runs each listener through its own Oxmgr service and shows the connection command and host-key fingerprint.

Both guests source one Zsh configuration at `~/.config/ghost-terminal/shared/ghost-shell.zsh`. It holds the prompt, completion, fzf bindings, mise activation, the `SHELL` fix, and the Git aliases. Edit it in either guest and the next prompt in both uses the change; a guest can add its own settings in `~/.config/ghost-terminal/local.zsh`.

## Use Android tools from the shell

Open a new Alpine or Ubuntu session and run `ghost-tools list --json`. The
[guest CLI](docs/agent-tools.md) checks staged TOML or the file on disk and
applies the phone’s personal dictation aliases to text. Discovery works offline.
Running either tool uses Control. Normalization also needs **Allow dictation normalization**.

## Search the demo catalog with PiG

1. In Ghost Terminal, open the sessions drawer (≡) → **Control → Android bridge**.
2. Tap **Open Accessibility settings**. Enable **Ghost Terminal catalog bridge**, then return to Ghost Terminal.
3. Tap **Start demo catalog session**.
4. Open a new Alpine shell and run these commands.

   ```sh
   apk add python3
   pig mcp add android --exposure direct -- /usr/local/bin/ghost-android-mcp
   pig mcp list
   ```

5. In PiG on the phone, reload the chat configuration with `/reload` or start a new chat. Ask PiG to open the Ghost Terminal demo catalog, search for `mug`, and read the result. The catalog returns `Demo Mug • ₹499 • In stock`.
6. Tap **Stop bridge** in the catalog or in **Control** to end the session.

**Copy PiG setup command** copies the MCP registration command. If PiG is installed through mise and is missing from your shell's PATH, run the PiG commands with `mise exec --`. If Android blocks the Accessibility toggle for a sideloaded APK, use the **Allow restricted settings** option in Ghost Terminal's Android app info. [Android restricted settings](https://support.google.com/android/answer/12623953)

The five MCP tools connect over a Unix socket that checks the app's Android UID. PiG runs in Ghost Terminal's Alpine environment. The service reads the search field, Search button, and result while the catalog is visible. Each action needs a current revision from `android_screen`. [Bridge source](app/src/main/java/dev/local/ghostterm/bridge)

## Search a store with PiG

After setting up the Android MCP server above, open the sessions drawer (≡) → **Control → Android bridge**. Start an Amazon Shopping or Blinkit session, then bring that app to the foreground. First-time setup may ask for notifications so the bridge can show its **Stop bridge** action.

Ask PiG in Ghost Terminal's Alpine environment to call `search_products` with a product name and an optional result limit from 1 to 8. It reports the visible listings, pack sizes, and displayed prices it finds. Tap **Stop bridge** from the notification or Control when you finish.

## Phone storage in Alpine

New Alpine sessions mount the phone’s primary shared storage at `/mnt/phone` after you grant Android file access. That includes folders such as `Download` and `DCIM`. The first Alpine launch offers the permission or lets you continue without storage.

Use **Distros → Alpine → Mount phone storage** to opt out for new sessions. After changing the switch or granting access, open a new Alpine session to apply the setting. UI and API sessions use the same setting.

## SSH into a guest

Open a new Alpine or Ubuntu session in Ghost Terminal and run `ghost-ssh`. The first run installs OpenSSH in that guest. If the guest has no authorized keys yet, paste the contents of `~/.ssh/id_ed25519.pub` from the Mac when prompted. Each guest keeps its own keys and host key.

From the Mac, run `ssh -p 2222 root@PHONE_ADDRESS` for Alpine or `ssh -p 2223 root@PHONE_ADDRESS` for Ubuntu, using the phone’s reachable IP address or Tailscale name. `ghost-ssh --port PORT` picks another port. OpenSSH listens on all local addresses by default, including addresses that become available after startup. Pass an IP to `ghost-ssh` to select one address. Compare the host-key fingerprint in the SSH prompt with the one printed in Ghost Terminal. Keep the session open while using SSH. Press Ctrl-C in that session to stop the listener.

## Run services in the background

In Alpine or Ubuntu, run `oxmgr enable` once. Ghost Terminal keeps the manager running when you close the terminal tab. It restores enabled services when you reopen the app. Each guest has its own manager and its own state, so enabling services in one does not start the other.

Run any command with `oxmgr start 'COMMAND' --name NAME`. Use `oxmgr list`, `oxmgr logs NAME`, `oxmgr stop NAME`, and `oxmgr restart NAME` to manage services.

To move SSH into the background, stop any foreground SSH listener first. Run `ghost-ssh --background` after enabling Oxmgr, or use the drawer's **SSH** and **Ubuntu SSH** actions, which do both. It reuses your existing SSH keys and registers the `ghost-ssh` service. Existing background SSH jobs also accept connections on all local addresses after upgrading. Use `oxmgr stop ghost-ssh` to stop SSH or `oxmgr disable` to turn off the manager.

## Terminal workspace

When a shell exits or is killed, Ghost Terminal removes it from the drawer and frees its slot, even if it was pinned. Reconnecting sessions keep their place. Any saved reading copies remain in **Saved history**.

Tap the session name, or swipe in from the left edge, to open the sessions drawer. It switches between running shells, starts a new one, opens SSH, and reaches distro management and programmatic control. Above 600 dp the drawer stays open beside the terminal instead of covering it. In fullscreen the same drawer is the way to switch sessions or exit fullscreen without leaving the terminal.

Tap a web link to open it in your phone’s browser. Ctrl-click still works with a mouse. Other taps go to terminal apps such as Herdr when they enable mouse input. Long-press a printed URL to select it across wrapped rows and copy it as one string.

Long-press a shell command to select it across wrapped rows and recognized continuation prompts. In a split terminal such as Herdr, long-press inside a pane to select text within its visible borders. If the boundaries are unclear, Ghost Terminal selects the usual line of output. Drag either handle to adjust the range, including after lifting your finger. Hold at the top or bottom edge to scroll. Tap **Copy** or **Paste** in the floating menu. To interrupt a foreground job, press **Ctrl-C**, tap **Ctrl** followed by **C**, or tap **^C**.

In a split pane, use **Adjust bounds** in the floating menu to set the left and right limits for your selection. Drag the handles again to include more text. **Join lines** shows a preview where you can choose which line breaks to remove before copying. Ordinary Copy keeps the visible breaks in split panes.

Hide the keyboard to open a second row of keys: the arrows plus **PgUp** and **PgDn**. The single row scrolls to the same keys while you type.

Use **Share → Ghost Terminal** in Photos to stage one image up to 64 MiB. Switch to the intended shell and tap **Paste image**. Sharing does not send anything to a host or change your clipboard. **Remove** discards the pending copy. **Terminal options → Saved images** shows files already pasted on this phone and lets you delete them individually.

Choose **Paste** in terminal options, press **Ctrl-Shift-V**, or select an image from a keyboard that supports image insertion. Ghost Terminal copies the image into app-private storage and inserts its path at the cursor. Alpine and Ubuntu expose the files under `/mnt/pasted-images`. The files stay available after the session ends and can be removed from the shell.

In a paired Ghost Link shell, **Paste** and keyboard image insertion upload the original image to a compatible host and insert its path without pressing Enter. The host retains the file, including for private shells. Older hosts remain text-only. See [image paste](docs/image-paste.md) for storage, limits and verification.

**Reader** captures the visible terminal text in a selectable snapshot. The shell continues to run with its current grid while you read. **Back to live** returns to the same session. The fullscreen button hides the system bars and trims the terminal controls. Tap **Exit** at the end of the shortcut row or use Android Back to return to the normal view.

## Terminal rendering

The Android renderer adapts the drawing passes, glyph fallback, and cursor shapes from [Chuchu’s TerminalCanvas](https://github.com/jossephus/chuchu/blob/d224458331894c7741b6e1d8fb3c75d7b6729e94/android/app/src/main/java/com/jossephus/chuchu/ui/terminal/TerminalCanvas.kt) to Ghost Terminal’s local sessions. Pinch to change text size or use the size buttons above the terminal. The terminal uses JetBrains Mono and falls back to Android system fonts and Noto Sans Symbols 2. The default cursor is a blinking vertical bar. The APK includes the renderer and font license notices.

## Control from a script

In the app, open **Control**, tap **Enable control**, and copy the access token. For access from an ADB-connected computer:

```sh
adb forward tcp:4739 tcp:4739
read -rs GHOSTTERM_TOKEN
export GHOSTTERM_TOKEN
./tools/ghostterm ping
./tools/ghostterm distro.install '{"environment":"alpine"}'
./tools/ghostterm distro.list
./tools/ghostterm session.open '{"environment":"alpine","title":"Alpine work"}'
./tools/ghostterm session.list
```

Paste the token at the silent `read` prompt, then press Enter. Use the ID returned by `session.open` in subsequent calls.

| Method | Fields |
| --- | --- |
| `ping` | None. Returns the protocol version. |
| `session.list` | None. Lists open sessions, including reconnecting ones. Each reports `command` (`argv`, `environment`, `mode`), `exitCode` (null), `disconnected`, `attempt` and `lastError`. A final exit removes the ID. |
| `session.open` | `environment` (`android`, `alpine`, `ubuntu`), optional `title`, `columns`, `rows` |
| `session.rename` | `id`, `title` |
| `session.send`, `session.paste` | `id`, `text`. Send a carriage return with `"\r"` to submit a command. |
| `session.key` | `id`, `key`, such as `Enter` or `Up` |
| `session.screen`, `session.close` | `id`. `session.screen` also reports `frames`, the number of frames the session has published, so a script can count how many updates a redraw took. |
| `session.resync` | `id`. The reconnect boundary: cancel a half-read escape sequence, put the modes back to their defaults, nudge the grid a column and back to force a repaint, and hold the frame until the repainted screen is finished. Reports `state` (the parser state it found: `ground`, `escape`, `csi`, `osc`, `string`), `cancelled`, `softReset`, `jiggled`, `ready` (`event` for a prompt mark, `idle` for a quiet window, `timeout` for the deadline), `ms`, and the byte counters `scanned`/`written`. |
| `session.resize` | `id`, `columns`, `rows` |
| `session.scroll` | `id`, signed `lines`. Zero returns to the live viewport. |
| `distro.list` | None |
| `distro.install`, `distro.cancel` | `environment` (`alpine`, `ubuntu`) |

Each TCP connection accepts one UTF-8 JSON request and returns one JSON response, both newline-terminated. The request contains `token`, `method`, and the method fields. A response contains `ok` and either `result` or `error`. The listener binds to device loopback and grants the token access to terminal input and output. Disable control in the app to revoke the token. Clear the ADB mapping with `adb forward --remove tcp:4739` when it is no longer needed.
