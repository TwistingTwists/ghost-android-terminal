# Dictate into a terminal

Tap the microphone in the terminal shortcut bar. On first use, download Phonon 2.5 (183 MB), then tap the microphone again and grant microphone access. Phonon is the default and runs offline in 25 languages.

Open **Terminal options → Dictation settings → Phonon backend** to choose how Phonon runs. **C++ (default)** uses the CPU. On Android 10 and later, **Zig / Vulkan (experimental)** uses the GPU when available and falls back to the CPU. Speed and wording can vary by device. Both options use the same installed model and language setting. Wait until transcription finishes before switching. The app remembers your choice across restarts.

To try Whistle, open **Terminal options → Dictation settings** and choose Whistle. Its weights download separately. Use the same mic button with any model and switch back to Phonon in settings. Whistle supports English, German, French, Spanish, Italian, Dutch, and Polish. [Whistle model](https://www.cactuscompute.com/blog/whistle)

On ARM64 devices with dot-product instructions, open **Terminal options → Dictation settings → Cohere Nano Redux**. Tap **Download 175 MB**, wait for **Installed**, then select the engine. For offline setup, choose **Install from file** and select the [pinned model](https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit/resolve/2631330c1dadf86fe153a32ca801e7b550dda504/cohere-nano-redux.bin). The app checks the file size and SHA-256. You can switch back to Phonon at any time.

Redux is experimental. It detects the language on each chunk and can mishear names and short commands. Tap the capsule to check the draft before inserting it. The app uses its own CPU runtime for the [Redux weights](https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit), derived from [Cohere Transcribe 2 Nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano).

For manual Phonon setup, save the model archive to your phone. Tap the microphone, choose **Install from file**, and select the archive. The app verifies the archive before installation. [Phonon 2.5 model archive](https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz)

Tap the microphone and speak. A small capsule above the shortcuts shows that Ghost Terminal is listening and widens to show your latest words. Tap the microphone again to insert the transcript at the terminal cursor. A green rim on the microphone key and a short vibration confirm that the text landed. Press Enter separately to submit a shell command. [Dictation details and attribution](offline-stt-plan.md)

To check a take before it reaches the shell, tap the capsule instead of the microphone. Recording stops and the full transcript opens for review. Edit it if needed, then tap **Insert** or **Discard**. Press Back to cancel an insert while the last words are still being decoded. A take also waits in review if you leave the app before it finishes or if the recording reaches two minutes.

Open **Terminal options → Dictation settings** to add or edit personal aliases. A spoken phrase such as “cube control” is inserted as `kubectl`.

When you edit a draft in review and tap **Insert**, Ghost Terminal saves the latest 500 corrections in a local database. Use **Export JSONL** to save a copy through Android’s file picker or **Clear dictation history** to remove the saved corrections. Microphone recordings stay in memory for transcription.
