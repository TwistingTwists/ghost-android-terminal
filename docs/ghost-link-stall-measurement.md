# Ghost Link stall recovery measurement

Ghost Link ships the adaptive stall-recovery hardening behind the
`link.adaptiveRecovery` config gate, off by default until paired-device
measurements pass. The watchdog runs the same way with the gate off and gate
on: adaptive probe deadline, `PATH` 1/2/3 and `HEALTH` diagnostics,
continuous reevaluation, both-counter liveness, and suspend/resume pause and
re-anchor. Only the transport notify differs. With the gate off, a stall sends
the legacy non-forced `network_change()` on the internet node, at most once
per escalated probe, with no handoff coalescing, so the visible warning and
refresh match 0.30.4. With the gate on, every Android network-change callback
and every stall refresh forces an Iroh transport rebind
(`force_network_change()`), coalesced per handoff epoch. This runbook records
the scenarios, captures and decision rule from
[the adaptive stall recovery design](../../projects/ghost-terminal/adaptive-stall-recovery.md).
The measurements are still pending.

## Decision rule

Enable adaptive recovery by default only if stalled sessions recover faster
without extra reconnects or false refreshes on healthy controls. If Iroh
already recovers first, keep the measurements and drop the redundant refresh.
Compare the gate-off and gate-on captures against the same host. Gate-off
runs keep 0.30.4's warning and refresh semantics on the hardened watchdog,
with the transport notify still the legacy non-forced `network_change()`, so
they are the "current build" baseline: the shipped default. Gate-on runs add
the forced transport rebind.

## Prerequisites

- A paired Android phone or tablet (for example the OnePlus device) and a
  host running `ghostd` at the same release, reachable both directly and over
  a relay.
- Ghost Terminal 0.30.7 (version code 116) or newer on the phone. Earlier
  builds are not a valid gate-off baseline: 0.30.5's gate-off path emitted only
  the six-second `HEALTH` signal and lost 0.30.4's stall warning and refresh.
- A remote shell with a working prompt. Run `echo $$` at the start so a
  reconnect that replaced the shell is visible.
- For the silent-loss scenario, a way to drop packets without changing the
  phone's network interface or emitting an Android callback: a router that
  keeps the association while blackholing traffic, or a host firewall rule
  that drops UDP while the interface stays up. Do not use airplane mode for
  this scenario.
- Optional USB debugging and `adb` for installing the debug build, reading
  `logcat`, and launching the app.

## Toggle `link.adaptiveRecovery`

Turn the gate off by default, or on for the candidate runs, in
`terminal.toml` (`<filesDir>/config/terminal.toml`, or **Terminal options →
Terminal config**):

```toml
[link]
adaptiveRecovery = false
```

Set it to `true` for the candidate variant. Save the file, then end and
reopen the remote shell (or reconnect) so the session reads the new setting.
Record the setting in each capture's `variant` field, for example
`0.30.7-off` and `0.30.7-on`.
The watchdog itself is the same in both variants; the gate selects the
transport notify.

## Scenarios

Run each scenario with the gate off and on against the same host. Use at
least three trials per scenario and variant, and keep outliers.

| Scenario | Name in capture | How to run it | What to check |
| --- | --- | --- | --- |
| Wi-Fi to cellular | `wifi-to-cellular` | With the shell active, turn Wi-Fi off so the phone fails over to cellular. | Traffic resumes on the same shell; first test key echoes once. |
| Cellular to Wi-Fi | `cellular-to-wifi` | The reverse handoff: enable Wi-Fi and let Android move off cellular. | Same shell and one echoed key. |
| Silent packet loss without an Android callback | `silent-loss` | Keep the phone's interface up and silently drop traffic between phone and host (see prerequisites), so no route change callback fires. | Gate on forces the transport rebind. Gate off sends only the legacy `network_change()`, which no-ops when netwatch sees no interface change, so the path stays blackholed until a timeout or manual action. |
| Relay-only | `relay-only` | Block direct UDP between phone and host so Iroh selects a relay, then disrupt the path as above. | Same shell; echo resumes over the relay. |
| Idle shell (control) | `idle-control` | Leave a healthy remote shell idle for the same window. Run it with the gate off and on. | No refreshes, no reconnects and no false stall warnings. |
| Slow healthy link (control) | `slow-healthy-link` | Add latency and loss while traffic continues (for example 100–500 ms and 5–30% loss, as in [the travel checks](ghost-link-travel.md)). Keep typing. | Continued traffic stays SLOW in both variants; no refresh, reconnect or lost key. |

Detection timing: the probe deadline is `max(3 s, 4 × RTT)` with six seconds for
unknown RTT, and the heartbeat interval is six seconds. Both gate settings use
this timing, and `HEAD` (pong) frames do not count as application inbound
traffic. Inbound frames do not wake the monitor. A plain silent loss is
detected within `INTERVAL + deadline` (up to 6 s + deadline). If a slow frame arrives just before the deadline, the
path reports SLOW at the deadline and escalates to STALLED one quiet window
later, so slow-then-silent detection can take up to `INTERVAL + 2 × deadline`
(up to 6 s + 2 × deadline).

