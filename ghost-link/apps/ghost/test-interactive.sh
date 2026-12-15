#!/usr/bin/env bash
# Interactive end-to-end test for the Ghost Link desktop CLI on macOS.
#
# Verifies:
#   1. Interactive pairing (`ghostctl pair --text` <-> `ghost pair devbox`)
#      with full Host ID and Client/Device ID comparison before approval.
#   2. PTY resize to 37 rows x 108 columns verified via `stty size`.
#   3. Refusal of a concurrent attach to the same shell.
#   4. Command execution and variable storage in the original shell.
#   5. Automatic reconnect after suspending and resuming the disposable daemon,
#      proving the stored variable survived with fresh output distinct from the
#      initial command and echo, followed by a zero-status clean shell exit.
#
# Prerequisites:
#   - macOS (Darwin; uses `stty -f` to resize the Expect PTY)
#   - bash, expect, stty, mktemp, kill
#   - An explicit directory containing executable `ghost`, `ghostctl`, and `ghostd`
#
# Example invocation (run from ghost-link/):
#   bash apps/ghost/test-interactive.sh /path/to/ghost-bin-dir
#
# Isolation & safety:
#   - Uses only disposable 0700 client and daemon homes under a temp directory.
#   - Signals only processes started by this test; resumes the disposable daemon
#     before cleanup if suspended.
#   - Keeps invitation tokens and terminal contents out of logs and argv.

set -euo pipefail

usage() {
    cat >&2 <<'EOF'
Usage: bash apps/ghost/test-interactive.sh BIN

BIN must be an explicit directory containing executable ghost, ghostctl, and ghostd.
Prerequisites: macOS (Darwin), bash, expect, stty, mktemp, kill.
Example (from ghost-link/):
  bash apps/ghost/test-interactive.sh /path/to/bin
EOF
}

