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
echo_pid=
fwd_pid=
cleanup() {
    kill -INT "$pid" 2>/dev/null || true
    [[ -n "$fwd_pid" ]] && kill -INT "$fwd_pid" 2>/dev/null || true
    [[ -n "$echo_pid" ]] && kill "$echo_pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    [[ -n "$fwd_pid" ]] && wait "$fwd_pid" 2>/dev/null || true
    [[ -n "$echo_pid" ]] && wait "$echo_pid" 2>/dev/null || true
    rm -rf "$tmp"
}
trap cleanup EXIT
ctl() { GHOST_LINK_HOME="$tmp/host" "$host/ghostctl" "$@"; }
for _ in {1..100}; do
    if ctl list &>/dev/null; then break; fi
    kill -0 "$pid"
    sleep .1
done
ctl invite --text >"$tmp/invite"
IFS=. read -r _ invite_ticket invite_token <"$tmp/invite"
assert_no_secrets() {
    local text="$1"
    if grep -Fq -e "$tmp" <<<"$text" \
        || grep -Fq "ghost1." <<<"$text" \
        || grep -Fq -e "$invite_ticket" <<<"$text" \
        || grep -Fq -e "$invite_token" <<<"$text"; then
        echo "Secret or path leaked in output: $text" >&2
        exit 1
    fi
}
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
doctor_text=$("$bin/ghost" doctor)
grep -Fq "testhost" <<<"$doctor_text"
grep -Fq "direct" <<<"$doctor_text"
assert_no_secrets "$doctor_text"
doctor_json=$("$bin/ghost" doctor --json)
grep -Fq '"testhost"' <<<"$doctor_json"
grep -Fq '"direct"' <<<"$doctor_json"
grep -Fq '"ok": true' <<<"$doctor_json"
assert_no_secrets "$doctor_json"
python3 - "$tmp/echo-port" <<'PY' &
import socket, sys, threading

port_file = sys.argv[1]
srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
srv.bind(("127.0.0.1", 0))
srv.listen(32)
with open(port_file, "w") as f:
    f.write(f"{srv.getsockname()[1]}\n")
    f.flush()

def handle(conn):
    try:
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.sendall(b"HELLO-GT25\n")
        while True:
            data = conn.recv(4096)
            if not data:
                break
            conn.sendall(data)
    finally:
        conn.close()

while True:
    conn, _ = srv.accept()
    threading.Thread(target=handle, args=(conn,), daemon=True).start()
PY
echo_pid=$!
for _ in {1..100}; do
    if [[ -s "$tmp/echo-port" ]]; then break; fi
    kill -0 "$echo_pid"
    sleep .05
done
echo_port=$(<"$tmp/echo-port")
[[ -n "$echo_port" ]]
if unapproved_fwd=$("$bin/ghost" forward testhost "$echo_port" --local 0 2>&1); then
    echo "Expected ghost forward to fail before host approval" >&2
    exit 1
