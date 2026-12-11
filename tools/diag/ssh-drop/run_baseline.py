#!/usr/bin/env python3
"""Baseline run for experiment 007 slice 1: what Ghost Terminal 0.20.5 does when the
transport underneath a session dies.

Nothing here changes the app. It drives the shipped build through its own loopback control
API, cuts the transport underneath it, and records what the grid shows at each of the four
pass-condition moments in the spec.

    adb -s emulator-5556 forward tcp:4739 tcp:4739      # Control enabled in the app UI
    python3 tools/diag/ssh-drop/run_baseline.py --token <token> --run /tmp/gt-baseline

Phases, in order (skip with --only / run a subset with --only a,b):

    m1     a frame is on screen, the network is cut, then a keystroke is typed while down
    state  bring the network back and prove it is back
    m2     reattach a transport, watch the grid for the refreshed frame, measure settle time
    m3     answer the question, then read the remote's log to see what it received
    m4     a second run: cut the instant the answer is typed, then reattach
    q3     feed half a CSI, abandon it, then print ordinary text into the same parser
    rc     the reconnect boundary and the single-update reveal, without and with session.resync

Every control call, grid dump and screenshot lands in the run directory, so the finding can
cite files rather than memory.
"""
import argparse
import base64
import json
import os
import re
import shlex
import socket
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
PORT = 4739
ARG_PORT = 4757


def now():
    return time.strftime("%H:%M:%S") + f".{int(time.time() * 1000) % 1000:03d}"


class Control:
    """The app's control API, one request per connection (see control/ControlServer.kt)."""

    def __init__(self, token, run):
        self.token = token
        self.run = run
        self.file = open(os.path.join(run, "control.jsonl"), "a", buffering=1)

    def call(self, method, **arguments):
        request = {"token": self.token, "method": method, **arguments}
        started = time.monotonic()
        with socket.create_connection(("127.0.0.1", PORT), timeout=10) as client:
            client.sendall((json.dumps(request) + "\n").encode())
            data = b""
            while not data.endswith(b"\n"):
                chunk = client.recv(65536)
                if not chunk:
                    break
                data += chunk
        reply = json.loads(data.decode())
        took = round((time.monotonic() - started) * 1000, 1)
        self.file.write(json.dumps({
            "event": "call", "method": method, "ms": took, "ok": reply.get("ok"),
            "error": reply.get("error"),
            "result": reply.get("result") if method != "session.screen" else "<grid>",
        }) + "\n")
        if not reply.get("ok"):
            raise RuntimeError(f"{method}: {reply.get('error')}")
        return reply["result"]

    def screen(self, session):
        return self.call("session.screen", id=session)["text"]

    def sample(self, session):
        """The grid and the session's frame counter in one call: how many updates so far."""
        reply = self.call("session.screen", id=session)
        return reply["text"], reply["frames"]

    def frames(self, session):
        return self.sample(session)[1]

    def resync(self, session):
        return self.call("session.resync", id=session)

    def send(self, session, text):
        return self.call("session.send", id=session, text=text)

    def key(self, session, name):
        return self.call("session.key", id=session, key=name)


class Sheet:
    """Writes the grid dumps: one file per observation, with the moment in the name."""

    def __init__(self, run, control, session):
        self.run = run
        self.control = control
        self.session = session

    def dump(self, name, note=""):
        text = self.control.screen(self.session)
        path = os.path.join(self.run, f"{name}.txt")
        with open(path, "w") as out:
            out.write(f"# {name}  {now()}  {note}\n")
            out.write("# grid (session.screen), non-blank lines as written:\n")
            out.write(text + "\n")
            out.write("# repr per line:\n")
            for line in text.split("\n"):
                if line.strip():
                    out.write(repr(line) + "\n")
        print(f"  [{now()}] grid -> {os.path.basename(path)}")
        return text

    def shot(self, name, adb):
        path = os.path.join(self.run, f"{name}.png")
        with open(path, "wb") as out:
            subprocess.run(shlex.split(adb) + ["exec-out", "screencap", "-p"],
                           stdout=out, check=True)
        print(f"  [{now()}] shot -> {os.path.basename(path)}")
        return path

    def watch(self, name, seconds, control, session):
        """Poll the grid and record every time its text changes: the reveal timeline."""
        started = time.monotonic()
        path = os.path.join(self.run, f"{name}.timeline.txt")
        last = None
        with open(path, "w") as out:
            while time.monotonic() - started < seconds:
                text = control.screen(session)
                at = round((time.monotonic() - started) * 1000)
                if text != last:
                    out.write(f"{at:6d}ms  changed\n")
                    for line in text.split("\n"):
                        if line.strip():
                            out.write(f"          {line!r}\n")
                    last = text
                time.sleep(0.02)
        print(f"  [{now()}] timeline -> {os.path.basename(path)}")
        return path


def ping(adb):
    """One ping to the host, as the whole output (the rtt line is not the interesting one)."""
    return shell(adb, "ping -c1 -W2 10.0.2.2 2>&1 | tr '\n' ' '")


def reachable(adb):
    return "1 received" in ping(adb)


def shell(adb, command):
    """Run a shell command in the guest (not the app's session) and return stdout."""
    return subprocess.run(shlex.split(adb) + ["shell", command],
                          capture_output=True, text=True).stdout.strip()


