---
name: terminal-config
description: Change Ghost Terminal's shortcut bar, keys, labels and fullscreen rules in terminal.toml from inside the Alpine or Ubuntu shell, then check the edit with ghost-terminal-config. Use when asked to add, remove, relabel or reorder a terminal shortcut key, hide the bar, or change what the bar does in fullscreen.
---

# Terminal config

Ghost Terminal reads one TOML file for its shortcut bar. Edit it in place from this shell; the app
watches the file and the bar changes without a restart.

```sh
ghost-terminal-config path     # the file, usually ~/.config/ghost-terminal/terminal.toml
ghost-terminal-config show     # what the app resolved right now
ghost-terminal-config validate # warnings and errors, with line numbers
```

`show` and `validate` ask the running app, so they report exactly what the bar shows. They need
**Terminal options → Control → Enable control**; copy the token once per shell and run
`export GHOSTTERM_TOKEN=<token>`. The helper never stores the token, and disabling control revokes
it. Without control they exit 3 and say so. `path` always works.

Always finish an edit with `ghost-terminal-config validate`. Exit code 1 means the file has an
error and the app fell back to defaults; 0 means it loaded (warnings are fine).

## Rules

- Keep `version = 1` at the top. `version` is required; a file with only `version = 1` is valid.
- Change one key at a time. Do not rewrite the whole file.
- Write a temporary file in the same directory and `mv` it over `terminal.toml`, or write it in
  place. Both are picked up; the app reloads the directory, not one inode.
- An unknown key is a warning. A bad value is a warning and that one setting falls back to its
  default. A value the parser cannot read (an unclosed string, a wrong type) is an error.
- The comments and the user's layout are theirs. Keep them.

## Schema

```toml
version = 1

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
```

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

In `[bar.labels]` the table key is one of those names and the value is the new label.

## Custom keys

Each `[[bar.custom]]` needs a `label`, plus exactly one of:

- `send = "text"` types that text, with `\n` for Enter;
- `key = "esc"` reuses a built-in action under a new label.

`description = "..."` is the accessibility description. A custom key with neither, or with both,
is an error.

## Example

Add a `clear` key that runs `clear` and submits it:

```sh
file=$(ghost-terminal-config path)
cat >> "$file" <<'TOML'

[[bar.custom]]
label = "Clr"
send = "clear\n"
TOML
ghost-terminal-config validate
```

Read one resolved value back from the app:

```sh
ghost-terminal-config --json show | jq '.result.config.bar.fullscreen'
```

## Notes

- `show` and `validate` print readable output when `jq` is installed (Alpine setup adds it) and the
  app's JSON when it is not. `--json` always prints the JSON line.
- The helper reaches the app on `127.0.0.1:4739`. Alpine's busybox `nc` and Ubuntu's `bash` both do
  that, so neither distro needs a package for it. The app does not put its token in the shell:
  export it in each session that needs `show` or `validate`, including over SSH.
