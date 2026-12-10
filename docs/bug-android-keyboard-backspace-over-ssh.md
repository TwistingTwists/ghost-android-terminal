# Backspace fails over SSH with some Android keyboards

Fixed in the working tree on 2026-12-10; not released yet. Reported 2026-12-10.

Ghost Terminal handled input poorly with Android keyboards other than Gboard. Backspace was the
clearest symptom, and an SSH session is where it showed. The app now forwards the text a keyboard
stages as it is typed and turns every delete request into a Backspace key.

## What was wrong

Android keyboards submit text, edit text still being composed, or ask for a deletion through an
`InputConnection`. Two paths lost the deletion:

1. `deleteSurroundingTextInCodePoints` has its own AOSP implementation. `TerminalView` only
   overrode `deleteSurroundingText`, so a keyboard that counts in code points reached
   `BaseInputConnection`, which deletes from the local buffer. With an empty buffer it deletes
   nothing, returns `true`, and no key reaches the PTY. [BaseInputConnection](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/inputmethod/BaseInputConnection.java)
2. Composing text from `setComposingText` stayed in the local buffer and never reached the shell.
   A backward delete while that buffer held the word ran the base implementation, which "ignores
   the composing text" by widening the range to the whole composition. The word shrank locally,
   the shell saw nothing.

Gboard with `TYPE_TEXT_FLAG_NO_SUGGESTIONS` commits one character at a time, so it never touched
either path. HeliBoard 4.2 and FUTO 0.1.30 also commit per character and already worked.

## Fix

`TerminalComposition` ([source](../app/src/main/java/dev/local/ghostterm/ui/input/TerminalComposition.kt))
tracks what the terminal already received. `TerminalView` sends the new tail of a composing word as
it is typed, sends only the missing text on commit (autocorrect retypes the corrected tail), and
turns `deleteSurroundingText` and `deleteSurroundingTextInCodePoints` into Backspace and Delete
keys. The local buffer is no longer the source of truth, so a staged word cannot absorb a delete.

## How input reaches SSH

```text
Android keyboard -> Ghost Terminal -> local PTY -> SSH -> remote PTY
```

The SSH client forwards terminal bytes to the remote session. The encoder emits `0x7f` for
Backspace unless the terminal turns on DEC mode 67 (backarrow key), which `0x08` follows. If the
apps still disagree, the remote `stty erase` and shell key binding are the next thing to check.
[SSH session data transfer](https://www.rfc-editor.org/rfc/rfc4254.html#section-6.6) ·
[Linux terminal erase behavior](https://man7.org/linux/man-pages/man3/termios.3.html)

## Evidence

Unit tests cover Gboard's per-character commit, a growing composing word, backspace during that
word, autocorrect, a changed prefix, deletions larger than the staged word, forward delete, the
64-key clamp, and emoji that must cost one backspace.
[Tests](../app/src/test/java/dev/local/ghostterm/ui/input/TerminalCompositionTest.kt)

On the Android 15 emulator, a probe IME sent the callbacks that break the old code. With the line
at `XYZ` and 0.20.2 installed:

| Probe call | 0.20.2 | Fixed |
| --- | --- | --- |
| `setComposingText("abc")`, then `deleteSurroundingText(1, 0)` | line unchanged | `XYZabc`, then `XYZab` |
| `deleteSurroundingTextInCodePoints(1, 0)` | line unchanged | `XYZab`, then `XYZa` |

Gboard, HeliBoard 4.2 and FUTO 0.1.30 typed `abc` and erased one character at the Android shell
prompt with the fixed build, and Gboard and HeliBoard did the same with 0.20.2.

## Still open

- The keyboard from the original report is unnamed; the probe confirms the mechanism, not that
  keyboard. Reproduce with it once it is known.
- Nothing separates local and remote shells yet. A failing remote prompt whose local prompt is
  fine points at the remote erase setting rather than at Ghost Terminal.
