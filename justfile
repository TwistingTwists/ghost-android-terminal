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

# Build the debug APK.
build: _require
    ./gradlew :app:assembleDebug --console=plain

# Install the debug APK on the connected phone.
install: build
    adb install -r app/build/outputs/apk/debug/app-debug.apk

# Run the architectural linter over both modules. Needs the Kotlin-capable
# build of deslop-please; see `just doctor` for the resolved binary.
slop:
    {{ deslop }} --lang kotlin

# semguard fails on a NEW violation, and the count is what matters, not only the exit
# code: a warning-severity rule exits 0 while still having found something, so a pass is
# the "No new violations" line, not a green exit. 36 violations are baselined in
# .semguard/baseline.json; a new one is fixed, or accepted on purpose, never tacked on.

# Run the semguard gate over the program's graph (semguard.toml) alone.
guard:
    #!/usr/bin/env bash
    set -euo pipefail
    command -v "{{ semguard }}" >/dev/null \
        || { echo "semguard not found; install it or set SEMGUARD (see semguard.toml)"; exit 1; }
    if ! out="$("{{ semguard }}" check 2>&1)"; then
        printf '%s\n' "$out"
        exit 1
    fi
    printf '%s\n' "$out"
    grep -q '^No new violations from ' <<<"$out" \
        || { echo "semguard found a new violation: fix it, or baseline it deliberately"; exit 1; }

# Release checks, both test modules, the architectural linter, then the semguard gate
# (`just guard`) last, so a structural regression cannot ride along with a green build.
# Everything a release has to pass before the version bump.
check: _require
    ./tools/check-release
    ./gradlew :core:test :app:testDebugUnitTest --console=plain
    {{ deslop }} --lang kotlin
    @just guard

# Bump the patch version, build and verify the release APK, then publish it.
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
