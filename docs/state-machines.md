# Terminal Lifecycle State Machines

Ghost Terminal isolates each stateful lifecycle in its own sealed type or enum
instead of combining unrelated flags into one god-enum or scattering booleans
across Compose screens. Every machine carries its own ASCII transition diagram
in source KDoc.

## System overview

```text
Application / ViewModel owners (survive Activity & Compose recreation)
|
+-- Local runtime
|   +-- SessionInfo.Phase     Connected <-> Reconnecting -> Ended (a final exit takes priority)
|   +-- PtyShell
|   |   +-- PtyPhase          Created -> Running(wakeFd) -> Exited <-> Spawning -> Destroyed
|   |   |                     Running(wakeFd) -> Stopping(wakeFd) -> Destroyed  (wakeFd closed once on finish)
|   |   +-- FrameGate         Live <-> Held -> Revealing(reveal, boundary, fromRestart, holding) -> Live | Held
|   |   +-- FramePacer        Idle -> Cooldown(publishedAtNs, quietFlushUsed) <-> Pending(publishedAtNs, lastDataNs, quietFlushUsed); clear -> Idle
|   +-- Supervisor.State      (core) Created -> Connected(epoch, health) -> Waiting(epoch, attempt, lastError, childRunning, retry?)
|   |                                -> Spawning(epoch, attempt, lastError, work) | Revealing(epoch, attempt, lastError, work)
|   |                                -> Connected | Waiting | Ended | Stopped  (epoch-gated waitToRetry)
|   +-- LazyVisibility<T>     deferred singleton creation with monotonic visibility replay (TerminalApp)
|   +-- ParserState           (core) escape sequence boundary scanner
|   +-- DictationController   (core)
|   |   +-- DictationState    Idle / Inserted -> Starting -> Recording -> Review(Decoding | ArmedInsert | Ready) -> Inserted -> Idle | Saving(failed) | Failure
|   |   |                     Recording -- confirm --> Review(ArmedInsert) -> Inserted  (direct insert, no review sheet)
|   |   +-- ControllerPhase   Idle / Inserted -> Latching -> Starting -> Recording -> ReviewDecoding(Decoding | ArmedInsert) -> ReviewReady <-> Pasting -> Inserted -> SaveFailed <-> RetryingSave -> Idle | Failed
|   |   +-- TakeArchive       Unopened -> Open(sink) -> Closed(capture?) | Failed -> Closed(null)
|   +-- ChunkPhase            BeforeCut -> CutAtPause -> ResumedAfterCut -> CutAtPause | BeforeCut
|   +-- DistroState           (core) Linux guest installation
|   +-- NoticeQueue<T>        (async) Empty -> Pending <-> Showing -> Empty | Closed
|   +-- PasteState            (core) PasteStatusMachine over private NoticeQueue
|   +-- Feedback              (core) origin-scoped NoticeQueue with burst coalescing
|
+-- Ghost Link (LinkWorkspace)
|   +-- AccessState           Locked -> Authorizing -> Unlocked | Failed | Invalidated
|   +-- LinkLifetime.Lease    Dormant -> Active(1..N) -> Idle(timer) -> Closed
|   +-- RouteChanges.State    Online(handle) <-> Offline -> Closed  (default network hints only)
|   +-- PairingState          Editing(code) <-> Resolving(code, attemptId) -> Resolved -> Requesting(resolved, attemptId)
|   |                         -> Saving(resolved, attemptId) -> Complete | Failed(code, error, resolved?) -> Closed
|   +-- DiscoveryState        Idle -> Loading -> Found(ids) | Failed
|   +-- DraftState            Empty -> Editing(text) -> Ready(text) -> Empty
|   +-- PreviewState          Closed -> Configuring -> Connecting -> Serving -> Stopped
|   +-- TransferHub.HubState  Locked <-> Unlocked(access, watcher, hosts, owners)
|   +-- TransferState         Idle -> Preparing -> Offered(outgoing) -> Copying <-> Paused -> Idle
|   |                         Idle -> Checking | acceptIncoming(f) | acceptSelectedIncoming(sel) -> Copying(f, k/N)
|   |                                 -> Verified(f) | Exporting(f, k/N) -> Idle  (orthogonal to incomingOffers & savedFiles)
|   +-- OfferWatcher          Hidden <-> Visible -> Closed (offer snapshots belong to the current ticket)
|   +-- HostWatchState        Stopped(mode) -> Streaming(StreamAll) --[Unsupported]--> Streaming(StreamSingle)
|   |                                       --[Unsupported]--> Polling(PollSingle) <-> Backoff | Unsupported | Revoked | Closed
|   +-- ExecSocketLifecycle   Stopped -> Starting(generation, signal, job?) -> Running(signal, handle) -> Stopped
|   +-- FilePickerController
|   |   +-- PickerState<T>    Idle -> Picking(accessToken, hostId, op) -> Ready(accessToken, hostId, op, target) -> Idle
|   |   +-- FilesDialog       Closed | Host(hostId) | AllTransfers
|   +-- HubFeedbackState      Locked (closed) <-> Unlocked(Feedback)
|   +-- LinkRecorder          RecorderPhase: Idle -> Recording(startedAt, outageSince?, pending?) -> Stopped
|   +-- TypingPreview         TrackState: Idle <-> Tracking(start, row, prefix, typed, confirmed)
|   +-- RemoteTerminal        Lifecycle: New -> Connecting(sockets) -> Live(sockets, vt, refreshing, scrolled)
|   |                                    -> Dropped(reason, keepReading, sockets?, vt?) -> Closed(keepReading)
|   +-- OutputCoalescer       Idle(lastPublishNanos?, quietFlushed) <-> Pending(bytes, ..., timer, token) -> Closed
|   +-- LinkConnection
|       +-- ShellPhase        New -> Dispatched -> Attached -> AttachOnly -> Ended | Closed
|       +-- RecoveryPhase     Connecting -> Healthy <-> Degraded
|       |                                -> Backoff -> WaitingForForeground -> Retrying
|       |                                -> Stopped
|       +-- ReaderMode        Following <-> Holding
|       +-- LinkedView        Live | Reading(live, newOutput) | Disconnected
|       +-- ResumeScreen.Slot Empty <-> Holding(engine, cursor)
|       +-- ScreenSync        Awaiting -> Replaying(prior, stagedHeader) -> Live -> Frozen
|       +-- LinkGapNotice     private NoticeQueue committed on replayed() under syncLock
|
+-- History and model storage
|   +-- ReaderPrivacy.Mode    Public -> MakingPrivate -> Private -> EnablingSave -> Public  (implemented by HistoryPrivacy)
|   +-- HistoryCheckpoints    Idle -> Pending -> Writing -> Idle
|   +-- ModelInstallation     Absent -> Installing -> Installed | Failed | Absent
|   +-- PhononWorker.Session  Cold -> Ready(process) -> Failed | Cold; Failed -> Cold on hide or deselect
|
+-- Disposable UI & input boundary
    +-- TerminalView
    |   +-- DisplayMode       Live(frame, held, inputSuspended) | Reader(screen)
    |   +-- LastDrawn         (frame, renderer, cursorVisible)? cleared on every renderer.release()
    |   +-- PendingFocus      TerminalInputFocus: None | HardwareOnly | SoftKeyboard
    +-- BackspaceHold         HoldState: Idle -> Pressed(start) -> FirstRepeat(start, previous) -> Repeating(start, previous, interval)
    +-- ImeLineMirror         bounded surrogate-safe line mirror with readline word-boundary deleteWord()
    +-- InputOwner            Unbound -> Suspended(bound) <-> Focused(bound) -> Closed
    +-- ShareState            Empty -> Staging -> Pending <-> Replacing -> Pasting
    +-- KeyboardGate.Phase    Ready -> Suppressed(height) -> Restoring(height) -> Ready; any -> Ready on dismiss
    +-- ImeGridGate           Ready -> Waiting -> Ready; detach -> Closed
    +-- TerminalFocus.Phase   Idle <-> Captured
    +-- TouchScrollState      Stopped -> Application(wheel, caughtFling) | History(caughtFling) -> Coasting(travelScale, lastY) -> Stopped
    +-- ReadingPosition       State: Free | Browsing | Away | Restoring | Holding; Binding: Detached(mode) <-> Attached(history, mode, follow, displayed?)
    +-- HandleDrag            Idle <-> Active(attempt, target = Pending | Handle, fromHandle, offset, cell, edgeScroll?)
    +-- ScrollTimingSampler   Idle -> Measuring(drawStartNs, window?) <-> BetweenDraws(window)
    +-- HistoryMotion         Idle -> Resting -> Moving -> Settling -> Idle
    |   |                             Resting -> Idle; Moving or Settling -> Held -> Moving or Settling
    |   +-- Crossing          Ready -> Crossing -> Ready
    |                                  Crossing -> Interrupted -> Ready
    +-- OperationState        Idle -> Running -> Idle | Failed
    +-- DictationDialog       Overview <-> EditAlias | ConfirmClear
    +-- SetupPromptState      Closed -> Offered(id) -> PickingArchive(id) -> Offered(id) | Closed
    +-- DockSlot              Hidden -> Active(state) -> Exiting(frozen) -> Hidden | Active(state)
    +-- DecodingCuePhase      Hidden <-> GraceWaiting -> Visible -> Hidden  (review header dots on Decoding; mic key arc on ArmedInsert)
    +-- LibraryState          Browsing(deleteFailed) <-> ConfirmDelete(file)
    +-- StorageAccess         Off -> Requesting -> Active | Off
    |                         Active <-> MissingPermission -> Off | Requesting
    +-- DeveloperMode         Locked(taps in 0..9) -> Enabled
```