def read_log(path):
    if not os.path.exists(path):
        return []
    with open(path) as handle:
        return [json.loads(line) for line in handle if line.strip().startswith("{")]


def transmit(log, pattern):
    """Wait until the remote's own log shows it has written `pattern`."""
    for record in read_log(log):
        if pattern in record.get("escaped", ""):
            return record
    return None


def wait_for_rx(log, text, timeout=5.0):
    """Wait until the remote's log shows it *received* `text` (not merely wrote it)."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for record in read_log(log):
            if record["event"] == "rx" and text in record.get("escaped", ""):
                return record
        time.sleep(0.02)
    return None


def wait_for(log, pattern, timeout=25.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        record = transmit(log, pattern)
        if record is not None:
            return record
        time.sleep(0.05)
    return None


def start_transport(run, name, port, frames, delay, program=None, program_args=(), poke="none"):
    log = os.path.join(run, f"{name}.jsonl")
    pidfile = os.path.join(run, f"{name}.pid")
    command = [sys.executable, os.path.join(HERE, "transport.py"),
               "--port", str(port), "--log", log, "--pidfile", pidfile,
               "--frames", str(frames), "--delay", str(delay), "--poke-on-attach", poke]
    if program:
        command += ["--program", program]
    for argument in program_args:
        command += [f"--program-arg={argument}"]
    process = subprocess.Popen(
        command,
        stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
    for _ in range(120):
        if any(r["event"] == "listening" for r in read_log(log)):
            return process, log
        if process.poll() is not None:
            raise RuntimeError(f"transport exited: see {log}")
        time.sleep(0.05)
    raise RuntimeError("transport did not start")


def state_path(run):
    return os.path.join(run, "state.json")


def load_state(run):
    with open(state_path(run)) as handle:
        return json.load(handle)


def save_state(run, **fields):
    path = state_path(run)
    current = {}
    if os.path.exists(path):
        with open(path) as handle:
            current = json.load(handle)
    current.update(fields)
    with open(path, "w") as handle:
        json.dump(current, handle, indent=2)


def phase_m1(arguments, control, sheet):
    """Moment 1: the connection drops.

    The link goes down for real (wifi off, both interfaces down). A real ssh client dies on
    that, and so does this stand-in; the app is told nothing, so this is the moment where the
    spec's first pass condition is either met or not.
    """
    run, adb = arguments.run, arguments.adb
    state = load_state(run)
    session = state["session"]
    port = ARG_PORT
    print(f"[{now()}] m1: remote on {port} (counter_question.sh, {arguments.frames} frames)")
    # The transport process outlives this phase on purpose: the pty it holds is the remote
    # session that m2 reattaches to after the drop.
    process, log = start_transport(run, "transport", port, arguments.frames, arguments.delay)
    save_state(run, transport_log=log, transport_port=port, frames=arguments.frames)

    print(f"[{now()}] m1: connecting a transport")
    control.send(session, f"nc 10.0.2.2 {port}\r")
    first = wait_for(log, "counter 1/", timeout=20)
    if first is None:
        raise RuntimeError("the transport never printed a frame")
    print(f"[{now()}] m1: first frame at mono {first['mono']}s")
    cut_frame = f"counter {arguments.cut_frame}/{arguments.frames}"
    wait_for(log, cut_frame, timeout=20)
    time.sleep(0.25)
    sheet.dump("m1-before-cut", f"live session, {cut_frame} on screen")
    sheet.shot("m1-before-cut", adb)

    print(f"[{now()}] m1: cutting the network (svc wifi disable, eth0 + wlan0 down)")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} cut: svc wifi disable; ip link set eth0 down; ip link set wlan0 down\n")
    shell(adb, "svc wifi disable; ip link set eth0 down; ip link set wlan0 down")
    time.sleep(2.5)
    print(f"[{now()}] m1: ping after the cut -> {ping(adb).strip()}")
    print(f"[{now()}] m1: transport events -> "
          f"{[r['event'] for r in read_log(log)][-3:]}")
    sheet.dump("m1-link-down", "2.5s after the link went down: what does the app do?")
    sheet.shot("m1-link-down", adb)

    print(f"[{now()}] m1: typing while the link is down")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} session.send 'echo TYPED-WHILE-DOWN\\r' with the link down\n")
    control.send(session, "echo TYPED-WHILE-DOWN\r")
    time.sleep(1.5)
    sheet.dump("m1-typed-while-down", "`echo TYPED-WHILE-DOWN` sent while the link was down")
    sheet.shot("m1-typed-while-down", adb)

    print(f"[{now()}] m1: restoring the link")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} restore: ip link set eth0 up; svc wifi enable\n")
    shell(adb, "ip link set eth0 up; svc wifi enable")
    for _ in range(25):
        if reachable(adb):
            break
        time.sleep(1)
    print(f"[{now()}] m1: link back -> {ping(adb).strip()}")

    print(f"[{now()}] m1: making sure the transport is gone either way")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} pkill -f 'nc 10.0.2.2 {port}'\n")
    shell(adb, f"pkill -f 'nc 10.0.2.2 {port}'")
    time.sleep(1.0)
    sheet.dump("m1-after-restore", "link back, transport gone, nothing reattached")
    sheet.shot("m1-after-restore", adb)


def phase_state(arguments, control, sheet):
    run, adb = arguments.run, arguments.adb
    print(f"[{now()}] state: restoring the network")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} restore: ip link set eth0 up; svc wifi enable\n")
    shell(adb, "ip link set eth0 up; svc wifi enable")
    for attempt in range(25):
        if reachable(adb):
            print(f"[{now()}] state: network back after {attempt}s ({ping(adb).strip()})")
            sheet.dump("state-network-back", "connectivity restored")
            return
        time.sleep(1)
    raise RuntimeError("network did not come back")


def phase_m2(arguments, control, sheet):
    """Moment 2: the connection returns. Is the same run at the question, in one update?"""
    run = arguments.run
    state = load_state(run)
    session, log = state["session"], state["transport_log"]

    print(f"[{now()}] m2: waiting for the remote to reach the question while detached")
    question = wait_for(log, "answer?", timeout=30)
    if question is None:
        raise RuntimeError("the remote never reached the question")
    discarded = [r for r in read_log(log) if r["event"] == "discarded"]
    print(f"[{now()}] m2: remote asked at mono {question['mono']}s; "
          f"{len(discarded)} output chunks produced with nobody attached")
    with open(os.path.join(run, "m2-detached.txt"), "w") as out:
        out.write("# what the remote wrote while the phone was not attached\n")
        for record in discarded:
            out.write(f"mono {record['mono']:>9}s  {record['bytes']:>4}B  "
                      f"{record['escaped']!r}\n")
    sheet.dump("m2-before-reattach", "transport down, remote is at the question")

    print(f"[{now()}] m2: reattaching the transport")
    control.send(session, f"nc 10.0.2.2 {state['transport_port']}\r")
    time.sleep(0.3)
    sheet.dump("m2-after-reattach", "0.3s after reattach")
    sheet.watch("m2-reattach", 3.0, control, session)
    sheet.dump("m2-settled", "3s after reattach")
    sheet.shot("m2-settled", arguments.adb)

    print(f"[{now()}] m2: redraw request by resize jiggle (79 columns, then back to 80)")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} resize jiggle: session.resize 79x24 then 80x24\n")
    control.call("session.resize", id=session, columns=79, rows=24)
    time.sleep(0.15)
    control.call("session.resize", id=session, columns=80, rows=24)
    sheet.watch("m2-jiggle", 3.0, control, session)
    sheet.dump("m2-after-jiggle", "3s after the resize jiggle")
    sheet.shot("m2-after-jiggle", arguments.adb)


def phase_m3(arguments, control, sheet):
    run = arguments.run
    state = load_state(run)
    session, log = state["session"], state["transport_log"]

    print(f"[{now()}] m3: answering")
    control.send(session, "42\r")
    time.sleep(1.5)
    sheet.dump("m3-after-answer", "1.5s after typing 42 + Enter")
    sheet.shot("m3-after-answer", arguments.adb)

    received = [r for r in read_log(log) if r["event"] == "rx"]
    print(f"[{now()}] m3: the remote received {len(received)} chunks:")
    for record in received:
        print(f"    mono {record['mono']:>9}s  {record['bytes']:>3}B  {record['escaped']!r}")
    with open(os.path.join(run, "m3-rx.txt"), "w") as out:
        out.write("# what the remote transport received after reattach\n")
        for record in received:
            out.write(f"mono {record['mono']:>9}s  {record['bytes']:>3}B  {record['escaped']!r}\n")


def phase_m4(arguments, control, sheet):
    """Cut the instant the answer is typed, then reattach: did it arrive, exactly once?"""
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]
    port = 4758
    log_port = port

    print(f"[{now()}] m4: second remote on {log_port}")
    process, log = start_transport(run, "m4-transport", log_port, arguments.m4_frames, 120)
    save_state(run, m4_transport_log=log, m4_transport_port=log_port)

    control.send(session, f"echo --- second run ---\r")
    time.sleep(0.5)
    control.send(session, f"nc 10.0.2.2 {log_port}\r")
    if wait_for(log, "counter 1/", timeout=20) is None:
        raise RuntimeError("the second transport never printed a frame")
    question = wait_for(log, "answer?", timeout=30)
    if question is None:
        raise RuntimeError("the second remote never reached the question")
    time.sleep(0.3)
    sheet.dump("m4-at-question", "second run, transport alive, at the question")

    print(f"[{now()}] m4: typing the answer and cutting in the same instant")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} m4: session.send '9\\r' then pkill -f 'nc 10.0.2.2 {log_port}'\n")
    control.send(session, "9\r")
    shell(adb, f"pkill -f 'nc 10.0.2.2 {log_port}'")
    time.sleep(3.0)
    sheet.dump("m4-after-cut", "3s after the answer was typed and the transport killed")
    sheet.shot("m4-after-cut", adb)

    print(f"[{now()}] m4: reattaching")
    control.send(session, f"nc 10.0.2.2 {log_port}\r")
    time.sleep(0.4)
    sheet.watch("m4-reattach", 4.0, control, session)
    sheet.dump("m4-after-reattach", "4s after reattach")
    sheet.shot("m4-after-reattach", adb)

    received = [r for r in read_log(log) if r["event"] == "rx"]
    print(f"[{now()}] m4: the remote received {len(received)} chunks in total:")
    for record in received:
        print(f"    mono {record['mono']:>9}s  {record['bytes']:>3}B  {record['escaped']!r}")
    with open(os.path.join(run, "m4-rx.txt"), "w") as out:
        out.write("# every chunk the remote transport received, over both connections\n")
        for record in received:
            out.write(f"mono {record['mono']:>9}s  {record['bytes']:>3}B  {record['escaped']!r}\n")
        out.write("\n# output the remote produced while no transport was attached:\n")
        for record in read_log(log):
            if record["event"] == "discarded" and "received" in record.get("escaped", ""):
                out.write(f"mono {record['mono']:>9}s  discarded  {record['escaped']!r}\n")
    process.terminate()


def phase_q3(arguments, control, sheet):
    """Q3: does a half-fed escape sequence corrupt the grid across a break?

    Two ways to abandon a CSI, because the damage depends on which byte arrives next.

    A: Ctrl-C. The tty echoes `^C`; `^` (0x5E) is a valid CSI final byte, so it is swallowed
       and the `C` prints as ordinary text.
    B: the program is killed. The shell prints `Terminated`; `T` is a final byte, so the CSI
       ends there and the rest of the word prints — the first letter of the next output is lost.
    """
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]

    print(f"[{now()}] q3A: half a CSI, then Ctrl-C")
    control.send(session, "echo --- q3A ---\r")
    time.sleep(0.4)
    control.send(session, "printf '\\033[38;5;'; sleep 300\r")
    time.sleep(1.2)
    sheet.dump("q3-mid-csi", "the shell is asleep holding ESC[38;5; — parser is mid-sequence")
    sheet.shot("q3-mid-csi", adb)
    control.send(session, "\u0003")
    time.sleep(1.0)
    sheet.dump("q3-after-ctrl-c", "Ctrl-C inside the pending CSI: `^` ends it, `C` prints")
    sheet.shot("q3-after-ctrl-c", adb)

    print(f"[{now()}] q3B: half a CSI, then the program is killed and a frame arrives")
    control.send(session, "echo --- q3B ---\r")
    time.sleep(0.4)
    control.send(session, "printf '\\033[48;5;'; sleep 300\r")
    time.sleep(1.2)
    sheet.dump("q3b-mid-csi", "parser holds ESC[48;5; with the transport-equivalent asleep")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} q3B: pkill -f 'sleep 300' (the drop)\n")
    shell(adb, "pkill -f 'sleep 300'")
    time.sleep(1.5)
    sheet.dump("q3b-after-kill", "`Terminated` printed into the pending CSI: its first letter")
    sheet.shot("q3b-after-kill", adb)
    print(f"[{now()}] q3B: a reconnect-shaped write (ESC[H + a full screen)")
    lines = "".join(f"q3b reconnect row {row:02d} {'=' * 30}\n" for row in range(1, 23))
    staged = base64.b64encode(("\x1b[H" + lines + "q3b reconnect complete\n").encode()).decode()
    control.send(session, f"echo {staged} | base64 -d > q3breconnect\r")
    time.sleep(0.5)
    control.send(session, "cat q3breconnect\r")
    time.sleep(1.0)
    sheet.dump("q3b-after-frame", "after the first frame of the 'reconnected' stream")
    sheet.shot("q3b-after-frame", adb)


def phase_q3t(arguments, control, sheet):
    """Q3, over a real transport: half a CSI, transport killed, transport reattached."""
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]
    port = 4759
    program = os.path.join(HERE, "partial_csi.sh")
    print(f"[{now()}] q3t: remote on {port} runs partial_csi.sh")
    process, log = start_transport(run, "q3t-transport", port, 0, 0, program=program)
    save_state(run, q3t_transport_log=log, q3t_transport_port=port)

    control.send(session, f"nc 10.0.2.2 {port}\r")
    if wait_for(log, "before the cut", timeout=20) is None:
        raise RuntimeError("the partial-csi program never painted its frame")
    time.sleep(0.5)
    sheet.dump("q3t-mid-csi", "transport alive, remote has written ESC[38;5; and stopped")
    sheet.shot("q3t-mid-csi", adb)

    print(f"[{now()}] q3t: killing the transport mid-sequence")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} q3t: pkill -f 'nc 10.0.2.2 {port}'\n")
    shell(adb, f"pkill -f 'nc 10.0.2.2 {port}'")
    time.sleep(1.5)
    sheet.dump("q3t-after-cut", "the pending CSI meets whatever the local shell writes next")
    sheet.shot("q3t-after-cut", adb)

    print(f"[{now()}] q3t: reattaching so the remote completes the sequence")
    control.send(session, f"nc 10.0.2.2 {port}\r")
    time.sleep(0.5)
    sheet.watch("q3t-reattach", 3.0, control, session)
    sheet.dump("q3t-after-reattach", "after the remote wrote its remaining bytes")
    sheet.shot("q3t-after-reattach", adb)
    process.terminate()


def phase_q2(arguments, control, sheet):
    """Q2: what could the app use as "the redraw has finished"?

    Two measurements, both against the harness:

    * `q2`  — one `printf` of a full screen, polled as fast as the control API answers. How
              long after the write does it appear, and does it appear in one piece?
    * `q2b` — the counter program itself, polled at the same rate. The question there is
              whether a frame the remote writes as one stream ever shows up *partially* on the
              grid, because that is what any "the redraw is finished" test has to survive.

    The bytes are base64 on the way in so nothing is re-quoted by two shells.
    """
    run = arguments.run
    session = load_state(run)["session"]

    for trial in range(1, 4):
        lines = "".join(f"q2 trial {trial} row {row:02d} {'#' * 30}\n" for row in range(1, 23))
        payload = b"\x1b[H" + lines.encode() + f"q2 trial {trial} complete\n".encode()
        # Stage the bytes in a file first so the paint itself is a bare `cat`, not the echo of
        # a 1.5KB command line (which would be all over the grid).
        staged = base64.b64encode(payload).decode()
        control.send(session, f"echo {staged} | base64 -d > q2paint-{trial}\r")
        time.sleep(0.5)
        control.send(session, "printf '\\033[2J\\033[H'\r")
        time.sleep(0.25)
        started = time.monotonic()
        control.send(session, f"cat q2paint-{trial}\r")
        states = []
        while time.monotonic() - started < 0.8:
            text = control.screen(session)
            at = round((time.monotonic() - started) * 1000)
            if not states or states[-1][1] != text:
                states.append((at, text))
        path = os.path.join(run, f"q2-paint-{trial}.txt")
        with open(path, "w") as out:
            out.write(f"# {now()} one write of {len(payload)} bytes into an 80x24 grid\n")
            for at, text in states:
                rows = [line for line in text.split("\n") if line.strip()]
                out.write(f"{at:4d}ms  {len(rows):2d} non-blank rows  last={rows[-1] if rows else ''!r}\n")
        print(f"[{now()}] q2 paint {trial}: {len(states)} grid states, "
              f"first {states[0][0]}ms last {states[-1][0]}ms, {len(payload)}B written")

    print(f"[{now()}] q2b: counter program, polling as fast as the API answers")
    port = 4760
    process, log = start_transport(run, "q2b-transport", port, 40, 120)
    control.send(session, f"nc 10.0.2.2 {port}\r")
    if wait_for(log, "counter 1/", timeout=20) is None:
        raise RuntimeError("the q2b transport never painted a frame")
    states = []
    started = time.monotonic()
    while time.monotonic() - started < 6.0:
        text = control.screen(session)
        at = round((time.monotonic() - started) * 1000)
        if not states or states[-1][1] != text:
            counter = re.search(r"counter (\d+)/40", text)
            footer = re.search(r"frame (\d+) of 40", text)
            states.append((at, text, counter.group(1) if counter else None,
                           footer.group(1) if footer else None))
        time.sleep(0.004)
    path = os.path.join(run, "q2b-partial-paints.txt")
    partial = [state for state in states if state[2] != state[3]]
    with open(path, "w") as out:
        out.write("# counter program, 40 frames, one frame = one stream; grid polled at ~4ms\n")
        out.write("# at(ms)  counter  footer  verdict\n")
        for at, _, counter, footer in states:
            verdict = "complete" if counter == footer else "PARTIAL"
            out.write(f"{at:6d}  {str(counter):>7}  {str(footer):>6}  {verdict}\n")
        out.write(f"\n# {len(states)} distinct grid states, {len(partial)} of them partial\n")
    print(f"[{now()}] q2b: {len(states)} grid states, {len(partial)} partial paints -> "
          f"{os.path.basename(path)}")
    process.terminate()


def phase_m4b(arguments, control, sheet):
    """Moment 4, deterministic version: the answer reaches the remote, the reply lands nowhere.

    The remote is told to wait four seconds after it reads the answer before printing anything.
    Those four seconds are the window where "you answered" and "you can see the answer" come
    apart: the transport is dead, so the remote's reply is produced with nobody attached.
    """
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]
    port = 4761
    print(f"[{now()}] m4b: remote on {port}, answers are echoed after 4s")
    process, log = start_transport(run, "m4b-transport", port, 6, 120,
                                   program_args=("--answer-delay", "4000"))
    control.send(session, f"echo --- m4b ---\r")
    time.sleep(0.4)
    control.send(session, f"nc 10.0.2.2 {port}\r")
    if wait_for(log, "answer?", timeout=25) is None:
        raise RuntimeError("the m4b remote never reached the question")
    time.sleep(0.3)
    sheet.dump("m4b-at-question", "transport alive, remote at the question")

    print(f"[{now()}] m4b: answering, waiting until the remote has it, then cutting")
    control.send(session, "7\r")
    received = wait_for_rx(log, "7")
    if received is None:
        raise RuntimeError("the answer never reached the remote")
    print(f"[{now()}] m4b: remote received {received['escaped']!r} at mono {received['mono']}s; cutting")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} m4b: pkill -f 'nc 10.0.2.2 {port}' after the answer was received\n")
    shell(adb, f"pkill -f 'nc 10.0.2.2 {port}'")
    time.sleep(5.0)
    sheet.dump("m4b-after-cut", "5s later: the remote has answered into a dead transport")
    sheet.shot("m4b-after-cut", adb)

    print(f"[{now()}] m4b: reattaching")
    control.send(session, f"nc 10.0.2.2 {port}\r")
    time.sleep(0.4)
    sheet.watch("m4b-reattach", 3.0, control, session)
    sheet.dump("m4b-after-reattach", "after reattach: does the grid show what the remote received?")
    sheet.shot("m4b-after-reattach", adb)

    with open(os.path.join(run, "m4b-transport.txt"), "w") as out:
        out.write("# what the remote received, and what it wrote with nobody attached\n")
        for record in read_log(log):
            if record["event"] in ("rx", "discarded"):
                out.write(f"{record['event']:<10} mono {record['mono']:>9}s  "
                          f"{record['bytes']:>4}B  {record.get('escaped')!r}\n")
    process.terminate()


def phase_exit(arguments, control, sheet):
    """Open question 3: when the session's own child exits, does the app keep the frame?"""
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]
    print(f"[{now()}] exit: painting a marker, then exiting the shell")
    control.send(session, "echo EXIT-PROBE-MARKER\r")
    time.sleep(0.8)
    sheet.dump("exit-before", "session alive, marker on the grid")
    control.send(session, "exit\r")
    time.sleep(2.0)
    state = {item["id"]: item for item in control.call("session.list")}[session]
    print(f"[{now()}] exit: session.list -> exitCode={state['exitCode']!r}")
    sheet.dump("exit-after", f"2s after `exit` (exitCode={state['exitCode']})")
    sheet.shot("exit-after", adb)
    with open(os.path.join(run, "exit-probe.txt"), "w") as out:
        out.write(f"session.list after the child exited: {json.dumps(state)}\n")
        out.write("session.screen after the child exited:\n")
        out.write(control.screen(session) + "\n")
        try:
            control.send(session, "echo AFTER-EXIT\r")
            out.write("\nsession.send after exit: accepted (no error)\n")
        except RuntimeError as failure:
            out.write(f"\nsession.send after exit: refused -> {failure}\n")
            print(f"[{now()}] exit: send refused -> {failure}")
        out.write("\nsession.screen 1s later:\n")
        time.sleep(1.0)
        out.write(control.call("session.screen", id=session)["text"] + "\n")
    sheet.dump("exit-after-send", "after trying to send into the ended session")
    sheet.shot("exit-after-send", adb)


