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

### Heartbeat stall check for 0.23.12

Add `-e stall true` to the paired test. Watch the emulator's LinkTest log for `PAUSE_HOST`. Immediately suspend **only the disposable test daemon** for 4.7 seconds, then resume it. The test triggers a probe after 550 ms, waits for the three-second warning, checks the last frame and rejects a draft insert while stalled. It checks the PID and explicit draft insertion after reconnecting. The optional test requires an external pause fixture. Keep it disabled on ordinary suite runs.

For a manual handoff, expand connection details to see open direct and relay paths. The selected path can change while a second path remains open. With drafts or typing preview active, confirm that a delayed response never submits a command twice. Check that reconnecting retains the keyboard and fullscreen setting. Try reading before and during the interruption.