## Isolation rules

1. **State owns its payload.** Transient handles, timers, active `PasteController`
   bindings, outage timestamps (`since`), and preview visibility (`hidden`) live
   inside the state variants where they are valid—not in sibling nullable fields.
2. **Terminal states stay terminal.** `Closed`, `Stopped`, `Destroyed`, and
   `Ended` reject or ignore late callbacks, retries, and stale async completions.
3. **Attempt identity guards async replies.** `AccessState.Authorizing`,
   `ShareState.Pasting`, `PreviewState.Running.attempt`, `PairingState.Resolving`,
   `PairingState.Requesting`, and `LinkLifetime.Lease.Idle.timer` ignore callbacks
   from superseded attempts.
4. **Failure rolls back cleanly.** `ScreenSync.Replaying` restores `prior` on
   replay failure; `TransferState.Copying` transitions to `Paused` on both
   cancellation and I/O failure; `PtyShell` snapshots `(fd, pid, forced)` under
   lock before releasing it to reap.

## Index

| Machine | Owner | File |
|---|---|---|
| `PtyPhase`, `FrameGate`, `FramePacer` | `PtyShell` | `app/src/main/java/dev/local/ghostterm/runtime/PtyShell.kt` |
| `SessionInfo.Phase` | `SessionStore` | `core/src/main/kotlin/dev/local/ghostterm/core/Terminal.kt` |
| `Supervisor.State` | `Supervisor` | `core/src/main/kotlin/dev/local/ghostterm/core/Supervisor.kt` |
| `LazyVisibility` | `TerminalGraph` | `app/src/main/java/dev/local/ghostterm/launcher/TerminalApp.kt` |
| `RemoteTerminal.Lifecycle` | `RemoteTerminal` | `app/src/main/java/dev/local/ghostterm/link/RemoteTerminal.kt` |
| `ShellPhase`, `RecoveryPhase`, `ReaderMode`, `LinkedView` | `LinkConnection` / `LinkedScreen` | `app/src/main/java/dev/local/ghostterm/link/recovery/RecoveryState.kt` |
| `ScreenSync`, `ResumeScreen.Slot`, `OutputCoalescer` | `LinkProgress` / `ResumeScreen` / `RemoteDisplay` | `app/src/main/java/dev/local/ghostterm/link/transport/LinkSync.kt` |
| `RecorderPhase` | `LinkRecorder` | `app/src/main/java/dev/local/ghostterm/link/transport/LinkRecorder.kt` |
| `TrackState` | `TypingPreview` | `app/src/main/java/dev/local/ghostterm/link/recovery/TypingPreview.kt` |
| `InputOwner` | `InputFocus` / `SessionWork` | `app/src/main/java/dev/local/ghostterm/ui/terminal/SessionWork.kt` |
| `TransferHub.HubState` | `TransferHub` | `app/src/main/java/dev/local/ghostterm/link/files/TransferHub.kt` |
| `TransferState` | `HostTransfer` | `app/src/main/java/dev/local/ghostterm/link/files/HostTransfer.kt` |
| `OfferWatcher.Lifecycle`, `HostWatchState` | `OfferWatcher` / `TransferHub` | `app/src/main/java/dev/local/ghostterm/link/files/OfferWatcher.kt` |
| `ExecSocketLifecycle` | `LinkExecSocket` | `app/src/main/java/dev/local/ghostterm/link/files/LinkExecSocket.kt` |
| `ReaderPrivacy.Mode`, `HistoryCheckpoints` | `Vault` / `HistoryPrivacy` | `app/src/main/java/dev/local/ghostterm/reader/{HistoryStore,HistoryPrivacy,HistoryCheckpoints}.kt` |
| `ModelInstallation` | `ModelInstaller` | `app/src/main/java/dev/local/ghostterm/runtime/dictation/ModelInstaller.kt` |
| `PhononWorker.Session` | `PhononModel` | `app/src/main/java/dev/local/ghostterm/runtime/dictation/PhononWorker.kt` |
| `MiskalModel.Session` (closed or open while selected or held) | `MiskalModel` | `app/src/main/java/dev/local/ghostterm/runtime/dictation/MiskalModel.kt` |
| `TinyAsrInstallation` (both downloads verified before activation) | `TinyAsrInstallation` | `app/src/main/java/dev/local/ghostterm/runtime/dictation/TinyAsrInstallation.kt` |
| `TranscriptionStream` (one live preview and final pass per take) | `DictationController` closes each stream before releasing its engine | `core/src/main/kotlin/dev/local/ghostterm/core/dictation/DictationController.kt` |
| `TinyAsrModel.Take` (streaming, finished, closed) | `TinyAsrModel` retains the model through the last native call | `app/src/main/java/dev/local/ghostterm/runtime/dictation/TinyAsrModel.kt` |
| `TakeArchive` | `DictationController` | `core/src/main/kotlin/dev/local/ghostterm/core/dictation/TakeArchive.kt` |
| `DictationState`, `ControllerPhase` | `DictationController` | `core/src/main/kotlin/dev/local/ghostterm/core/dictation/DictationController.kt` |
| `ChunkPhase` | `DictationChunks` | `app/src/main/java/dev/local/ghostterm/runtime/dictation/DictationChunks.kt` |
| `SetupPromptState`, `DockSlot` | `TerminalDictation` | `app/src/main/java/dev/local/ghostterm/ui/terminal/TerminalDictation.kt` |
| `DecodingCuePhase` | Review dock header and `DictationButton`, one instance each | `app/src/main/java/dev/local/ghostterm/ui/dictation/DecodingCue.kt` |
| `DisplayMode`, `LastDrawn`, `TerminalInputFocus.PendingFocus` | `TerminalView` | `app/src/main/java/dev/local/ghostterm/ui/terminal/TerminalView.kt` |
| `HoldState` | `BackspaceHold` | `app/src/main/java/dev/local/ghostterm/ui/input/BackspaceHold.kt` |
| `ImeLineMirror` | `TerminalIme` | `app/src/main/java/dev/local/ghostterm/ui/input/ImeLineMirror.kt` |
| `HandleDrag`, `DragTarget`, `EdgeScrollDirection` | `TerminalSelectionController` | `app/src/main/java/dev/local/ghostterm/ui/terminal/TerminalSelection.kt` |
| `ScrollTimingSampler` | `ScrollTimings` | `app/src/main/java/dev/local/ghostterm/ui/terminal/ScrollTimings.kt` |
| `TouchScrollState`, `ScrollDirection` | `TouchScroll` | `app/src/main/java/dev/local/ghostterm/ui/terminal/scroll/TouchScroll.kt` |
| `KeyboardGate.Phase`, `ImeGridGate`, `TerminalFocus.Phase` | `TerminalViewport` | `app/src/main/java/dev/local/ghostterm/ui/workspace/{KeyboardGate,TerminalViewport}.kt` |
| `ReadingPosition` (`State`, `Binding`) | One per `InputBinding` | `app/src/main/java/dev/local/ghostterm/ui/terminal/scroll/ReadingPosition.kt` |
| `HistoryMotion` | `TouchScroll` in `TerminalView` | `app/src/main/java/dev/local/ghostterm/ui/terminal/scroll/HistoryMotion.kt` |
| `AccessState` | `LinkWorkspace` / `LinkGate` | `app/src/main/java/dev/local/ghostterm/link/recovery/LinkWorkspace.kt` |
| `ShareState` | `SharedImages` | `app/src/main/java/dev/local/ghostterm/ui/input/SharedImages.kt` |
| `PreviewState` | `PreviewController` | `app/src/main/java/dev/local/ghostterm/link/tunnels/PreviewRegistry.kt` |
| `LinkLifetime.Lease` | `LinkLifetime` | `app/src/main/java/dev/local/ghostterm/link/transport/LinkLifetime.kt` |
| `PairingState` | `Pairing` | `app/src/main/java/dev/local/ghostterm/link/recovery/Pairing.kt` |
| Ghost Web pairing attempt, browser credential | `Access` / ghostd web adapter (web module) | `ghost-link/apps/ghostd/src/` |
| `DiscoveryState` | `DiscoveryController` | `app/src/main/java/dev/local/ghostterm/ui/link/Discovery.kt` |
| `DraftState` | `LinkTools` | `app/src/main/java/dev/local/ghostterm/link/recovery/RecoveryTools.kt` |
| `RouteChanges.RouteState` | `RouteChanges` | `app/src/main/java/dev/local/ghostterm/link/transport/RouteChanges.kt` |
| `OperationState` | `SettingsOperation` | `app/src/main/java/dev/local/ghostterm/ui/components/SettingsOperation.kt` |
| `DictationDialog` | `DictationSettings` | `app/src/main/java/dev/local/ghostterm/ui/dictation/DictationSettings.kt` |
| `LibraryState` | `ImageLibrary` | `app/src/main/java/dev/local/ghostterm/ui/input/ImageLibrary.kt` |
| `NoticeQueue<T>` | Per-owner private instance | `core/src/main/kotlin/dev/local/ghostterm/async/NoticeQueue.kt` |
| `Feedback` | `SessionWork` / `LinkConnection` / `HubFeedbackState` / `SetupRequests` | `core/src/main/kotlin/dev/local/ghostterm/core/Feedback.kt` |
| `PickerState<T>`, `FilesDialog` | `FilePickerController` / `LinkWorkspace` | `app/src/main/java/dev/local/ghostterm/link/recovery/LinkWorkspace.kt` |
| `GuardedSelection` | Local and linked session runtimes | `core/src/main/kotlin/dev/local/ghostterm/core/Terminal.kt` |
| `SelectionSession` | `TerminalSelectionController` | `app/src/main/java/dev/local/ghostterm/ui/terminal/selection/SelectionSession.kt` |
| `NoticePresentationSlot` | `TerminalNoticeOverlay` / `NoticeHostBar` | `app/src/main/java/dev/local/ghostterm/ui/notices/NoticeSelection.kt` |
| `StorageAccess` | `Workspace` | `app/src/main/java/dev/local/ghostterm/ui/workspace/Workspace.kt` |
| `DeveloperMode` | `Workspace` | `app/src/main/java/dev/local/ghostterm/ui/workspace/Workspace.kt` |

