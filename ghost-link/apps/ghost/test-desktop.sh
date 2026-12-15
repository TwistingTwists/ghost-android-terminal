#!/usr/bin/env bash
# Real CLI, daemon and disposable identities. Never touch a user's running service.
set -euo pipefail
bin=${1:?Pass the directory containing ghost, ghostd and ghostctl}
host=${2:-$bin}
tmp=$(mktemp -d)
export GHOST_LINK_HOME="$tmp/client"
export SHELL=/bin/sh
umask 077
GHOST_LINK_HOME="$tmp/host" "$host/ghostd" >"$tmp/log" 2>&1 &
pid=$!
cleanup() { kill -INT "$pid" 2>/dev/null || true; wait "$pid" || true; rm -rf "$tmp"; }
trap cleanup EXIT
ctl() { GHOST_LINK_HOME="$tmp/host" "$host/ghostctl" "$@"; }
for _ in {1..100}; do
    if ctl list &>/dev/null; then break; fi
    kill -0 "$pid"
    sleep .1
done
ctl invite --text >"$tmp/invite"
"$bin/ghost" pair testhost <"$tmp/invite" >"$tmp/client-log" 2>&1 &
client=$!
for _ in {1..150}; do
    peer=$(ctl list | awk '$1=="pending"{print $2}')
    if [[ -n "$peer" ]]; then break; fi
    if ! kill -0 "$client" 2>/dev/null; then cat "$tmp/client-log"; exit 1; fi
    sleep .1
done
[[ -n "$peer" ]] && grep -Fq "$peer" "$tmp/client-log" || { cat "$tmp/client-log"; exit 1; }
ctl approve "$peer"
wait "$client"
[[ $("$bin/ghost" ls) == testhost ]]
[[ -z $("$bin/ghost" sessions testhost) ]]
if "$bin/ghost" pair testhost <"$tmp/invite" 2>/dev/null; then exit 1; fi
if "$bin/ghost" pair ../alias <"$tmp/invite" 2>/dev/null; then exit 1; fi
export GT22_BIN="$bin"
expect <<'TCL'
log_user 0
set timeout 20
proc see {pattern} {expect {
    -re $pattern {return}
    eof {puts stderr "Unexpected EOF"; exit 1}
    timeout {puts stderr "Timed out"; exit 1}
}}
spawn -noecho $env(GT22_BIN)/ghost testhost --session work
see {[$#] }
send -- "answer=7319; echo ready-\$answer\r"
see "ready-7319"
send -- "\035"
expect {
    eof {wait}
    timeout {exit 1}
}
spawn -noecho $env(GT22_BIN)/ghost testhost --session work
see {[$#] }
send -- "echo preserved-\$answer\r"
see "preserved-7319"
send -- "\035"
expect {
    eof {wait}
    timeout {exit 1}
}
TCL
[[ $("$bin/ghost" sessions testhost) == work ]]
ctl revoke "$peer"
if "$bin/ghost" sessions testhost; then exit 1; fi
"$bin/ghost" forget testhost
[[ -z $("$bin/ghost" ls) ]]
echo "Desktop pairing, shell state, detach, resume, revoke and forget passed"
