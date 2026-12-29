# Terminal workspace

When a shell exits or is killed, Ghost Terminal removes it from the drawer and frees its slot, even if it was pinned. Reconnecting sessions keep their place. Any saved reading copies remain in **Saved history**.

Tap the leftmost sidebar button, the session name, or swipe in from the left edge to open the sessions drawer. It switches between running shells, starts a new one, opens SSH, and reaches distro management (plus programmatic control once Developer Mode is unlocked from **About**). At 600 dp and wider the drawer opens beside the terminal; tap the leftmost top-bar button again to hide it or bring it back, even after rotation (or swipe in from the left edge). In fullscreen the same drawer is the way to switch sessions or exit fullscreen without leaving the terminal.

Tap a web link to open it in your phone’s browser. Ctrl-click still works with a mouse. Other taps go to terminal apps such as Herdr when they enable mouse input. Long-press a printed URL to select it across wrapped rows and copy it as one string.

Long-press a shell command to select it across wrapped rows and recognized continuation prompts. In a split terminal such as Herdr, long-press inside a pane to select text within its visible borders. If the boundaries are unclear, Ghost Terminal selects the usual line of output. Drag either handle to adjust the range, including after lifting your finger. Hold at the top or bottom edge to scroll. Tap **Copy** or **Paste** in the floating menu. To interrupt a foreground job, press **Ctrl-C**, tap **Ctrl** followed by **C**, or tap **^C**.

In a split pane, use **Adjust bounds** in the floating menu to set the left and right limits for your selection. Drag the handles again to include more text. **Join lines** shows a preview where you can choose which line breaks to remove before copying. Ordinary Copy keeps the visible breaks in split panes.

Hide the keyboard to open a second row of keys: the arrows plus **PgUp** and **PgDn**. The single row scrolls to the same keys while you type.

Use **Share → Ghost Terminal** in Photos to stage one image up to 64 MiB. Switch to the intended shell and tap **Paste image**. Sharing does not send anything to a host or change your clipboard. **Remove** discards the pending copy. **Terminal options → Saved images** shows files already pasted on this phone and lets you delete them individually.

Choose **Paste** in terminal options, press **Ctrl-Shift-V**, or select an image from a keyboard that supports image insertion. Ghost Terminal copies the image into app-private storage and inserts its path at the cursor. Alpine and Ubuntu expose the files under `/mnt/pasted-images`. The files stay available after the session ends and can be removed from the shell.

In a paired Ghost Link shell, **Paste** and keyboard image insertion upload the original image to a compatible host and insert its path without pressing Enter. The host retains the file, including for private shells. Older hosts remain text-only. See [image paste](image-paste.md) for storage, limits and verification.

**Reader** captures the visible terminal text in a selectable snapshot. The shell continues to run with its current grid while you read. **Back to live** returns to the same session. The fullscreen button hides the system bars and trims the terminal controls. Tap **Exit** at the end of the shortcut row or use Android Back to return to the normal view.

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
[Terminal configuration reference](config.md)