## Ghost Link tunnels

The unlocked workspace owns a `PreviewRegistry` keyed by host identity and numeric host port. A panel draft never binds a socket. Confirmation reuses an existing live entry or creates one `PreviewMachine` for one attempt. Each attempt owns its transport and browser credentials. Late callbacks cannot update a replacement entry.

```text
Absent -- confirm --> Connecting -- ready --> Serving
                          |                    |
                          +------ end ---------+--> Stopped
Stopped -- retry --> new Connecting attempt
Any entry -- stop / forget host / lock --> Closed
```

Closing the panel or changing shells leaves the entries alone. Renaming a device updates the open panel draft and active tunnel headers in place without interrupting running tunnels. A host disconnect closes its transport. A phone port conflict fails only the new attempt. The native listener reserves IPv4 and IPv6 together. On updated hosts Android reports the actual port and waits for confirmation before showing the browser address.

## Ghost Web

Ghost Web reuses the Ghost Link pairing slot, trusted-device store, and `Session`
attachment. The browser identity/pairing adapter is the only new primitive;
its server attempt and browser credential are separate from the existing
`Session` lifecycle that owns WebSocket attachment.

```text
Server pairing attempt (Access)
  Idle -- POST /api/pair (valid invite) --> Pending(browser-id, deadline, watch)
  Pending -- ghostctl approve <browser-id> --> Approved
  Pending -- 90 s deadline --> Expired
  Pending -- requester cancel or disconnect --> Cancelled
  Approved | Expired | Cancelled -- terminal (late approvals ignored)
  Pending -- another valid POST /api/pair --> stays Pending (new attempt rejected)

Invitation (Access.invite)
  Idle -- ghostctl invite --> Issued(token, 120 s)
  Issued -- accepted pair request --> Consumed (first accepted attempt only)
  Issued -- 120 s deadline --> Expired
  Pending -- ghostctl invite / invite-code --> rejected "Pairing already in progress"

Browser credential
  Unpaired -- approved (HttpOnly cookie set) --> Paired(cookie)
  Paired -- revoke / /ws 403 / /api/me paired:false --> Unpaired
  Paired -- missing or invalid cookie / 401 --> Unpaired
  Paired -- browser storage cleared --> Unpaired

Browser UI pairing request
  Idle -- submit invitation --> Requesting
  Requesting -- accepted by host --> PendingApproval
  Requesting -- invalid/expired/consumed invite (403), busy (409), error --> Failed
  PendingApproval -- approval --> Paired
  PendingApproval -- 90 s timeout or error --> Failed
  PendingApproval -- cancel or page close --> Cancelled (approval rolled back)
  Failed | Cancelled -- submit new invitation --> Requesting
  Paired -- revoke, 403, 401, or storage cleared --> Unpaired

WebSocket attach (Session)
  Attach -- same-owner newer connection --> superseded: ERROR "Session taken over" sent
  Superseded socket -- server closes --> old tab stops auto-reconnect (manual "Reattach here")
  Superseded tab -- "Reattach here" --> new Attach (supersedes the other tab)
  Attach -- revoke --> closed (next /ws returns 403; /api/me returns paired:false)
  Attach -- socket close or DETACH --> PTY left alive
```

