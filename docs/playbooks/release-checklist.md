# Check a Ghost Terminal release before it ships

Run this before `tools/release`. Each step names what to do, what to observe, and what to record.
A step that cannot pass blocks the release; anything that merely annoys but still works goes in the
changelog as a known issue instead of being silently shipped.

Keep the evidence: screenshots, the test count, the APK hash and the Slack permalink, in a
`RELEASE.md` under the release directory or in the changelog entry's notes.

## 1. Scope and version

- [ ] The work is described in `changelog/<version>.md`: `- Released:`, `- Version code:` (previous
      code + 1), `- Features: GT-*`, and a `## Notes` section with `- ` bullets.
- [ ] The first note bullet is one sentence under 80 characters. The index table copies it verbatim,
      so a long first line truncates in `CHANGELOG.md`.
- [ ] Every `GT-` id in the entry exists in `docs/features.md`.
- [ ] A user-visible change is described in the user's terms. "Refactor rows" is not a note.
- [ ] No note claims a feature that is not in this build. Planned work (for example GT-14 remote
      hosts) stays out.

## 2. Automated gates and `apksim` smoke

```sh
./tools/check-release --write-index
./tools/check-release
just check
bash ../playbooks/android-terminal-apksim/apksim-test.sh smoke --no-build
bash ../playbooks/android-terminal-apksim/apksim-test.sh test --no-build
```

- [ ] `check-release` prints `changelog OK: … current <version>` with no `error:` lines.
- [ ] Every test suite passes (unit tests + 15-class `apksim` instrumentation suite). Record the
      total; a drop from the previous release needs an explanation.
- [ ] No new compiler warnings that name a file you touched, `just slop` is `ok`, and `just guard`
      prints `No new violations`.
- [ ] After building the signed release APK in step 3, run
      `bash ../playbooks/android-terminal-apksim/apksim-test.sh smoke --no-build --release` to
      verify first-frame, `MainActivity`, UI tree, and screenshot on the R8-minified artifact.
- [ ] When local PTY (`PtyShell`), PRoot Alpine/Ubuntu, `SocketPair`/`TransferChannel`, or
      `FileObserver` paths changed, also run `just check-device` on a booted emulator or physical
      phone.

## 3. The artifact

```sh
./gradlew :app:assembleRelease --console=plain
apk=app/build/outputs/apk/release/app-release.apk
$ANDROID_HOME/build-tools/36.0.0/aapt dump badging "$apk" | head -3
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --print-certs "$apk" | head -3
unzip -l "$apk" | grep -E 'lib/arm64-v8a/(libghostterm|libproot)|assets/oxmgr-bin'
shasum -a 256 "$apk"
```

- [ ] The APK is the **release** variant, not `-debug`.
- [ ] `versionCode` and `versionName` match the changelog entry.
- [ ] `aapt dump badging` does not list `application-debuggable`.
- [ ] `apksigner verify` passes and the certificate matches the previously shipped APK, so an
      installed copy upgrades in place instead of requiring an uninstall.
- [ ] `libghostterm.so`, the four PRoot libraries and `assets/oxmgr-bin` are present.
- [ ] Record the SHA-256. The publish step refuses to re-upload the same version with different
      bytes, so a mismatch means you are looking at a stale file.

## 4. Device matrix

Install the exact artifact from step 3. Run the same checklist on an emulator and on the physical
phone; a phone-specific failure is common in the PRoot and storage paths.

```sh
adb -s "$serial" install -r "$apk"
adb -s "$serial" shell am start -W -n dev.local.ghostterm/.ui.MainActivity
```

- [ ] Fresh start with no sessions, and again with a session already running.
- [ ] Widths: a 320 dp window (`adb shell wm size 720x1280` at 420 dpi gives ~274 dp, use `wm density`
      to hit 320), a 360 dp phone and a 411 dp phone. The shortcut bar changes layout across these.
- [ ] Font scale 1.0 and 2.0 (`adb shell settings put system font_scale 2.0`) — keys widen, so the
      bar must still keep a usable rail.
- [ ] Android Back, rotation and returning from the background do not lose the session.

## 5. Terminal and the shortcut bar

