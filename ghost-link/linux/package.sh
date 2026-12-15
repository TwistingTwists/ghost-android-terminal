#!/usr/bin/env bash
# Run after linux/build.sh. Only files listed here belong in a host release.
set -euo pipefail
cd "$(dirname "$0")/.."
target=${CARGO_TARGET_DIR:-$PWD/target}
version=$(sed -n 's/^version = "\(.*\)"/\1/p' apps/ghostd/Cargo.toml)
grep -Fxq "version = \"$version\"" apps/ghostctl/Cargo.toml
grep -Fxq "version = \"$version\"" apps/ghost/Cargo.toml
out="$target/ghost-link-v$version"
mkdir -p "$out"
export COPYFILE_DISABLE=1
for arch in x86_64 aarch64; do
    dir="$target/$arch-unknown-linux-musl/release"
    tar --format=ustar -czf "$out/ghost-link-$version-linux-$arch.tar.gz" LICENSE README.md CHANGELOG.md \
        -C "$dir" ghostctl ghostd ghost
done
digest() { shasum -a 256 "$out/ghost-link-$version-linux-$1.tar.gz" | cut -d' ' -f1; }
sed -e "s/@VERSION@/$version/g" \
    -e "s/@X86_64@/$(digest x86_64)/" \
    -e "s/@AARCH64@/$(digest aarch64)/" linux/install.sh.in > "$out/install.sh"
cd "$out"
shasum -a 256 install.sh "ghost-link-$version-linux-"{aarch64,x86_64}.tar.gz > SHA256SUMS
echo "$out"
