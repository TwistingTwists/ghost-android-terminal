# Ghost Terminal configuration file

Ghost Terminal reads `terminal.toml` for scrollback behavior, terminal margins, shortcut bar visibility, key order, labels, and custom
actions. Open **Terminal options → Terminal config** to see the active settings and file path.

The same settings apply to local and attached Ghost Link shells. Tap the fullscreen icon in the header to enter fullscreen. Keep `"keyboard"` in `bar.keys` for the keyboard toggle. With `reveal_on_tap = true`, tapping a remote terminal also opens the keyboard when a full-screen program handles the click.

## Where the file lives

| Context | Path |
| --- | --- |
| On the phone | `<filesDir>/config/terminal.toml` |
| In an Alpine or Ubuntu shell | `~/.config/ghost-terminal/app/terminal.toml` |

The phone path is canonical. The app mounts the config directory into new guest shells, so an
editor can replace `terminal.toml` atomically and both paths still point to the same file.
Use `ghost-terminal-config path` to find the current path after an upgrade.

The file lives in app storage and survives app upgrades and distro reinstalls. A factory reset
clears app storage, and Ghost Terminal disables Android automatic backup. Use **Export** to keep
a copy.

## Shared Zsh settings

The same mount carries the shell settings. Both guests source
`~/.config/ghost-terminal/shared/ghost-shell.zsh`, which the app writes once from the APK and
mounts from `<filesDir>/dotfiles`. It holds the prompt, completion setup, fzf bindings, mise
activation, the `SHELL` fix and the Git aliases. Edit it inside either guest and the file on the
phone changes, so the next prompt in both uses the edit. The app never overwrites it after the
first write.

Each distro keeps its own startup files. `~/.zshrc` sources the shared file. An Alpine install
from before the shared file keeps its own `~/.config/ghost-terminal/local.zsh`, which the shared
file sources last, so guest additions still win over a default.

## Format

A deliberately small subset of TOML, parsed by hand in `core` so the app needs no new dependency.
The supported subset is:

- comments starting with `#`,
- tables with dotted headers, `[bar]` and `[bar.labels]`,
- top-level key/value pairs before any table header,
- string values in double or single quotes,
- booleans, `true` and `false`,
- integers,
- arrays of strings, `[ "a", "b" ]`, possibly spanning lines,
- inline tables, `{ label = "Clr", send = "clear\n" }`,
- array-of-tables, `[[bar.custom]]`.

Unsupported syntax produces an error with a line number. The app validates the whole file
before making it active.

## Schema, version 1

```toml
version = 1

[terminal]
# Extra space inside the terminal viewport, in dp (0–64). Applies in fullscreen too.
margin_top_dp = 0
margin_left_dp = 0
scroll_on_input = "stay"    # "stay" | "follow" | "back"
theme = "dark"              # "dark" | "light" | "system" (follow Android)

[bar]
# When the bar is shown. "always" shows it always, "keyboard" only while the
# keyboard is up, "hidden" never.
visible = "always"

# What the bar does in fullscreen. "follow" uses the visible rule.
# "always" shows it, "hidden" hides it, and "keyboard" shows it with the keyboard.
fullscreen = "follow"

# Tap the terminal to show the keyboard. The bar appears with it when its
# visibility depends on the keyboard.
reveal_on_tap = true

# Which keys the bar holds, in order. See "Keys" below.
keys = ["esc", "ctrl", "tab", "interrupt", "arrows", "dictation", "keyboard", "exit_fullscreen"]

# Whether the second row of arrows opens when the keyboard is down.
expanded_row = true
expanded_keys = ["arrows"]

# Whether Esc, Ctrl and Tab stay pinned left of the scrolling rail.
# "auto" keeps them pinned while the rail keeps at least 88 dp of room,
# "always" pins them, "never" scrolls them with the rail.
pin_modifiers = "auto"

# Relabel keys. The key is the name from the "Keys" table below.
[bar.labels]
interrupt = "Kill"

# Extra keys, appended after the built-in ones.
[[bar.custom]]
label = "Clr"
send = "clear\n"
```

Only `version` is required. All omitted settings use their defaults.

To hide the bar in fullscreen until you tap the terminal, set `fullscreen = "keyboard"`
and `reveal_on_tap = true` under `[bar]`. Keep `visible = "always"` to keep the bar
visible outside fullscreen.

### Terminal colours

Open **Terminal options → Terminal config** and choose **Terminal colours**, or set `theme`
under `[terminal]`. Open sessions change immediately.

| Choice | TOML value | What you see |
| --- | --- | --- |
| Dark | `"dark"` | The default colours |
| Light | `"light"` | Gruvbox Light Hard: dark text on cream |
| Follow Android | `"system"` | Light or dark with the phone's dark theme |

Programs that ask the terminal whether it is light or dark, such as Herdr with
`auto_switch = true`, get this choice and are told when it changes. The rest of the app stays dark.

