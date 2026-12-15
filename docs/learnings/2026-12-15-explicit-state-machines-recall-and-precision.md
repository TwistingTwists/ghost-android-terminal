# Explicit State Machines: Recall, Precision, and Controller Tests

- **Date:** 2026-12-15
- **Releases:** `0.23.26` (initial pass), `0.23.27` (hardened)
- **Commits:** `fa44c4e..9e5316e`

## What went wrong in `0.23.26`

- **Incomplete isolation (recall):** Adding a named enum/sealed type while leaving sibling booleans or nullables (`holding`/`revealing`/`restartArmed`, `dropped`, `paste`/`store`/`binding`, `hidden`, `LinkedScreen` flags) produced *two* state machines per class that drifted apart. Smaller lifecycles (`Pairing`, `SettingsOperation`, `RouteChanges`) were missed completely.
- **Helper-only tests missed controller bugs (precision):** Unit tests called transition methods on the extracted enums/classes directly while skipping failure and race paths on the owning controllers. That hid 7 bugs:
  1. `PtyShell.start()` read mutable `fd`/`pid`/`stopping` outside `lock` before calling `Native.reap()`.
  2. `RemoteTerminal.snapshot()` left `ScreenSync` permanently wedged in `Replaying` if replay threw.
  3. `RetrySchedule` never reset to `Connecting` on manual retry and allowed `failed()`/`live()` after `Stopped`.
  4. `SessionWork.bind()` allocated `PasteController` before rejecting `Closed` and ignored `session` changes when reusing a cached binding.
  5. `FileDialog` cleared picked URIs even when `HostTransfer` rejected `refresh()` while `Working`; `HostTransfer` recovered mid-copy errors to `Offered` instead of `Paused` and wrote Compose state from `terminalIo`.
  6. `FocusTerminal` keyed its 900 ms keyboard-restore `LaunchedEffect` on `showKeyboardOnOpen`, cancelling itself when calling `onKeyboardRequested()`, and lost `readerKeyboardHeight` if covered during `RestoringReader`.
  7. `openPreview()` threw out of `scope.launch` on malformed host lines, leaving `PreviewController` stuck in `Connecting`.

## Rules to keep

- **State owns its payload:** Keep transient handles, timers, active bindings, outage timestamps, and visibility flags inside the sealed state variants where they are valid—delete parallel nullable fields.
- **Terminal states stay terminal:** Every mutating method must reject or ignore transitions out of `Closed`, `Stopped`, `Destroyed`, and `Ended`.
- **In-progress states define rollback:** Any state entered before I/O or native work (`Replaying`, `Copying`, `Staging`, `Spawning`) must specify what happens on both cancellation and failure.
- **Draw the machine where it lives:** Add a short plain-ASCII transition diagram in KDoc above every state machine and keep `docs/state-machines.md` updated as the system map.
- **Test the owner, not just the enum:** Cover error, cancellation, stale-callback, and lock-boundary paths through the owning controller.
