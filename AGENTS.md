# Ghost Terminal repository

Android terminal emulator (`core/`, `app/`) plus Rust host bridge (`ghost-link/`).

## Feature development

Follow [the feature development playbook](docs/playbooks/feature-development.md) for every new feature or substantial change:

1. Write a clear user story (`As a ... I should be able to ... if I want to ...`).
2. Write a short architecture overview and verify it via a subagent against [composable primitives](docs/experiments/011-composable-primitives/plans/01-2026-12-16-04-12-27-principles-and-guidelines.md), [deep modules](docs/refactor-deep-modules.md), and [state machines](docs/state-machines.md) before coding.
3. Implement via a subagent with controller-level failure/race tests.
4. Review with `just slop` (`deslop-please`), `just guard` (`semguard`), and [code quality checks](docs/playbooks/code-quality.md).
5. Run `just check` (plus `just check-device` when `androidTest` changes), complete [the release checklist](docs/playbooks/release-checklist.md), and release via `bash ../playbooks/android-terminal-release/release.sh --publish`.

## Commands

Use `just` recipes from `android-terminal/` rather than ad-hoc Gradle invocations (`just doctor` checks JDK/SDK/`deslop-please`/`semguard`):

- `just test`: `:core:test`, `:app:testDebugUnitTest`, and `tools/test_terminal_config_helper.py`
- `just slop`: `deslop-please --lang kotlin`
- `just guard`: `semguard check --format full` (requires `No new violations from ...`; never expand `.semguard/baseline.json` to hide new findings)
- `just check`: release metadata, unit tests, `androidTest` compile, `deslop-please`, and `just guard`
- `just check-device`: run `app/src/androidTest` on a booted device/emulator (`paired` mode tests Ghost Link)