def survived(text, word):
    """The last line that mentions `word`, whatever survived of it."""
    for line in reversed(text.split("\n")):
        if word in line or word[1:] in line:
            return line.strip()
    return "<missing>"


def phase_rc(arguments, control, sheet):
    """Slices C and D on the wire: the reconnect boundary, and one update for a repaint.

    Two probes, each run twice in the same session — once with no resync (what a reconnect does
    today) and once through `session.resync`:

      csi    the remote paints, then writes half an SGR (`ESC[38;5;`) and stalls. The transport is
             killed with that sequence still open in the parser, so the shell's next output is the
             first stream to meet it: without a resync its first byte is eaten as the CSI's final
             byte, with one the sequence is cancelled first.
      reveal the remote repaints in two writes ~35 ms apart, the way a full-screen program
             redraws. Without a resync the grid publishes both halves, one of them half a screen;
             with one the reveal publishes the finished screen once.

    The repaint is asked for by `transport.py --poke-on-attach newline`: the far end redraws
    because a client attached, which is what a reattach tells a real full-screen program. The
    reattach itself is a shell loop standing in for the supervisor (plan 02, decision 2) — the
    transport dies, the loop runs `nc` again, and nothing is typed, so nothing pollutes the grid.

    The drop is Ctrl-D: `nc` sees end-of-file on stdin and exits, which is the same thing it does
    when the far end goes away, and the pty does not echo it.
    """
    run, adb = arguments.run, arguments.adb
    session = load_state(run)["session"]
    verdicts = []

    # --- C: a half-read CSI across the boundary ---------------------------------------------
    for name, resync in (("before", False), ("after", True)):
        port = 4762 if not resync else 4763
        print(f"\n[{now()}] rc/{name}: transport on {port} running partial_csi.sh")
        process, log = start_transport(run, f"rc-csi-{name}", port, 0, 0,
                                       program=os.path.join(HERE, "partial_csi.sh"),
                                       program_args=("--stall", "30"))
        control.send(session, f"nc 10.0.2.2 {port}\r")
        if wait_for(log, "before the cut", timeout=20) is None:
            raise RuntimeError("partial_csi.sh never painted its frame")
        time.sleep(0.5)
        sheet.dump(f"rc-csi-{name}-pending",
                   "the remote has written ESC[38;5; and stopped: the parser is pending")
        if resync:
            result = control.resync(session)
            print(f"[{now()}] rc/after: session.resync -> {json.dumps(result)}")
            with open(os.path.join(run, "rc-resync.jsonl"), "a") as out:
                out.write(json.dumps({"case": "csi", **result}) + "\n")
            if result["scanned"] != result["written"]:
                raise RuntimeError(f"bytes went missing: {result}")
        print(f"[{now()}] rc/{name}: killing the transport so the shell writes next")
        with open(os.path.join(run, "actions.log"), "a") as out:
            out.write(f"{now()} rc/{name}: pkill -f 'nc 10.0.2.2 {port}' with ESC[38;5; pending"
                      f"{' after session.resync' if resync else ' and no resync'}\n")
        shell(adb, f"pkill -f 'nc 10.0.2.2 {port}'")
        time.sleep(1.5)
        text = sheet.dump(f"rc-csi-{name}-after-cut",
                          "the shell's job message is the first stream to meet the CSI")
        sheet.shot(f"rc-csi-{name}-after-cut", adb)
        line = survived(text, "Terminated")
        print(f"[{now()}] rc/{name}: grid line -> {line!r}")
        verdicts.append((f"csi/{name}", line))
        process.terminate()
        time.sleep(0.5)

    # --- D: a two-write repaint, with and without a reveal -----------------------------------
    port = 4764
    print(f"\n[{now()}] rc: transport on {port} running repaint_probe.sh (two writes, ~35 ms apart)")
    process, log = start_transport(run, "rc-reveal", port, 0, 0,
                                   program=os.path.join(HERE, "repaint_probe.sh"),
                                   program_args=("--split", "20"), poke="newline")
    loop = f"while :; do nc 10.0.2.2 {port}; sleep 0.4; done"
    print(f"[{now()}] rc: supervisor stand-in -> {loop}")
    with open(os.path.join(run, "actions.log"), "a") as out:
        out.write(f"{now()} rc: session.send {loop!r} (stands in for the respawn loop)\n")
    control.send(session, loop + "\r")
    if wait_for(log, "REVEAL 1 COMPLETE", timeout=25) is None:
        raise RuntimeError("the repaint probe never painted")
    time.sleep(0.6)
    sheet.dump("rc-reveal-live", "repaint probe attached, generation 1 on the grid")

    generation = 1
    for name, resync in (("before", False), ("after", True)):
        generation += 1
        before_frames, started = control.frames(session), time.monotonic()
        print(f"\n[{now()}] rc/reveal/{name}: dropping the transport (Ctrl-D to nc), "
              f"{before_frames} frames so far")
        with open(os.path.join(run, "actions.log"), "a") as out:
            out.write(f"{now()} rc/reveal/{name}: Ctrl-D to nc (the drop)"
                      f"{' then session.resync' if resync else ' and no resync'}\n")
        control.send(session, "\u0004")
        resynced = None
        if resync:
            resynced = control.resync(session)
            print(f"[{now()}] rc/reveal/after: session.resync -> {json.dumps(resynced)}")
            with open(os.path.join(run, "rc-resync.jsonl"), "a") as out:
                out.write(json.dumps({"case": "reveal", "generation": generation, **resynced}) + "\n")
            if resynced["scanned"] != resynced["written"]:
                raise RuntimeError(f"bytes went missing: {resynced}")

        complete = f"REVEAL {generation} COMPLETE 2/2"
        half = f"REVEAL {generation} half 1/2"
        # One row per grid the app actually shows: the verdict is what the session.screen text
        # holds, the frames column is the app's own count of published frames.
        states = []
        while time.monotonic() - started < 4.0:
            text, frames = control.sample(session)
            at = round((time.monotonic() - started) * 1000)
            verdict = "complete" if complete in text else "partial" if half in text else "stale"
            if not states or states[-1][2] != verdict:
                states.append((at, frames, verdict))
            if complete in text and at > 1200:
                break
            time.sleep(0.004)
        after_frames = control.frames(session)
        updates = after_frames - before_frames
        partials = [row for row in states if row[2] == "partial"]
        visible = states[-1][0] - partials[0][0] if partials else 0
        summary = (f"{updates} update(s), half-painted grid visible for {visible}ms" if partials
                   else f"{updates} update(s), never a half-painted grid")
        path = os.path.join(run, f"rc-reveal-{name}.timeline.txt")
        with open(path, "w") as out:
            out.write(f"# {now()} repaint generation {generation}, two writes ~35 ms apart\n")
            if resynced:
                out.write(f"# session.resync -> {json.dumps(resynced)}\n")
            out.write("#  at(ms)  frames  grid\n")
            for at, frames, verdict in states:
                out.write(f"{at:8d}  {frames:6d}  {verdict}\n")
            out.write(f"\n# {updates} frame(s) published after the drop, from {before_frames}\n")
            if partials:
                out.write(f"# a half-painted grid was visible for {visible}ms\n")
            else:
                out.write("# no half-painted grid was ever visible\n")
        print(f"[{now()}] rc/reveal/{name}: timeline -> {os.path.basename(path)}")
        sheet.dump(f"rc-reveal-{name}", f"after repaint generation {generation}")
        sheet.shot(f"rc-reveal-{name}", adb)

        print(f"[{now()}] rc/reveal/{name}: {summary}")
        verdicts.append((f"reveal/{name}", summary + (f"  resync={json.dumps(resynced)}" if resynced else "")))
        time.sleep(0.4)

    process.terminate()
    with open(os.path.join(run, "rc-verdicts.txt"), "w") as out:
        out.write(f"# {now()} slices C and D, before and after\n")
        for case, verdict in verdicts:
            out.write(f"{case:<14} {verdict}\n")
    print(f"\n[{now()}] rc: verdicts")
    for case, verdict in verdicts:
        print(f"    {case:<14} {verdict}")


