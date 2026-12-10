# Ghost Terminal configuration file

Ghost Terminal reads one TOML file that describes the terminal's shortcut bar and, later, the
other settings that a power user wants to change without rebuilding the app. The file is the
single source of truth for these settings: the app never writes it except when the user asks for a
reset, and every edit comes from the user or from an agent acting for the user.

This document is the contract. `core` parses it, the app applies it, and the guest sees it.

## Where the file lives

| Context | Path |
| --- | --- |
| On the phone | `<filesDir>/config/terminal.toml` |
| In an Alpine or Ubuntu shell | `~/.config/ghost-terminal/terminal.toml` |

The phone path is canonical. The app bind-mounts the canonical file into guest shells, so the
guest path is the same bytes. The directory `~/.config/ghost-terminal` already exists after the
Alpine bootstrap.

The file survives app upgrades and survives reinstalling a distro. It does not survive a factory
reset, and Android's automatic backup is off (`android:allowBackup="false"`), so **Export** in the
app's Terminal config screen is the backup path.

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

Anything outside that subset is a parse error with a line number. The app does not silently skip
what it does not understand.

## Schema, version 1

```toml
version = 1

[bar]
# When the bar is shown. "always" shows it always, "keyboard" only while the
# keyboard is up, "hidden" never.
visible = "always"

# What the bar does in fullscreen. "follow" uses the `visible` rule,
# "always" keeps the bar up, "hidden" hides it.
fullscreen = "follow"

# When the bar is hidden, the first tap on the terminal shows the keyboard and
# the bar with it.
reveal_on_tap = true

# Which keys the bar holds, in order. See "Keys" below.
keys = ["esc", "ctrl", "tab", "interrupt", "arrows", "dictation", "keyboard", "exit_fullscreen"]

# Whether the second row of arrows opens when the keyboard is down.
expanded_row = true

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

Every key is optional. A file that sets nothing is valid and means "use the defaults".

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

The `arrows` group is how the shipped bar is written today. A user who wants the arrows but not
PgUp and PgDn lists `left`, `down`, `up` and `right` instead.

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

1. **A version integer is required.** `version = 1` is the current schema. A file without one is
   an error that names the line.
2. **A version newer than the app understands is an error** that says so plainly. The app does not
   guess at a schema it does not know.
3. **A version older than the app understands is migrated.** `core` carries a migration ladder, and
   the test suite holds a fixture for every shipped version.
4. **An unknown key is a warning, not an error.** A config written for a newer release still loads
   the parts this release understands, and the app shows the warning so the user knows.
5. **A key added by a later release gets its documented default.** The user's file is not rewritten
   and does not need editing.
6. **A bad value falls back to the default for that one setting** and reports the line. The bar
   still works.

## Where the app shows it

**Terminal options → Terminal config** opens a screen that shows:

- the absolute path of the file on the phone,
- the resolved values, one per setting,
- any warnings and any errors, with line numbers,
- **Open in editor**, which hands the file to any Android editor through a FileProvider,
- **Export**, which writes a copy through the system file picker,
- **Import**, which reads a copy back through the system file picker,
- **Reset**, which restores the defaults after saving the old copy into the app's history.

The app watches the file and reloads it when it changes, so an edit from an agent in Alpine shows
up in the bar without restarting the app.

## Control API

The device-local control API gains three methods, alongside the existing `session.*` and
`distro.*` ones:

| Method | Result |
| --- | --- |
| `config.get` | The resolved configuration and the file's absolute path |
| `config.validate` | The warnings and errors, each with a line number |
| `config.set` | Sets one key, writes the file, and returns the new resolved configuration |

`config.set` writes the file. It is the one path by which the app writes the config, and it exists
so that an agent can change a setting without editing the file by hand.

## The agent skill

The Alpine bootstrap installs a skill at `/root/.agents/skills/terminal-config/SKILL.md`, which PiG
discovers. It carries this schema, the list of valid values for each setting, and the rules for
editing the file.

The skill tells the agent to edit the file in place, to keep `version = 1`, and to run the
`ghost-terminal-config validate` helper afterwards.

## The helper

`ghost-terminal-config` is installed into Alpine at `/usr/local/bin/ghost-terminal-config`:

```sh
ghost-terminal-config path      # print the path of the config file
ghost-terminal-config show      # print the resolved configuration
ghost-terminal-config validate  # report warnings and errors with line numbers
```

It is a small shell script that reads the file and reports on it. It does not need the app to be
running.

## The Kotlin API

`core` owns the format. The app applies what `core` resolves. This is the surface the two halves
share, so it is fixed here rather than left to either side.

Everything below lives in `core/src/main/kotlin/dev/local/ghostterm/core/config/` and is pure Kotlin
with no Android dependency, so `core`'s unit tests can cover it.

```kotlin
package dev.local.ghostterm.core.config

