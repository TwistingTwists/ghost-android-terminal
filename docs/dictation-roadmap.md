# Ghost Terminal dictation roadmap

## V0 shipped in 0.18.0

**Terminal options → Dictation settings** has personal aliases, corpus export, and history deletion. Aliases match whole phrases before review. You can edit a draft and tap **Insert** to save the original Phonon transcript, the draft shown in review, and the exact text inserted. **Insert** pastes text at the cursor. Press Enter to submit it to the shell.

Every finished recording is kept, not just the edited ones: an insert, an edited insert, a dismissed draft, and a take that produced no speech each become one row with its audio. The local SQLite database keeps up to 50,000 rows and the audio behind them for 180 days, in app-private storage that Android does not back up. **Export corpus** writes `manifest.jsonl` plus one WAV per recording as a zip; each WAV is the 16-bit mono capture Phonon 2.5 was given, at the rate the microphone opened, which is the sample the encoder actually scored.

Version 0.18.0 adds live subtitles and assembles the draft from completed audio chunks. The OnePlus tests opened review in 186 ms and 207 ms on 21-second and 97-second narrations. Both finished decoding before Stop. [Release APK](https://example.invalid/files/U0AQKN83T5K/F0CRNU5L82C/ghost-terminal-0.18.0-arm64-release.apk) · [OnePlus test notes](../../.local/android-terminal-dictation-2026-12-09/v0-live/test-notes.md)

On the OnePlus CPH2569 running Android 15, version 0.16.3 showed the first draft about 1.3 seconds after Stop and the second about 1.2 seconds after Stop. Both recordings used the same short phrase played through the phone microphone. With Battery Saver active, the screen was awake after 16 seconds of recording and dozed after 17 seconds idle. OxygenOS reported a 10-second minimum screen timeout. The Stop timings are approximate readings from the screen recording.

## V1. Learn from feedback

[Feedback and evaluation plan](experiments/003-dictation-personalization/plans/03-2026-12-09-07-10-39-v1-feedback-and-evaluation.md)

The local `dictation-v1` branch at `82b4cf4` has a Kotlin ranker prototype. Repeated edits confirmed with **Insert** raise a phrase's score. Explicit **Reject** and **Undo learned correction** lower it. In an emulator check, two matching edits taught a correction, Reject suppressed it, and Undo restored the draft before the correction. A follow-up change anchors single-word edits to nearby words so an edit from “Get status” to “git status” doesn't rewrite “Get the current directory.” Unit tests cover that case. The revised ranker still needs a complete run through the app.

1. Rebase the prototype onto V0. Verify that V0's saved corrections and aliases survive the upgrade and that new feedback remains local.
2. Test confirmed edits, Reject, Undo, and ordinary dismissal through review. Test repeated phrases, competing replacements, and conflicts with explicit aliases. Verify that none of these actions submits a command.
3. Use reviewed dictation samples to compare aliases alone with aliases plus the ranker. Count correct fixes and unintended rewrites on examples outside the training set. Include paths, flags, and case-sensitive identifiers before enabling automatic suggestions.

## V2. Test Phonon vocabulary hints

[Vocabulary hint evaluation plan](experiments/003-dictation-personalization/plans/04-2026-12-09-07-10-39-v2-vocabulary-hint-evaluation.md)

Ghost Terminal pins a Phonon 2.5 C runtime whose transcription API has no vocabulary-hint argument. Fermion's published hotword interface documents Phonon-2. A local prototype tested a similar word-piece score bonus in the pinned 2.5 decoder, using the same audio and encoder output with and without the hint. [Pinned Phonon 2.5 API](https://github.com/eschmidbauer/phonon-2.5-c/blob/510e1f77c7d596f36f70c0f4c793c66cc632c7fb/csrc/phonon25.h) · [Fermion hotword documentation](https://www.fermionresearch.com/docs/speech/#hotwords)

The test used six synthesized target clips and four controls. The baseline spelled neither `kubectl` nor `GhostTerm` correctly in the target clips. A score bonus of 2 fixed two `GhostTerm` clips and none of the `kubectl` clips. A bonus of 4 fixed one `kubectl` clip but changed “cube root” to “kube root.” A bonus of 6 inserted `GhostTerm` into a control about the Hydra constellation and corrupted the rest of that transcript. These results cover a small synthetic set.

1. After V1, collect a small set of consented audio clips for errors that still reach review. Include recordings where a hint is absent but a similar-sounding word is present.
2. Compare the same clips with hints on and off. Measure exact spelling of the intended term, changes to surrounding words, false term insertions, and Stop-to-review time on the OnePlus.
3. Add audio hints to the app only if they improve the remaining errors while keeping confusable controls intact and review latency acceptable.

[Current data and handoff checkpoint](experiments/003-dictation-personalization/checkpoints/01-2026-12-09-07-10-39-v0-data-and-handoff.md)
