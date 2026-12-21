# Embedded in ghostd. Replace files only. Never signal or restart the service.
set -euo pipefail
umask 077
bin=$(dirname "$1")
current=$2
shift 2
mode=${1:---install}
case "$mode" in --check|--install|--rollback) ;; *) echo 'ghostd upgrade [--check|--rollback]' >&2; exit 2;; esac
[[ $# -le 1 ]] || exit 2
repo=TwistingTwists/ghost-android-terminal
previous="$bin/.ghost-link-previous"
if [[ $mode != --rollback ]]; then
    tag=$(gh release list -R "$repo" --limit 100 --exclude-drafts --exclude-pre-releases --json tagName --jq '.[].tagName | select(test("^ghost-link-v[0-9]+[.][0-9]+[.][0-9]+$"))' | awk -Fv '{print $2}' | sort -t. -k1,1nr -k2,2nr -k3,3nr | sed -n '1p')
    [[ $tag =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "No stable host release" >&2; exit 1; }
    echo "Installed $current, available $tag"
    if [[ $mode == --check || $current == "$tag" ]]; then exit 0; fi
    [[ $(printf '%s\n' "$tag" "$current" | sort -t. -k1,1nr -k2,2nr -k3,3nr | sed -n '1p') == "$tag" ]] || exit 0
fi
cd "$bin"
[[ -f ghostctl && ! -L ghostctl && $(./ghostctl --version) == "ghostctl $current" ]] || { echo 'Expected a matching ghostctl beside ghostd' >&2; exit 1; }
mkdir .ghost-upgrade-lock
tmp=.ghost-upgrade-lock
trap 'rm -rf "$tmp"' EXIT
if [[ $mode == --rollback ]]; then
    cp "$previous/ghostd" "$previous/ghostctl" "$tmp/"
    tag=$("$tmp/ghostd" --version | cut -d' ' -f2)
else
    case $(uname -s)-$(uname -m) in
        Linux-x86_64) platform=linux-x86_64;;
        Linux-aarch64) platform=linux-aarch64;;
        Darwin-arm64) platform=macos-arm64;;
        *) echo "Unsupported platform" >&2; exit 1;;
    esac
    asset=ghost-link-$tag-$platform.tar.gz
    gh release download "ghost-link-v$tag" -R "$repo" -p "$asset" -p SHA256SUMS -D "$tmp"
    (cd "$tmp"
     digest=$(awk -v name="$asset" '$2==name {print $1}' SHA256SUMS)
     [[ $digest =~ ^[0-9a-f]{64}$ ]]
     if command -v sha256sum >/dev/null; then actual=$(sha256sum "$asset"); else actual=$(shasum -a 256 "$asset"); fi
     [[ ${actual%% *} == "$digest" ]] || { echo 'Checksum mismatch' >&2; exit 1; }
     tar -xzf "$asset" ghostd ghostctl)
fi
for cmd in ghostd ghostctl; do
    [[ -f $tmp/$cmd && ! -L $tmp/$cmd && $("$tmp/$cmd" --version) == "$cmd $tag" ]]
done
mkdir "$tmp/backup"
cp ghostd ghostctl "$tmp/backup/"
if [[ -d $previous ]]; then mv "$previous" "$tmp/old"; fi
mv "$tmp/backup" "$previous"
mv -f "$tmp/ghostctl" ghostctl
if ! mv -f "$tmp/ghostd" ghostd; then cp "$previous/ghostctl" ghostctl; exit 1; fi
echo "Installed $tag. No service restarted. Finish live shells before restarting ghostd."
