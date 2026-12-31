# Ghost Terminal developer commands.
#
# The build needs a JDK and the Android SDK. Paths resolve the same way every
# time, from any shell: put them in a git-ignored `.env` next to this file (see
# `.env.example`), or export them, or let the candidates below find them.
#
#   JDK 21 to run Gradle. The app and core modules target Java 17 bytecode, so
#   the build JDK may be newer than the target.
#   Android SDK with platform 36 and NDK 28.2.13676358.
#
# `just doctor` prints what was resolved before you build or release.

set shell := ["bash", "-uc"]
set dotenv-load := true

jdk := ```
    for prefix in "${JAVA_HOME:-}" \
        "$HOME/.local/share/mise/installs/java"/temurin-21* \
        "$HOME/.local/share/mise/installs/java"/temurin-17* \
        "$HOME/Library/Java/JavaVirtualMachines"/*/Contents/Home \
        /Library/Java/JavaVirtualMachines/*/Contents/Home; do
        [ -n "$prefix" ] || continue
        [ -x "$prefix/bin/java" ] && { echo "$prefix"; exit 0; }
        [ -x "$prefix/Contents/Home/bin/java" ] && { echo "$prefix/Contents/Home"; exit 0; }
    done
    /usr/libexec/java_home 2>/dev/null || true
```

sdk := ```
    for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
        "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
        [ -n "$candidate" ] && [ -d "$candidate/platforms" ] && { echo "$candidate"; exit 0; }
    done
    sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null | head -1
```

deslop := env("DESLOP_PLEASE", "deslop-please")
rust_deslop := env("RUST_DESLOP_PLEASE", "deslop-please")

# The architecture gate, resolved like the JDK and SDK: SEMGUARD, the mise shim (which finds
# the npm and cargo installs), or the usual binary directories. Never one absolute path.
semguard := ```
    for candidate in "${SEMGUARD:-}" \
        "$HOME/.local/share/mise/shims/semguard" \
        "$HOME"/.local/share/mise/installs/npm-semguard/*/node_modules/.bin/semguard \
        "$HOME/.cargo/bin/semguard" \
        /opt/homebrew/bin/semguard /usr/local/bin/semguard; do
        [ -n "$candidate" ] || continue
        [ -x "$candidate" ] && { echo "$candidate"; exit 0; }
    done
    command -v semguard 2>/dev/null || echo semguard
```

export JAVA_HOME := jdk
export ANDROID_HOME := sdk

default:
    @just --list

# Print the resolved JDK, SDK and tool versions.
doctor:
    @echo "JAVA_HOME    {{ jdk }}"
    @echo "ANDROID_HOME {{ sdk }}"
    @echo "deslop       {{ deslop }}"
    @echo "Rust deslop  {{ rust_deslop }}"
    @echo "semguard     {{ semguard }}"
    @[ -x "{{ jdk }}/bin/java" ] && "{{ jdk }}/bin/java" -version 2>&1 | head -1 | sed 's/^/             /' || echo "             not found"
    @[ -d "{{ sdk }}/platforms" ] && ls "{{ sdk }}/platforms" | sed 's/^/             /' || echo "             not found"
    @[ -x "{{ semguard }}" ] && "{{ semguard }}" --version 2>&1 | head -1 | sed 's/^/             /' || echo "             not found"
    @./gradlew --version 2>/dev/null | sed -n '2,3p'

# Fail with a readable message when the environment is incomplete.
_require:
    @[ -x "{{ jdk }}/bin/java" ] || { echo "No JDK found. Set JAVA_HOME in .env or run: mise install java@21"; exit 1; }
    @[ -d "{{ sdk }}/platforms" ] || { echo "No Android SDK found. Set ANDROID_HOME in .env"; exit 1; }

# Unit tests for the pure Kotlin core and the Android app, then the guest tools.
test: _require
    ./gradlew :core:test :app:testDebugUnitTest --console=plain
    python3 tools/test_terminal_config_helper.py
    python3 tools/test_benchmark_scroll.py
    python3 tools/test_scroll_trace.py
    python3 tools/test_native_generation.py
    python3 tools/test_stall_recovery_report.py

# Measure a prepared foreground terminal. Run just benchmark-scroll --help for setup.
[positional-arguments]
benchmark-scroll *args:
    python3 tools/benchmark-scroll "$@"

# Summarize pixel motion and elapsed work in a saved Android trace.
[positional-arguments]
scroll-trace *args:
    python3 tools/scroll-trace "$@"

# Build the debug APK.
build: _require
    ./gradlew :app:assembleDebug --console=plain

# Install the debug APK on the connected phone.
install: build
    adb install -r app/build/outputs/apk/debug/app-debug.apk

# Open the debug APK in an apksim Mac window (no emulator).
[positional-arguments]
sim *args: build
    APKSIM_HOME="${APKSIM_HOME:-$HOME/.local/state/apksim}" APKSIM_OWNER="ghost-terminal" \
        apksim --window front --device phone --appearance dark --permissions grant "$@" \
        app/build/outputs/apk/debug/app-debug.apk

# Check Kotlin and the Rust workspace. Needs the Kotlin-capable
# build of deslop-please; see `just doctor` for the resolved binary.
slop:
    "{{ deslop }}" --lang kotlin
    cd ghost-link && "{{ rust_deslop }}" --lang rust