/** Which keys the bar holds and how it behaves. */
data class BarConfig(
    val visible: BarVisibility = BarVisibility.Always,
    val fullscreen: FullscreenBar = FullscreenBar.Follow,
    val revealOnTap: Boolean = true,
    val keys: List<BarKey> = defaultBarKeys(),
    val expandedRow: Boolean = true,
    val pinModifiers: ModifierPinning = ModifierPinning.Auto,
    val labels: Map<BarKey, String> = emptyMap(),
    val custom: List<CustomKey> = emptyList(),
)

enum class BarVisibility { Always, Keyboard, Hidden }
enum class FullscreenBar { Follow, Always, Hidden }
enum class ModifierPinning { Auto, Always, Never }

/** A key the bar can show. `Arrows` stands for the six arrow and page keys. */
enum class BarKey {
    Escape, Control, Tab, Interrupt,
    Left, Down, Up, Right, PageUp, PageDown,
    Arrows, Dictation, Keyboard, ExitFullscreen,
}

/** A key the user added. `send` types text; `key` reuses a built-in action. */
data class CustomKey(
    val label: String,
    val send: String? = null,
    val key: BarKey? = null,
    val description: String = "",
)

/** The whole file, resolved. */
data class TerminalConfig(
    val version: Int = CURRENT_CONFIG_VERSION,
    val bar: BarConfig = BarConfig(),
)

/** A problem in the file. `line` is 1-based; 0 means the problem is in the file as a whole. */
data class ConfigProblem(val line: Int, val message: String, val fatal: Boolean)

/** What the parser produced. A fatal problem leaves `config` at the defaults. */
data class ConfigResult(
    val config: TerminalConfig,
    val problems: List<ConfigProblem> = emptyList(),
)
```

The parser and the resolver:

```kotlin
/** Parses the file's text. Never throws; problems come back in the result. */
fun parseConfig(text: String): ConfigResult

/** Parses, then migrates from an older version. */
fun loadConfig(text: String): ConfigResult

/** The file's default text, written when the app creates the file. */
fun defaultConfigText(): String

/** The settings that apply right now, given what the terminal is showing. */
fun effectiveBar(
    config: TerminalConfig,
    fullscreen: Boolean,
    keyboardVisible: Boolean,
): EffectiveBar

/** Whether the bar is on screen. */
data class EffectiveBar(
    val visible: Boolean,
    val keys: List<BarKey>,
    val custom: List<CustomKey>,
    val labels: Map<BarKey, String>,
    val expandedRow: Boolean,
    val pinModifiers: ModifierPinning,
)
```

The truth table for `effectiveBar` is:

| `visible` | `fullscreen` | Fullscreen | Keyboard | Bar shown |
| --- | --- | --- | --- | --- |
| Always | Follow | no | no | yes |
| Always | Follow | no | yes | yes |
| Always | Follow | yes | no | yes |
| Always | Follow | yes | yes | yes |
| Always | Always | either | either | yes |
| Always | Hidden | either | either | no |
| Keyboard | Follow | no | no | no |
| Keyboard | Follow | no | yes | yes |
| Keyboard | Follow | yes | no | no |
| Keyboard | Follow | yes | yes | yes |
| Keyboard | Always | either | either | yes |
| Keyboard | Hidden | either | either | no |
| Hidden | Follow | either | either | no |
| Hidden | Always | either | either | yes |
| Hidden | Hidden | either | either | no |

`fullscreen = "follow"` means the bar follows the `visible` rule. That is what the shipped app
does today, and it is the default.

The app calls `effectiveBar` and renders what it says. `reveal_on_tap` decides whether a tap on the
terminal raises the keyboard, which raises the bar with it when `visible = "keyboard"`.
