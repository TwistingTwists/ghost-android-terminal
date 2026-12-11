#!/usr/bin/env python3
"""A stand-in for the far end of an SSH connection: a pty, a program on it, and a listener
that any number of transports can attach to.

This is the piece that makes "the remote session survives the drop" true, because that is
what sshd + tmux/herdr does in the real setup. Each TCP connection is one transport
(one `ssh` client). The program keeps running on the pty whether or not anyone is attached,
and while nobody is attached its output is drained and thrown away exactly as a real sshd
does with a pty nobody has claimed.

    python3 transport.py --port 4757 --program ./counter_question.sh --frames 40 --delay 120 \
        --log runs/01/transport.jsonl --pidfile runs/01/remote.pid

Every event is one JSON object per line in the log, with both wall-clock and monotonic
timestamps so gaps between the program's writes can be measured later:

    {"event":"tx","bytes":812,"t":1765...,"mono":123.456,"escaped":"\\u001b[Hcounter 1/40..."}
    {"event":"attach","peer":["127.0.0.1",52111],...}
    {"event":"detach",...}
    {"event":"discarded","bytes":812,"t":...}      # output produced while nobody attached
    {"event":"rx","bytes":3,"escaped":"7\\r"}      # what the transport actually delivered

The log is the record of what the *remote* received, so "the answer arrived once" and "the
app never resends" are facts read off this file rather than assertions.
"""
import argparse
import json
import os
import pty
import select
import signal
import socket
import struct
import subprocess
import sys
import termios
import time

START = time.monotonic()


def escaped(data: bytes) -> str:
    return data.decode("utf-8", "backslashreplace").replace("\x1b", "\\e")


class Log:
    def __init__(self, path):
        self.file = open(path, "a", buffering=1)

    def __call__(self, event, **fields):
        record = {"event": event, "t": round(time.time(), 6),
                  "mono": round(time.monotonic() - START, 6), **fields}
        self.file.write(json.dumps(record) + "\n")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=4757)
    parser.add_argument("--program", default=os.path.join(os.path.dirname(__file__), "counter_question.sh"))
    parser.add_argument("--frames", default="40")
    parser.add_argument("--delay", default="120")
    parser.add_argument("--log", required=True)
    parser.add_argument("--pidfile")
    parser.add_argument("--columns", type=int, default=80)
    parser.add_argument("--rows", type=int, default=24)
    parser.add_argument("--max-connections", type=int, default=8)
    parser.add_argument("--poke-on-attach", choices=("none", "newline"), default="none",
                        help="on attach, write one newline into the remote pty so a program that "
                             "watches for a client repaints, the way a full-screen program "
                             "redraws on the window-size change of a reattach")
    parser.add_argument("--program-arg", action="append", default=[])
    arguments = parser.parse_args()

    log = Log(arguments.log)
    master, slave = pty.openpty()
    # A pty size the phone's grid will disagree with, on purpose: the real transport's
    # window size is whatever ssh negotiated, not what the Android viewport is today.
    termios.tcsetwinsize(slave, (arguments.rows, arguments.columns))
    program = [arguments.program, "--frames", arguments.frames, "--delay", arguments.delay]
    program += arguments.program_arg
    child = None

    def start_remote():
        """First transport in starts the program, like sshd starting a login session.

        Nothing is written before a transport is attached, so the phone's parser sees the
        program's first byte — an alternate-screen switch, say — instead of joining mid-stream.
        """
        nonlocal child
        if child is not None:
            return
        child = subprocess.Popen(program, stdin=slave, stdout=slave, stderr=slave,
                                 start_new_session=True, close_fds=True)
        if arguments.pidfile:
            with open(arguments.pidfile, "w") as pidfile:
                pidfile.write(str(child.pid))
        log("remote-started", pid=child.pid, program=program,
            columns=arguments.columns, rows=arguments.rows)

    def poke():
        """Tell the program a transport is attached, the way a reattach tells a real one."""
        if arguments.poke_on_attach != "newline" or child is None:
            return
        try:
            os.write(master, b"\r")
            log("poke", bytes=1, escaped="\\r", reason="attach")
        except OSError as failure:
            log("poke-failed", error=str(failure))

    listener = socket.create_server(("127.0.0.1", arguments.port))
    log("listening", port=arguments.port)

    connection = None
    connections = 0
    exiting = False

    def describe(peer):
        return {"peer": list(peer), "connection": connections}

    while not exiting:
        watch = [listener, master]
        if connection is not None:
            watch.append(connection)
        try:
            ready, _, _ = select.select(watch, [], [], 1.0)
        except InterruptedError:
            continue

        for item in ready:
            if item is listener:
                connection, peer = listener.accept()
                connections += 1
                connection.setblocking(False)
                log("attach", **describe(peer))
                start_remote()
                poke()
                continue

            if item is master:
                try:
                    data = os.read(master, 65536)
                except OSError:
                    data = b""
                if not data:
                    # The program on the pty has exited: the pty is gone for good.
                    log("pty-eof", attached=connection is not None)
                    exiting = True
                    break
                if connection is None:
                    # Nobody attached: drain and discard, like sshd holding an orphaned pty.
                    log("discarded", bytes=len(data), escaped=escaped(data[:400]))
                else:
                    log("tx", bytes=len(data), escaped=escaped(data))
                    try:
                        connection.sendall(data)
                    except OSError as failure:
                        log("tx-failed", error=str(failure))
                        connection.close()
                        connection = None
                        log("detach", reason="broken-pipe")
                continue

            # The transport side: whatever the phone sent, into the remote pty.
            try:
                data = item.recv(65536)
            except OSError:
                data = b""
            if not data:
                log("detach", reason="eof")
                item.close()
                connection = None
                continue
            log("rx", bytes=len(data), escaped=escaped(data))
            try:
                os.write(master, data)
            except OSError as failure:
                log("rx-failed", error=str(failure))

        if child is not None and child.poll() is not None and not exiting:
            deadline = time.monotonic() + 0.5
            while time.monotonic() < deadline:
                try:
                    data = os.read(master, 65536)
                except OSError:
                    break
                if not data:
                    break
                if connection is not None:
                    log("tx", bytes=len(data), escaped=escaped(data))
                    try:
                        connection.sendall(data)
                    except OSError:
                        break
            log("remote-exited", code=child.returncode)
            exiting = True

        if connections >= arguments.max_connections and connection is None:
            exiting = True

    log("done")
    listener.close()
    if connection is not None:
        connection.close()
    if child is not None and child.poll() is None:
        try:
            os.killpg(child.pid, signal.SIGKILL)
        except OSError:
            pass
    os.close(master)
    return 0


if __name__ == "__main__":
    sys.exit(main())
