#!/usr/bin/env python3
"""The four pass-condition moments, driven through the app's own supervisor.

`run_baseline.py` measures what a build without supervision does: it types `nc` into a login shell,
so the transport is a child of the shell and the app never learns it left. This script measures the
build that owns the transport instead: the session's *command* is the transport, it is opened
`supervised`, and from the moment `nc` leaves the app holds the frame, shuts the input gate and runs
`nc` again on its own. Nothing here types `nc`, and nothing here types it a second time to
"reattach": the reattach is the app's.

    adb -s emulator-5556 forward tcp:4739 tcp:4739      # Control enabled in the app UI
    python3 tools/diag/ssh-drop/run_resilience.py --token <token> --run /tmp/gt-res

Phases, in order:

    open    start the far end, open the supervised transport session, wait for its first frame
    m1      cut the link mid-paint, type while it is down, and check the held frame never changes
    state   bring the link back and watch the reveal: one update, at the question
    m2      the same run is at the question on screen
    m3      answer it, then read the far end's log: delivered once
    m4      a fresh run, cut at Enter: no resend, and the screen matches what the far end received
    m4b     the same with the reply four seconds late, so it is produced with nobody attached
    cleanup stop the far ends, close the sessions

The far end repaints on attach (`transport.py --poke-on-attach newline`): a real full-screen program
repaints when a client reattaches, and `counter_question.sh` treats the empty line as "repaint where
the run actually is". Without that there is nothing for the app to reveal, which is exactly why the
baseline's return moment failed.

Every control call, grid dump and screenshot lands in the run directory, so the finding can cite
files rather than memory.
"""
import argparse
import json
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from run_baseline import (  # noqa: E402  (the harness helpers, one place)
    Control,
    Sheet,
    focus_session,
    load_state,
    now,
    ping,
    read_log,
    reachable,
    save_state,
    shell,
    start_transport,
    state_path,
    ui_nodes,
    wait_for,
)

PORT = 4739
M1_PORT = 4757
M4_PORT = 4758
M4B_PORT = 4761

# The session's command is the transport: a supervised child that leaves is a drop to recover from.
TRANSPORT = ["/system/bin/sh", "-c", "exec /system/bin/nc 10.0.2.2 {port}"]


def transport_command(port):
    return [part.format(port=port) for part in TRANSPORT]


def bring_to_front(arguments, title):
    """A session the control API opens comes to the front on its own; if it did not, pick its row."""
    for _ in range(4):
        headers = [text for text, bounds in ui_nodes(arguments.adb) if bounds[1] < 300]
        if title in headers:
            print(f"[{now()}] {title} is in front")
            return
        time.sleep(0.5)
    focus_session(arguments, title)


def open_transport_session(arguments, control, sheet, port, title):
    """Open a session whose own command is the transport, and bring it to the front."""
    run = arguments.run
    session = control.call(
        "session.open", environment="android", title=title, columns=80, rows=24,
        argv=transport_command(port), mode="supervised",
    )["id"]
    print(f"[{now()}] opened supervised session {session}: {transport_command(port)}")
    save_state(run, session=session, session_port=port)
    sheet.session = session
    time.sleep(1.0)
    print(f"[{now()}] bringing the session to the front so screenshots show the grid")
    bring_to_front(arguments, title)
    return session


def free_port(port):
    """The far end has to be this run's. A listener left over from another run would be answered
    instead of the one this run started, and nothing in the log would say so."""
    held = subprocess.run(["lsof", "-nP", f"-iTCP:{port}", "-sTCP:LISTEN"],
                          capture_output=True, text=True).stdout.strip()
    if held:
        raise RuntimeError(f"port {port} is already taken:\n{held}")


def session_state(control, session):
    return {item["id"]: item for item in control.call("session.list")}[session]


def record(path, line):
    """One line in `actions.log`: what was done to the phone, when, and why."""
    with open(path, "a") as out:
        out.write(f"{now()} {line}\n")


def cut_link(arguments, reason):
    print(f"[{now()}] cutting the network ({reason})")
    record(os.path.join(arguments.run, "actions.log"), f"cut: svc wifi disable; eth0 down; wlan0 down ({reason})")
    shell(arguments.adb, "svc wifi disable; ip link set eth0 down; ip link set wlan0 down")


