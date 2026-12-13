# Image paste in Ghost Terminal

Paste once. The terminal should receive a path that the program running there can read.
A successful copy and successful submission of the path are separate facts.

## Sharing and resuming in 0.23.20

Share one image into Ghost Terminal. The phone stages a private copy and a thumbnail. Switching terminals leaves it pending. Tap **Paste image** to send it to the displayed destination. A second share asks before replacing the first. Closing the activity or losing its process can require sharing again.

Linked hosts that advertise sync flag 8 use the verified Files protocol on a separate connection. The checkpoint is scoped to device, live shell generation, content digest and extension. A retry reads the source again locally but sends only missing bytes. A completed transfer can reuse its path. A user must request every insertion. When delivery is uncertain, inspect the current line before retrying. Use **Saved images** for phone cleanup and [host image management](../ghost-link/README.md#host-updates-and-image-storage-in-02320) for remote copies.

## What the user should experience

Copy a screenshot on Android. In Ghost Terminal, tap Paste, use Ctrl-Shift-V, or choose
the image from a compatible keyboard. Continue typing the prompt. The image path should
appear exactly once, before the text typed after the paste. Paste never submits a command.

For a local shell, use the Android file or its Alpine or Ubuntu mount. For a supported
remote shell, Ghost uploads to the connected computer and inserts the path on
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
  close an active stream, remove temporary phone files and release keyboard access exactly once.
  A late read error must not replace cancellation. Never replay input across a reconnect.

## Where the file goes

Android, Alpine and Ubuntu keep their original local storage. A paired Ghost Link host
that advertises image support receives a copy over a separate authenticated connection.
An SSH command typed into a local shell does not change the paste destination.
Older Ghost Link hosts continue to accept text only.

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
| app/link/files/GhostLinkImageStore.kt | GhostLinkImageStore | Stream the source through a bounded socket, cancel on disposal and wait for the host receipt. |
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
| Upload in progress | Show bytes passed to the upload worker. Wait for the host after the provider finishes. |
| Missing receipt | Upload unconfirmed. Never insert or retry the path. |
| Storage committed | Submitting the path |
| Input accepted | Path sent to terminal input. This makes no claim about what the foreground program did. |
| Storage failed | Show the reason. Keep only resumable host checkpoints and leave input untouched. |
| Input closed after commit | Saved, path not sent. Do not repeat the write. |
| Write interrupted | Delivery unconfirmed. Never assume the write reached the application or replay it. |
| Screen disposed or request cancelled | Cancel pending work, release grants and suppress late insertion. |

Use the same state for feedback and rendering. The view can animate a spinner and hide a finished label.
It must never infer completion from a byte count, timer, or connection indicator.

## Legacy Ghost Link image protocol (flag 4 only)

1. The phone opts in with `Sync.images`. The host responds with bit 4 in the sync flags byte.
   Bits 1 and 2 still indicate a history gap or truncation. Without the new flag, Android
   declines images before acquiring a keyboard grant.
2. The [Android store](../app/src/main/java/dev/local/ghostterm/link/files/GhostLinkImageStore.kt)
   streams 32 KiB chunks from the provider. The JNI worker reuses the unlocked Iroh endpoint
   and dials a separate connection. The terminal keeps its original stream and keyboard.
3. An upload offer identifies the session, its generation and the extension. The host
   checks device approval, ownership and the live generation, watches revocation and checks
   again before publication. No remote filename or URI is accepted.
4. The [stream codec](../ghost-link/crates/ghost-link/src/upload.rs) borrows the BLAKE3
   content identity used by [Iroh Blobs](https://docs.rs/iroh-blobs/0.105.0/iroh_blobs/).
   Ghost can read a non-seekable image in one pass. It sends the final byte count and digest
   in an explicit finish frame and checks them before publication. This is a Ghost-specific
   push protocol. It has no general blob-serving endpoint, range resume or persistent phone cache.
   The transport authenticates the peer. The digest verifies the transferred bytes.
5. [Host storage](../ghost-link/apps/ghostd/src/images.rs) stages a private file in
   `$GHOST_LINK_HOME/pasted-images` (normally `~/.ghost-link/pasted-images`). One upload at
   a time, 180 seconds per transfer, 1 byte to 64 MiB per image. Committed files stay until
   manually removed. New uploads are refused above 256 MiB or 256 files. The host directory
   must have a safe absolute path without spaces or shell metacharacters. The extension is
   metadata. Ghost does not decode or transcode the image.
6. A successful save returns the generated absolute path. The original attachment must still
   accept input before Android inserts the path. No automatic Enter. Cancelling after the host
   commits may leave a saved file. No paste is replayed. The connection recorder omits the
   image and its path. The foreground program may echo the inserted path into terminal history.

## Verification and review

Exercise ordered requests, source errors, capability denial, permission lifetime, unknown lengths, byte
limits, cancellation, failed writes, gate close and reopen, and both Android and guest paths.
Run JVM suites, compile Android tests and run the architecture checks. Exercise real clipboard and PTY
behaviour on an emulator. Test old hosts, revocation, quota and disk failures, disconnects before and after
commit, and typing during a slow upload. For [RemoteImageTest](../app/src/androidTest/java/dev/local/ghostterm/link/RemoteImageTest.kt),
start a disposable emulator-mode daemon as described in the [host guide](../ghost-link/README.md).
Pass `-e imageInvite INVITATION`, compare the RemoteImageTest device ID with the pending request
and approve it only in this test home. Add `-e legacy true` when testing an older host.
The new-host test compares the PNG against a SHA-256 digest computed with the host's shasum.

## App behavior suite

[PasteBehaviorTest.kt](../app/src/androidTest/java/dev/local/ghostterm/ui/input/PasteBehaviorTest.kt)
covers menu paste into a real shell, IME insertion, text-only sessions,
the hardware shortcut, empty clipboard, failed copy, rapid pastes with progress, reconnect, partial write
and screen disposal. Four further cases cover typing and Enter, a failed paste followed by
text, repeated failures and a provider blocked in read. Android ClipData and a FileProvider
URI stand in for a user's clipboard. Failure and
timing cases use controlled destinations. The suite leaves the system clipboard untouched.

The UI binds these components in app/ui/input/PasteBinding.kt. Local screens declare TextAndImages.
Linked screens use the negotiated capability. The same declaration controls IME advertisement and admission. A real
keyboard grant and a physical phone remain manual checks.
