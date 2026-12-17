# Feature development in Ghost Terminal

Follow these five stages for any new feature or substantial change in `android-terminal/`.
Design from the user journey, keep interfaces narrow, and reuse existing primitives before adding new ones.

## 1. Clear user story

Write the story before looking at code or designing modules:

- **Format:** `As a <user>, I should be able to <action/capability>, if I want to <goal/outcome>.`
- **Failure and boundary cases:** State what happens on cancel, offline/disconnect, backgrounding, rotation, invalid input, and repeated triggers.
- **Non-goals:** Name what this feature intentionally does not build.

## 2. Short architecture overview (verified via subagent)

Write a brief architecture note answering these questions in order:

1. **Journey to layers:** Map what lives in UI (presentation/gestures), Feature (user outcome), and Primitives / State Machines (capabilities & invariants). Keep `core/` free of Android and arrows pointing one way (`ui -> ports <- runtime`).
2. **Existing primitives reused:** List the exact primitives this feature composes (for example `TransferChannel`, `VerifiedCopy`, `KeyboardGate`, `ForegroundLabel`, `HistoryPrivacy`, `HistoryCheckpoints`, `PtyShell`, `ghost-rsh`, `ghost-tools`).
3. **New-primitive gate:**
   - Does this feature need to invent any new primitive?
   - **Are you sure?** Check whether an existing primitive already owns the mechanism and only a feature-layer product decision differs. Do not add a primitive for a one-off workflow.
   - **If yes, verify composability:** Define how the new primitive fits the current primitives abstraction layer:
     - Exposes intent (commands, observable state, actionable outcomes); hides threads, file descriptors, sentinels, and error-string parsing.
     - Isolates its state machine (state owns transient payloads, terminal states stay terminal, attempt IDs guard async replies, rollback is specified for in-progress states).
     - Gives every resource one owner and stops work/polling when unconsumed.
     - Passes the litmus test: *Can the next feature reuse this guarantee without learning how it works?*

**Subagent verification gate:** Before writing implementation code, send the user story and architecture overview to a read-only review subagent to check adherence against:
- [Composable primitives principles and guidelines](../experiments/011-composable-primitives/plans/01-2026-12-16-04-12-27-principles-and-guidelines.md)
- [Deep-module design notes](../refactor-deep-modules.md)
- [Terminal lifecycle state machines](../state-machines.md)
- [Explicit state machines learning](../learnings/2026-12-15-explicit-state-machines-recall-and-precision.md)

Resolve any leaked decisions, widened interfaces, or unjustified new primitives before proceeding.

## 3. Code implementation via subagent

Delegate implementation to an implementation subagent with:
- The approved user story and architecture overview.
- Explicit module/file ownership and primitive boundaries.
- Testing requirements: test through the highest useful interface plus focused controller tests covering failure, cancellation, stale callbacks, and lock boundaries (never test only extracted enum helpers).
- Documentation requirements: add a plain-ASCII transition diagram in KDoc above any new/changed state machine and update `docs/state-machines.md` if lifecycles changed.

## 4. Review (`semguard` + `deslop-please`)

Run the automated gates from `android-terminal/`:

```sh
just slop
just guard
```

Verify all of the following:
- `just slop` (`deslop-please --lang kotlin`) scans Kotlin and exits 0 with zero diagnostics (`tangle`, `module-cycle`, `field-leak`, `shallow-module`, `wide-directory`, `long-file`, `time-in-test`). Never expand allowlists or shuffle code just to silence a rule.
- `just guard` (`semguard check --format full`) prints `No new violations from ...`. Do not add to `.semguard/baseline.json` to mask new warnings or errors.
- Manual checks from [code quality review](code-quality.md):
  - `kotlin/catch-cancellation` (broad catches/`runCatching` rethrow `CancellationException`).
  - `structure/no-test-code-in-production` (no production imports of test sources).
  - Check for cycles missed by gates if packages/files were restructured (`semguard facts --no-cache scc scc_member` and `jdeps`).
  - Trace ownership, lifetime, partial success, and boundary behavior end to end.

## 5. Check, release, and publish

1. **Changelog:** Author `changelog/<next>.md` (`- Released:`, `- Version code:`, `- Features: GT-*`, `## Notes` with first bullet under 80 chars), run `./tools/check-release --write-index`, and commit `changelog/<next>.md` + `CHANGELOG.md` on `main`.
2. **Full pre-release check:** Run `just check` (runs `tools/check-release`, config helper tests, `:core:test`, `:app:testDebugUnitTest`, `:app:assembleDebugAndroidTest`, `deslop-please`, and `just guard`). If `app/src/androidTest` changed, also run `just check-device` (or `just check-device paired`).
3. **Device checklist:** Complete the relevant verification items in [release checklist](release-checklist.md).
4. **Release & publish:** From the parent workspace root with a booted emulator running:
   ```sh
   bash playbooks/android-terminal-release/release.sh --publish
   ```
   (Use `bash playbooks/android-terminal-release/ship.sh` when merging feature branches + a changelog draft onto `main`.)
   Verify the emulator smoke test passes, the signed ARM64 APK uploads to Slack, and the release commit + `v<version>` tag are created cleanly.
