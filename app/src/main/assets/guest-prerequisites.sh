#!/bin/sh
# Install the base packages every Ghost Terminal guest needs.
#
# One script for both distros: only the package manager and a few package names
# differ. Packages already present are not reinstalled, so a retry after an
# interrupted setup costs nothing.
set -eu

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

step() {
    printf 'Ghost setup: %s\n' "$1"
}

[ "$(id -u)" = 0 ] || fail 'Run this as the default guest root user.'
[ "$(uname -m)" = aarch64 ] || fail 'Ghost Terminal guests need Linux ARM64.'

if [ -f /etc/alpine-release ]; then
    # flock and jq are in Alpine's base repositories, so the guest always has them.
    packages='ca-certificates curl flock git jq openssh-server python3 rsync xz zsh'
    if ! apk info -e $packages >/dev/null; then
        step 'Installing Alpine packages'
        apk add --no-cache $packages
    fi
elif [ -r /etc/os-release ] && . /etc/os-release && [ "${ID:-}" = ubuntu ]; then
    # flock comes from util-linux, which Ubuntu marks essential, so it is not a package to request.
    packages='ca-certificates curl git jq openssh-client openssh-server python3 rsync xz-utils zsh'
    missing=
    for package in $packages; do
        status=$(dpkg-query -W -f='${Status}' "$package" 2>/dev/null || true)
        [ "$status" = 'install ok installed' ] || missing="$missing $package"
    done
    if [ -n "$missing" ]; then
        step 'Installing Ubuntu packages'
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq
        apt-get install -y -qq --no-install-recommends $missing
    fi
else
    fail 'Run this inside a Ghost Terminal Alpine or Ubuntu shell.'
fi

for tool in curl flock git python3 rsync zsh; do
    command -v "$tool" >/dev/null 2>&1 || fail "$tool is missing after the package step."
done
