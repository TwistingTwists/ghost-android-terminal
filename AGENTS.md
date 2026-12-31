# Ghost Terminal repository

Android terminal emulator (`core/`, `app/`) plus Rust host bridge (`ghost-link/`).

## Feature development

Follow [the feature development playbook](docs/playbooks/feature-development.md) for every new feature or substantial change:

1. Write a clear user story (`As a ... I should be able to ... if I want to ...`).
2. Write a short architecture overview and verify it via a subagent against [deep modules](docs/refactor-deep-modules.md) and [state machines](docs/state-machines.md) before coding.
3. Implement via a subagent with controller-level failure/race tests.
4. Review with `just slop` (`deslop-please`), `just guard` (`semguard`), and [code quality checks](docs/playbooks/code-quality.md).
5. Run `just check` (plus `apksim` smoke/tests and `just check-device` when native/PTY/PRoot `androidTest` changes), complete [the release checklist](docs/playbooks/release-checklist.md), and build/publish via the workspace release playbook ([`../playbooks/android-terminal-release/AGENTS.md`](../playbooks/android-terminal-release/AGENTS.md) / `release.sh`) or `just preview` / `just release`.

## Release workflow

Follow [the release checklist](docs/playbooks/release-checklist.md) and, inside the workspace, [the deterministic release playbook](../playbooks/android-terminal-release/AGENTS.md) (`bash ../playbooks/android-terminal-release/release.sh --publish`):

- Default smoke & fast instrumentation run on `apksim` (`bash ../playbooks/android-terminal-apksim/apksim-test.sh smoke --no-build`, `test --no-build`, and `smoke --no-build --release`) with no booted emulator required; pass `--emulator` to `release.sh` or run `just check-device` when verifying local PTY (`PtyShell`), PRoot Alpine/Ubuntu shells, socket-pair, or `FileObserver` paths.
- Before bumping, check both `git tag --list 'v*'` and GitHub Releases (`gh release list`), author `changelog/<next>.md`, regenerate `CHANGELOG.md` via `./tools/check-release --write-index`, and verify `./tools/check-release --target <next>`.

## Commands

Use `just` recipes from `android-terminal/` rather than ad-hoc Gradle invocations (`just doctor` checks JDK/SDK/`deslop-please`/`semguard`):

- `just test`: `:core:test`, `:app:testDebugUnitTest`, and `tools/test_terminal_config_helper.py`
- `just slop`: Kotlin deslop at the project root and Rust deslop in `ghost-link/`
- `just guard`: `semguard check --format full` (requires `No new violations from ...`; never expand `.semguard/baseline.json` to hide new findings)
- `just check`: release metadata, unit tests, `androidTest` compile, `deslop-please`, and `just guard`
- `just check-device`: run `app/src/androidTest` on a booted device/emulator (`paired` mode tests Ghost Link)
