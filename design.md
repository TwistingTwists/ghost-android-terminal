# Ghost Terminal · Obsidian

Obsidian is the visual language for Ghost Terminal. It keeps the session and launch behavior of 0.24.7.

## Palette

| Role | Color | Use |
| --- | --- | --- |
| Terminal | `#101214` | Fallback canvas before the first terminal frame |
| Ink | `#111112` | Screens, system bar backing, labels on primary buttons |
| Surface | `#201E1D` | Remote access panel and menus |
| Raised surface | `#242325` | Local actions and shortcut key faces |
| Ivory | `#FFF7E9` | Primary labels and icons |
| Muted text | `#C4BBB0` | Secondary labels and hints |
| Champagne | `#F3CE93` | Primary actions, focus, cursor, selection handles and latched Ctrl |
| Sage | `#C6D7BC` | Healthy status dots, always paired with a label |

## Screen conventions

- Use ObsidianTheme across the local and linked workspaces. Keep the native startup window and Demo catalog aligned through the Obsidian Android style.
- On the chooser, pair the Ghost Link action with the ring motif. Group local shells and setup actions by environment. Only show SSH actions for ready guests.
- Keep artwork outside the live terminal. Preserve application-supplied terminal colors and the full touch area around each inset key face.
- Use a muted surface for secondary controls, including Reader metadata. Keep status and error text legible without relying on color.

## Sessions drawer

- Keep the session list, new shell action and Terminal config reachable from the drawer.
- Below 600 dp the drawer overlays the screen. From 600 dp it takes a permanent 300 dp column outside fullscreen. In fullscreen, Open sidebar or an edge swipe reveals the drawer and Exit fullscreen.
- Only show the close button on a dismissible drawer.

## Acceptance checks

- At 320 dp, a long session name truncates in the header and in the drawer while the status, fullscreen, and menu controls stay visible.
- On Android 15, open each screen above and check idle, focused, selected, and error states where available. Check the keyboard open and closed, and both gesture and three-button navigation.
- Enter and exit fullscreen in portrait and landscape. Check for visible seams at the system bars and cutout. [Device test guide](docs/playbooks/adb-device-test.md)
