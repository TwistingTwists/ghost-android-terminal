# Ghost Link travel and regression tests

## Quick check on the phone

1. Start a new remote shell. Open **Terminal options → Show connection details**. Tap the strip to expand. Note the path and run `echo $$` to see the shell PID.
2. Run `seq 1 300; sleep 20; echo "back in $$"`. Turn on airplane mode before the sleep ends. Scroll up, remember the top number and copy a few lines.
3. Wait for the command to finish on the host. Restore connectivity. The reader should remain on the same line. Tap **New output ↓**. Check the PID and that the final message appears once.
4. Repeat across Wi-Fi and cellular, then leave the reader untouched for one disconnect. Expect automatic live output. Check the recovery time and whether the route changed. Turn off details when done.

Record the network, time offline, route, latency, sync type, retries, recovery duration, any gap warning and whether reading position moved. Avoid including terminal secrets.

## Extended checks

| Situation | Expected result |
| --- | --- |
| Force-stop the app while reading | Unlock if required, restore the last non-private reading copy, then refresh the same running shell. |
| Remove the shortcut while detached | Find running shells lists the shell for its owner. Save shortcut and attach. Other devices’ shells stay hidden. |
| Run Vim, htop, tmux, Herdr or Codex | Verify redraw, cursor, input and resize. Alternate screen uses a full snapshot. |
| Disconnect for 30 minutes or exceed host retention | Restore available output, mark gaps, never replay input. |
| Host restarts or access is revoked | End retry attempts and report the reason. |
| 100–500 ms latency, 5–30% loss or forced relay | Measure time to recovery, retained lines and input counts. Compare bandwidth and battery over equal reading intervals. |

## Repeatable tests

Use an isolated test host as described in the [setup guide](../ghost-link/README.md). Run `cargo test --locked --workspace` from `ghost-link`. Tests cover interruption at every byte of a stream with Unicode and escape codes, retention limits, screen replacement, session ownership and revocation.

Run `just check-device` and then the guide’s paired instrumented test with `-e cycles 100` on the instrumentation command. Compare the phone ID before approval. The test checks the same PID, one output marker per command, incremental sync and offline input suppression. It also generates 10,000 lines while detached, reconnects with a fresh parser and checks the history gap and retained lines. Use a disposable emulator and daemon. This loop deliberately drops the client connection. Test actual radio handovers separately.

### Slow replies and network changes

Add `-e stall true` to the paired test. Watch the emulator's LinkTest log for `PAUSE_HOST`. Immediately suspend **only the disposable test daemon** for 4.7 seconds, then resume it. The test sends a command after the former three-second cutoff. Expect one marker on the original attachment, the same PID and a working draft insert. The test also simulates loss of the default route, waits 1.8 seconds and checks that the same stream still accepts input. The optional stall test requires an external pause fixture.

In the UI, repeat with **Show connection details** enabled. Pause the test daemon for eight seconds. Expect a delayed reply in details, no overlay, no retry and no keyboard reset. Confirm that a real stream failure keeps the last frame, shows status in the header and permits a manual retry. Check repeated failures and short-lived recoveries against the retry schedule in the setup guide.

For a manual handoff, expand connection details to see open direct and relay paths. The selected path can change while a second path remains open. With drafts or typing preview active, confirm that a delayed response never submits a command twice. Check that reconnecting retains the keyboard and fullscreen setting. Try reading before and during the interruption.

### Recording a problematic connection

Open **Connection recorder** in Ghost Link or **Terminal options** and choose **Start recording**. The recorder follows all shells in the current unlocked Ghost Link view. Reproduce the interruption, then open the recorder again to review the snapshot. **Stop recording** freezes it. **Copy report** copies the latest report as sensitive text. **Clear** discards it. Leaving or locking Ghost Link, including backgrounding with biometric lock enabled, also discards it. A clipboard copy is separate.

Times are milliseconds since recording started. The last 256 events are retained. Connection changes, foreground transitions, late heartbeats, input pauses, classified failures and scheduled retries have separate entries. A scheduled retry waits for the foreground. NoDefault means Android has no default network. The host may still be reachable. Recovery time runs from the first retryable failure to the next live screen. Manual reconnects have their own marker. No shell names, addresses, raw errors or terminal contents are included.

Path samples reuse the existing heartbeats and path notifications. RTT is the selected path estimate. Sent and lost are cumulative QUIC packet counts across paths for that connection, reset on a new connection. Compare differences within one connection. Loss is the sender's estimate. Input to next output measures the first input in a burst until new shell output reaches the parser. The summary uses the latest 256 completed samples. A silent prompt or unrelated background output can skew it. No character values or individual typing times are recorded.

### Optional Alpine SSH comparison

Use an isolated ARM64 emulator with a disposable Alpine root at the debug app's `cache/ghost-benchmark`, including OpenSSH, a disposable `/root/client` key and pinned `/root/known_hosts` for `[10.0.2.2]:41893`. Use a loopback-only SSH test server on port 41893 on the same machine as the emulator-mode test daemon. Restrict it to the disposable key, disable forwarding and use the forced command below.

```sh
printf 'BENCH-READY\n'; sleep 4.7; exec /bin/cat
```

Add `-e sshUser USER` to the paired test, replacing USER with the fixture account. The test uses a disposable Ghost Link shell, turns off PTY echo and runs the same delay and echo workload. It checks the first delayed character separately, then times 40 sequential characters from send to the corresponding parsed frame. This excludes keyboard, screen composition and startup time. Compare repeated runs under matched network conditions. A delayed echo tests host responsiveness only. Use the separate daemon pause and physical handoff tests for transport interruptions. Stop the disposable servers and remove their keys and test root after use.