- [ ] Typing reaches the shell; the cursor blinks; output wraps at the grid width.
- [ ] **Pinned versus scrolling:** at 384 dp and wider in fullscreen the three modifiers stay pinned
      with a rail of at least 88 dp. Below that (320 and 360 dp, and 320 dp with the keyboard up in
      normal mode) Esc, Ctrl and Tab scroll with `^C` and the arrows, and the rail is usable.
- [ ] **Second row:** with the keyboard hidden, a full-width row appears with ← ↓ ↑ → PgUp PgDn; with
      the keyboard shown it collapses and the single rail scrolls. Both directions, no flicker.
- [ ] `^C` interrupts a running command (`sleep 30` then `^C`).
- [ ] `PgUp`/`PgDn` page a full-screen program (`vi` on a long file, or `seq 1 300 | less`).
- [ ] Ctrl arms on one tap and clears after one key; a double tap locks it and the lock survives
      until a second tap; switching sessions clears both.
- [ ] Mic button opens dictation; the keyboard toggle shows/hides the IME; `Exit` leaves fullscreen.
- [ ] Long output scrolls with a swipe and returns to the prompt without redraw artefacts.

## 6. Connections, Distros and Control

- [ ] The sheet is titled **Connections**; Running and Exited groups appear only when non-empty.
- [ ] A session with an 80-character name ellipsizes on one line and never overlaps the Active
      marker. The current session shows the active state; an exited one shows `Exited (code)`.
- [ ] Every row's status dot matches its state, and only one vocabulary is used across the three
      screens.
- [ ] `Distros`: not installed, installing with a known total (bar plus amount and percentage once),
      installing with an unknown total (moving indeterminate bar), failed with `Retry`, ready with
      its shell action. Cancel works in the progress footer.
- [ ] The storage switch mounts at `/mnt/phone`, prompts once for permission, and new Alpine sessions
      see the path.
- [ ] `Control`: enable, token mask and reveal, copy token, copy the `adb forward` command, disable.
      Enabling then disabling closes the listener (`adb shell ss -ltn | grep 4739`).
- [ ] The bridge section reflects its three states, and with accessibility off the primary action is
      the settings jump — no start button is enabled.
- [ ] No touch target on any of these screens measures under 44 dp.

## 7. Dictation, fullscreen and Reader

- [ ] First dictation asks for the model download and microphone permission, then runs offline.
- [ ] Upgrade with Phonon already installed and selected, with microphone permission granted.
      Tap Dictate on the signed APK, speak, stop, discard and repeat. Check that the app process
      survives and reaches review. First-use setup alone never opens the native speech engine.
- [ ] Subtitles appear above the shortcuts while dictating; Stop reviews the text; Insert pastes it at
      the cursor without submitting it.
- [ ] Fullscreen hides the system bars, keeps the shortcut row, and `Exit` or Back returns.
- [ ] Reader shows a selectable snapshot, the shell keeps running, and Back to live returns to the
      same grid and scroll position.

## 8. Regressions this checklist must not skip

These broke or nearly broke in past releases; check them by hand every time.

- [ ] A release build runs a shell. Minification can break the JNI bridge silently, so run a command
      and read its output, not just the app launching. `echo ghostterm-ok` must print.
- [ ] The APK installs over the previously shipped one without uninstalling.
- [ ] Opening a second Alpine shell reuses the same files and installed packages.
- [ ] The bar is drawn above the IME, not behind it, with the display cutout present.
- [ ] `adb forward` from a computer reaches the control API with the current token.

## 9. Publish and record

```sh
./tools/release            # bumps the version, builds, verifies, uploads to Slack
# or, after a --build-only run:
./tools/release --publish-current
git add -A && git commit -m "Release <description> as Ghost Terminal <version>"
git tag v<version>
```

- [ ] The Slack post contains the changelog notes and the APK.
- [ ] The permalink is recorded with the hash.
- [ ] The commit contains only the release files (changelog entry, index, version bump) plus the code
      the release describes.
- [ ] The tag exists locally and the tree is clean.

## 10. If it goes wrong

- **The upload failed but the APK built:** fix the cause and run `tools/release --publish-current`.
  It re-uploads the same bytes and refuses to swap a different build under one version.
- **The build is wrong after publishing:** do not reuse the version. Cut the next patch.
- **The app crashes on a phone but not the emulator:** keep the previous APK available and point the
  user at it from the same Slack thread; the tag for the previous version still builds.