def phase_cleanup(arguments, control, sheet):
    """Leave the phone as it was found: no scratch sessions, no transports, no stray process."""
    run, adb = arguments.run, arguments.adb
    print(f"[{now()}] cleanup: stopping transports")
    subprocess.run(shlex.split(adb) + ["shell", "pkill -f 'nc 10.0.2.2'"], check=False)
    subprocess.run(["pkill", "-f", "tools/diag/ssh-drop/transport.py"], check=False)
    path = state_path(run)
    if os.path.exists(path):
        session = load_state(run)["session"]
        for attempt in range(3):
            try:
                control.call("session.close", id=session)
                print(f"[{now()}] cleanup: closed session {session}")
                break
            except RuntimeError as failure:
                print(f"[{now()}] cleanup: {failure}")
                break
    print(f"[{now()}] cleanup: sessions now -> "
          f"{[s['title'] for s in control.call('session.list')]}")


def ui_nodes(adb):
    """The current screen as (text, bounds) pairs, via uiautomator."""
    subprocess.run(shlex.split(adb) + ["shell", "uiautomator dump /sdcard/ui.xml"],
                   capture_output=True)
    xml = subprocess.run(shlex.split(adb) + ["shell", "cat /sdcard/ui.xml"],
                         capture_output=True, text=True).stdout
    nodes = []
    for match in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        text, *numbers = match.groups()
        nodes.append((text, [int(number) for number in numbers]))
    return nodes