The single-use invitation and the one live pending slot are owned by `Access`,
beside phone pairing. The pending attempt owns its browser id, 90-second
deadline, and revocation watch sender; the adapter keeps no second copy. A
dropped waiting request releases the slot, and the watch sender ties approval
delivery to that attempt. Approved, Expired, and Cancelled stay terminal and
ignore late approvals or duplicate pair replies. While a pending pairing is
live, `ghostctl invite` and `ghostctl invite-code` are rejected with "Pairing
already in progress". A second browser pair request is rejected without
clobbering the existing pending pairing; because the single-use invitation is
normally already consumed it returns 403 (invalid or no invitation), and 409
busy only when a valid unused invitation exists. Pair request bodies have a
short read timeout and concurrency cap; a failed or aborted approval leaves no trusted
device state, and a client cancel rolls back an approval in progress.

The browser credential is only the cookie set on approval (Secure and
`__Host-` when the request arrives over HTTPS). `/api/me` returns 200
`{"paired":false}` when unpaired or revoked; `/ws` returns 401 only when the
cookie is missing or invalid and 403 when the identity is revoked. Clearing the
cookie or revoking the device returns the page to Unpaired. WebSocket attach
uses the existing `Session` lifecycle: owner filtering, the single-writer rule
where the same owner's newest connection supersedes the older one, `DELTA`/
`FULL` sync with no input replay, and `DETACH` leaving the PTY alive. Before
closing a superseded socket the server sends `ERROR` `Session taken over`;
that tab stops auto-reconnect, shows a manual "Reattach here" action that
supersedes the other tab, and does not loop. Revocation closes the live
WebSocket through the existing watch.