# Scan each workspace at its own root. Warnings and empty scans fail the gate.
guard:
    #!/usr/bin/env bash
    set -euo pipefail
    for project in . ghost-link; do
        echo "Semguard ($project)"
        if ! out="$(cd "$project" && "{{ semguard }}" check --format full 2>&1)"; then
            printf '%s\n' "$out"
            exit 1
        fi
        printf '%s\n' "$out"
        grep -Eq '^No (new )?violations from [1-9][0-9]* rules.*\([1-9][0-9]* files\)' <<<"$out" \
            || { echo "Review Semguard findings or empty scan in $project"; exit 1; }
    done

# Exercise design rules against small, isolated examples.
guard-test:
    @bash tools/test-semguard "{{ semguard }}"

# Release checks, both test modules, an instrumentation compile, the architectural linter,
# then the semguard gate (`just guard`) last, so a structural regression cannot ride along
# with a green build. Everything a release has to pass before the version bump.
#
# Order is cheapest first: the release tools fail in a second, the unit tests are one warm
# Gradle call, the androidTest compile is a second incremental Gradle call (seconds once the
# daemon is up), and the tree-wide deslop scan and semguard graph build are the slow tail. A
# broken androidTest file therefore reports its file and line from Gradle before two linters
# have run. The instrumentation suite itself needs a device and is `just check-device`.
check: _require
    ./tools/check-release
    ./tools/launcher-icon --check
    python3 tools/test_terminal_config_helper.py
    python3 tools/test_benchmark_scroll.py
    python3 tools/test_scroll_trace.py
    python3 tools/test_native_generation.py
    python3 tools/test_stall_recovery_report.py
    ./gradlew :core:test :app:testDebugUnitTest --console=plain
    ./gradlew :app:assembleDebugAndroidTest --console=plain
    @just slop
    @just guard-test
    @just guard

# Run the instrumentation suite (app/src/androidTest) on a booted device or emulator.
# Separate from `check` on purpose: it needs a device and takes minutes, so a release gate
# must not depend on it, and a release must not ship androidTest code that never compiled.
#
# Do NOT replace this with Gradle's `:app:connectedDebugAndroidTest`. It hangs at the
# connected task in this environment (two attempts, the test APK never installed, killed by
# hand), so the steps are driven through adb here instead. `-w` waits for the result.
# Pass "paired" to also verify the live Ghost Link shell against a disposable host.
[positional-arguments]
check-device mode="standard": _require
    #!/usr/bin/env bash
    set -euo pipefail
    command -v adb >/dev/null \
        || { echo "adb not on PATH; install Android platform-tools or add it"; exit 1; }
    serial="${ANDROID_SERIAL:-}"
    if [ -n "$serial" ]; then
        state="$(adb -s "$serial" get-state 2>/dev/null | tr -d '\r' || true)"
        [ "$state" = "device" ] \
            || { echo "ANDROID_SERIAL=$serial is not an attached device (state: ${state:-none})"; exit 1; }
    else
        # Like the release smoke, never boot one: take the first device that finished booting.
        serial=""
        while IFS= read -r candidate; do
            boot="$(adb -s "$candidate" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
            if [ "$boot" = "1" ]; then serial="$candidate"; break; fi
            echo "$candidate is online but still booting"
        done < <(adb devices | awk '$2 == "device" { print $1 }')
        [ -n "$serial" ] \
            || { echo "no booted device: start an emulator or attach a phone, or set ANDROID_SERIAL (adb devices shows none ready)"; exit 1; }
    fi
    case "$1" in
        standard) ;;
        paired)
            : "${GHOST_LINK_HOME:?Set GHOST_LINK_HOME to the isolated test daemon directory}"
            [[ "$serial" == emulator-* ]] || { echo "Use an emulator with ghostd --emulator"; exit 1; }
            ;;
        *) echo "Usage: just check-device [paired]"; exit 1 ;;
    esac
    echo "using $serial"
    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
    adb -s "$serial" install -r app/build/outputs/apk/debug/app-debug.apk
    adb -s "$serial" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    run_instrumentation() {
        local status=0 out
        out="$(adb -s "$serial" shell am instrument -w "$@" dev.local.ghostterm.test/androidx.test.runner.AndroidJUnitRunner 2>&1)" || status=$?
        printf '%s\n' "$out"
        # adb can exit successfully on a failing suite. Require the runner's verdict too.
        [[ "$status" == 0 ]] && grep -q '^OK (' <<<"$out" || { echo "Instrumentation failed"; exit 1; }
    }
    run_instrumentation
    if [[ "$1" == paired ]]; then
        echo "Compare NavigationTest in logcat to ghostctl list, then approve the matching phone."
        invite="$(ghost-link/target/release/ghostctl invite --text)"
        [[ -n "$invite" ]] || exit 1
        run_instrumentation -e class 'dev.local.ghostterm.ui.workspace.WorkspaceNavigationBehaviorTest#pairedShellSurvivesSettingsAndReconnect' -e invite "$invite"
    fi

# Bump the patch version (or set GHOST_RELEASE_VERSION for a jump), build, verify and publish.
release: _require
    ./tools/release

# Bump the patch version and build the release APK for a device test.
preview: _require
    ./tools/release --build-only

# Publish the APK this checkout already built.
publish: _require
    ./tools/release --publish-current

# Fetch the pinned native dependencies.
native:
    ./tools/prepare-native.py

clean:
    ./gradlew clean
