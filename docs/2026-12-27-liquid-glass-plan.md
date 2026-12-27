# Ghost Terminal · Android 13 minimum, then liquid glass

27 December 2026 · Kata android-terminal#v7r9 · Implementation plan

**Ship two separate releases.** Keep compileSdk and targetSdk at 36 throughout. The version numbers below assume no intervening releases.

| Release | Only product change | Upgrade to verify |
| --- | --- | --- |
| 0.28.0 · code 96 | Raise minSdk from 26 to 33. Keep the current UI and behavior. | 0.27.0 → 0.28.0 |
| 0.29.0 · code 97 | Apply the liquid glass UI. Keep minSdk at 33. | 0.28.0 → 0.29.0 and 0.27.0 → 0.29.0 on supported devices |

Finish, publish and verify the first release before starting UI work. If the first upgrade regresses, fix it separately and recalculate the next version code. This supersedes the ticket's API 26 fallback and early dock proposal. The 0.28 names on the demo files predate the split.

As a terminal user, I should be able to follow the newest words while dictating, review my complete command and use familiar square shortcuts without losing my place in the terminal.

## What changes for users

- Android 13 and newer can upgrade in place with the same application ID and signing certificate. Android 8 through 12L cannot install this build. Keep the signed 0.27.0 artifact available for those devices and call out the new minimum in the first release note. An installed older build keeps working.
- The compact key row keeps its footprint. The mic gains a square face, and the transcript opens into the review editor without moving the terminal grid.
- Menus, drawers, dialogs, settings and progress indicators share a dark glass finish. Terminal cells retain application colors and stay sharp.

## UI release only · Reference and boundaries

Use the local Ghost-Terminal-0.28-app-tour.html in ~/Documents for surfaces and key proportions. Use Ghost-Terminal-0.28-preview.html and the 08:58:49 and 08:58:51 screenshots from 27 December for the ring and transcript rim. The HTML files are visual references. Production state, labels, routes and actions come from the app.

Exclude the demo timeline, bezel, status bar, boot sequence, mock data, extra keys, simulated actions and standalone History tab. Preserve real pairing, setup, transfers, backend choices, aliases and config history. Keep the overflow menu separate from the drawer. Keep existing dialogs and full-screen destinations in their current containers.

## UI release only · Architecture and motion

Compose owns presentation. DictationState, ReviewTail, DockSlot, BarModel and the workspace controllers keep their existing responsibilities. No new runtime port, domain state, recognition engine, PTY path or change to core/. Keep the overlay in FocusTerminal outside terminal measurement. Recheck this revised boundary against docs/refactor-deep-modules.md and docs/state-machines.md in the independent architecture review before coding.

**Material.** Define the palette once in ui/theme/Obsidian.kt. Keep the Champagne name, use #F5D6A6 for primary and #FFDDA8 for selected ink. In ui/theme/Glass.kt build a cached rounded fill, thin directional silver rim, soft inner reflection and restrained shadow. Use a warmer selected fill and a distinct red recording face. Share these through a modifier and the existing row, group, progress and action components. Add a specialized component only when a real call site needs it. Update design.md alongside the theme.

**Rendering.** API 33 exposes RuntimeShader and RenderEffect.createRuntimeShaderEffect. Use a small AGSL shader for the moving reflection and edge distortion, clipped to the active rim. Cache the shader and brushes, update uniforms in the draw phase and stop frames when hidden or stationary. Keep text and icons outside the effect. A layer effect samples its own input. It does not automatically blur content behind a Compose drawer. Use a dark panel and scrim by default. Only add sampled backdrop blur if the device trace supports it. Never capture the live terminal per frame. A static gradient must remain legible if effects are disabled, unsupported by the renderer or too costly. No pre-33 compatibility branch is needed.

**Dictation.** DictationButtonTest requires the dock to stay hidden during Starting and blank Recording. Show the loading rim inside the mic key during Starting and keep Stop accessible during silent recording. On the first nonblank transcript, open the dock from a circle into a capsule over about 240 ms. Start at 50 dp diameter at normal text scale and grow with font metrics. Keep a shared centerline and an end-cap glint. Use the ring for existing indefinite waits only. Keep measured progress determinate and never delay startup.