def tap_text(arguments, label, below=0, last=False):
    """Tap a node whose text is exactly `label`; `below` skips the header, `last` takes the newest."""
    matches = [(text, bounds) for text, bounds in ui_nodes(arguments.adb)
               if text == label and bounds[1] > below]
    if last:
        matches = matches[-1:]
    for text, (x1, y1, x2, y2) in matches:
        if True:
            point = f"{(x1 + x2) // 2} {(y1 + y2) // 2}"
            shell(arguments.adb, f"input tap {point}")
            print(f"[{now()}] tapped {label!r} at {point}")
            return True
    return False


def focus_session(arguments, title):
    """Bring a session to the front the way a person does: open the drawer, pick its row.

    The newest session is the last row (the drawer lists live shells in the order they were
    opened), so `last=True`; `below` skips the header, which also carries the session title.
    """
    shell(arguments.adb, "input tap 420 192")
    time.sleep(1.2)
    if not tap_text(arguments, title, below=300, last=True):
        raise RuntimeError(f"no session titled {title!r} in the drawer")
    time.sleep(1.0)
    tap_text(arguments, "✕")
    time.sleep(0.8)
    headers = [text for text, bounds in ui_nodes(arguments.adb)
               if bounds[1] < 300 and text.strip()]
    print(f"[{now()}] header now: {headers[:4]}")


