# GT-19 Guest CLI for Android tools

Open a new Alpine or Ubuntu session after updating the APK. Humans and agents can discover the two commands without credentials. Ghost Terminal also installs [a skill](../app/src/main/assets/ghost-tools-skill.md) under `~/.agents/skills/ghost-tools/SKILL.md` on guest launch.

```sh
ghost-tools list --json
ghost-tools describe config.validate --json
ghost-tools describe dictation.normalize --json
```

## Run the tools

In **Control**, tap **Enable control**. Set `GHOSTTERM_TOKEN` in the invoking shell. For example, in Bash use `read -rs GHOSTTERM_TOKEN`, paste the token, press Enter and run `export GHOSTTERM_TOKEN`. The token also permits reading and controlling sessions. Share it only with trusted programs. Disable Control to revoke it.

```sh
ghost-tools run config.validate
ghost-tools run config.validate ./candidate.toml --json
ghost-tools run dictation.normalize --text 'cube control get pods'
ghost-tools run dictation.normalize --stdin --json < draft.txt
```

- **config.validate** uses the existing [config helper](../app/src/main/assets/ghost-terminal-config) and the app's TOML parser. Omit the file to read `terminal.toml` from disk, or validate defaults if it is missing. The file may differ from the running settings. Check `.result.active` for activation status and `ghost-terminal-config show` for the settings in use. A candidate leaves active settings and history alone. JSON contains `.result.valid` and `.result.problems` with line numbers and severity.
- **dictation.normalize** requires **Control → Allow dictation normalization** for the current token. The switch defaults to off and resets when Control stops. Anyone with the grant can infer personal aliases. Text defaults to stdin. The app applies the same single-line formatting and phrase replacements as the review draft. With “cube control” mapped to “kubectl”, the example prints `kubectl get pods`. JSON contains `.result.text`. Treat it as data. The tool never inserts text, records audio or saves corrections.

Normalization accepts up to 8192 UTF-16 units per call. Both normalization and staged config validation use jq, installed by guest setup. Exit 0 means success, 1 means invalid TOML, 2 means incorrect usage, oversized input or a failed stdin read, and 3 means the tool could not complete the request. Errors go to stderr.

## Deferred design for file transcription

Everything below is an earlier proposal. File transcription, background jobs and MCP are outside the implemented CLI. A remote Ghost Link process has a different filesystem and no implicit access to the phone.

### First user story

“I have an hour-long meeting in Downloads. Transcribe it with the model I picked on my phone and put the result in my project.”

```sh
ghost-tools list --json
ghost-tools describe audio.transcribe --json
ghost-tools run audio.transcribe --input "/mnt/phone/Download/team sync.m4a" --output ./meeting.txt
```

That example uses Alpine with phone storage granted and mounted (GT-7). Both guests support files in their own home. Resolve relative paths against the invoking directory. For MCP require absolute guest paths because the server may start elsewhere.

The CLI waits by default. Print progress to stderr and one JSON result to stdout. Return nonzero on failure. With `--async`, return a job ID immediately after preflight. Support `ghost-tools status ID` and `ghost-tools cancel ID`. An illustrative completion looks like this.

```json
{"state":"succeeded","tool":"audio.transcribe","engine":"whistle","duration_ms":3600000,"output":"/root/project/meeting.txt","bytes":41856,"aliases_applied":true}
```

Write the UTF-8 transcript to the requested file. Keep transcript content out of logs, job metadata and model context. Treat it as untrusted text when read. Never insert or execute it.

### How agents find the tool