def restore_link(arguments, reason):
    print(f"[{now()}] restoring the network ({reason})")
    record(os.path.join(arguments.run, "actions.log"), f"restore: ip link set eth0 up; svc wifi enable ({reason})")
    shell(arguments.adb, "ip link set eth0 up; svc wifi enable")
    for attempt in range(30):
        if reachable(arguments.adb):
            print(f"[{now()}] link back after {attempt}s ({ping(arguments.adb).strip()})")
            return
        time.sleep(1)
    raise RuntimeError("network did not come back")


def watch(sheet, control, session, limit, settle, until=None):
    """Poll the grid and the app's frame counter; return every state the app actually showed.

    One row per distinct grid, with the frame number it was published as. The reveal verdict is the
    number of rows after the first: a screen that arrived "in one update" has exactly one.

    [limit] and [settle] are milliseconds.
    """
    states = []
    started = time.monotonic()
    reached = None
    while (time.monotonic() - started) * 1000 < limit:
        text, frames = control.sample(session)
        at = round((time.monotonic() - started) * 1000)
        if not states or states[-1]["text"] != text:
            states.append({"at": at, "frames": frames, "text": text})
        if until is not None and until in text:
            if reached is None:
                reached = at
            elif at - reached >= settle:
                break
        time.sleep(0.02)
    path = os.path.join(sheet.run, "reveal.timeline.txt")
    with open(path, "a") as out:
        out.write(f"\n# {now()} {limit / 1000:.0f}s window: {len(states)} grid states\n")
        for state in states:
            rows = [line for line in state["text"].split("\n") if line.strip()]
            out.write(f"{state['at']:6d}ms  frame {state['frames']:>4}  "
                      f"last={rows[-1] if rows else ''!r}\n")
    print(f"  [{now()}] reveal timeline -> {os.path.basename(path)} "
          f"({len(states)} grid states)")
    return states


def phase_open(arguments, control, sheet):
    """The far end and a supervised session that runs the transport as its own command."""
    run = arguments.run
    os.makedirs(run, exist_ok=True)
    free_port(M1_PORT)
    process, log = start_transport(run, "transport", M1_PORT, arguments.frames, arguments.delay,
                                   poke="newline")
    save_state(run, transport_log=log, transport_port=M1_PORT, frames=arguments.frames)
    session = open_transport_session(arguments, control, sheet, M1_PORT, "ssh-drop resume")
    first = wait_for(log, "counter 1/", timeout=25)
    if first is None:
        raise RuntimeError("the supervised transport never painted a frame")
    print(f"[{now()}] first frame at mono {first['mono']}s")
    sheet.dump("00-opened", "supervised session, transport attached, counter running")
    sheet.shot("00-opened", arguments.adb)


