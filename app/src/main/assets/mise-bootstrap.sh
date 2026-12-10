#!/bin/sh
# Install mise inside a Ghost Terminal guest and prove that it runs there.
#
# Shared by Alpine and Ubuntu. The archive follows the guest's libc, not its
# distro name: Alpine's aarch64 userland is musl, Ubuntu's is glibc. Both
# archives are pinned. The installed binary is left alone on a rerun and only
# re-verified, so an interrupted setup resumes without a download.
#
# Usage: mise-bootstrap.sh [TOOL...]
#
# Every TOOL is checked with `mise exec -- TOOL --version`.
set -eu

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

step() {
    printf 'Ghost setup: %s\n' "$1"
}

download() {
    curl -fLsS --connect-timeout 15 --max-time 600 --retry 2 "$1" -o "$3"
    printf '%s  %s\n' "$2" "$3" | sha256sum -c -
}

mise_version=v2026.12.1
musl_sha=d6e63b239f20ec9ea657d98d34e05c687151e64ac2982069a4ef592be6331c2f
gnu_sha=ced8872f29f0d32386653b3b9e788b7c20461a05a516c0a3266341a2b42fe905

[ "$(id -u)" = 0 ] || fail 'Run this as the default guest root user.'
[ "$(uname -m)" = aarch64 ] || fail 'Ghost Terminal guests need Linux ARM64.'
command -v curl >/dev/null 2>&1 || fail 'curl is missing; run the prerequisite step first.'

if [ -e /lib/ld-musl-aarch64.so.1 ] || [ -e /lib/ld-musl-aarch64.so.1.1 ]; then
    archive="mise-$mise_version-linux-arm64-musl.tar.xz"
    archive_sha=$musl_sha
else
    archive="mise-$mise_version-linux-arm64.tar.xz"
    archive_sha=$gnu_sha
fi

bin_dir="$HOME/.local/bin"
tool_dir="$HOME/.local/share/ghost-terminal"
stage="$tool_dir/.mise-bootstrap"
mkdir -p "$bin_dir" "$tool_dir"

if [ ! -x "$bin_dir/mise" ]; then
    step "Installing mise ($archive)"
    rm -rf "$stage"
    mkdir "$stage"
    trap 'rm -rf "$stage"' EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM
    download "https://github.com/jdx/mise/releases/download/$mise_version/$archive" \
        "$archive_sha" "$stage/mise.tar.xz"
    tar -xJf "$stage/mise.tar.xz" -C "$stage"
    install -m 755 "$stage/mise/bin/mise" "$stage/mise-executable"
    mv "$stage/mise-executable" "$bin_dir/mise"
    rm -rf "$stage"
    trap - EXIT INT TERM
fi

export PATH="$bin_dir:$PATH"
mise --version
for tool in "$@"; do
    mise exec -- "$tool" --version
done