## Pane selection

```text
Idle -- accepted Begin --> Active -- press handle --> Dragging
                             ^                          |
                             +---- release or cancel ---+
Active or Dragging -- copy, clear, anchor loss, resize or detach --> Idle
```

SelectionSession owns one attempt per terminal view. The header and floating toolbar act on the same attempt. Replacing it invalidates delayed menu actions, edits and edge scrolling. Gesture cancellation stops dragging without copying. A preview can only copy if its source text still matches.

The live runtime validates the displayed frame under its lock and issues a selection token. A rejected begin preserves the current attempt. Only the current token may edit, adjust columns, read or clear the range. The engine reports whether the selection exists independently of endpoint visibility. The view observes token invalidation without guessing from the viewport. Repaint with intact anchors and viewport-only scrolling preserve it. Replay, a grid change or disconnection invalidates it. Ghost Link decides whether to keep a reading page before clearing the live range. Reader uses its captured frame and owns a separate range. The native row spans drive clipping for both sources.

Equivalent repaints may change cursor paint and the history cache generation.
GuardedSelection compares the grid and viewport under the engine lock.
Preview clamps both endpoints before ordering rows. TouchScroll cancels its
scope at detach and creates a fresh camera and scope on reattachment.

## Operations across interruptions

```text
Pairing   Requesting(resolved, attemptId) -> Saving(resolved, attemptId) -> Complete
          Requesting | Saving -- cancel or Back --> Closed
Hub       Reading -> Ready -> Changing -> Reading
          Ready -- deviceNames changed --> Ready (in-memory host re-projection)
          Reading -- refresh --> discard old result -> Reading
          Any -- lock --> Closed (cancels reads, writes and deviceNames observer)
Files     Offered(outgoing) or Paused or Verified -> Discarding -> Idle
          incomingOffers (orthogonal queue) <-- onRemoteOffers(list) - suppressedOffers
          acceptIncoming(f)          -> Copying(f) -> Exporting(f) -> Idle (or Verified on API < 29 / export error)
          acceptSelectedIncoming(s)  -> sequential Copying(f_k, k/N) -> Exporting(f_k, k/N) -> Idle (acceptAll delegates here)
          declineIncoming(f)         -> suppresses f immediately; async best-effort notifyDiscard (or discard() if active)
          declineAllIncoming()       -> suppresses queuedIncomingOffers immediately; async best-effort notifyDiscard per offer
          savedFiles                 -> session-scoped list (cap 20) prepended on each export; cleared on close
Offers    Stopped(mode) -> Streaming(StreamAll) -- Unsupported --> Streaming(StreamSingle)
          Streaming(StreamSingle) -- Unsupported --> Polling(PollSingle) <-> Backoff (30s)
          Streaming or Polling -- Denied --> Revoked; Polling -- Unsupported --> Unsupported
          Streaming(mode) / Polling / Backoff(mode) -- background --> Stopped(mode)
Recording Starting -- background --> Idle
          Recording -- stop / EOF / background --> Review(Decoding) -- confirm --> Review(ArmedInsert)
          Recording -- confirm (mic key) --> Review(ArmedInsert)  (stops capture; one transition, never Review(Decoding))
          Review(ArmedInsert) -- edit / background --> Review(Decoding)
          Review(Ready | ArmedInsert finished) -- paste --> Inserted -- hold + save --> Idle | Saving(failed)
          Inserted -- background --> Idle (save continues in NonCancellable)
Download  Installing -- hide --> Installing -- verified --> Installed
          Installing -- interrupted --> Failed -- retry --> Installing
```