## Capture a trial

1. Open the remote shell and note the PID from `echo $$`.
2. Open **Connection recorder** in Ghost Link or **Terminal options** and
   choose **Start recording**. The recorder follows all shells in the unlocked
   Ghost Link view and keeps only fixed labels and relative times.
3. Reproduce the scenario. Record the disruption time and type one test key;
   note the milliseconds from the disruption to the first echo of that key on
   screen. A screen recording with frame timestamps is more repeatable than
   a stopwatch. For the silent-loss scenario the test key is the one sent
   after the blackhole starts. Use the screen-recording timing for
   `disruption-to-echo-ms`. The recorder's `Input to echo` summary is a local
   heuristic: it matches queued printable keys against changed cells at the
   expected cursor position and abandons on non-printable keys, but background
   output writing the same characters into still-blank expected cells at the
   exact position can still be misattributed. Exact gate evidence is
   EchoBenchmark's sentinel measurement or manual screen-recording timing
   where available; the recorder echo summary is approximate and used for
   trends alongside it. Stopping, clearing or restarting the recorder drops any
   pending echo matches, so keys typed before that boundary cannot complete a
   later sample.
4. Confirm the same PID answers, the key appears once, and an explicit detach
   stays detached.
5. Wait for the connection to be healthy, reopen the recorder, choose **Stop
   recording**, then **Copy report**. Leaving or locking Ghost Link discards
   the report without copying.
6. Save one capture file per scenario and variant. Each trial is its timing
   line followed by the copied report:

```text
# Wi-Fi to cellular, adaptive recovery off.
scenario: wifi-to-cellular
variant: 0.30.7-off
control: no

disruption-to-echo-ms: 1480
Ghost Link · Outages 0 · Retries scheduled 0
Input to echo (n=2) p50=12ms p95=18ms max=24ms
+0ms Started · Wifi
+1200ms Network Cellular
+3000ms PingSent rtt=unknown deadline=6000ms
+9000ms PathSlow
+10200ms PathStalled
+10900ms PathCleared
```

Format rules:

- Blank lines and lines starting with `#` are ignored.
- Before the first trial, list `scenario` and `variant` (both required) and
  `control: yes` only for the healthy control scenarios (`idle-control` and
  `slow-healthy-link`).
- Each trial starts with exactly one timing line. For disruption scenarios use
  `disruption-to-echo-ms: <int>`, the milliseconds from the disruption to the
  first echoed test key.
- The lines after a trial timing line and before the next timing line are the
  copied LinkRecorder report. A disruption trial must include its report. The
  first line must be `Ghost Link · Outages N · Retries scheduled M`. The
  parser accepts the 0.30.5 `Input to echo` summary line and the older
  0.30.4 `Input to next output` line.

### EchoBenchmark output

When an instrumented run emits `LinkTest` output, copy the line as an
`echo-benchmark:` timing line instead of a manual timing line:

```text
echo-benchmark: I/LinkTest: GhostLink n=40 p50=12000us p95=18000us max=24000us
echo-benchmark: GhostLink first echo 4700000 us
```

`adb logcat -s LinkTest` prints those lines. Each line starts its own trial.
The parser records the median p50/p95 and worst max in milliseconds under
`echo_benchmark`; first-echo lines are accepted but are not part of the
decision metrics. The existing `compareEcho` fixture in `EchoBenchmark.kt`
uses the emulator SSH setup in [the travel checks](ghost-link-travel.md); on
the paired phone, use the manual `disruption-to-echo-ms` line from
screen-recording timing where available. The recorder's `Input to echo` line
is approximate (local cell-match heuristic, and background output writing the
same characters into still-blank expected cells at the exact position can still
be misattributed) and is used for trends alongside it, not as exact gate
evidence. Starting, stopping or clearing a recording resets the matcher, so
samples never carry across a recording boundary.

## Run the parser

```sh
python3 tools/stall-recovery-report.py captures/*.txt
python3 tools/stall-recovery-report.py --json captures/*.txt
python3 tools/test_stall_recovery_report.py
```

The table reports one row per `scenario / variant`:

- `disruption_to_echo_ms`: median and worst case across disruption trials.
- `reconnects`: sum of LinkRecorder `Outages` from the reports; a retryable
  stream failure that starts the reconnect flow.
- `refreshes`: `PathStalled` events (stall refresh attempts: a forced
  transport rebind with the gate on, the legacy non-forced `network_change()`
  with the gate off).
- `false_refreshes`: refreshes on a `control: yes` scenario.
- `coalesced`: `PathCoalesced` events, where a stall was coalesced instead of
  refreshing: a handoff epoch already covered by an Android-triggered rebind
  with the gate on, or no internet node available to notify (the only path to
  `PathCoalesced` with the gate off).
- `slow_warnings`: `PathSlow` events.
- `trials_with_reconnects` and `trials_with_omitted_events` flag trials that
  reconnected or whose report wrapped past 256 events.

Record the resulting numbers with the decision: enable adaptive recovery only
under the rule above. Until those paired-device runs are recorded, keep
`link.adaptiveRecovery` off.
