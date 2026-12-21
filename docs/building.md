# Building, rendering, and releasing Ghost Terminal

## Build

Use stable Rust, JDK 17, Python 3, and the Android SDK with platform 36, NDK 28.2.13676358, and CMake 3.22.1.

```sh
rustup target add aarch64-linux-android
./tools/prepare-native.py
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK targets ARM64. The preparation script checks the hashes of the Ghostty static library and Termux runtime packages. Runtime sources are [Ghostty at the packaged revision](https://github.com/ghostty-org/ghostty/tree/b0947378349eff70f7030dda0e6d022fae1e6fbd), [Termux PRoot](https://github.com/termux/proot/tree/v5.1.107.104), [Termux package recipes](https://github.com/termux/termux-packages/tree/master/packages), [talloc](https://talloc.samba.org/), and [libandroid-shmem](https://github.com/termux/libandroid-shmem). The distro importer uses pinned official ARM64 root filesystem archives and packages Termux's PRoot plus its loader. It implements the two-distro install workflow in Kotlin.

See the [code quality playbook](playbooks/code-quality.md) for Kotlin de-slop, Semguard, package dependency checks and architecture reviews.

## Terminal rendering

The Android renderer adapts the drawing passes, glyph fallback, and cursor shapes from [Chuchu’s TerminalCanvas](https://github.com/jossephus/chuchu/blob/d224458331894c7741b6e1d8fb3c75d7b6729e94/android/app/src/main/java/com/jossephus/chuchu/ui/terminal/TerminalCanvas.kt) to Ghost Terminal’s local sessions. Pinch to change text size or use the size buttons above the terminal. The terminal uses JetBrains Mono and falls back to Android system fonts and Noto Sans Symbols 2. The default cursor is a blinking vertical bar. The APK includes the renderer and font license notices.

## Release

Add an entry to `changelog/<version>.md` with its release date, Android version code, feature IDs, and notes, then run `./tools/check-release --write-index` to refresh the [index](../CHANGELOG.md). Run `./tools/release --build-only` to bump the patch version and Android version code, build and verify the ARM64 release APK under `app/build/outputs/apk/release/`. The release script runs `./tools/check-release` first and refuses to build a version that has no entry. Tag the release after committing it: `git tag v<version>`.

To optionally publish a release APK to Slack with an authenticated `slackcli`, set `GHOST_SLACK_CHANNEL` to the target channel ID and run `./tools/release` (or `./tools/release --publish-current` to upload an already built APK or retry a failed upload). The Slack post uses the changelog entry’s notes by default; pass `--notes` to override the post text.
