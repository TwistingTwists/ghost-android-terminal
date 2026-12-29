# Ghost Terminal · Graphite

Graphite uses a quiet shell around live terminal content. The strongest silver edge belongs to the recording capsule. A warm fill identifies the active session and latched keys. The implementation keeps the existing ObsidianTheme entry point.

## Palette

The palette lives once in `ui/theme/Obsidian.kt`. `res/values/obsidian.xml` keeps the native startup window aligned with the same accent, background and button face.

| Role | Color | Use |
| --- | --- | --- |
| Terminal | `#101214` | Fallback canvas before the first terminal frame |
| Ink | `#0C0E10` | Screens, system bar backing, labels on primary buttons |
| Panel glass | `#24282D` → `#1B1E22` | `GlassRole.Panel` fill for keys, cards and grouped controls |
| Raised glass | `#2B3035` → `#202429` | `GlassRole.Raised` fill for local actions, emphasised keys and in-progress rows |
| Selected glass | `#3B352C` → `#292621` | `GlassRole.Selected` warm fill on selected rows and keys; inset ring `#29FFE6BF` |
| Primary text | `#F2F3F4` | Primary labels and icons |
| Muted text | `#AAB3BC` | Secondary labels and hints |
| Champagne | `#F5D6A6` | Primary actions, focus, cursor, selection handles and latched Ctrl |
| Selected ink | `#FFDDA8` | `SelectedInk`: text and glyphs on a selected glass surface |
| Recording face | `#522E2C` → `#3A2423` | `GlassRole.Recording`: mic stop key face only; recording is distinct from error |
| Recording capsule | `#1E2226` → `#0E1013` (alpha `#F5` → `#FC`) | `GlassRole.RecordingCapsule`: dark glass fill for the recording dock capsule |
| Recording ink | `#FFAEA0` | Mic stop icon |
| Done green | `#5FC987` | Mic key rim and wash for about half a second after dictated text lands; never a persistent state |
| Warm accent | `#E0B062` | Warning accents and in-progress row dots |
| Sage | `#93D9BC` | Healthy status dots, always paired with a label |
| Error face | `#341C1F` → `#1A0F11` | Failure surfaces; `colorScheme.error` stays failure text |

## App icon

- The mark is the launch screen's ring sculpture: the same sweep (-50° to 77°), drift direction and wire gradient (`#FFFFFF` → `#96BDCB` → `#404D54` → `#F7CE95`), cut from 32 hairlines to 11 rings of 1.7 units so it reads at 48 px. It sits on graphite (`#1D2227` → `#0C0E10`).
- `tools/launcher-icon` is the only source. It writes the three adaptive icon layers and the website's SVG, keeps the mark inside the 33 unit circle every launcher mask shows, and `just check` fails when a drawable was edited by hand. The themed layer is the same rings in one colour.

## Glass material

- `Modifier.glass(role, shape, enabled, elevation)` in `ui/theme/Glass.kt` draws every shared surface. The role enum is `Panel`, `Raised`, `Selected`, `Recording`, `RecordingCapsule` and `Error`; call sites map their own state to a role (rows map `RowStatus`, notices map `NoticeTone`, the dictation mic key maps `Recording`, the recording dock capsule maps `RecordingCapsule`, the drawer maps `Selected`).
- Panel and Raised use opaque graphite gradients with a faint edge that fades to transparent. The launcher, session header and drawer actions stay flat. Compact keys use 8 dp corners and zero elevation.
- Selected draws a warm fill (`#3B352C` → `#292621`), `SelectedInk` (`#FFDDA8`) where the component owns text, and a 1 dp inset ring (`#29FFE6BF`).
- Recording draws the red face (`#522E2C` → `#3A2423`) with the `#9E655E` rim and `#FFAEA0` ink. It stays on the mic stop key only and never reuses `colorScheme.error`. The recording dock capsule uses `RecordingCapsule`: dark glass (`#1E2226` → `#0E1013`) with the silver rim and the moving glint.
- Glass is draw-only: it adds no semantics of its own and changes no measured size. Pinned shortcut key geometry (42 dp minimum width, 40 dp minimum height, 1.5 dp face inset) and header/overlay geometry are unchanged; some rows and controls gained 48 dp minimum touch targets and padding for touch.
- In the drawer, place the current session above setup notices. Group tools under muted section labels. Keep Ghost Link neutral while a shell is selected.
- Text and icons, transcripts, live terminal content, `AndroidView` and scrolling lists never take the effect. There is no backdrop blur or terminal sampling; dark panels and scrims carry the depth.