1. Mount one self-contained guest executable at `/usr/local/bin/ghost-tools` through [LocalShells](../app/src/main/java/dev/local/ghostterm/runtime/LocalShells.kt). Ship a short `~/.agents/skills/ghost-tools/SKILL.md` via [GuestTools](../app/src/main/java/dev/local/ghostterm/runtime/GuestTools.kt), following GT-17. Include trigger phrases, the example above and error recovery. Install on existing guests at next launch. Advertise the command in guest setup help.
2. Ship one versioned manifest with tool IDs, descriptions, JSON input and result schemas, side effects, required grants and examples. Merge live availability from Android at list time. Show disabled tools with a reason and setup action, even if the phone service is offline. Never list personal aliases or filenames. Validate requests again in the app.
3. Expose the same manifest through `ghost-tools mcp` over stdio. Provide a copyable registration command under Control, following the [PiG setup](../README.md#search-the-demo-catalog-with-pig). Proposed command is `pig mcp add ghost-tools --exposure direct -- /usr/local/bin/ghost-tools mcp`. Once registered, clients see `audio_transcribe`, `job_status` and `job_cancel` via `tools/list`. Map explicit MCP names to CLI IDs. MCP starts asynchronously so a request never needs to last an hour. A new MCP process can query the same guest worker.
4. An agent with shell access can use the CLI without MCP. Agents that read neither skills nor registered tools need an explicit instruction to run `ghost-tools list --json`. Do not silently edit agent configurations.

### One file job from start to finish

**Authority.** Add a user-controlled file transcription switch in Control, off initially. Explain that any process in these guests, including one reached through guest SSH, can use the enabled model and infer personal replacements. Offer a separate alias grant. If aliases exist and access is withheld, require explicit `--raw` or return `aliases_disabled`. Default to the review draft when allowed. No microphone, Accessibility, broad terminal Control token or new storage grant is needed.

**Paths.** The guest worker owns file access. Open a readable regular input once, reject devices, pipes and symlinks, and retain its descriptor. Open the destination parent directory and create a private exclusive temporary sibling before inference. Reject existing destinations including dangling links, missing parents and input/output collisions. Use directory-relative operations with no symlink traversal. Check actual creation, since a writable flag alone cannot establish access. Preflight no-replace publication support on the destination mount. If unsupported, suggest a guest-home output. Never fall back to truncating the target.

**Transport.** Give GT-19 a separate local Unix socket owned by the app while terminal service is active. Reuse the same-UID check in [LocalBridgeSocket](../app/src/main/java/dev/local/ghostterm/bridge/LocalBridgeSocket.kt) on both ends. UID identifies the app, not individual agents. Enforce the switch per request and cancel on revocation. Keep GT-6 and the demo catalog independent. Send a bounded versioned header and a read-only input descriptor via SCM_RIGHTS. Verify descriptor type, mode and size on receipt. Android never opens guest-supplied paths. Return framed progress, text and terminal status on the connection. Test descriptor passing under PRoot first. If unavailable, stream bounded blocks into a quota-limited private seekable cache and delete on exit.

**Audio.** Decode one audio track incrementally using Android MediaExtractor and MediaCodec, downmix to mono PCM16 and retain the decoded sample rate for the existing engine conversion. Target PCM WAV and AAC in M4A first. Advertise only tested combinations. Reject unsupported, corrupt or changing formats explicitly. Feed approximately 20 ms frames into the existing pause-aware [DictationChunks](../app/src/main/java/dev/local/ghostterm/runtime/dictation/DictationChunks.kt), respect remaining capacity and flush once at EOF. Widen cumulative sample positions to Long before testing multi-hour files. At 48 kHz an Int overflows after about 12.4 hours.

**Shared processing.** Extract a reusable recognition and draft builder from [DictationController](../core/src/main/kotlin/dev/local/ghostterm/core/dictation/DictationController.kt). Keep the mic's 120-second limit, preview, audio archive, review and correction writes on the human path. File jobs pull one chunk at a time instead of filling the controller's unlimited channel. Skip all-zero PCM, trim and join nonblank results with spaces, normalize to one line and apply the same longest-phrase alias rules across chunk boundaries. Snapshot aliases once. Keep only text up to a documented initial 8 MiB cap, fail explicitly above it and never truncate. Return `no_speech` for blank recognition. No recordings or correction rows from file jobs.

**Model lifetime.** Acquire the effective model ID and transcriber together under the [DictationEngines](../app/src/main/java/dev/local/ghostterm/runtime/dictation/DictationEngines.kt) lock. Honor the existing fallback and report the actual engine. Return `model_missing` with the Dictation settings action when unavailable. Never auto-download. Hold one engine through completion, release in finally. Today activity visibility closes even held models. Add an explicit file-job hold independent of activity visibility while [TerminalService](../app/src/main/java/dev/local/ghostterm/launcher/TerminalService.kt) is active. Show progress and Cancel in the notification. Allow one file job, return `busy` for a second, and give mic work priority between inference calls.

**Completion.** A guest worker survives the initiating CLI or MCP request, owns the connection and temporary file, and records private job state under a random ID. Report processed audio time even when total duration is unknown. Flush and close output, then publish atomically without replacement. Mark success only after publication. On cancellation, service stop, disconnect, decoder failure or disk full, close descriptors, release the model and remove partial files. Reconcile abandoned jobs as interrupted on next launch, cleaning only worker-owned temporary files. No automatic restart. A cancellation after publication returns the completed result.

### Build and verify in order

1. Prove the guest boundary on an ARM64 device with a stub that returns fixed text. Test both guests, a mounted Alpine input, spaces, Unicode, unwritable parents, symlinks, a racing destination creator and service revocation. A rejected output must cause zero inference calls.
2. Extract the shared recognition code with existing mic tests green. Replay identical PCM frames through both paths with a deterministic transcriber. Compare the exact review text including a split alias, silence and the final partial chunk. Repeat with each installed model.
3. Run a 60-minute M4A with known speech near the beginning, middle and end. Measure peak memory against a short run, verify bounded PCM buffering and end-of-file speech. Switch engines, dictate, lock the phone, cancel, fill the destination and kill the worker in separate runs. Verify cleanup and that the next job succeeds.
4. Test fresh and upgraded guests. Have a shell agent and a registered MCP client independently discover the schema, start a job, reconnect, poll and read the saved file. Check missing-model guidance and that disabling transcription blocks direct socket requests too. Run `just check` before shipping.