Many programs pick colours for a dark screen, such as pale yellow. In Light, text that would be hard
to read on the background behind it gets darker or lighter until its contrast is at least 4.5:1 (3.5:1
for dim text, 3:1 for box lines). The hue stays the same, so yellow turns gold. Text that already
reads well, block shapes and Powerline separators keep the colour the program chose.

### Typing or pasting in scrollback

Open **Terminal options → Terminal config** and choose a mode, or set
`scroll_on_input` under `[terminal]`. The setting applies to all shells immediately.

| Mode | TOML value | What happens when you send input while scrolled up |
| --- | --- | --- |
| Stay where I am (default) | `"stay"` | Keep reading while the shell receives your input. |
| Follow input | `"follow"` | Jump to live output. |
| Back to reading | `"back"` | Jump to live output and offer a button to return to your reading position. |

Tap **Live output** to catch up. After three seconds its label collapses to a small down arrow. Tap the arrow for the same action. Input always goes to the running shell, even while
you are looking at earlier output. Return to live output to check a prompt before submitting it.

Ghost Terminal tracks the top row in normal scrollback. A full-screen program may
handle swipes itself and repaint its own history. After you scroll back to earlier
output, Ghost Terminal can keep the visible screen as a snapshot when you type.
A snapshot holds one screen in memory. Tap **Live output** to resume interacting
with the program's own scroll controls. Ghost Terminal never sends extra keystrokes
to scroll a program back to a guessed position.

### Keys

| Name | Label | Action |
| --- | --- | --- |
| `esc` | Esc | Sends Escape |
| `ctrl` | Ctrl | Latches Control for the next key |
| `tab` | Tab | Sends Tab |
| `interrupt` | ^C | Sends Ctrl-C |
| `left` | ← | Arrow left |
| `down` | ↓ | Arrow down |
| `up` | ↑ | Arrow up |
| `right` | → | Arrow right |
| `page_up` | PgUp | Page up |
| `page_down` | PgDn | Page down |
| `arrows` | — | Expands to the six arrow and page keys above |
| `dictation` | mic | Starts and stops dictation |
| `keyboard` | ⌨ | Shows or hides the keyboard |
| `exit_fullscreen` | Exit | Leaves fullscreen |

The `arrows` group expands to all six arrow and page keys. To show the four arrow keys
without PgUp and PgDn, list `left`, `down`, `up`, and `right` in both `keys` and
`expanded_keys`.

### Custom keys

Each `[[bar.custom]]` entry needs a `label`. It may also carry:

| Field | Meaning |
| --- | --- |
| `send` | Literal text to type into the shell, with `\n` for Enter |
| `key` | A built-in key name from the table above, to reuse its action under a new label |
| `description` | The accessibility description for the key |

A custom key with `send` types text. A custom key with `key` runs that key's action. A custom key
with neither is an error. A custom key with both is an error.

## Rules that keep the file working across upgrades

- `version = 1` is required. Unsupported versions produce an error. The core test suite loads
  a version 1 fixture to check compatibility.
- Unknown settings in a supported version produce warnings. Missing settings use their
  documented defaults.
- Invalid values for known settings and malformed TOML produce errors. The app keeps the last
  accepted config active, including after a restart. On first launch, the app uses defaults
  until it accepts a file.
- A rejected live edit stays on disk so you can fix it. An invalid import or API update
  leaves the current file byte-for-byte intact.

## Where the app shows it

Open **Terminal options → Terminal config** to see the file path, the active values, and
any line-numbered diagnostics. The screen has these file actions.

| Action | What it does |
| --- | --- |
| **Open in editor** | Opens the file in an installed Android text editor. |
| **Export** | Saves a copy through Android's file picker. |
| **Import** | Validates a file from the picker and applies it if it passes. |
| **Reset to defaults** | Applies the defaults and keeps accepted versions in history. |
| **Restore** | Applies a previous accepted version from history. |

The app watches the file. A valid edit from an agent in Alpine appears in the bar without
restarting the app. If validation fails, **Terminal config** shows the errors and the settings
that are still active. History keeps up to ten distinct accepted versions.

## Control API

In the sessions drawer, open **Control** and enable it to use the authenticated device-local API.
The API has three config methods.

| Method | Result |
| --- | --- |
| `config.get` | The resolved configuration and the file's absolute path |
| `config.validate` | Whether the candidate is valid, with line-numbered warnings and errors |
| `config.set` | Sets one key, writes the file, and returns the new resolved configuration |

`config.validate` checks the current file. Pass a `text` string to check a candidate before
writing it. Validation leaves the file and active settings as they are.

`config.set` takes a dotted `key` and a `value` string containing the TOML value. For
example, send `bar.fullscreen` with the TOML literal `"keyboard"`, including the quotes.
This updates one setting in the file.

## The agent skill

New Alpine and Ubuntu shells have a skill at `~/.agents/skills/terminal-config/SKILL.md`.
PiG uses it to find the config file, look up allowed values, and validate edits.

