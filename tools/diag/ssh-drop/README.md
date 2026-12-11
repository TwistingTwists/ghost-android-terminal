# SSH-drop harness

Diagnosis-only tooling for experiment 007. Slice 1 used `run_baseline.py` to record what Ghost
Terminal 0.20.5 does when the transport under a live session dies (finding 01); the `rc` phase
measures the two halves of the fix — the reconnect boundary and the single-update reveal; and
`run_resilience.py` measures the four moments against a build that owns the transport, where the
session's *command is* the transport (finding 02). Nothing here is part of the app.

The findings these tools produced:
[`findings/01`](../../../docs/experiments/007-ssh-drop-resume/findings/01-2026-12-11-14-33-56-ssh-drop-baseline-no-reconnect-no-gate-no-reset.md)
(the baseline) and
[`findings/02`](../../../docs/experiments/007-ssh-drop-resume/findings/02-2026-12-11-15-35-59-four-moments-pass-under-a-supervised-transport.md)
(all four moments passing).

## The pieces

| File | Role |
| --- | --- |
| `counter_question.sh` | The remote program: N full redraws of `counter n/N` on the alternate screen, then `answer? `, then `read`. `--answer-delay MS` widens the gap between "the answer arrived" and "anything is printed about it". |
| `partial_csi.sh` | The remote program for the parser probe: paint a frame, write `ESC[38;5;` and stop dead inside the sequence. |
| `repaint_probe.sh` | The remote program for the reveal probe: paints when a client attaches and repaints on every request it reads, in **two writes** ~35 ms apart, so a half-painted screen is possible at all. `--split MS` sets the gap. |
| `transport.py` | The far end of the connection: runs a program on a pty that **survives disconnects**, drains and discards output while nobody is attached (what sshd does with an unclaimed pty), and logs every byte sent and received with monotonic timestamps. Each TCP connection is one transport — one `ssh` client. `--poke-on-attach newline` writes one empty line into the pty when a client attaches, which `repaint_probe.sh` treats as "redraw": the deterministic version of a full-screen program repainting on the window-size change of a reattach. |
| `run_baseline.py` | Drives the app through its loopback control API (port 4739): opens a session, types `nc` as the transport, cuts the link or kills the transport, dumps the grid and screenshots at each moment, and reads the remote's log for what actually arrived. Its `rc` phase measures `session.resync` itself. |
| `run_resilience.py` | The same four moments against a build that owns the transport: the session is opened with `argv` + `mode: supervised`, so `nc` *is* the session's command and the app respawns it. Nothing here types `nc`, and a reattach is the app's, not the harness's. |
| `vt_resync.cpp` | A device probe (arm64, `adb shell`, not part of the app) that links the same libghostty-vt and answers two questions with the grid rather than with reasoning: does CAN cancel a half-read CSI/OSC, and does the scanner change what the terminal draws. Build it against `native-deps`, as `tools/diag/escape_leak.cpp` does. |

`rssh` does not exist in this repo, on the Mac, or in the emulator guest, and the guest has no ssh
client at all, so the transport is `nc 10.0.2.2 <port>` talking to `transport.py`. "Reattach" is a
second `nc` attached to the same pty. See the finding, section 1.

## Running it

```bash
# Control must be enabled in the app UI (Terminal -> rail -> Control -> Enable control -> Show)
adb -s emulator-5556 forward tcp:4739 tcp:4739

python3 tools/diag/ssh-drop/run_baseline.py --token <token> --run /tmp/gt-a2 \
    --only open,m1,state,m2,m3      # a live frame, the link cut, the answer

python3 tools/diag/ssh-drop/run_baseline.py --token <token> --run /tmp/gt-rc \
    --only open,rc                  # the boundary and the reveal, before and after a resync

run=tools/diag/ssh-drop/run_resilience.py   # the four moments, transport owned by the app
python3 $run --token <token> --run /tmp/gt-r2 --frames 100 --delay 300 --cut-frame 40 --only open
python3 $run --token <token> --run /tmp/gt-r2 --frames 100 --delay 300 --cut-frame 40 --only m1
python3 $run --token <token> --run /tmp/gt-r2 --frames 100 --delay 300 --cut-frame 40 --only state,m2,m3
python3 $run --token <token> --run /tmp/gt-r3 --only m4,m4b,cleanup
```

