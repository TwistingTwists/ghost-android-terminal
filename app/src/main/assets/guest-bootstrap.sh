#!/bin/sh
# Set up the shell tools inside a Ghost Terminal guest.
#
# Ghost Terminal runs this as `/bin/sh /usr/local/bin/ghost-guest-bootstrap` in
# both PRoot guests. The base packages live in guest-prerequisites.sh and mise
# in mise-bootstrap.sh because both distros share them; this file owns the tool
# installs, the Zsh startup files and the checks a finished setup has to pass.
set -eu

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

if [ -f /etc/alpine-release ]; then
    distro=alpine
    distro_name=Alpine
elif [ -r /etc/os-release ] && . /etc/os-release && [ "${ID:-}" = ubuntu ]; then
    distro=ubuntu
    distro_name='Ubuntu LTS'
else
    fail "Run this inside the Ghost Terminal Alpine or Ubuntu shell."
fi

[ "$(uname -m)" = aarch64 ] || fail "This bootstrap uses Linux ARM64 release binaries."
[ "$(id -u)" = 0 ] || fail "Run this as the default $distro root user."

step() {
    printf 'Ghost setup: %s\n' "$1"
}

download() {
    curl -fLsS --connect-timeout 15 --max-time 600 --retry 2 "$1" -o "$3"
    printf '%s  %s\n' "$2" "$3" | sha256sum -c -
}

pig_version=0.9.0
herdr_version=0.9.5
codex_version=0.174.0
pig_archive_sha=57c25f639c941210bc73300d6aee8deb69032b4fd30e2691364b6d04e3c79ec2
herdr_sha=17d7536f2da50859523680ef279dffcac8e4a235f4e46fe8da6c2ec44141897c
codex_archive_sha=9f1bb312a958178ac3e08a1cadb39a9f1a7eaa8db49de69108e53c4500a5e90a

bin_dir="$HOME/.local/bin"
config_dir="$HOME/.config/ghost-terminal"
tool_dir="$HOME/.local/share/ghost-terminal"
mkdir -p "$bin_dir" "$config_dir" "$tool_dir"
export PATH="$bin_dir:$PATH"
exec 9>"$config_dir/bootstrap.lock"
flock -n 9 || fail 'Guest setup is already running.'

# A retry reuses the same staging directory after the previous process exits.
stage="$tool_dir/.bootstrap"
rm -rf "$stage"
mkdir "$stage"
trap 'rm -rf "$stage"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

step 'Installing base packages'
sh /usr/local/bin/guest-prerequisites

if ! command -v mise >/dev/null 2>&1; then
    sh /usr/local/bin/mise-bootstrap
fi

step 'Installing Herdr and PiG'
if ! mise exec -- pig --version >/dev/null 2>&1 ||
   ! mise exec -- herdr --version >/dev/null 2>&1; then
    mise use --global \
        "github:MichaelKinsy/PiG[asset_pattern=pig-$pig_version-linux-arm64.tar.gz,checksum=sha256:$pig_archive_sha]@$pig_version" \
        "github:herdrdev/herdr[asset_pattern=herdr-linux-aarch64,format=raw,rename_exe=herdr,checksum=sha256:$herdr_sha]@$herdr_version"
fi

if ! codex --version >/dev/null 2>&1; then
    step 'Installing Codex'
    version_dir="$tool_dir/codex-$codex_version"
    if ! "$version_dir/bin/codex" --version >/dev/null 2>&1; then
        archive=codex-package-aarch64-unknown-linux-musl.tar.gz
        download "https://github.com/openai/codex/releases/download/rust-v$codex_version/$archive" \
            "$codex_archive_sha" "$stage/codex.tar.gz"
        mkdir "$stage/codex"
        tar -xzf "$stage/codex.tar.gz" -C "$stage/codex"
        "$stage/codex/bin/codex" --version
        mv "$stage/codex" "$version_dir"
    fi
    ln -s "$version_dir/bin/codex" "$stage/codex-link"
    mv -f "$stage/codex-link" "$bin_dir/codex"
fi

step 'Checking the shell tools'
zsh --version
mise --version
mise exec -- pig --version
mise exec -- herdr --version
codex --version

# The app bind-mounts the helper and writes the skill into $HOME before this
# session starts; verify them so an old APK gets a useful message instead of a
# shell that cannot report on terminal.toml.
step 'Checking the terminal config helper and skill'
config_helper=/usr/local/bin/ghost-terminal-config
config_skill="$HOME/.agents/skills/terminal-config/SKILL.md"
if [ -x "$config_helper" ]; then
    printf '%s\n' "$config_helper"
else
    printf 'ghost-terminal-config is missing. Update Ghost Terminal, then open a new session.\n' >&2
fi
if [ -f "$config_skill" ]; then
    printf '%s\n' "$config_skill"
else
    printf '%s is missing. Update Ghost Terminal, then open a new session.\n' "$config_skill" >&2
fi
config_file="$config_dir/terminal.toml"
if [ -f "$config_file" ]; then
    printf '%s\n' "$config_file"
else
    printf '%s is not written yet; the app creates it on the next start.\n' "$config_file" >&2
fi

printf '\nNew Ghost Terminal %s sessions start Zsh from the shared config. For this session, run: exec zsh -l\n' \
    "$distro_name"

printf "Discover native tools with ghost-tools list --json.\n"
