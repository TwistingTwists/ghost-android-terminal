#!/usr/bin/env python3
"""Drive Ghost Terminal's loopback control API (127.0.0.1:4739) to watch the grid.

Enable Control in the app (Terminal -> rail -> Control -> Enable control -> Show),
then:

    adb -s emulator-5556 forward tcp:4739 tcp:4739
    python3 tools/diag/control_probe.py <token>

It opens a scratch session, pastes the escape sequences from the bug report and
prints the grid, then has the shell *print* SGR sequences (single write, split
write, and while the grid is being resized) and prints the grid again.
"""
import json
import socket
import sys
import time

PORT = 4739


class Control:
    def __init__(self, token: str, port: int = PORT):
        self.token = token
        self.port = port

    def call(self, method: str, **arguments):
        request = {"token": self.token, "method": method, **arguments}
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as client:
            client.sendall((json.dumps(request) + "\n").encode())
            data = b""
            while not data.endswith(b"\n"):
                chunk = client.recv(65536)
                if not chunk:
                    break
                data += chunk
        reply = json.loads(data.decode())
        if not reply.get("ok"):
            raise RuntimeError(f"{method}: {reply.get('error')}")
        return reply["result"]

    def screen(self, session: str) -> str:
        return self.call("session.screen", id=session)["text"]


def show(label: str, text: str) -> None:
    print(f"\n--- {label} ---")
    for line in text.split("\n"):
        if line.strip():
            print(repr(line))


def main(token: str) -> None:
    control = Control(token)
    session = control.call("session.open", environment="android", title="diag",
                           columns=90, rows=24)["id"]
    print("session", session)

    # 1. What paste() does: the ESC introducer is dropped, the parameters are not.
    control.call("session.send", id=session, text="clear\r")
    time.sleep(0.7)
    payload = "\x1b[65;33;33M\x1b[33;33m\x1b[0;47;48m\x1b[;1:1C"
    control.call("session.paste", id=session, text=payload)
    time.sleep(0.7)
    show("grid after pasting the reported sequences (before Enter)", control.screen(session))

    # 2. Output side: the parser must swallow SGR even when the bytes arrive split.
    control.call("session.send", id=session, text="clear\r")
    time.sleep(0.7)
    control.call("session.send", id=session,
                 text="printf '\\033[33;33mHELLO\\033[0m\\n'\r")
    time.sleep(1.0)
    show("shell prints SGR-wrapped text in one write()", control.screen(session))

    control.call("session.send", id=session, text="clear\r")
    time.sleep(0.7)
    control.call("session.send", id=session,
                 text="printf '\\033[33;'; sleep 0.3; printf '33mSPLIT\\033[0m\\n'\r")
    time.sleep(1.5)
    show("same SGR split across two write() calls", control.screen(session))

    control.call("session.send", id=session, text="clear\r")
    time.sleep(0.7)
    control.call("session.send", id=session,
                 text="i=0; while [ $i -lt 40 ]; do printf '\\033[33;33mROW%s\\033[0m\\n' $i; i=$((i+1)); done\r")
    for columns, rows in [(60, 20), (90, 24), (40, 12), (90, 24), (50, 18), (90, 24)]:
        control.call("session.resize", id=session, columns=columns, rows=rows)
        time.sleep(0.05)
    time.sleep(2.0)
    show("SGR output while the grid is resized underneath it", control.screen(session))

    control.call("session.close", id=session)


if __name__ == "__main__":
    main(sys.argv[1])
