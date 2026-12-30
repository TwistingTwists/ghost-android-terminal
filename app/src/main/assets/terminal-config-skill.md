---
name: terminal-config
description: Change Ghost Terminal's scrollback behavior, margins, shortcut bar, keys, labels and fullscreen rules in terminal.toml from inside the Alpine or Ubuntu shell, check the edit with ghost-terminal-config validate, and only then replace the file. Use when asked to change scrolling on input, add, remove, relabel or reorder a terminal shortcut key, hide the bar, or change what the bar does in fullscreen.
---

# Terminal config

Ghost Terminal reads one TOML file for scrollback behavior, margins and the shortcut bar.
Edit it in place from this shell. The app applies changes without a restart.

```sh
ghost-terminal-config path              # the file, usually ~/.config/ghost-terminal/app/terminal.toml
ghost-terminal-config show              # what the app is using right now
ghost-terminal-config validate          # warnings and errors for the file on disk
ghost-terminal-config validate FILE     # check a staged candidate before mv
```

`show` reports the active settings. `validate` checks the current file on disk,
which may have changed since the last reload. Both need
**Terminal options → Control → Enable control**; copy the token once per shell and run
`export GHOSTTERM_TOKEN=<token>`. The helper never stores the token, and disabling control revokes
it. Without control they exit 3 and say so. `path` always works.

`validate FILE` sends the candidate's text to the app without changing the file, the active
settings or the history. It needs `jq` (Alpine setup installs it); plain `validate` and `show` do
not.

## Validate before you replace the file

An error rejects the whole candidate. The app keeps the settings it last accepted, or the built-in
defaults only when nothing has been accepted before. The rejected bytes stay on disk so they can be
fixed; they never join the accepted history.

Unknown sections and keys are warnings, and the settings this release understands still apply. A
bad value for a setting this release knows is an error.

Always finish an edit with `ghost-terminal-config validate`:

- exit 0: accepted (warnings are fine);
- exit 1: rejected, with line-numbered diagnostics;
- exit 3: the app or `jq` could not be reached.

To stage an edit safely, write a candidate beside the file, validate it, then `mv` it over:

```sh
file=$(ghost-terminal-config path)
cp "$file" "$file.candidate"
# ... edit "$file.candidate" ...
ghost-terminal-config validate "$file.candidate" && mv "$file.candidate" "$file"
```

The `mv` is atomic on the same filesystem and the app reloads the directory, not one inode.

## Rules

- Keep `version = 1` at the top. `version` is required; a file with only `version = 1` is valid.
- Change one setting at a time. Do not rewrite the whole file.
- Unknown sections and keys are warnings. A bad value for a known setting is an error that
  rejects the whole file; the app does not fall back to that one setting's default.
- The comments and the user's layout are theirs. Keep them.
- If `validate` reports an error, fix the named lines. Do not delete the file or reset it; the app
  is still running on the settings it last accepted.

## Schema

```toml
version = 1

[terminal]
# Extra space inside the terminal viewport, in dp (0–64). Applies in fullscreen too.
margin_top_dp = 0
margin_left_dp = 0
scroll_on_input = "stay"    # "stay" | "follow" | "back"
theme = "dark"              # "dark" | "light" | "system" (follow Android)

[bar]
visible = "always"          # "always" | "keyboard" | "hidden"
fullscreen = "follow"       # "follow" | "always" | "hidden" | "keyboard"
reveal_on_tap = true        # a normal tap shows the keyboard, and keyboard-dependent bars
keys = ["esc", "ctrl", "tab", "interrupt", "arrows", "dictation", "keyboard", "exit_fullscreen"]
expanded_row = true         # the second row opens when the keyboard is down
expanded_keys = ["arrows"]  # which keys the second row holds; same names as keys
pin_modifiers = "auto"      # "auto" | "always" | "never"

[bar.labels]                # relabel a built-in key; the key names are below
interrupt = "Kill"

[[bar.custom]]              # extra keys, appended after the built-in ones
label = "Clr"
send = "clear\n"

[devices.names]             # local-only display names keyed by device ID (max 48 chars)
a1b2c3d4e5f6 = "Work Mac"
```

- When typing or pasting in terminal scrollback, `scroll_on_input` keeps your place by
  default (`"stay"`). Use `"follow"` to jump to live output or `"back"` to jump and
  show a button to return to your reading position.
- `theme` sets the terminal's colours only; the app around it stays dark. Programs that ask for
  the colour scheme (Herdr with `auto_switch = true`) follow it.
- Outside fullscreen, `visible` decides. Inside fullscreen, `fullscreen` decides: `follow` uses
  the `visible` rule, `always` and `hidden` are strict, and `keyboard` shows the bar only while the
  keyboard is up (a fullscreen-only keyboard accessory).
- `reveal_on_tap = false` stops a tap from raising the keyboard. With `visible = "keyboard"` or
  `fullscreen = "keyboard"` the bar then needs the ⌨ key or a real keyboard.
- The shipped defaults are: bar always visible, `follow` in fullscreen, tap reveals, the key list
  above, second row on, arrows group, modifiers pinned when there is room. Keep them unless asked.
- `expanded_keys` reorders or narrows the second row. Omit it and the row is the arrows group.

## Keys

`esc` (Escape), `ctrl` (latches Control), `tab`, `interrupt` (Ctrl-C), `left`, `down`, `up`,
`right`, `page_up`, `page_down`, `arrows` (the six arrow and page keys), `dictation`, `keyboard`
(show or hide the keyboard), `exit_fullscreen`.

In `[bar.labels]` the table key is one of those names and the value is the new label. A label for a
name this release does not know is a warning.

## Custom keys

Each `[[bar.custom]]` needs a `label`, plus exactly one of:

- `send = "text"` types that text, with `\n` for Enter;
- `key = "esc"` reuses a built-in action under a new label.

`description = "..."` is the accessibility description. A custom key with neither, or with both,
or with a `key` this release does not know, is an error.

## Example

Add a `clear` key that runs `clear` and submits it, checking the candidate first:

```sh
file=$(ghost-terminal-config path)
cp "$file" "$file.candidate"
cat >> "$file.candidate" <<'TOML'

[[bar.custom]]
label = "Clr"
send = "clear\n"
TOML
if ghost-terminal-config validate "$file.candidate"; then
    mv "$file.candidate" "$file"
else
    rm -f "$file.candidate"
fi
```

Read one resolved value back from the app:

```sh
ghost-terminal-config --json show | jq '.result.config.bar.fullscreen'
```

The JSON from `show` and `validate` also reports the active status: `terminal.toml` when the file is accepted,
`last accepted settings` when the edited file was rejected, or `built-in defaults` when nothing has
been accepted.

## Notes

- `show` and `validate` print readable output when `jq` is installed (Alpine setup adds it) and the
  app's JSON when it is not. `--json` always prints the JSON line.
- The helper reaches the app on `127.0.0.1:4739`. Alpine's busybox `nc` and Ubuntu's `bash` both do
  that, so neither distro needs a package for reaching the app. `validate FILE` is the one path that
  needs `jq`, to encode the candidate.
- The app does not put its token in the shell: export it in each session that needs `show` or
  `validate`, including over SSH.
