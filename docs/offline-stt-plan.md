# Offline dictation for Ghost Terminal

A microphone button on the bottom bar lets the user dictate into the active terminal. Audio stays on the phone. The first model is Fermion Research's multilingual Phonon 2.5, which detects the spoken language automatically. [Phonon 2.5 model card](https://huggingface.co/FermionResearch/Phonon-2.5)

## What the user does

1. Tap **Dictate**. On first use, download the model, then tap **Dictate** again to grant microphone permission and record. The microphone button is reachable with the keyboard open and in fullscreen.
2. Speak, then tap **Stop**. Show a recording indicator once the microphone is capturing. Release the microphone immediately on Stop, and show **Transcribing** with a Cancel action while the model finishes.
3. Review or edit the transcript. **Insert** pastes it once at the cursor of the session that started dictation. **Discard** returns to the terminal. Enter remains a separate action. The same interaction works for a shell prompt, an editor, or a terminal chat client.

Use an editable single-line draft for the first release. Normalize newlines and tabs to spaces and remove control characters before insertion, including in edited text. This matters for shells with bracketed paste disabled. The destination program retains its normal paste behavior. Empty or silent recordings return to idle with “No speech detected.” Keep a draft intact if insertion fails.

## What to take from Handy

The local Handy checkout at revision `4a15bd4` separates capture, model installation, and transcription. Its catalog associates each model with an engine type, files, languages, and download metadata. The transcription manager loads the corresponding runtime and exposes one transcription operation over audio samples. Its custom-file discovery specifically recognizes Whisper GGML files. Supporting another model family requires a compatible decoder and its assets. [Model catalog and imports](../../../../Downloads/experiments/2026-06/handy/src-tauri/src/managers/model.rs) · [Engine dispatch](../../../../Downloads/experiments/2026-06/handy/src-tauri/src/managers/transcription.rs) · [Audio capture](../../../../Downloads/experiments/2026-06/handy/src-tauri/src/managers/audio.rs)

## Android implementation

- **Capture.** A foreground dictation controller owns Android AudioRecord, the current session ID and a unique recording ID. Capture mono PCM 16-bit, resampling to 16 kHz if the device requires a different rate. Bound each recording, initially to 60 seconds. At the limit, stop capture and transcribe what was recorded. Release the recorder on every exit. Keep audio out of logs and out of any file the user did not pick. Phonon 2.5 resamples the capture to its own 16 kHz itself, so the samples written to the archive are exactly the ones the encoder was given.
- **Recognition.** `PhononModel` loads the model while the first mic recording is in progress. Later recordings reuse it while Ghost Terminal is visible. The app closes the model in the background after any in-flight inference finishes. Capture and inference run off the main thread. Cancelling discards the result if the native call is still running. [Pinned C runtime](https://github.com/eschmidbauer/phonon-2.5-c/tree/510e1f77c7d596f36f70c0f4c793c66cc632c7fb)
- **Model installation.** The app downloads one pinned 183 MB archive, verifies its SHA-256, and moves the extracted files into app-private storage. The model uses 255 MB after installation and about 440 MB during setup. The archive re-encodes Fermion Research's Phonon 2.5 weights, derived from NVIDIA's Parakeet TDT 0.6B v3, under CC BY 4.0. [Archive and attribution](https://huggingface.co/eschmidbauer/phonon-2.5-c/blob/d137463efa79e61f8eecd528fe3760f53af5a1f5/NOTICE)
- **Terminal integration.** Keep the microphone control fixed beside the scrollable key row in FocusTerminal. Only Insert calls TerminalSession.paste. Cancel capture or inference on backgrounding, leaving the terminal, switching sessions, or closing the originating session. Ignore a late result even if the user has already started another recording. If microphone access is denied or revoked, keep keyboard input available. [Terminal UI](../app/src/main/java/dev/local/ghostterm/ui/FocusTerminal.kt) · [Session paste](../app/src/main/java/dev/local/ghostterm/runtime/PtyShell.kt)

## Release checks

On a physical ARM64 phone in airplane mode, dictate short commands, flags, file paths, identifiers, noisy speech, and silence. Measure stop-to-draft latency and peak memory. Check microphone denial, cancellation during transcription, session changes, and rapid stop and restart. Verify Insert sends the reviewed text once and Enter sends it to the shell, with bracketed paste both on and off. Cancel a model download and confirm a retry can complete setup.
