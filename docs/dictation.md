# Dictate into a terminal

**For English without a download**, open **Terminal options → Dictation settings → Miskal EN-LM**. Tap the microphone in the terminal shortcut bar and grant microphone access. Ghost Terminal remembers your choice. The built-in Rust engine runs on the CPU, using the English acoustic model and its external language model. It writes lowercase text without punctuation and spells out numbers. Review commands carefully, especially short ones.

**For live English previews with TinyASR**, open **Terminal options → Dictation settings**. Under **TinyASR English**, tap **Download 35.3 MB**. Once the download finishes, select **TinyASR English**. Installing it leaves your current choice in place until you select it. You can switch back in the same menu.

TinyASR updates the preview as you speak and transcribes the full recording again when you stop. The wording can change during this second pass. Tap the capsule to review before inserting, especially when dictating commands. TinyASR runs offline after setup and always recognizes English, regardless of the Phonon language setting.

**Phonon 2.5** remains the default and runs offline in 25 languages. With Phonon selected, tap the microphone to download its weights (183 MB), then tap again and grant microphone access.

Open **Terminal options → Dictation settings → Phonon backend** to choose how Phonon runs. **C++ (default)** uses the CPU. On Android 10 and later, **Zig / Vulkan (experimental)** uses the GPU when available and falls back to the CPU. Speed and wording can vary by device. Both options use the same installed model and language setting. Wait until transcription finishes before switching. The app remembers your choice across restarts.


For manual Phonon setup, save the model archive to your phone. Tap the microphone, choose **Install from file**, and select the archive. The app verifies the archive before installation. [Phonon 2.5 model archive](https://huggingface.co/eschmidbauer/phonon-2.5-c/resolve/d137463efa79e61f8eecd528fe3760f53af5a1f5/phonon-2.5-c-weights-v1.tar.gz)

Tap the microphone and speak. A small capsule above the shortcuts shows that Ghost Terminal is listening and widens to show your latest words. Tap the microphone again to insert the transcript at the terminal cursor. A green rim on the microphone key and a short vibration confirm that the text landed. Press Enter separately to submit a shell command. [Dictation details and attribution](offline-stt-plan.md)

To check a take before it reaches the shell, tap the capsule instead of the microphone. Recording stops and the full transcript opens for review. Edit it if needed, then tap **Insert** or **Discard**. Press Back to cancel an insert while the last words are still being decoded. A take also waits in review if you leave the app before it finishes or if the recording reaches two minutes.

Open **Terminal options → Dictation settings** to add or edit personal aliases. A spoken phrase such as “cube control” is inserted as `kubectl`.

When you edit a draft in review and tap **Insert**, Ghost Terminal saves corrections in a local database. Use **Export corpus** to save a copy through Android’s file picker or **Clear dictation history** to remove the saved corrections. Recordings are stored locally with dictation history. Export includes audio, so treat the archive as private.