fi
assert_no_secrets "$unapproved_fwd"
ctl forward "$echo_port" "$peer"
"$bin/ghost" forward testhost "$echo_port" --local 0 >"$tmp/fwd-log" 2>&1 &
fwd_pid=$!
local_fwd_port=
for _ in {1..150}; do
    if line=$(grep -Em1 "^Forwarding 127\.0\.0\.1:[0-9]+ -> testhost:127\.0\.0\.1:${echo_port} " "$tmp/fwd-log" 2>/dev/null); then
        local_fwd_port=${line#Forwarding 127.0.0.1:}
        local_fwd_port=${local_fwd_port%% ->*}
        break
    fi
    if ! kill -0 "$fwd_pid" 2>/dev/null; then cat "$tmp/fwd-log"; exit 1; fi
    sleep .1
done
[[ -n "$local_fwd_port" ]] || { cat "$tmp/fwd-log"; exit 1; }
assert_no_secrets "$(<"$tmp/fwd-log")"
python3 - "$local_fwd_port" <<'PY'
import socket, sys

port = int(sys.argv[1])
for i in range(2):
    with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        banner = b""
        while not banner.endswith(b"\n"):
            chunk = s.recv(64)
            assert chunk, "EOF waiting for banner"
            banner += chunk
        assert banner == b"HELLO-GT25\n", f"bad banner: {banner!r}"
        payload = bytes([i, 0, 255, 66]) + b"-gt25-echo\n"
        s.sendall(payload)
        s.shutdown(socket.SHUT_WR)
        got = b""
        while len(got) < len(payload):
            chunk = s.recv(64)
            assert chunk, f"EOF waiting for echo: got {got!r}"
            got += chunk
        assert got == payload, f"echo mismatch: {got!r} != {payload!r}"
PY
ctl stop-forward "$echo_port"
wait "$fwd_pid"
fwd_pid=
if python3 -c "import socket, sys; socket.create_connection(('127.0.0.1', int(sys.argv[1])), timeout=1)" "$local_fwd_port" 2>/dev/null; then
    echo "Expected forwarded port $local_fwd_port to stop listening after stop-forward" >&2
    exit 1
fi
if outside_tunnel=$("$bin/ghost" tunnel "$echo_port" 2>&1); then
    echo "Expected ghost tunnel to fail outside a remote shell" >&2
    exit 1
fi
assert_no_secrets "$outside_tunnel"
work_session=$(ctl list | awk '$1=="session" && $2 ~ /-work$/{print $2; exit}')
work_gen=$(ctl list | awk -v id="$work_session" '$1=="session" && $2==id{for(i=1;i<=NF;i++) if($i~/^generation=/) print substr($i,12)}')
[[ -n "$work_session" && -n "$work_gen" ]]
export GT26_SESSION="$work_session"
export GT26_HOST_BIN="$(cd "$host" && pwd)"
export GT26_ECHO_PORT="$echo_port"
export GT26_TUN_LOG="$tmp/tunnel-log"
export GT26_TUN_PID="$tmp/tunnel.pid"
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
send -- "echo env:\$GHOST_LINK_SESSION:\$(test -n \"\$GHOST_LINK_GENERATION\" && echo set)\r"
see "env:$env(GT26_SESSION):set"
see {[$#] }
send -- "sh -c 'echo \$\$ >\"$env(GT26_TUN_PID)\"; exec \"$env(GT26_HOST_BIN)/ghost\" tunnel $env(GT26_ECHO_PORT) >\"$env(GT26_TUN_LOG)\" 2>&1' &\r"
see {[$#] }
send -- "\035"
expect {
    eof {wait}
    timeout {exit 1}
}
TCL
for _ in {1..100}; do
    if [[ -s "$tmp/tunnel.pid" ]] && grep -Fq "Tunneling 127.0.0.1:${echo_port} for session ${work_session}" "$tmp/tunnel-log" 2>/dev/null; then
        break
    fi
    sleep .1
done
grep -Fq "Tunneling 127.0.0.1:${echo_port} for session ${work_session}" "$tmp/tunnel-log"
if grep -Fq -e "$work_gen" "$tmp/tunnel-log"; then
    echo "Session generation leaked in tunnel log" >&2
    exit 1
fi
ctl list | grep -Fq "tunnel ${echo_port} ${peer} session=${work_session}"
doctor_tunnel=$(GHOST_LINK_HOME="$tmp/host" "$host/ghost" doctor)
grep -Fq "previews: 1" <<<"$doctor_tunnel"
assert_no_secrets "$doctor_tunnel"
"$bin/ghost" forward testhost "$echo_port" --local 0 >"$tmp/tun-fwd-log" 2>&1 &
fwd_pid=$!
local_tun_port=
for _ in {1..150}; do
    if line=$(grep -Em1 "^Forwarding 127\.0\.0\.1:[0-9]+ -> testhost:127\.0\.0\.1:${echo_port} " "$tmp/tun-fwd-log" 2>/dev/null); then
        local_tun_port=${line#Forwarding 127.0.0.1:}
        local_tun_port=${local_tun_port%% ->*}
        break
    fi
    if ! kill -0 "$fwd_pid" 2>/dev/null; then cat "$tmp/tun-fwd-log"; exit 1; fi
    sleep .1
done
[[ -n "$local_tun_port" ]] || { cat "$tmp/tun-fwd-log"; exit 1; }
assert_no_secrets "$(<"$tmp/tun-fwd-log")"
python3 - "$local_tun_port" <<'PY'
import socket, sys

port = int(sys.argv[1])
with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    banner = b""
    while not banner.endswith(b"\n"):
        chunk = s.recv(64)
        assert chunk, "EOF waiting for banner"
        banner += chunk
    assert banner == b"HELLO-GT25\n", f"bad banner: {banner!r}"
    payload = b"\x00\xffgt26-tunnel\n"
    s.sendall(payload)
    s.shutdown(socket.SHUT_WR)
    got = b""
    while len(got) < len(payload):
        chunk = s.recv(64)
        assert chunk, f"EOF waiting for echo: got {got!r}"
        got += chunk
    assert got == payload, f"echo mismatch: {got!r} != {payload!r}"
PY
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
send -- "p=\$(cat \"$env(GT26_TUN_PID)\"); kill -INT \"\$p\"; wait \"\$p\"; echo TUN_OK_\$?\r"
see "TUN_OK_0"
send -- "\035"
expect {
    eof {wait}
    timeout {exit 1}
}
TCL
wait "$fwd_pid"
fwd_pid=
if python3 -c "import socket, sys; socket.create_connection(('127.0.0.1', int(sys.argv[1])), timeout=1)" "$local_tun_port" 2>/dev/null; then
    echo "Expected tunneled port $local_tun_port to stop listening after ghost tunnel exited" >&2
    exit 1
fi
if closed_tun_fwd=$("$bin/ghost" forward testhost "$echo_port" --local 0 2>&1); then
    echo "Expected ghost forward to reject after ghost tunnel exited" >&2
    exit 1
fi
assert_no_secrets "$closed_tun_fwd"
kill "$echo_pid" 2>/dev/null || true
wait "$echo_pid" 2>/dev/null || true
echo_pid=
ctl revoke "$peer"
if "$bin/ghost" sessions testhost; then exit 1; fi
if doctor_revoked=$("$bin/ghost" doctor testhost 2>&1); then
    echo "Expected ghost doctor testhost to fail after revoke" >&2
    exit 1
fi
grep -Fq "testhost" <<<"$doctor_revoked"
grep -qiE "unauthorized|not authorized|rejected" <<<"$doctor_revoked"
assert_no_secrets "$doctor_revoked"
"$bin/ghost" forget testhost
[[ -z $("$bin/ghost" ls) ]]
code_out=$(ctl invite --code)
[[ $code_out =~ ^[a-z]{4,6}-[a-z]{4,6}$ ]]
assert_no_secrets "$code_out"
if bad_code_err=$("$bin/ghost" pair badalias <<<"notaword-stillbad" 2>&1); then
    echo "Expected ghost pair to reject malformed two-word code" >&2
    exit 1
fi
if grep -Fq "notaword-stillbad" <<<"$bad_code_err"; then
    echo "Malformed two-word code leaked in error output: $bad_code_err" >&2
    exit 1
fi
if bad_code_space=$("$bin/ghost" pair badalias --code <<<"bogus input" 2>&1); then
    echo "Expected ghost pair --code to reject malformed input" >&2
    exit 1
fi
if grep -Fq "bogus input" <<<"$bad_code_space"; then
    echo "Malformed code leaked in --code error output: $bad_code_space" >&2
    exit 1
fi
echo "Desktop pairing, shell state, detach, resume, revoke and forget passed"