The `--frames`/`--delay` pair only has to be long enough that the cut lands mid-paint while the
screen is being brought to the front; 100 frames × 300 ms leaves 30 s for that. Run `open` and `m1`
separately when you want to look at the screen in between.

Phases, in the order they make sense:

| Phase | What it does |
| --- | --- |
| `open` | opens an 80×24 Android session and brings it to the front so screenshots show the grid |
| `m1` | starts `transport.py`, types `nc`, cuts the network (`svc wifi disable` + both interfaces down), types while it is down, restores |
| `state` | restores connectivity and proves it with a ping |
| `m2` | waits for the remote to reach the question while detached, reattaches, records the reveal timeline, tries a resize jiggle |
| `m3` | answers, then reads the remote's `rx` log |
| `m4` | second remote; types the answer and kills the transport in the same instant |
| `m4b` | second remote with `--answer-delay 4000`; kills the transport *after* the answer is known to have arrived |
| `q2` | measures what a "redraw finished" signal could be: paint latency, partial paints, chunk gaps |
| `q3` | half a CSI, abandoned two ways (Ctrl-C, and the program killed), then ordinary output |
| `q3t` | the same over a real transport: kill it mid-CSI, reattach |
| `exit` | what the app does when the session's own child exits |
| `rc` | slices C and D, each measured twice in one session — without a `session.resync` (what a reconnect does today) and through one. `csi`: the remote stalls inside `ESC[38;5;`, the transport is killed, and the shell's `Terminated` is the first stream to meet it. `reveal`: the far end repaints in two writes ~35 ms apart and the grid is polled at ~4 ms, counting the frames the app published. |
| `cleanup` | kills transports and closes the session |

Each `--run` directory gets `control.jsonl` (every API call with its duration), `transport.jsonl`
(every byte the far end sent and received), `actions.log` (every cut and restore), a `.txt` grid
dump per observation (grid text plus a `repr` of each line), a `.timeline.txt` per reveal
measurement (`at(ms)`, the app's frame counter, and whether the grid held a half paint), a
`rc-resync.jsonl` per resync with what it found and did, a `rc-verdicts.txt` summary, and a `.png`
screenshot per moment.

`rc` runs the reveal probe behind a shell loop — `while :; do nc …; sleep 0.4; done` — that stands
in for the supervisor of plan 02 (decision 2): the transport dies and the loop reconnects without
anything being typed, so the grid carries no echo of a command line into the measurement. The drop
is Ctrl-D, which `nc` reads as end-of-file on stdin; the pty does not echo it.

`run_resilience.py` needs no such loop: the session's command *is* `nc`, opened with
`"argv": ["/system/bin/sh", "-c", "exec /system/bin/nc 10.0.2.2 <port>"]` and `"mode":
"supervised"`, so the app's supervisor is the thing that reattaches. Its `m1` takes two dumps after
the cut (2.5 s and 4.5 s) because the ladder has already fired three times by then, and a frame a
failed respawn managed to draw would be in the first one.

## Environment notes

- Use emulator-5556. `svc wifi disable` alone does **not** cut this emulator: `eth0`
  (10.0.2.15) keeps its route. Both interfaces have to go down, and the restore is
  `ip link set eth0 up; svc wifi enable`.
- The Android guest has no `ssh`, no `/tmp` the app can write to (its `TMPDIR` is the app cache),
  and `HOME=/data/data/dev.local.ghostterm/files/home`. Shell scratch files therefore go in the
  cwd, not `/tmp`.
- Killing a foreground child makes the guest shell print `Terminated` and a `143|`-prefixed prompt.
  That is the shell, not the terminal.
