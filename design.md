# Ghost Terminal graphite design

Extend the Ghost Terminal 0.1.14 top bar palette across the Android app. Use near-black for the terminal, graphite for the surrounding UI, and mint for primary actions, focus, and active status. [0.1.14 release notes](CHANGELOG.md#0114)

## Palette

| Role | Color | Use |
| --- | --- | --- |
| Terminal | `#101214` | Default terminal canvas and fullscreen background |
| Graphite | `#151819` | Screen backgrounds, top bar, and shortcut row |
| Raised graphite | `#222725` | Cards, sheets, menus, dialogs, and input backgrounds |
| Text | `#EAF0EE` | Primary labels and icons |
| Muted text | `#BBC9C9` | Secondary labels, hints, and inactive status |
| Mint | `#9FE4CA` | Primary actions, focus outlines, and active indicators |
| On mint | `#143B31` | Text and icons on filled mint controls |

Share these color roles across Compose and the native Demo catalog screen. Use the app's error color and a text label for failures. Honor colors supplied by terminal applications.

## Apply the palette across the app

- Give **Connections**, Alpine setup, **Control**, **Android bridge**, and the **Demo catalog** the same graphite backgrounds and controls. Use a graphite card and a mint **Active** label for the current session.
- Use raised graphite for menus, dialogs, and input fields. Show focus with a mint outline. Give the shortcut row graphite keys and a mint label when **Ctrl** is latched.
- Give **Reader** a graphite background and light text. Keep the snapshot metadata muted and **Back to live** easy to find.
- Paint behind the Android status and navigation bars with the adjacent screen color. Use light system icons and fill the fullscreen cutout with the terminal background.

## Acceptance checks

- At 320 dp, a long session name truncates while the status, fullscreen, and menu controls stay visible.
- On Android 15, open each screen above and check idle, focused, selected, and error states where available. Check the keyboard open and closed, and both gesture and three-button navigation.
- Enter and exit fullscreen in portrait and landscape. Check for visible seams at the system bars and cutout. [Device test guide](docs/playbooks/adb-device-test.md)