The skill tells the agent to keep `version = 1`, validate a staged copy, and move it over the
active file only if validation succeeds.

## The helper

`ghost-terminal-config` is available in new Alpine and Ubuntu shells.

```sh
ghost-terminal-config path               # print the path of the config file
ghost-terminal-config show               # print the active configuration
ghost-terminal-config validate           # check the current file
ghost-terminal-config validate draft.toml # check a candidate without applying it
```

`path` works directly in the shell. For `show` and `validate`, enable **Control** in the
sessions drawer and set `GHOSTTERM_TOKEN` in the shell to the token shown there. These
commands use the app's parser for the same diagnostics that **Terminal config** shows.
Install `jq` to pass a candidate file to `validate`. The command exits with status 1 if
validation finds errors.

## Validation and activation

The core config module parses and validates TOML into a typed `TerminalConfig` and
line-numbered `ConfigProblem` values. The app's config store uses that result before
applying a disk edit, import, or Control API update. The guest helper calls the same
validator through `config.validate`. [Core config code](../core/src/main/kotlin/dev/local/ghostterm/core/config/) · [App config store](../app/src/main/java/dev/local/ghostterm/config/ConfigStore.kt)

## Bar visibility

Outside fullscreen, `visible` always controls whether the bar appears. In fullscreen,
`fullscreen` controls it.

| Mode | Keyboard hidden | Keyboard shown |
| --- | --- | --- |
| Fullscreen `follow` | Uses `visible` | Uses `visible` |
| Fullscreen `always` | Shown | Shown |
| Fullscreen `hidden` | Hidden | Hidden |
| Fullscreen `keyboard` | Hidden | Shown |
| `visible = "always"` | Shown | Shown |
| `visible = "hidden"` | Hidden | Hidden |
| `visible = "keyboard"` | Hidden | Shown |

Fullscreen defaults to `follow`. `reveal_on_tap` controls whether a tap on the terminal
raises the keyboard.

## Ghost Link diagnostics

The remote terminal header shows connection details by default. Change the setting from **Terminal options → Hide connection details** or add this section to `terminal.toml`.

```toml
[link]
debug = false
adaptiveRecovery = false
```

Tap the strip to expand sync and recovery details. Set `debug = true` or choose **Show connection details** to restore it after hiding. Fullscreen hides the header and its strip.

`adaptiveRecovery` is a boolean key, strict `true` or `false`, that defaults to `false`. It selects the Ghost Link stall-recovery transport path. Both settings run the same hardened watchdog: the `max(3 s, 4 × RTT)` probe deadline (six seconds for unknown RTT), `PATH` slow/stalled/cleared diagnostics, continuous reevaluation, liveness from both UDP and application inbound counters (pong/`HEAD` frames excluded), and explicit suspend/resume pause and re-anchor. With `false`, a stall sends the legacy non-forced Iroh `network_change()` on the internet node at most once per escalated probe (reported as coalesced only when no internet node is available), which keeps 0.30.4's visible stall warning and refresh without forcing a rebind. With `true`, every Android network change and every stall refresh forces an Iroh transport rebind (fresh UDP socket plus QUIC `LocalAddressChanged`) on the internet node, coalesced per handoff epoch. Leave it off until paired-device measurements pass; see [Ghost Link stall recovery measurement](ghost-link-stall-measurement.md).

## Local device names

Give any paired device a local display name from Ghost Link (**Rename** on a host card or in the Ghost Link sessions sidebar) or under `[devices.names]` in `terminal.toml`.

```toml
[devices.names]
a1b2c3d4e5f6 = "Work MacBook"
```

- Keys are device IDs (quote IDs containing dots or special characters); values are single-line names up to 48 characters.
- Overrides apply across Ghost Link host lists, the sessions sidebar, shell headers, file transfers, tunnels, and `ghost-rsh` host lookup.
- Clearing a local name removes its entry from `[devices.names]` and falls back to the device's default paired or derived name.
- Local names stay on this phone only; they are never synced and never alter the remote host's advertised name.

## Dictation configuration

`dictation.toml` lives beside `terminal.toml` in the same bound config directory (`<filesDir>/config/dictation.toml`, mounted in Alpine and Ubuntu at `~/.config/ghost-terminal/app/dictation.toml`). Existing SQLite aliases migrate once on upgrade.

```toml
version = 1

[dictation]
# "en" locks Phonon 2.5 to English/ASCII tokens; "auto" detects language automatically.
language = "en"

[dictation.aliases]
"cube control" = "kubectl"
"post gres" = "PostgreSQL"
```

- Maximum file size is `256 KiB` and up to `500` aliases.
- Spoken phrases are normalized lowercase/single-spaced (`1..120` chars) and replacements are single-line (`1..512` chars). Duplicate normalized phrases fail validation with line numbers.
- Like `terminal.toml`, the app watches the directory and validates every edit (from an editor, `rsync -e ghost-rsh`, or Dictation settings) before activating it. An invalid file keeps the previous active language and aliases in place.
