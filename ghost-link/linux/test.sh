#!/usr/bin/env bash
# End-to-end offline install and PTY checks on both release architectures.
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(sed -n 's/^version = "\(.*\)"/\1/p' apps/ghostd/Cargo.toml)
out="${CARGO_TARGET_DIR:-$PWD/target}/ghost-link-v$version"
for platform in arm64 amd64; do
    docker run --rm -i --platform "linux/$platform" -v "$out:/release:ro" \
        -e VERSION="$version" alpine:3.24 sh -eu <<'TEST'
cd /release
sha256sum -c SHA256SUMS
archive="ghost-link-$VERSION-linux-$(uname -m).tar.gz"
mkdir /bad
head -c 64 "$archive" > "/bad/$archive"
if sh install.sh --no-service --from /bad >/tmp/bad.log 2>&1; then exit 1; fi
grep -q FAILED /tmp/bad.log
test ! -e "$HOME/.local/bin/ghostd"
sh install.sh --no-service --from .
export PATH="$HOME/.local/bin:$PATH"
test "$(ghost --version)" = "ghost $VERSION"
test -z "$(ghost ls)"
ghostd --emulator &
daemon=$!
trap 'kill -INT "$daemon"' EXIT
for i in 1 2 3 4 5; do ghostctl list >/dev/null 2>&1 && break; sleep 1; done
ghostctl invite --text | grep -q '^ghost1\.'
if ghostctl pair </dev/null 2>/tmp/err; then exit 1; fi
grep -q 'requires a terminal' /tmp/err
{ sleep 1; printf 'answer=7319\r'; sleep 1; printf '\035'; } | ghostctl new smoke >/dev/null
ghostctl list | grep -q '^session smoke '
sha256sum "$HOME/.ghost-link/identity" > /tmp/identity
sh install.sh --no-service --from .
sha256sum -c /tmp/identity
{ sleep 1; printf 'echo preserved-$answer\r'; sleep 1; printf '\035'; } | ghostctl attach smoke >/tmp/pty
grep -q 'preserved-7319' /tmp/pty
ghostctl terminate smoke
test -z "$(ghostctl list)"
echo "Passed on $(uname -m)"
TEST
done
