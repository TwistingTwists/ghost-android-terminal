#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
case "$(uname)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Run on macOS or Linux" >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android30-clang"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" || { echo "Missing Android NDK at $ndk" >&2; exit 1; }

# The Android C API catches panics and reports them through lct_last_error.
export CARGO_PROFILE_RELEASE_PANIC=unwind
cargo rustc --locked --release --lib --target aarch64-linux-android \
    --target-dir build --crate-type staticlib
