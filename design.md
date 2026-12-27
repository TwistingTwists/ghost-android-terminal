# Ghost Terminal · Obsidian

Obsidian is the visual language for Ghost Terminal. It keeps the session and launch behavior of 0.24.7.

## Palette

The palette lives once in `ui/theme/Obsidian.kt`. `res/values/obsidian.xml` keeps the native startup window aligned with the same accent, background and button face.

| Role | Color | Use |
| --- | --- | --- |
| Terminal | `#101214` | Fallback canvas before the first terminal frame |
| Ink | `#111112` | Screens, system bar backing, labels on primary buttons |
| Panel glass | `#24282D` → `#111316` (alpha `#F7` → `#FC`) | `GlassRole.Panel` fill for cards, rows, headers, bars and action surfaces |
| Raised glass | `#2B3035` → `#16191C` (alpha `#F7` → `#FC`) | `GlassRole.Raised` fill for local actions, emphasised keys and in-progress rows |
| Selected glass | `#41372A` → `#25211D` | `GlassRole.Selected` warm fill on selected rows and keys; inset ring `#66F2D39C` |
| Ivory | `#FFF7E9` | Primary labels and icons |
| Muted text | `#C4BBB0` | Secondary labels and hints |
| Champagne | `#F5D6A6` | Primary actions, focus, cursor, selection handles and latched Ctrl |
| Selected ink | `#FFDDA8` | `SelectedInk`: text and glyphs on a selected glass surface |
| Recording face | `#522E2C` → `#3A2423` | `GlassRole.Recording`: mic stop key face only; recording is distinct from error |
| Recording capsule | `#1E2226` → `#0E1013` (alpha `#F5` → `#FC`) | `GlassRole.RecordingCapsule`: dark glass fill for the recording dock capsule |
| Recording ink | `#FFAEA0` | Mic stop icon |
| Warm accent | `#E0B062` | Warning accents and in-progress row dots |
| Sage | `#C6D7BC` | Healthy status dots, always paired with a label |
| Error face | `#341C1F` → `#1A0F11` | Failure surfaces; `colorScheme.error` stays failure text |

## Glass material

- `Modifier.glass(role, shape, enabled, elevation)` in `ui/theme/Glass.kt` draws every shared surface. The role enum is `Panel`, `Raised`, `Selected`, `Recording`, `RecordingCapsule` and `Error`; call sites map their own state to a role (rows map `RowStatus`, notices map `NoticeTone`, the dictation mic key maps `Recording`, the recording dock capsule maps `RecordingCapsule`, the drawer maps `Selected`).
- Panel and Raised draw a vertical fill (panel `#24282D` → `#111316`, raised `#2B3035` → `#16191C`), a thin directional silver rim (`#989DA3` → `#272A2E` 24% → `#343639` 75% → `#74787E`), a soft inner top reflection and a restrained drop shadow. Dense elements such as the compact shortcut keys pass `elevation = 0.dp` to skip the shadow layer.
- Selected draws a warm fill (`#41372A` → `#25211D`), `SelectedInk` (`#FFDDA8`) where the component owns text, and a 1 dp inset ring (`#66F2D39C`).
- Recording draws the red face (`#522E2C` → `#3A2423`) with the `#9E655E` rim and `#FFAEA0` ink. It stays on the mic stop key only and never reuses `colorScheme.error`. The recording dock capsule uses `RecordingCapsule`: dark glass (`#1E2226` → `#0E1013`) with the silver rim and the moving glint.
- Glass is draw-only: it adds no semantics of its own and changes no measured size. Pinned shortcut key geometry (42 dp minimum width, 40 dp minimum height, 1.5 dp face inset) and header/overlay geometry are unchanged; some rows and controls gained 48 dp minimum touch targets and padding for touch.
- Glass covers cards, rows, headers, bars and action surfaces. Material `DropdownMenu` and platform `AlertDialog`/dialog containers keep their existing Material containers.
- Text and icons, transcripts, live terminal content, `AndroidView` and scrolling lists never take the effect. There is no backdrop blur or terminal sampling; dark panels and scrims carry the depth.

## Motion and fallback

- The cached static gradient is the default and the fallback. It stays legible when effects are disabled, unsupported by the renderer, in preview or too costly, with identical geometry and contrast.
- An API 33 AGSL `RuntimeShader` draws only the moving rim reflection on an active `Recording` or `RecordingCapsule` surface, clipped to the rim. Shaders, brushes, paths and uniform arrays are cached outside the draw lambda and scalar uniforms update in the draw phase.
- The frame loop runs only while the recording rim is active, the lifecycle is at least `STARTED`, animators are enabled and the view is hardware accelerated and not a preview. It stops on background, dispose or reduced motion; stationary roles and rows run no frame loop and cause no redraws.
- Reduced motion (`ValueAnimator` scale 0) shows the static reflection with no frame loop.

## Screen conventions

- Use ObsidianTheme across the local and linked workspaces, with the shared glass material on cards, rows, headers, bars and action surfaces (drawers and settings included). Material `DropdownMenu` and platform `AlertDialog`/dialog containers keep their existing Material containers. Keep the native startup window aligned through the Obsidian Android style.
- On the chooser, pair the Ghost Link action with the ring motif. Group local shells and setup actions by environment. Only show SSH actions for ready guests.
- Keep artwork outside the live terminal. Preserve application-supplied terminal colors and the full touch area around each inset key face. The compact shortcut key cell (42 dp minimum width, 40 dp minimum height, 1.5 dp face inset) is the deliberate compact-target exception: the full cell is the hit target and the inset face alone is not. The mic key shares this cell geometry.
- Use a muted surface for secondary controls, including Reader metadata. Keep status and error text legible without relying on color. Require 4.5:1 contrast for normal text over the lightest relevant fill.
- Section headings share `SectionLabel` in `ui/components/Rows.kt`. Selected, healthy, warm and error states stay distinct.

## Sessions drawer

- Keep the session list, new shell action and Terminal config reachable from the drawer.
- Below 600 dp the drawer overlays the screen. From 600 dp it takes a permanent 300 dp column outside fullscreen. In fullscreen, Open sidebar or an edge swipe reveals the drawer and Exit fullscreen.
- Only show the close button on a dismissible drawer.

## Acceptance checks

- At 320 dp, a long session name truncates in the header and in the drawer while the status, fullscreen, and menu controls stay visible.
- On Android 15, open each screen above and check idle, focused, selected, and error states where available. Check the keyboard open and closed, and both gesture and three-button navigation.
- Enter and exit fullscreen in portrait and landscape. Check for visible seams at the system bars and cutout. [Device test guide](docs/playbooks/adb-device-test.md)
