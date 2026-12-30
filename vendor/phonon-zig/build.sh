#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/28.2.13676358}"
case "$(uname)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "Use macOS or Linux" >&2; exit 1 ;;
esac
version=$(zig version)
[[ "$version" = 0.17.1 ]] || { echo "Phonon requires Zig 0.17.1" >&2; exit 1; }
clang="$ndk/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android29-clang"
glslc="$ndk/shader-tools/$host/glslc"
out=build/jniLibs/arm64-v8a/libphonon_zig.so
mkdir -p "$(dirname "$out")"
hash=$({ echo "$version"; cat "$ndk/source.properties"; shasum -a 256 src/*.zig gpu.c worker.c linear.comp build.sh; } | shasum -a 256)
if [[ -s "$out" && -f build/stamp && "$(cat build/stamp)" = "$hash" ]]; then exit 0; fi
"$glslc" -O -mfmt=num linear.comp -o build/linear.inc
zig build-obj src/main.zig -target aarch64-linux-android -O ReleaseFast -fPIC -fcompiler-rt -fstrip -femit-bin=build/phonon.o
"$clang" -Wall -Wextra -Werror -O3 -Ibuild worker.c gpu.c build/phonon.o -Wl,-z,max-page-size=16384 -Wl,-s -lvulkan -pthread -lm -o build/worker
mv build/worker "$out"
echo "$hash" > build/stamp