The pairing attempt owns its control socket. Closing it aborts the native wait.
Only a current approval can start saving. The unlocked workspace owns hub reads
and writes. Locking invalidates outstanding callbacks. A live shell stays
attached until the user confirms Back. Retrying a tunnel preserves the open
host draft, and biometric lock still closes all tunnels.

Discard commits locally before the host request. Cancel removes an upload
partial. Decline removes only the matching outgoing offer under the host's
transfer lock. Incoming offers live in an orthogonal `incomingOffers` queue so
multiple host offers can be queued, accepted individually, accepted in a
snapshotted sequential batch (`acceptSelectedIncoming` / `acceptAllIncoming`), or declined individually or in bulk (`declineAllIncoming`, excluding any active slot)
even while another file is copying or paused. Each completed incoming export prepends a `SavedTransfer` entry to the session-scoped `savedFiles` list (capped at 20, cleared on close). When decline notification fails
the controller suppresses only that offer until the host omits it or the
unlocked transfer owner closes. One-tap `Accept` and `Accept all` download and
stream each verified file into `Downloads/Ghost Terminal` (API 29+) via
`IS_PENDING`, deleting the pending row on error and rolling back to `Verified`
for the active file so the user can retry or choose a location manually. After
export succeeds, best-effort decline clears the host offer (or suppresses
re-notification while offline). `OfferWatcher` keeps foreground-only watches
per paired host, starting with multi-offer streaming (`file-watch-all`),
downgrading through single-offer streaming (`file-watch`) to 30s single-offer
polling (`file-list`) on older hosts (`Unsupported`), preserving the discovered
mode across background/backoff transitions, stopping on `Denied` (`Revoked`),
and pausing immediately on `ON_STOP`.

