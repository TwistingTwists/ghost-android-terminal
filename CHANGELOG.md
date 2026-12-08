# Ghost Terminal changelog

## 0.16.1

- Dictate into a terminal with Phonon 2.5. Tap the mic for the one-time 183 MB model download.
- Review or edit the offline transcript, then tap **Insert**. Press Enter separately to run a command.

## 0.16.0

- Start an Amazon Shopping or Blinkit session from Control and use PiG's `search_products` tool to read product listings and displayed prices.
- Stop the active store session from Control or the session notification.

## 0.1.15

- Open the keyboard automatically when you start a new Alpine shell so you can type as the prompt starts.

## 0.1.14

- Redesigned the terminal header with a graphite session picker, a live status indicator, and separate fullscreen and menu buttons.
- Added a local Android bridge for PiG to search the built-in demo catalog. Start and stop it under Connections → Control → Android bridge.
- Removed the Launch Codex shortcut.

## 0.1.13

- Tap web links to open them in the phone’s browser. Taps elsewhere reach terminal apps such as Herdr when mouse reporting is on.
- Tap **Exit** in the shortcut row to leave fullscreen.
- After Alpine setup succeeds, use **Open Alpine** for normal sessions. Setup reruns live under **Control**.

## 0.1.12

- Set up Alpine in one tap. The app installs Zsh, mise, Herdr, PiG, OpenSSH, and Codex and can retry setup in the existing Alpine environment.
- Open Codex or pair an SSH key from Connections. SSH runs in the background through Oxmgr.

## 0.1.11

- Run `ghost-ssh` or `ghost-ssh --background` without an IP address. SSH listens for IPv4 and IPv6 connections as networks come and go. Existing background SSH jobs pick up this behavior on upgrade and keep their keys.

## 0.1.10

- Fullscreen extends the terminal to the screen edges and keeps the Esc, Ctrl, Tab, and arrow keys visible above the keyboard. Use Android Back to exit fullscreen.
- Touch swipes follow standard terminal mouse and alternate-screen scroll modes. Shell sessions use local scrollback.

## 0.1.9

- Enable Oxmgr in Alpine with `oxmgr enable`. It keeps services running after you close the terminal and restores them when you reopen Ghost Terminal. Register SSH with `ghost-ssh --background PHONE_IP`.

## 0.1.8

- Fullscreen keeps the terminal clear of the camera notch and fills the cutout area with black in portrait and landscape.

## 0.1.7

- Run `ghost-ssh PHONE_IP` from Alpine to accept public-key SSH logins on port 2222, including interactive terminals, on unrooted Android.

## 0.1.6

- Long-press a shell command to select it across wrapped rows and recognized continuation prompts. Copy omits those prompts. On other output, long-press selects the line.
- After lifting your finger, drag either handle to extend or shrink the selection. Hold at the edge to select through scrollback.
- Tap Copy or Paste in the floating menu beside the selection.

## 0.1.5

- Paste an image from the clipboard or keyboard as a file path in Android, Alpine, or Ubuntu.
- Long-press and drag to select text across scrollback.
- Interrupt a foreground job with the new `^C` button, latched Ctrl, or a hardware keyboard.

## 0.1.4

- Switch sessions from the Connections sheet, use terminal shortcuts with the keyboard open, and enter fullscreen.
- Read or copy a frozen snapshot in Reader while the live shell retains its grid.

## 0.1.3

- Mount shared phone storage at `/mnt/phone` in Alpine after granting file access. The mount can be disabled in the distro settings.

## 0.1.2

- Show a blinking vertical cursor by default and honor applications’ requests for a steady bar or a cursor reset.

## 0.1.1

- Added the Chuchu-based terminal renderer, pinch-to-zoom, and text-size controls.

## 0.1.0

- Open Android shells, install Alpine or Ubuntu, and control local Ghostty sessions through the device-local API.