def phase_open(arguments, control, sheet):
    """A fresh session, wide enough for a real program and no transport attached yet."""
    run = arguments.run
    os.makedirs(run, exist_ok=True)
    session = control.call("session.open", environment="android", title="ssh-drop baseline",
                           columns=80, rows=24)["id"]
    print(f"[{now()}] opened session {session}")
    save_state(run, session=session)
    sheet.session = session
    time.sleep(1.0)
    print(f"[{now()}] bringing the session to the front so screenshots show the grid")
    focus_session(arguments, "ssh-drop baseline")
    sheet.dump("00-opened", "fresh Android session, before any transport")
    sheet.shot("00-opened", arguments.adb)


PHASES = {
    "open": phase_open,
    "m1": phase_m1,
    "state": phase_state,
    "m2": phase_m2,
    "m3": phase_m3,
    "m4": phase_m4,
    "q3": phase_q3,
    "q3t": phase_q3t,
    "q2": phase_q2,
    "m4b": phase_m4b,
    "exit": phase_exit,
    "rc": phase_rc,
    "cleanup": phase_cleanup,
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--token", required=True)
    parser.add_argument("--run", required=True)
    parser.add_argument("--adb", default="adb -s emulator-5556")
    parser.add_argument("--frames", type=int, default=40)
    parser.add_argument("--delay", type=int, default=120)
    parser.add_argument("--cut-frame", type=int, default=6)
    parser.add_argument("--m4-frames", type=int, default=6)
    parser.add_argument("--only", default=",".join(PHASES))
    arguments = parser.parse_args()

    os.makedirs(arguments.run, exist_ok=True)
    control = Control(arguments.token, arguments.run)
    session = None
    sheet = None
    for name in [part.strip() for part in arguments.only.split(",") if part.strip()]:
        phase = PHASES[name]
        if sheet is None:
            state = None
            path = state_path(arguments.run)
            if os.path.exists(path):
                state = load_state(arguments.run)
            sheet = Sheet(arguments.run, control, state["session"] if state else None)
        if name != "open":
            session = load_state(arguments.run)["session"]
            sheet.session = session
        print(f"\n=== {name} ===")
        phase(arguments, control, sheet)
    print(f"\n[{now()}] done; run directory {arguments.run}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