Keep short text stationary. Measure the single line against the available width, reserve end padding and fade only the leading overflow. Animate to the new overflow distance from the current offset over roughly 160 ms. Retarget on corrections, including shorter replacements. Respect text direction and grapheme boundaries. Avoid unbounded layout work during long recordings. The preview can be bounded independently of the full editable draft. Never key the dock by transcript text. Stop animating on exit and preserve the frozen noninteractive exit state.

On Stop, let the existing review state open the editor. Preserve focus, cursor, decoding grace period, armed insert, retry, discard and save failure handling. Keep existing announcements and avoid announcing animation frames. With motion disabled, show static status and snap to the final geometry. Cancel, repeated taps, session changes, disconnect, backgrounding and rotation must never replay an insert or revive stale text.

## Delivery order

### 0 · Establish a baseline

Start from main at v0.27.0 (5314ce7, code 95), rechecking the actual HEAD first. Use a clean feature worktree on feat/0.28-min-sdk. Leave docs/dictation-roadmap.md, design/ghost-studies/ and both roughnotes files in the original checkout. Include this plan explicitly. Use GHOST_TERMINAL_REPO and GHOST_TERMINAL_DOTENV for a worktree and point the latter at the original .env. Run commands from the target checkout with the workspace playbook paths adjusted as needed.

```sh
just doctor
./tools/check-release
just check
just build
bash ../playbooks/android-terminal-apksim/apksim-test.sh smoke --no-build
bash ../playbooks/android-terminal-apksim/apksim-test.sh test --no-build
bash ../playbooks/android-terminal-apksim/apksim-test.sh matrix --no-build --out /tmp/ghost-028-before
```

Record actual suite totals, screenshots, device model, refresh rate and a frame trace with terminal output plus dictation. Compare like workloads after integration. Do not assume earlier test counts.

### 1 · Ship 0.28.0 with the existing UI

Change only minSdk in app/build.gradle.kts from 26 to 33, plus the required release metadata and support documentation. Review the diff against v0.27.0. Exclude theme, shader, dependency, toolchain, native source, schema and behavior changes. Verify the signed manifest, unchanged app ID and signing certificate. Confirm API 32 rejects the update and the existing install remains usable.

On API 33 and the primary phone, upgrade a populated 0.27.0 installation without uninstalling or clearing data. Compare screenshots and test cold launch, native library loading, PTY, PRoot, input, dictation, saved settings, history and Ghost Link pairings. Resolve regressions before publishing. Run the release procedure below for 0.28.0, verify the published artifact and tag, then record the result. Retain the signed SDK-only APK as the UI comparison build.

### 2 · Start 0.29.0 from the verified v0.28.0 tag

Create feat/0.29-ui from v0.28.0. Repeat the baseline on this tag using /tmp/ghost-029-before. Implement the material and static rendering path, then run just test and just build before parallel work. Keep SDK values fixed.

#### Prove the terminal experience

Assign separate owners to these files. Review a device recording of the combined result before expanding the rollout.

| Area | Files under the app package | Acceptance |
| --- | --- | --- |
| Shortcuts | ui/shortcuts/TerminalShortcutBar.kt | Preserve 42 dp minimum width, 40 dp minimum height, 1.5 dp face inset, 8 dp corners, 4 dp side padding and 88 dp rail threshold. Keep pinning, scrolling and key order. Show latched Ctrl in amber. Scale only the face on press. |
| Mic and dock | ui/terminal/TerminalDictation.kt | Match the key face and preserve custom labels. Verify first words, overflow, partial revisions, review, insert and failures. |
| Header and sessions | ui/terminal/TerminalHeader.kt, ui/workspace/WorkspaceScaffold.kt, SessionDrawer.kt, screens/SessionsScreen.kt | Quiet glass header, status dot with text, selected rows and rounded overlay drawer. Preserve the 300 dp column at the 600 dp breakpoint, edge gestures, fullscreen and system insets. |

### 3 · Apply the material across the app