## Motion and fallback

- Dictation reports on the mic key, not on a card. The key turns red on the tap that starts a take, with no spinner. After the stop tap it returns to the mic glyph; if the last words take longer than 180 ms to decode, a champagne arc travels the key rim. A done-green rim and a confirm haptic mark the insert and fade in about 420 ms. Ring values are read in the draw phase, so they cause no recomposition.
- The recording dock opens at once as a 50 dp listening circle and widens into the capsule when the first words arrive. Collapsing back to the circle snaps; only the widening animates. Tapping the capsule stops into the review sheet. The capsule and the sheet leave as soon as an insert is pending.
- A dictation state change recomposes the mic key, the dock and their dialogs only. The terminal screen reads derived booleans that flip at most twice per take.
- During live transcription, reserve 22 dp for six decorative bars and 12 dp for the gap before measuring overflow. Mirror placement with text direction. The bars indicate recording activity, not microphone volume. Hold them still when motion is disabled.

- The cached static gradient is the default and the fallback. It stays legible when effects are disabled, unsupported by the renderer, in preview or too costly, with identical geometry and contrast.
- On Android 11 and 12, the rim stays static. On Android 13 and newer, an AGSL `RuntimeShader` draws only the moving rim reflection on an active `Recording` or `RecordingCapsule` surface, clipped to the rim. Shaders, brushes, paths and uniform arrays are cached outside the draw lambda and scalar uniforms update in the draw phase.
- The frame loop runs only while the recording rim is active, the lifecycle is at least `STARTED`, animators are enabled and the view is hardware accelerated and not a preview. It stops on background, dispose or reduced motion; stationary roles and rows run no frame loop and cause no redraws.
- Reduced motion (`ValueAnimator` scale 0) shows the static reflection with no frame loop.

## Screen conventions

- Use ObsidianTheme across local and linked workspaces. Keep startup colors aligned in obsidian.xml. The header drawer icon retains the session count in its accessible name.
- On the chooser, center the Ghost Link action below 32 fine silver and champagne ellipses. Group local shells and setup actions by environment. Only show SSH actions for ready guests.
- Keep artwork outside the live terminal. Preserve application-supplied terminal colors and the full touch area around each inset key face. The compact shortcut key cell (42 dp minimum width, 40 dp minimum height, 1.5 dp face inset) is the deliberate compact-target exception: the full cell is the hit target and the inset face alone is not. The mic key shares this cell geometry.
- Use a muted surface for secondary controls, including Reader metadata. Keep status and error text legible without relying on color. Require 4.5:1 contrast for normal text over the lightest relevant fill.
- Section headings share `SectionLabel` in `ui/components/Rows.kt`. Selected, healthy, warm and error states stay distinct.

## Sessions drawer

- Keep the session list, new shell action and Terminal config reachable from the drawer.
- Below 600 dp and in fullscreen, the sidebar overlays the screen. At 600 dp and wider it starts as a 300 dp column. Tap the × in the sidebar header to hide it. Tap the menu button or swipe in from the middle of the left edge to reopen it. Hiding the column leaves the terminal mounted through rotation.
- Only show the close button on a dismissible drawer.

## Acceptance checks

- At 320 dp, a long session name truncates in the header and in the drawer while the status, fullscreen, and menu controls stay visible.
- On Android 15, open each screen above and check idle, focused, selected, and error states where available. Check the keyboard open and closed, and both gesture and three-button navigation.
- Enter and exit fullscreen in portrait and landscape. Check for visible seams at the system bars and cutout. [Device test guide](docs/playbooks/adb-device-test.md)
