#!/usr/bin/env bash
# Offline release fixtures. No GitHub requests or service management.
set -euo pipefail
script="$(cd "$(dirname "$0")" && pwd)/upgrade.sh"
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
cd "$root"
export PATH="$root:$PATH"
mkdir bin assets
for name in ghostd ghostctl; do
    printf '#!/bin/sh\necho "%s 1.0.0"\n' "$name" > "bin/$name"
    printf '#!/bin/sh\necho "%s 1.1.0"\n' "$name" > "assets/$name"
    chmod +x "bin/$name" "assets/$name"
done
cat > gh <<'END'
#!/usr/bin/env bash
set -eu
if [[ $2 == list ]]; then echo ghost-link-v1.1.0; exit; fi
while [[ $1 != -p ]]; do shift; done
asset=$2
dir=${!#}
tar czf "$dir/$asset" -C ../assets ghostd ghostctl
(cd "$dir" && shasum -a 256 "$asset" >SHA256SUMS)
if [[ -n ${CORRUPT:-} ]]; then echo bad >> "$dir/$asset"; fi
END
chmod +x gh
upgrade() { bash "$script" "$root/bin/ghostd" "$("$root/bin/ghostd" --version | cut -d' ' -f2)" "$@"; }
upgrade --check
[[ $(bin/ghostd --version) == 'ghostd 1.0.0' ]]
if CORRUPT=yes upgrade; then exit 1; fi
[[ $(bin/ghostd --version) == 'ghostd 1.0.0' ]]
upgrade
[[ $(bin/ghostd --version) == 'ghostd 1.1.0' && $(bin/ghostctl --version) == 'ghostctl 1.1.0' ]]
upgrade --rollback
[[ $(bin/ghostd --version) == 'ghostd 1.0.0' && $(bin/ghostctl --version) == 'ghostctl 1.0.0' ]]