| Area | Primary files | Check |
| --- | --- | --- |
| Terminal, Reader and history | FocusTerminal.kt, TerminalViewport.kt, FrozenScreen.kt, LocalHistoryScreen.kt | Restyle surrounding controls only. Preserve selection, reading position, keyboard geometry and history privacy. Leave reader/Reading.kt behavior alone. |
| New shell and files | WorkspaceScreen.kt, ShellDialogs.kt, FileDialog.kt | Keep real shell actions, empty states, queue, batch controls, cancel and transfer progress. |
| Ghost Link | Hub.kt, LinkGate.kt, LinkedWorkspace.kt, LinkedScreen.kt, PairHost.kt | Apply the ring motif, host groups and connection states. Check offline and reconnect flows. |
| Settings and shared controls | AboutScreen.kt, TerminalConfigScreen.kt, DictationSettings.kt, EngineOptions.kt, ModelProgress.kt, Rows.kt, NoticeChips.kt, PasteIndicator.kt | Preserve validation, destructive confirmations, accessible labels and existing settings. Keep busy, selected and error states distinct. |

Give shared controls one owner. Run the relevant tests per change and serialize Gradle gates in the shared checkout.

### 4 · Verify and review independently

- Repeat the baseline commands with a separate after directory. Require just check, deslop-please and semguard with no new violations. Run just check-device for changed instrumentation or native paths. Run WorkspaceNavigationBehaviorTest on a device and verify RailLayoutTest, BarModelTest and DictationButtonTest. Add deterministic tests for overflow growth, correction, cancellation and rapid restart.
- The apksim matrix captures the current screen at 320, 360 and 411 dp, with 2× text at 320 and 411. Navigate and capture the ten reference views separately. Check 599 and 600 dp, portrait and landscape, keyboard open and closed, fullscreen, gesture and three-button navigation.
- On Android 13 and a current device, verify TalkBack focus, 2× text, reduced motion, RTL, long commands, permission denial, offline use and retry. Preserve exact labels including Open sidebar, Terminal options, Fullscreen and New session. Check adjacent key hit bounds and edge taps. The face inset alone does not provide a 48 dp target. Keep the full cell tappable and document any compact-target exception. Require 4.5:1 contrast for normal text over the lightest relevant fill.
- Measure frame times and missed frames during dictation, scrolling and drawer motion on physical hardware. Compare with the baseline at the same refresh rate. At 120 Hz the frame interval is 8.33 ms. Check idle redraws, typing latency and Stop latency. If effects cause repeatable regressions, simplify the shader or ship the static material. Screenshots alone do not verify GPU performance.
- An independent reviewer checks the diff and captures against the demo, flags any behavioral change, and confirms no mock actions, accidental labels, security-sensitive terminal captures or unrelated files entered the build. Resolve failures before publishing.

## Release procedure · Run once per version

Use ../playbooks/android-terminal-release/release.sh for each release. Recheck local tags and GitHub releases. Set GHOST_RELEASE_VERSION to the current row only. Write changelog/<version>.md with the actual date, corresponding code and valid feature IDs from docs/features.md. Keep the UI entry out of the SDK release. Reserve GT-29 for the UI if still available.

| Version | Suggested first note |
| --- | --- |
| 0.28.0 | Ghost Terminal now requires Android 13 or newer. |
| 0.29.0 | Glass controls and a sliding transcript keep the latest words visible. |

Regenerate and validate the index, then commit only intended paths.

```sh
export GHOST_RELEASE_VERSION=0.28.0  # Use 0.29.0 for the second run
./tools/check-release --write-index
./tools/check-release --target "$GHOST_RELEASE_VERSION"
```

Merge reviewed commits into main before shipping. Preserve unrelated originals with a path-specific stash including untracked files if necessary and restore them after release. Verify main, a clean tree, the intended commits since the previous release tag and the signing certificate against the previous APK. The release build uses the local debug signing configuration. A different key breaks in-place upgrades. Never uninstall to bypass a mismatch.

```sh
bash ../playbooks/android-terminal-release/release.sh
```

Use the signed preview to test each upgrade path listed for this release. Verify the expected version code, settings, shell access, dictation and paired hosts. Check the minified smoke evidence. If a gate fails, stop and fix it before publishing. Follow the playbook's interrupted-release procedure for a stale artifact.

```sh
bash ../playbooks/android-terminal-release/release.sh --publish
git push origin main "v${GHOST_RELEASE_VERSION}"
```

The publish step resumes the verified preview, uploads to Slack, commits the version bump and tags locally. Verify the receipt and tag before the separate push. Review all outgoing main commits, including any previously unpushed work. Record the APK digest, signing fingerprint, suite totals, device results, screenshots, frame comparison and publish receipt in RELEASE.md in the release output directory. A GitHub release is separate and optional.