Backgrounding during recorder startup cancels the attempt. Active recording
enters docked `Review(Decoding)` immediately while the last chunk finishes;
backgrounding also disarms a pending `ArmedInsert` back to `Decoding` and
dismisses `Inserted` to `Idle` while the correction save finishes.

The mic key calls `confirm()` while recording, which stops capture and arms the
insert in one transition. Tapping the listening capsule calls `stop()` and opens
the review sheet instead. The dock shows the capsule for `Starting` and
`Recording`, a sheet for an unarmed `Review` and for failures, and nothing for
`Review(ArmedInsert)` or `Inserted`: those two report on the mic key, as an arc
after a 180 ms grace and a green rim. So a take that leaves the app during the
armed tail, or whose paste fails, returns as the review sheet, and a recorder
that ends on its own at the two-minute limit also opens review, not an insert. Hiding setup
leaves installation running. Only incomplete HTTPS downloads retain a prefix.
Retries validate the range and verify the whole file before activation.

## Reading while sending input

`ReadingPosition` owns one in-memory bookmark for the current terminal attachment. An accepted
write while reading local history moves Free to Holding (stay) or Away (back). Follow requests
live output. For application-owned scrolling, upward wheel movement first enters Browsing.
Downward movement offsets it. The app controls its own scroll position, so a bookmark there
holds the last displayed screen and never replays mouse or keyboard input.

Back moves Away through Restoring to Holding. The history owner validates the frame and
offset under its lock. Row positions survive a height change, so opening the keyboard keeps
the bookmark. If closing it already shows the row, Restoring goes to Free. If the row was
pruned, rewrapped by a new width or rewritten, Holding presents a snapshot while the session
continues accepting input. A manual history drag or Live output
releases the bookmark. Detaching cancels a pending restore and drops the view callbacks.
The viewport reports its current grid again on returning live, applying deferred keyboard
resizes without replaying intermediate sizes.

## Keyboard motion and terminal size

While Android animates the keyboard, `ImeGridGate` keeps the last terminal grid. Each inset
change cancels the pending measurement. Once the final layout includes the shortcut rail,
the view measures the current grid through the normal Reader, scrollback and keyboard
restoration checks. An interrupted animation can settle at a quiet height even when the
platform still reports the original target. Detaching the view cancels the observer.
