# Escape-parameter leak: diagnosis

Question: why does Ghost Terminal 0.20.5 show ANSI escape *parameters* (`[0;47;48m`,
`[33;33m`, `[;1:1C`) as literal text on the grid and leave them in the zsh line buffer?

Verdict: **input side**. `paste()` deletes the ESC byte and keeps the rest, so the
parameters reach the shell as ordinary characters, the tty echoes them back, and the
shell then treats them as a command. The VT parser (output side) is not involved — it
was tested and it is clean.

## 1. The defect

`app/src/main/java/dev/local/ghostterm/runtime/PtyShell.kt:97`

```kotlin
override fun paste(text: String) = active {
    val safeText = text.replace("\u001b", "").replace("\u0000", "")
    val payload = if (Native.bracketedPaste(handle)) "\u001b[200~${safeText}\u001b[201~" else safeText
    send(payload.toByteArray())
}
```

Deleting `\u001b` only removes the CSI *introducer*; the final byte and every parameter
survive. `"\u001b[0;47;48m"` becomes `"[0;47;48m"`, which is wrapped as
`ESC[200~[0;47;48mESC[201~`. Bracketed paste guarantees the shell inserts that text
verbatim instead of interpreting it, so the residue is exactly what lands in the line
buffer, gets echoed by the tty, and is then executed as a command.

## 2. Reproduced in a real zsh (macOS, zsh 5.9.2)

    python3 tools/diag/zsh_buffer_probe.py

```
payload (escaped)                bracketed $BUFFER      raw $BUFFER
1;1C                             '1;1C'                 '1;1C'
[1;1C                            '[1;1C'                '[1;1C'
\x1b[0;47;48m                    '\x1b[0;47;48m'        ';47;48m'
\x1b[33;33m                      '\x1b[33;33m'          ';33m'
\x1b[65;33;33M                   '\x1b[65;33;33M'       '5;33;33M'
```

Bracketed paste (`ESC[200~ … ESC[201~`) inserts the payload byte for byte. The app's
payload is the ESC-stripped payload, so the buffer holds `[0;47;48m` — the reported
parameters with an orphan `[` in front. (The raw column shows what ZLE does to an
unwrapped CSI: it swallows `ESC`, `[` and one more byte. That is why some reports show
the parameters with no `[` at all, but the app's paste path never puts ESC on the pty,
so the orphan `[` is what actually reaches the shell.)

## 3. Reproduced end to end on emulator-5556 (0.20.5, build 34)

    adb -s emulator-5556 forward tcp:4739 tcp:4739
    python3 tools/diag/control_probe.py <control token>

```
--- grid after pasting the reported sequences (before Enter) ---
':/data/data/dev.local.ghostterm/files/home $ [65;33;33M[33;33m[0;47;48m[;1:1C'

--- after Enter ---
'/system/bin/sh: [65: inaccessible or not found'
'/system/bin/sh: 33: inaccessible or not found'
'/system/bin/sh: 33M[33: inaccessible or not found'
...
'/system/bin/sh: 1:1Cclear: inaccessible or not found'
```

The grid content is the tty echo of the pasted residue; the renderer draws what the
shell put on the pty.

## 4. Output side ruled out

Two candidates were tested and both are clean.

### 4a. The 8 KiB × 16 chunk loop in `consume()`

`app/src/main/cpp/bridge.cpp:174` reads up to 8192 bytes per `read()` and calls
`ghostty_terminal_vt_write()` once per chunk (line 183). A harness links the *same*
`native-deps/ghostty/arm64-v8a/libghostty-vt.a`:

    NDK=/private/tmp/android-terminal-toolchain/sdk/ndk/28.2.13676358
    $NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang++ \
      -std=c++17 -O1 -fno-emulated-tls -static-libstdc++ \
      -I native-deps/ghostty/include tools/diag/escape_leak.cpp tools/diag/tls_pad.cpp \
      native-deps/ghostty/arm64-v8a/libghostty-vt.a -o escape_leak
    adb -s emulator-5556 push escape_leak /data/local/tmp/escape_leak
    adb -s emulator-5556 shell /data/local/tmp/escape_leak

```
single vt_write, one piece                     chunks=1 row0=[HELLO]   leaks_params=no
split after ESC[33;                            chunks=2 row0=[HELLO]   leaks_params=no
split after ESC[                               chunks=2 row0=[HELLO]   leaks_params=no
split one byte per vt_write                    chunks=17 row0=[HELLO]  leaks_params=no
real-world 8 KiB boundary                      chunks=2 row0=[xxxx…]   leaks_params=no
```

The parser state survives `vt_write` boundaries, so a sequence split across `read()`
chunks is consumed correctly. (`tools/diag/tls_pad.cpp` and `-fno-emulated-tls` are a
link-time workaround: the Zig archive's 8-byte-aligned TLS segment is rejected by
Bionic on arm64 unless the merged segment reaches 64-byte alignment.)

### 4b. `resize` racing `publish()`

Same probe script, 40 lines of SGR-wrapped output while the grid is resized through
`session.resize` (60×20 → 90×24 → 40×12 → …): every row renders as `ROW<n>`, no
parameter glyphs, `leaked param glyphs: []`. The same script shows a two-write split of
`ESC[33;` / `33mSPLIT` through the real app rendering as `SPLIT`, i.e. the production
`consume()` loop is clean too.

## 5. Root cause

`app/src/main/java/dev/local/ghostterm/runtime/PtyShell.kt:98` — the paste sanitiser
removes only `\u001b` (and `\u0000`) from the text and then hands the remainder to the
shell inside a bracketed-paste pair. Removing the escape byte does not remove the
sequence: the parameters and the final byte become plain text that bracketed paste
inserts verbatim. `libghostty-vt` ships the correct primitive for this in
`native-deps/ghostty/include/ghostty/vt/paste.h` (`ghostty_paste_is_safe`,
`ghostty_paste_encode`), which the app does not use — that is the fix site, not the
parser or the chunk loop.

## SSH-drop baseline (experiment 007)

`tools/diag/ssh-drop/` is a separate harness for a different question: what the shipped build does
when the transport under a live session dies (frame hold, reattach, input gate, parser state at the
cut). It drives the app through its control API rather than the parser directly.

    python3 tools/diag/ssh-drop/run_baseline.py --token <token> --run /tmp/gt-a2 --only open,m1

See [ssh-drop/README.md](ssh-drop/README.md) for the phases and the environment notes, and
[finding 01](../../docs/experiments/007-ssh-drop-resume/findings/01-2026-12-11-14-33-56-ssh-drop-baseline-no-reconnect-no-gate-no-reset.md)
for the results.
