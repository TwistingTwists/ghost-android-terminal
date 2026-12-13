# Ghost Terminal 0.23.20 · Release checklist

[Android 0.23.20](../changelog/0.23.20.md) and [Ghost Link 0.23.20](../ghost-link/CHANGELOG.md) ship together. Earlier hosts need a manual install to get the updater.

## Five changes ready to try

| Feature | How to try it | What to check |
| --- | --- | --- |
| IM-002 · Share into Ghost Terminal | Share a screenshot from Photos, switch shells and tap **Paste image**. | Confirm the preview, destination and size. A second share asks before replacement. **Remove** discards the copy. Sharing alone sends nothing. |
| CODE-002 · Host upgrades | Run [ghostd upgrade --check](../ghost-link/README.md#host-updates-and-image-storage-in-02320). | Confirm the version before installation. The updater leaves the daemon running. Finish shells before restarting. The two-hour Linux timer is opt-in. |
| IM-003 · Resume image upload | Interrupt a paste and retry the same image in the original shell on ghostd 0.23.20. | Only missing bytes cross the network. A lost receipt reuses the saved file. Check the line before retrying an uncertain write. Older hosts retain one-shot paste or text-only mode. |
| Image storage | Open **Terminal options → Saved images** for local files. Run `ghostd images` on the host. | Review byte counts. Delete one file on the phone or use `ghostd images --remove NAME` on the host. Private shells also save files. |
| Connection responsiveness | Start the connection recorder and type during a transfer. | Compare idle and transfer delays in the report. Device charge is sampled at start and stop when supported. File traffic slows briefly during typing. |

## What was already there

IM-001 clipboard and keyboard image paste shipped in [0.23.15](../changelog/0.23.15.md). CODE-001 shared navigation shipped in [0.23.16](../changelog/0.23.16.md) and the standard check includes Semguard. [Files](../changelog/0.23.18.md) already supported manual resume for files up to 256 MiB. [Image paste](image-paste.md) keeps its 64 MiB limit.

OPTIMISE-001 stays deferred. The [Android bridge](../ghost-link/bindings/ghost-android/src/lib.rs) dials per attachment and [Files](../ghost-link/bindings/ghost-android/src/files_io.rs) dials separately. Measure two to four active sessions before revisiting pooling.

## Verification

- A host test interrupted a 20 MiB image at 10 MiB, resumed from the checked prefix and simulated a lost path receipt. The next attempt skipped all verified bytes and returned the same file.
- A disposable daemon kept the same shell PID and generation through a fixture upgrade. The offline suite covered a corrupt checksum and rollback. A clean mise install selected the published Apple Silicon 0.23.15 archive.
- The paired emulator verified the image digest and 100 incremental reconnects to PID 20515 without duplicate markers or replayed offline input. For the transfer benchmark, run RemoteImageTest with a fresh imageInvite and `-e load true`. Compare 24 shell markers before and during a 100 MiB upload in logcat. The recorder measures time to the next output, which can arrive before the complete marker.

### Local test results

The 100 MiB upload initially pushed shell marker p95 from 7 ms idle to 504 ms under load. After pacing, three runs measured 5/5, 5/5 and 5/6 ms idle/under load. Each sample had 24 markers on an ARM64 emulator and a Mac host. The test began with a short input burst immediately before the upload. It does not cover a congested cellular link.

A separate sender app shared a PNG with the release APK. Cold launch, keeping the original on a second share, fullscreen paste and deleting the 423-byte copy all passed. The Android suite passed on rerun after one keyboard restore timeout. Linux ARM64 and x86_64 archives passed offline installation, bad checksum rejection and reconnect checks in Docker. The release workflow passed actionlint.

## Physical phone checks

These are verification gaps. Record results separately from implementation status.

- **OnePlus upgrade** — preserve Alpine SSH fingerprint and local shell settings. Connect to both guests concurrently, check shared Zsh edits, distinct keys and independent SSH restarts.
- **Images** — use a real keyboard and Share from Photos. Check the resulting bytes locally and on the Mac and Linux hosts. Include a legacy text-only host.
- **[Travel](ghost-link-travel.md)** — switch Wi-Fi to cellular and back during numbered output. Confirm the same PID, reader position and no repeated input. Interrupt a 100 MiB Files transfer at 40%, restart the app, resume and compare digests. Measure typing latency during transfer, relay recovery and idle battery use.

## Later candidates

[Dictation feedback](dictation-roadmap.md) has a prototype. Check false corrections on paths and flags before enabling it. [Existing tmux and Herdr attachment](ghost-link.md) remains open. The [feature index](features.md) also tracks offline read-aloud, API streaming, cron and inline graphics. Inline rendering is separate from pasting a file path. Private device discovery remains deferred.