def phase_m1(arguments, control, sheet):
    """Moment 1: the connection drops.

    The link goes down for real. The transport's child dies, and from that instant the app is the
    only thing that can keep the last clean frame clean: nothing the respawned `nc` prints may land
    on it, and nothing typed may reach the far end.
    """
    run, adb = arguments.run, arguments.adb
    state = load_state(run)
    session, log = state["session"], state["transport_log"]
    port = state["transport_port"]

    cut_frame = f"counter {arguments.cut_frame}/{arguments.frames}"
    wait_for(log, cut_frame, timeout=20)
    before = sheet.dump("m1-before-cut", f"live session, {cut_frame} on screen")
    sheet.shot("m1-before-cut", adb)
    before_frames = control.frames(session)

    cut_link(arguments, "svc wifi disable, eth0 + wlan0 down")
    # Two dumps after the cut, two seconds apart: the retry ladder fires at 0.5 s, 1.5 s and 3.5 s,
    # so by the first one the app has already run the command again at least twice, and a frame the
    # respawn's own failure output managed to draw would be in it. The second proves it stopped.
    time.sleep(2.5)
    print(f"[{now()}] m1: ping after the cut -> {ping(adb).strip()}")
    print(f"[{now()}] m1: transport events -> {[r['event'] for r in read_log(log)][-3:]}")
    down = sheet.dump("m1-link-down", "2.5s after the link went down: what does the app do?")
    down_frames = control.frames(session)
    sheet.shot("m1-link-down", adb)
    time.sleep(2.0)
    settled = sheet.dump("m1-down-settled", "4.5s after the cut: the frame the app settled on")
    settled_frames = control.frames(session)

    print(f"[{now()}] m1: typing while the link is down")
    record(os.path.join(run, "actions.log"), "session.send 'echo TYPED-WHILE-DOWN\\r' while the link is down")
    control.send(session, "echo TYPED-WHILE-DOWN\r")
    time.sleep(1.5)
    typed = sheet.dump("m1-typed-while-down", "`echo TYPED-WHILE-DOWN` sent while the link was down")
    typed_frames = control.frames(session)
    sheet.shot("m1-typed-while-down", adb)

    listed = session_state(control, session)
    received = [r for r in read_log(log) if r["event"] == "rx"]
    # What a respawned `nc` prints when it cannot connect: it must never be on the grid.
    leaked = [word for word in ("unreachable", "connect:", "refused") if word in settled.lower()]
    verdict = {
        "frame_before_cut": before,
        "frame_after_drop": down,
        "frame_settled": settled,
        "frame_after_typing": typed,
        # Moment 1, in three parts: the frame stops at the drop and stays where it stopped, nothing
        # typed changes it, and nothing typed reached the far end.
        "frame_stable_through_the_retries": down == settled,
        "frame_held_through_the_typing": typed == settled,
        "frames_before_cut": before_frames,
        "frames_after_drop": down_frames,
        "frames_settled": settled_frames,
        "frames_after_typing": typed_frames,
        "no_publish_while_down": down_frames == settled_frames == typed_frames,
        "respawn_error_on_the_grid": leaked,
        "typed_while_down_reached_the_remote": [r["escaped"] for r in received],
        "session_disconnected": listed["disconnected"],
        "session_attempt": listed["attempt"],
    }
    with open(os.path.join(run, "m1-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] m1: frame stable through the retries -> "
          f"{verdict['frame_stable_through_the_retries']} "
          f"(frames {before_frames} -> {down_frames} -> {settled_frames} -> {typed_frames}); "
          f"typing changes nothing -> {verdict['frame_held_through_the_typing']}; "
          f"respawn output on the grid -> {leaked or 'none'}; "
          f"disconnected -> {listed['disconnected']} (attempt {listed['attempt']}); "
          f"remote received {verdict['typed_while_down_reached_the_remote']}")


def phase_state(arguments, control, sheet):
    """Moment 2, first half: the link returns and the app reattaches by itself.

    The order matters: the far end is allowed to reach the question *while detached* first, so the
    link comes back onto a run that is sitting at the question — the state the phone cannot know.
    The retry ladder is the app's, so "reattach" is a thing that happens to the harness, not
    something it types. Everything the grid shows from here on is the reveal the app chose to
    publish.
    """
    run = arguments.run
    state = load_state(run)
    session, log = state["session"], state["transport_log"]
    print(f"[{now()}] state: waiting for the far end to reach the question with nobody attached")
    question = wait_for(log, "answer?", timeout=60)
    if question is None:
        raise RuntimeError("the far end never reached the question")
    print(f"[{now()}] state: the far end asked at mono {question['mono']}s, still detached")
    sheet.dump("state-before-return", "the run is at the question, transport still down")
    sheet.shot("state-before-return", arguments.adb)
    before_frames = control.frames(session)
    # The restore blocks for a few seconds, and the retry that connects may fire inside it: watch
    # from before it, in a thread, so a repaint that arrives early is still counted.
    threading.Thread(target=restore_link, args=(arguments, "ip link set eth0 up; svc wifi enable"),
                     daemon=True).start()
    states = watch(sheet, control, session, limit=40_000, settle=2_000, until="answer?")
    revealed = next((state for state in states if "answer?" in state["text"]), None)
    verdict = {
        "frames_before": before_frames,
        "grid_states_after_restore": len(states) - 1,
        "question_arrived": revealed is not None,
        "question_frame": revealed["frames"] if revealed else None,
        # One update means exactly one publish: the frame counter moved by one, and the grid states
        # the app showed along the way are the held frame and then the refreshed one.
        "one_update": revealed is not None and revealed["frames"] == before_frames + 1
                      and len(states) == 2,
    }
    with open(os.path.join(run, "m2-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] state: {len(states) - 1} grid state(s) after the restore, "
          f"question in frame {verdict['question_frame']} (was {before_frames}), "
          f"one update -> {verdict['one_update']}")
    sheet.dump("state-revealed", "the app reattached and revealed on its own")


def phase_m2(arguments, control, sheet):
    """Moment 2: the same run is at the question."""
    run = arguments.run
    state = load_state(run)
    session, log = state["session"], state["transport_log"]
    question = wait_for(log, "answer?", timeout=5)
    text, frames = control.sample(session)
    sheet.dump("m2-at-question", "the same run, at the question, after the reattach")
    sheet.shot("m2-at-question", arguments.adb)
    verdict = {
        "remote_at_question": question is not None,
        "question_on_screen": "answer?" in text,
        "frames": frames,
    }
    with open(os.path.join(run, "m2-screen-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] m2: question on screen -> {verdict['question_on_screen']} "
          f"(frame {frames})")


def phase_m3(arguments, control, sheet):
    """Moment 3: the answer reaches the original program exactly once."""
    run = arguments.run
    state = load_state(run)
    session, log = state["session"], state["transport_log"]
    before = len([r for r in read_log(log) if r["event"] == "rx"])

    print(f"[{now()}] m3: answering")
    control.send(session, "42\r")
    time.sleep(1.5)
    text = sheet.dump("m3-after-answer", "1.5s after typing 42 + Enter")
    sheet.shot("m3-after-answer", arguments.adb)

    received = [r for r in read_log(log) if r["event"] == "rx"]
    answers = [r for r in received[before:] if "42" in r.get("escaped", "")]
    with open(os.path.join(run, "m3-rx.txt"), "w") as out:
        out.write("# what the far end received over the whole run\n")
        for item in received:
            out.write(f"mono {item['mono']:>9}s  {item['bytes']:>3}B  {item['escaped']!r}\n")
        out.write(f"\n# answer chunks after the question: {len(answers)}\n")
    verdict = {
        "answer_chunks": len(answers),
        "delivered_once": len(answers) == 1,
        "remote_acknowledged_on_screen": "received: [42]" in text,
    }
    with open(os.path.join(run, "m3-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] m3: answer chunks -> {len(answers)}; "
          f"reply on screen -> {verdict['remote_acknowledged_on_screen']}")


def cut_at_enter(arguments, control, sheet, port, title, answer, frames):
    """A fresh supervised run, cut in the same instant as the answer, then left to the app."""
    run, adb = arguments.run, arguments.adb
    free_port(port)
    process, log = start_transport(run, f"{title}-transport", port, frames, 120, poke="newline")
    session = open_transport_session(arguments, control, sheet, port, title)
    if wait_for(log, "answer?", timeout=40) is None:
        raise RuntimeError("the remote never reached the question")
    time.sleep(0.3)
    sheet.dump(f"{title}-at-question", "transport alive, at the question")

    print(f"[{now()}] {title}: typing the answer and cutting in the same instant")
    record(os.path.join(run, "actions.log"),
           f"session.send '{answer}\\r' then pkill -f 'nc 10.0.2.2 {port}'")
    control.send(session, f"{answer}\r")
    shell(adb, f"pkill -f 'nc 10.0.2.2 {port}'")
    return session, log, process


def phase_m4(arguments, control, sheet):
    """Moment 4: the drop lands on Enter. No automatic resend, and the screen says what got in."""
    run, adb = arguments.run, arguments.adb
    session, log, process = cut_at_enter(
        arguments, control, sheet, M4_PORT, "m4", "9", arguments.m4_frames)
    time.sleep(3.0)
    held = sheet.dump("m4-after-cut", "3s after the answer was typed and the transport killed")
    sheet.shot("m4-after-cut", adb)

    # The app runs the transport again on its own; the far end repaints where the run is.
    states = watch(sheet, control, session, limit=25_000, settle=1_500, until="received: [9]")
    text = sheet.dump("m4-after-reveal", "after the app reattached and revealed on its own")
    sheet.shot("m4-after-reveal", adb)

    received = [r for r in read_log(log) if r["event"] == "rx"]
    answers = [r for r in received if "9" in r.get("escaped", "")]
    acknowledged = "received: [9]" in text
    still_asking = "answer?" in text and not acknowledged
    verdict = {
        "answer_chunks": len(answers),
        "no_resend": len(answers) <= 1,
        "screen_reflects_the_remote": acknowledged or still_asking,
        "screen_shows": "received" if acknowledged else "question" if still_asking else "neither",
        "grid_states_after_the_cut": len(states) - 1,
        "held_frame_after_cut": held,
    }
    with open(os.path.join(run, "m4-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] m4: answer chunks -> {len(answers)}, no resend -> {verdict['no_resend']}, "
          f"screen -> {verdict['screen_shows']}")
    process.terminate()


def phase_m4b(arguments, control, sheet):
    """Moment 4, deterministic: the answer arrives, the reply is produced with nobody attached.

    The far end waits four seconds after reading the answer. The link is cut for those four seconds,
    so the reply is written with nobody attached and thrown away — exactly what happened under the
    baseline. The pass condition is not "the reply is recovered": it is that the screen ends up
    showing what the far end actually received, and that the answer is never sent twice.
    """
    run, adb = arguments.run, arguments.adb
    free_port(M4B_PORT)
    process, log = start_transport(run, "m4b-transport", M4B_PORT, arguments.m4_frames, 120,
                                   program_args=("--answer-delay", "4000"), poke="newline")
    session = open_transport_session(arguments, control, sheet, M4B_PORT, "ssh-drop m4b")
    if wait_for(log, "answer?", timeout=40) is None:
        raise RuntimeError("the remote never reached the question")
    time.sleep(0.3)
    sheet.dump("m4b-at-question", "transport alive, at the question")

    print(f"[{now()}] m4b: answering, then cutting before the reply")
    record(os.path.join(run, "actions.log"),
           "session.send '7\\r', then the link down before the 4s reply")
    control.send(session, "7\r")
    arrived = None
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        arrived = next((r for r in read_log(log) if r["event"] == "rx" and "7" in r.get("escaped", "")), None)
        if arrived is not None:
            break
        time.sleep(0.02)
    if arrived is None:
        raise RuntimeError("the far end never received the answer")
    print(f"[{now()}] m4b: answer received at mono {arrived['mono']}s; cutting the link")
    cut_link(arguments, "before the 4s reply, so it is produced with nobody attached")
    time.sleep(5.5)
    sheet.dump("m4b-during-the-outage", "5s later: the reply was produced with nobody attached")
    sheet.shot("m4b-during-the-outage", adb)

    restore_link(arguments, "the app reattaches on its own")
    states = watch(sheet, control, session, limit=30_000, settle=2_000, until="received: [7]")
    text = sheet.dump("m4b-after-reveal", "after the app reattached and revealed on its own")
    sheet.shot("m4b-after-reveal", adb)

    received = [r for r in read_log(log) if r["event"] == "rx"]
    answers = [r for r in received if "7" in r.get("escaped", "")]
    discarded = [r for r in read_log(log)
                 if r["event"] == "discarded" and "received" in r.get("escaped", "")]
    with open(os.path.join(run, "m4b-transport.txt"), "w") as out:
        out.write("# what the far end received, and what it wrote with nobody attached\n")
        for item in read_log(log):
            if item["event"] in ("rx", "discarded", "poke"):
                out.write(f"{item['event']:<10} mono {item['mono']:>9}s  "
                          f"{item.get('bytes', 0):>4}B  {item.get('escaped')!r}\n")
    verdict = {
        "answer_chunks": len(answers),
        "no_resend": len(answers) == 1,
        "reply_discarded_while_detached": len(discarded) > 0,
        "screen_reflects_the_remote": "received: [7]" in text,
        "grid_states_after_the_restore": len(states) - 1,
    }
    with open(os.path.join(run, "m4b-verdict.json"), "w") as out:
        json.dump(verdict, out, indent=2)
    print(f"[{now()}] m4b: answer chunks -> {len(answers)}, reply discarded -> "
          f"{verdict['reply_discarded_while_detached']}, screen shows it -> "
          f"{verdict['screen_reflects_the_remote']}")
    process.terminate()


def phase_cleanup(arguments, control, sheet):
    """Leave the phone as it was found: no transports, no scratch sessions, the link up."""
    run, adb = arguments.run, arguments.adb
    print(f"[{now()}] cleanup: restoring the link")
    restore_link(arguments, "always leave the emulator's network up")
    print(f"[{now()}] cleanup: stopping transports")
    shell(adb, "pkill -f 'nc 10.0.2.2'")
    subprocess.run(["pkill", "-f", "tools/diag/ssh-drop/transport.py"], check=False)
    for item in control.call("session.list"):
        try:
            control.call("session.close", id=item["id"])
            print(f"[{now()}] cleanup: closed {item['title']} ({item['id']})")
        except RuntimeError as failure:
            print(f"[{now()}] cleanup: {failure}")
    print(f"[{now()}] cleanup: sessions now -> {control.call('session.list')}")


PHASES = {
    "open": phase_open,
    "m1": phase_m1,
    "state": phase_state,
    "m2": phase_m2,
    "m3": phase_m3,
    "m4": phase_m4,
    "m4b": phase_m4b,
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
    sheet = Sheet(arguments.run, control, None)
    for name in [part.strip() for part in arguments.only.split(",") if part.strip()]:
        print(f"\n=== {name} ===")
        if name != "open" and os.path.exists(state_path(arguments.run)):
            sheet.session = load_state(arguments.run)["session"]
        PHASES[name](arguments, control, sheet)
    print(f"\n[{now()}] done; run directory {arguments.run}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
