# Image paste in Ghost Terminal

Paste once. The terminal should receive a path that the program running there can read.
A successful copy and successful submission of the path are separate facts.

## What the user should experience

Copy a screenshot on Android. In Ghost Terminal, tap Paste, use Ctrl-Shift-V, or choose
the image from a compatible keyboard. Continue typing the prompt. The image path should
appear exactly once, before the text typed after the paste. Paste never submits a command.

For a local shell, use the Android file or its Alpine or Ubuntu mount. For a supported
remote shell, the goal is to upload to the connected computer and insert the path on
that computer. A program such as Codex running there can read the image without a
separate upload step, file picker, or manual filename. Never substitute a phone path
when remote placement is unavailable.

While the image moves, show a small ASCII spinner and measured bytes above the shortcut
bar. Keep the terminal grid stable. Show a separate outcome for each attempt, including
two identical failures. Explain when the file exists but delivery of the path is uncertain.

### Typing and cancellation

- Queue edits behind the paste in arrival order. If Enter arrives during the wait, show
  that it was skipped. Review the line and press Enter again once ready. Never replay a
  pending Enter, including a newline from a keyboard, shortcut or multiline paste.
- Ctrl+C interrupts immediately and cancels pending edits and pastes. A new paste can
  start in the same session. A dictation draft stays available if insertion is busy.
- Keep progress and the oldest unacknowledged result visible together. When the UI
  dismisses that result, show the next. A later text write cannot clear an earlier failure.
- Leaving the terminal cancels queued work. Cancel an in-flight Android provider open,
  close an active stream, remove unfinished files and release keyboard access exactly once.
  A late read error must not replace cancellation. Never replay input across a reconnect.

## Scope of the first change

Keep Android, Alpine and Ubuntu file placement local. Keep Ghost Link text-only.
Extract the contracts, the session-bound state machine and the status display first.
Review remote transfer after this refactor. Defer outbound SSH design until then.
The existing guest SSH listener serves connections into the phone.

## Where each decision belongs

Paths below are relative to the Kotlin package roots and the ghost-link workspace.

| Owner | Contract | Responsibility |
| --- | --- | --- |
| app/ui/input/TerminalPaste.kt | clipboard and keyboard callbacks | Interpret ClipData, request IME access synchronously and release it on every exit. Keep Android URIs here. |
| core/input | PasteContent, PasteCapabilities | Describe the offered content and the kinds of paste a session accepts. Declare capabilities independently of the implementation. |
| core/input/PasteController.kt | paste, observable state, disposal | Admit requests, capture the destination, serialize edits and decide when to submit. |
| core/input/PasteStatus.kt | progress, outcome and dismissal | Own the status transitions and retain distinct notices until consumed. |
| core/input/OrderedTerminal.kt | interactive terminal input | Keep typing and editing keys ordered behind storage. Block early submission. |
| core/input/ImageSource.kt | place and release | Own cancellation of open and read operations and close the borrowed stream once. |
| core/input/PasteContent.kt | store image with progress, return ImagePath | Return a path only after the file is complete. Hide storage layout and protocol from the controller. |
| app/runtime/paste | LocalImageStore | Stream into private storage, enforce the 64 MiB limit, clean partial files and translate paths for guest mounts. |
| core/Terminal.kt, core/input/InputGate.kt, app/runtime/PtyShell.kt, app/link/RemoteTerminal.kt | capture input and report acceptance | Protect the original attachment across disconnects. Preserve terminal paste encoding. |
| app/ui/workspace/TerminalScreen.kt and app/link/LinkedScreen.kt | bind session capabilities and destination | Select dependencies when composing the screen. FocusTerminal has no routing rules. |
| app/ui/input/PasteIndicator.kt | render state | Draw a compact monospace overlay above the keys. Keep animation local to the label. Never write progress to the PTY or resize it. |

The dependency direction is UI to core contracts, with storage and terminal adapters implementing them.
The controller has no Android, SSH, JNI, Compose or filesystem dependencies.

## One state machine

Capture a writable input destination before starting asynchronous work. Keep ordered requests bound to that
destination. A closed gate or new child invalidates outstanding writes even if the session ID is reused.

| Event | Visible state or effect |
| --- | --- |
| No work | Idle |
| Unsupported input, denied permission or invalid source | Show the reason. Never open an unsupported image. |
| Image accepted | Preparing |
| Bytes copied | Show measured bytes and an ASCII spinner. Only show percentages for a reliable total. |
| Storage committed | Submitting the path |
| Input accepted | Path sent to terminal input. This makes no claim about what the foreground program did. |
| Storage failed | Show the reason. Discard partial data and leave input untouched. |
| Input closed after commit | Saved, path not sent. Do not repeat the write. |
| Write interrupted | Delivery unconfirmed. Never assume the write reached the application or replay it. |
| Screen disposed or request cancelled | Cancel pending work, release grants and suppress late insertion. |

Use the same state for feedback and rendering. The view can animate a spinner and hide a finished label.
It must never infer completion from a byte count, timer, or connection indicator.

## Later Ghost Link change

1. Advertise support in the host protocol. Older hosts retain text paste. Bind an authorized
   GhostLinkImageStore only when the paired host declares support.
2. In ghost-link/crates/ghost-link add a reusable bounded file transfer request and streaming codec.
   Keep content type, declared length when known, byte counts and completion separate from PTY frames.
   The current daemon accepts one stream per connection. Use a separate authenticated connection via the
   existing client first. Keep keyboard input, heartbeat and reconnection independent.
3. In ghost-link/bindings/ghost-android bridge a readable descriptor, progress and cancellation.
   LinkAccess owns the unlocked identity. No image payload belongs in terminal input, logs or screen history.
4. In ghost-link/apps/ghostd dispatch after checking pairing, session ownership and generation. Watch revocation.
   Isolate host storage from the request handler and session.rs. The host chooses a private directory and
   unique filename, enforces size and retention limits, and publishes by atomic rename. Return a safe
   absolute path only after commit. Reject client-selected filesystem paths.
5. Add distinct uploading and waiting-for-host states when those events exist. An interrupted final
   acknowledgement leaves the outcome unknown. Never claim a completed upload from bytes sent alone.

## Verification and review

Exercise ordered requests, source errors, capability denial, permission lifetime, unknown lengths, byte
limits, cancellation, failed writes, gate close and reopen, and both Android and guest paths.
Run JVM suites, compile Android tests and run the architecture checks. Exercise real clipboard and PTY
behaviour on an emulator. Before enabling remote transfer, test old hosts, revocation, full disks,
disconnects before and after commit, and typing during a slow upload.

## App behavior suite

[PasteBehaviorTest.kt](../app/src/androidTest/java/dev/local/ghostterm/ui/input/PasteBehaviorTest.kt)
is the single app-level suite. It covers menu paste into a real shell, IME insertion, text-only sessions,
the hardware shortcut, empty clipboard, failed copy, rapid pastes with progress, reconnect, partial write
and screen disposal. Four further cases cover typing and Enter, a failed paste followed by
text, repeated failures and a provider blocked in read. Android ClipData and a FileProvider
URI stand in for a user's clipboard. Failure and
timing cases use controlled destinations. The suite leaves the system clipboard untouched.

The UI binds these components in app/ui/input/PasteBinding.kt. Local screens declare TextAndImages,
linked screens declare TextOnly. The same declaration controls IME advertisement and admission. A real
keyboard grant and a physical phone remain manual checks.
