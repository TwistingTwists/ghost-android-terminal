#!/usr/bin/env bash
# Cross-compile both static Linux hosts from macOS or Linux using Rust's bundled
# musl runtime and linker. Zig provides a target C compiler for ring.
set -euo pipefail
cd "$(dirname "$0")/.."
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$PWD/target}"
export ZIG="${ZIG:-$(command -v zig || true)}"
test -x "$ZIG" || { echo 'Set ZIG to the Zig executable' >&2; exit 1; }
host=$(rustc -vV | sed -n 's/^host: //p')
linker="$(rustc --print sysroot)/lib/rustlib/$host/bin/rust-lld"
test -x "$linker" || { echo 'Rust toolchain is missing rust-lld' >&2; exit 1; }
for arch in x86_64 aarch64; do
    target="$arch-unknown-linux-musl"
    rustlib=$(rustc --print target-libdir --target "$target")
    test -d "$rustlib" || { echo "Run rustup target add $target" >&2; exit 1; }
    mkdir -p "$CARGO_TARGET_DIR/$target"
    cc="$CARGO_TARGET_DIR/$target/zig-cc"
    cat > "$cc" <<'WRAPPER'
#!/usr/bin/env bash
# cc-rs injects a Rust-style triple when it recognizes clang.
args=()
for arg in "$@"; do
    case "$arg" in --target=*-unknown-linux-musl) continue ;; esac
    args+=("$arg")
done
exec "$ZIG" cc -target "$ZIG_TARGET" "${args[@]}"
WRAPPER
    ar="$CARGO_TARGET_DIR/$target/zig-ar"
    printf '%s\n' '#!/bin/sh' 'exec "$ZIG" ar "$@"' > "$ar"
    chmod 755 "$cc" "$ar"
    key=${target//-/_}
    upper=$(printf '%s' "$key" | tr '[:lower:]' '[:upper:]')
    env "ZIG_TARGET=$arch-linux-musl" "CC_$key=$cc" "AR_$key=$ar" "CARGO_TARGET_${upper}_LINKER=$linker" \
        cargo build --locked --release --target "$target" -p ghostd -p ghostctl -p ghost
done