if [[ $# -ne 1 || -z "${1:-}" ]]; then
    usage
    exit 2
fi

if [[ "$(uname -s)" != "Darwin" ]]; then
    echo "FAIL: apps/ghost/test-interactive.sh requires macOS (Darwin)" >&2
    exit 1
fi

for tool in expect stty mktemp kill; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "FAIL: Missing required tool: $tool" >&2
        exit 1
    fi
done

bin_arg=$1
if [[ ! -d "$bin_arg" ]]; then
    echo "FAIL: Binary directory does not exist: $bin_arg" >&2
    exit 1
fi

bin=$(cd "$bin_arg" && pwd)
for exe in ghost ghostctl ghostd; do
    if [[ ! -x "$bin/$exe" ]]; then
        echo "FAIL: Missing executable '$exe' in $bin" >&2
        exit 1
    fi
done

umask 077
tmp=$(mktemp -d "${TMPDIR:-/tmp}/ghost-interactive.XXXXXX")
server_home="$tmp/server"
client_home="$tmp/client"
mkdir -p "$server_home" "$client_home"

daemon_pid=""
expect_pid=""
cleaned=0

stop_pid() {
    local pid=$1
    local sig=$2
    local i
    if [[ -z "$pid" ]]; then
        return 0
    fi
    # Resume first in case the process was suspended with SIGSTOP.
    kill -CONT "$pid" 2>/dev/null || true
    if ! kill -0 "$pid" 2>/dev/null; then
        wait "$pid" 2>/dev/null || true
        return 0
    fi
    kill "-$sig" "$pid" 2>/dev/null || true
    for ((i = 0; i < 50; i++)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            wait "$pid" 2>/dev/null || true
            return 0
        fi
        sleep 0.1
    done
    kill -TERM "$pid" 2>/dev/null || true
    for ((i = 0; i < 20; i++)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            wait "$pid" 2>/dev/null || true
            return 0
        fi
        sleep 0.1
    done
    kill -KILL "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
}

cleanup() {
    set +e
    if [[ "$cleaned" -eq 1 ]]; then
        return 0
    fi
    cleaned=1
    stop_pid "$expect_pid" TERM
    stop_pid "$daemon_pid" INT
    if [[ -n "${tmp:-}" && -d "$tmp" ]]; then
        rm -rf "$tmp"
    fi
}

trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

unset ENV
export SHELL=/bin/sh
export TERM="${TERM:-xterm-256color}"
if [[ "$TERM" == "dumb" ]]; then
    export TERM=xterm-256color
fi

GHOST_LINK_HOME="$server_home" "$bin/ghostd" </dev/null >/dev/null 2>&1 &
daemon_pid=$!

ready=0
for ((i = 0; i < 100; i++)); do
    if [[ -S "$server_home/control.sock" ]]; then
        ready=1
        break
    fi
    if ! kill -0 "$daemon_pid" 2>/dev/null; then
        echo "FAIL: Disposable ghostd exited before becoming ready" >&2
        exit 1
    fi
    sleep 0.1
done

if [[ "$ready" -ne 1 ]]; then
    echo "FAIL: Timed out waiting for disposable ghostd to become ready" >&2
    exit 1
fi

export GHOST_TEST_BIN="$bin"
export GHOST_TEST_SERVER_HOME="$server_home"
export GHOST_TEST_CLIENT_HOME="$client_home"
export GHOST_TEST_DAEMON_PID="$daemon_pid"

expect <<'TCL' &
log_user 0
match_max 65536

set server_sid ""
set client_sid ""
set shell_sid ""
set dup_sid ""
set daemon_suspended 0

proc cleanup_spawn {varName} {
    upvar #0 $varName sid
    if {$sid eq ""} {
        return
    }
    set pid ""
    catch { set pid [exp_pid -i $sid] }
    catch { close -i $sid }
    if {$pid ne ""} {
        catch { exec kill -TERM $pid }
        for {set i 0} {$i < 20} {incr i} {
            if {[catch { exec kill -0 $pid }]} {
                break
            }
            after 100
        }
        if {![catch { exec kill -0 $pid }]} {
            catch { exec kill -KILL $pid }
        }
    }
    catch { wait -nowait -i $sid }
    set sid ""
}

proc cleanup_all {} {
    global daemon_suspended env
    if {$daemon_suspended} {
        catch { exec kill -CONT $env(GHOST_TEST_DAEMON_PID) }
        set daemon_suspended 0
    }
    cleanup_spawn dup_sid
    cleanup_spawn shell_sid
    cleanup_spawn client_sid
    cleanup_spawn server_sid
}

proc fail {msg} {
    puts stderr "FAIL: $msg"
    cleanup_all
    exit 1
}

trap { puts stderr "FAIL: Interrupted"; cleanup_all; exit 130 } SIGINT
trap { puts stderr "FAIL: Terminated"; cleanup_all; exit 143 } SIGTERM

proc see {sid pattern label {secs 35}} {
    set timeout $secs
    expect {
        -i $sid -re $pattern { return }
        -i $sid eof { fail "Unexpected EOF while awaiting $label" }
        -i $sid timeout { fail "Timed out after ${secs}s while awaiting $label" }
    }
}

proc see_capture {sid pattern label {secs 35}} {
    set timeout $secs
    expect {
        -i $sid -re $pattern { return $expect_out(1,string) }
        -i $sid eof { fail "Unexpected EOF while awaiting $label" }
        -i $sid timeout { fail "Timed out after ${secs}s while awaiting $label" }
    }
}

proc expect_exit {varName expected_zero label {secs 20}} {
    upvar #0 $varName sid
    set timeout $secs
    expect {
        -i $sid eof {}
        -i $sid timeout { fail "Timed out after ${secs}s while awaiting exit of $label" }
    }
    set status [wait -i $sid]
    set sid ""
    if {[llength $status] != 4 || [lindex $status 2] != 0} {
        fail "$label terminated abnormally"
    }
    set code [lindex $status 3]
    if {$expected_zero && $code != 0} {
        fail "$label exited with status $code (expected 0)"
    }
    if {!$expected_zero && $code == 0} {
        fail "$label exited with status 0 (expected nonzero)"
    }
}

# 1. Interactive pairing with full Host ID and Client/Device ID comparison.
set env(GHOST_LINK_HOME) $env(GHOST_TEST_SERVER_HOME)
spawn -noecho $env(GHOST_TEST_BIN)/ghostctl pair --text
set server_sid $spawn_id

set host_on_server [see_capture $server_sid {Host ID: ([^\r\n]+)\r*\n} "host ID from ghostctl" 35]
if {![regexp {^[A-Za-z0-9]{32,128}$} $host_on_server]} {
    fail "Unexpected host ID format from ghostctl"
}

set invite [see_capture $server_sid {(ghost1\.[^\r\n ]+)\r*\n} "invitation from ghostctl" 35]

set env(GHOST_LINK_HOME) $env(GHOST_TEST_CLIENT_HOME)
spawn -noecho $env(GHOST_TEST_BIN)/ghost pair devbox
set client_sid $spawn_id

see $client_sid {Paste invitation \(hidden\), then press Enter: } "hidden invitation prompt" 20
# Allow ghost to finish enabling raw mode before pasting the hidden invitation.
after 200
send -i $client_sid -- "$invite\r"
unset invite

set host_on_client [see_capture $client_sid {Host ID: ([^\r\n]+)\r*\n} "host ID from ghost" 35]
if {![regexp {^[A-Za-z0-9]{32,128}$} $host_on_client]} {
    fail "Unexpected host ID format from ghost"
}
if {$host_on_client ne $host_on_server} {
    fail "Host ID mismatch between ghostctl and ghost"
}

set client_id [see_capture $client_sid {Client ID: ([^\r\n]+)\r*\n} "client ID from ghost" 35]
if {![regexp {^[A-Za-z0-9]{32,128}$} $client_id]} {
    fail "Unexpected client ID format from ghost"
}

set device_id [see_capture $server_sid {Device ID: ([^\r\n]+)\r*\n} "device ID from ghostctl" 35]
if {![regexp {^[A-Za-z0-9]{32,128}$} $device_id]} {
    fail "Unexpected device ID format from ghostctl"
}
if {$device_id ne $client_id} {
    fail "Client/Device ID mismatch between ghost and ghostctl"
}

see $server_sid {Type yes within 90 seconds} "approval prompt from ghostctl" 20
send -i $server_sid -- "yes\r"
see $server_sid {Approved\r*\n} "approval confirmation from ghostctl" 35
expect_exit server_sid 1 "ghostctl pair" 20

see $client_sid {Paired\. Run ghost devbox\r*\n} "pairing confirmation from ghost" 35
expect_exit client_sid 1 "ghost pair" 20
puts "PASS: Interactive pairing matched both complete IDs"

# 2. Interactive shell, PTY resize to 37x108, concurrent attach refusal, and command execution.
spawn -noecho $env(GHOST_TEST_BIN)/ghost devbox
set shell_sid $spawn_id
set shell_tty $spawn_out(slave,name)

see $shell_sid {[$#] } "initial shell prompt" 35

exec stty -f $shell_tty rows 37 cols 108
set resized 0
for {set attempt 1} {$attempt <= 5} {incr attempt} {
    after 400
    send -i $shell_sid -- "stty size\r"
    set dims [see_capture $shell_sid {(?:\r|\n)([0-9]+ [0-9]+)\r*\n} "stty size output" 20]
    see $shell_sid {[$#] } "shell prompt after stty size" 20
    if {$dims eq "37 108"} {
        set resized 1
        break
    }
}
if {!$resized} {
    fail "Remote PTY size did not reach 37 108"
}
puts "PASS: PTY resize to 37x108 verified"

spawn -noecho $env(GHOST_TEST_BIN)/ghost devbox
set dup_sid $spawn_id
see $dup_sid {This session is already open on this machine} "concurrent attach refusal" 25
expect_exit dup_sid 0 "concurrent ghost attach" 20
puts "PASS: Concurrent attach to same shell refused"

send -i $shell_sid -- {answer=9442; printf 'before-%s\n' "$answer"}
send -i $shell_sid -- "\r"
see $shell_sid {(?:\r|\n)before-9442\r*\n} "initial shell command output" 20
see $shell_sid {[$#] } "shell prompt after storing variable" 20
puts "PASS: Original shell executed command and stored variable"

# 3. Suspend disposable daemon, verify automatic reconnect, resume, prove variable survived, exit cleanly.
set daemon_suspended 1
exec kill -STOP $env(GHOST_TEST_DAEMON_PID)

see $shell_sid {Disconnected\. Reattaching devbox/main} "automatic reconnect message" 55
puts "PASS: Automatic reconnect message observed while daemon suspended"

exec kill -CONT $env(GHOST_TEST_DAEMON_PID)
set daemon_suspended 0

see $shell_sid {before-9442} "reattach snapshot" 45
see $shell_sid {[$#]} "prompt in reattach snapshot" 20

send -i $shell_sid -- {printf 'after-%d\n' "$((answer + 7))"}
send -i $shell_sid -- "\r"
see $shell_sid {(?:\r|\n)after-9449\r*\n} "fresh post-reconnect variable output" 20
see $shell_sid {[$#] } "shell prompt after post-reconnect command" 20
puts "PASS: Stored variable survived automatic reconnect"

send -i $shell_sid -- "exit\r"
expect_exit shell_sid 1 "ghost shell" 20
puts "PASS: Clean shell exit with status 0"
TCL
expect_pid=$!

status=0
wait "$expect_pid" || status=$?
expect_pid=""
exit "$status"
