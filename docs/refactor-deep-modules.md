# Split Ghost Terminal into deep modules

The app already has good seams in `search/` and `core/`. The remaining code carries several concerns
at once, so a change to one of them edits four files. This note lists those concerns, then proposes
ports, strategies, and deeper modules that hold each one in one place. It closes with an order of
work where every step keeps the app shippable.

## What `deslop-please` reports

`deslop-please` is the architectural linter that enforces *A Philosophy of Software Design*: deep
modules and narrow interfaces. Its released binary does not read Kotlin yet, so build `main`:

```sh
cargo build --release   # src/treesitter/lang/jvm/ adds Java and Kotlin
deslop-please --lang kotlin
```

Run against this checkout, it reports 2 errors.

| Lint | Finding | Where |
| --- | --- | --- |
| `tangle` | `TerminalApp`, `TerminalService`, `MainActivity`, `FocusTerminal`, `TerminalDictation`, `DictationButton`, `DictationSubtitle` and `rememberTerminalDictation` know each other in a circle across 2 modules | `TerminalApp.kt:70` |
| `field-leak` | `AlpineSetup` reaches into `DistroStore::installations` to wait for an install | `AlpineSetup.kt:75` |

Those two are the visible end of the problem. The linter reads knowledge between things, so it
reports cycles and leaked fields. It does not see a concern that is *copied* into four files, or a
public surface that is wider than the interface needs, which is most of what follows. Its layout
lints are also quiet because the thresholds sit above today's numbers: `wide-directory` fires at 15
members and `ui/` holds 11 files, `long-file` fires at 2000 lines and `MainActivity.kt` is 976.

## The concerns that cut files

| Concern | Where it lives today | What it costs |
| --- | --- | --- |
| Process lifetime and notification copy | `TerminalService.onCreate` combines 5 flows into an English string; `TerminalApp.kt:70` starts it from a lifecycle callback; `MainActivity.keepRunning` (`:85`) starts it again and asks for notification permission | The "what keeps the process alive" rule, the 2.5 s idle delay, and the notification text cannot be tested without a device |
| Alpine readiness | Three sources: `DistroStore.installations`, the marker file behind `AlpineSetup.hasCompleted`, and `AlpineSetup.status`. The precedence rule is written in the UI at `MainActivity.kt:103`, again at `:230`, again at `:266`, and a fourth time in `TerminalService` | Adding a setup stage edits the service and two tabs |
| Which command a session runs | `TerminalApp.connectAlpineSsh` (`:52`) builds the SSH command and reads `ConnectivityManager`; `LocalShells.launch` (`PtyShell.kt:91`) branches on environment and host app; `BackgroundServices` takes a shell factory lambda | A new mission (an SSH listener, a service manager, a setup shell) is a new lambda in `TerminalApp`, not a new case in one module |
| Waiting for an install | `AlpineSetup.installAlpine` polls `distros.installations.first { … }` (`:75`) | The `field-leak` above, and every caller invents its own wait loop |
| Permission and settings flows | Notification permission at `MainActivity.kt:85` and again at `:380`; microphone inside `TerminalDictation.dictate` and `DictationButton`; all-files access in `MainActivity.requestPhoneStorage` and `PhoneStorage.hasPermission` | Four places make the same API-level decision with different code |
| Errors | `fun perform { runCatching … }` is written twice (`MainActivity.kt:130`, `FocusTerminal.kt:92`), then `message` and `errorBanner` are threaded through `FocusTerminal` as two more parameters | Every new action repeats the wrapper and the parameter |
| Ctrl latch and key encoding | `ctrl` in `FocusTerminal`, mirrored to `TerminalView.ctrlLatched` (`:118`), toggled from `TerminalShortcutBar`, and consumed by the control-character transform inline at `FocusTerminal.kt:97` | Three owners for one boolean, and the transform has no test |
| Dictation | `TerminalDictation(app: TerminalApp)` reaches for `phononModel`, `dictationStore` and `checkSelfPermission` (`TerminalDictation.kt:76`), while `DictationButton` reaches for `phononModel` again (`:235`) | The state machine cannot be constructed in a test, so only `DictationChunks` and `DictationAliases` have tests |
| Keyboard, insets, reader | `FocusTerminal` owns the snapshot, the reader keyboard height, and a `withTimeoutOrNull(900)` guess at when the keyboard is back (`:162`) | A timing guarantee is expressed as a sleep, which `deslop-please` flags as `time-in-test` when it appears in a test |
| Screen capture for the bridge | `AndroidStorefront` mixes window and keyguard capture, control binding, and a second view of the screen for the legacy node list | The strategy seam in `search/` is the right shape but the mechanics are welded to it |

## Target structure

`core/` stays free of Android and holds the ports. `runtime/` implements them. `ui/` consumes them and
nothing else. The graph is built once.

```mermaid
graph TD
  subgraph ui
    Act[MainActivity] --> Workspace
    Workspace --> SessionsScreen
    Workspace --> DistrosScreen
    Workspace --> ControlScreen
    Workspace --> TerminalScreen
  end
  subgraph ports
    Sessions
    Shells
    Distros
    Presence
    Dictation
    Control
    Feedback
  end
  subgraph runtime
    LocalShells --> Shells
    SessionStore --> Sessions
    DistroStore --> Distros
    ForegroundPresence --> Presence
    DictationController --> Dictation
    ControlServer --> Control
  end
  App[TerminalApp] --> runtime
  Svc[TerminalService] --> Presence
  ui --> ports
```

`ui` no longer reaches for `TerminalApp`, `TerminalService` no longer reaches for `ui` or back into
`TerminalApp`, and `TerminalApp` only assembles. The `tangle` disappears because the arrows point one
way.

## The ports

Each port is narrower than what it replaces, and each hides a body bigger than its interface.

```kotlin
// core/Shells.kt — one mission, one shell, no session registry
internal sealed interface Mission {
    data object LoginShell : Mission
    data object ServeSsh : Mission
    data object ManageServices : Mission
    data object SetupTools : Mission
}

internal interface Shells {
    fun open(environment: Environment, mission: Mission, grid: Grid = Mission.defaultGrid): Shell
}
```

`Shells` replaces `ShellProvider` (`SessionStore.kt:12`) and the `create: () -> Shell` overload on
`SessionStore` (`:25`). That overload is how `TerminalApp.connectAlpineSsh` bypasses the `Sessions`
interface today: the interface says *open a session*, the implementation says *open a session with
your own shell*. With `Mission`, `Sessions.open(Environment.Alpine, Mission.ServeSsh)` says the same
thing at both levels, and `SessionStore` keeps only the visible registry it is named for.

```kotlin
// core/Distros.kt — the only place that knows what "ready" means
internal sealed interface DistroState {
    data object Absent : DistroState
    data class Installing(val stage: String, val bytes: Long, val total: Long?) : DistroState
    data class NeedsSetup(val installed: Boolean) : DistroState
    data class SettingUp(val stage: String) : DistroState
    data object Ready : DistroState
    data class Failed(val message: String) : DistroState
}

internal interface Distros {
    val states: StateFlow<Map<Environment, DistroState>>
    suspend fun ready(environment: Environment): DistroState
    fun cancel(environment: Environment)
}
```

`ready()` is install, await, run the setup steps, write the marker, and return the terminal state.
`AlpineSetup`'s four methods and `AlpineSetup.hasCompleted` fold into it, and the precedence rule at
`MainActivity.kt:103` becomes one read of `states[Alpine]`. `Ubuntu` needs no setup steps, so it is
the same module with an empty step list.

```kotlin
// core/Presence.kt — why the process stays alive, with no English in the logic
internal sealed interface PresenceSummary {
    data class SettingUp(val stage: String) : PresenceSummary
    data class Services(val status: BackgroundServices.Status) : PresenceSummary
    data object Control : PresenceSummary
    data class Installing(val environment: Environment) : PresenceSummary
    data class Sessions(val running: Int) : PresenceSummary
}

internal interface Presence {
    val summary: StateFlow<PresenceSummary?>
    fun request()
}
```

`TerminalService` becomes a subscriber that maps `PresenceSummary` to a string and a notification, and
stops when the summary is null. The 2.5 s idle window moves inside `ForegroundPresence` behind an
injected clock, so it is a unit test instead of a device test. The notification that opens the app
belongs to the notification adapter, which removes the last `ui` reference from the service.

## The strategies

One per axis of variation. The first four already have a shape in this codebase; `StoreStrategy`
(`AndroidStorefront.kt:25`) with `AmazonSearch` and `BlinkitSearch` is the template.

| Strategy | Cases | Replaces |
| --- | --- | --- |
| `EnvironmentLauncher` | Android shell, PRoot Alpine, PRoot Ubuntu | `if (environment == Android) … else if (environment == Alpine)` at `PtyShell.kt:101` and `:130` |
| `SetupStep` | Install archive, bootstrap tools, write marker | the fixed call sequence in `AlpineSetup.start()` |
| `StoreStrategy` | Amazon, Blinkit | already in place; keep |
| `PermissionGrant` | runtime request, settings intent, legacy storage | four API-level branches across `MainActivity`, `TerminalDictation`, `PhoneStorage` |
| `PasteSource` | clipboard text, clipboard image, keyboard image | three ad-hoc paths in `FocusTerminal.pasteClipboard` and `onImage` |

A launcher returns data, not a launched process:

```kotlin
internal data class Launch(val argv: List<String>, val variables: Map<String, String>, val mounts: List<Mount>)
internal interface EnvironmentLauncher {
    val environment: Environment
    fun launch(mission: Mission): Launch
}
```

`ServeSsh` adds the reachable address from `ConnectivityManager`, so `TerminalApp` stops owning
network lookup. Mounts become a list composed per mission instead of four conditionals in `buildList`
(`PtyShell.kt:122`): pasted images for every PRoot environment, the phone storage and the SSH and
catalog tools for Alpine only.

## The deep modules

Depth is the ratio of what a caller must know to what the module does. These are the four places
where the ratio is worst today.

| Module | Interface before | Interface after | Hidden body |
| --- | --- | --- | --- |
| `Sessions` | 6 members plus a shell-factory overload on the impl | 5 members | uuid, lock, 24-session cap, exit codes, title validation |
| `Distros` | `installations` map, `install`, `cancel`, plus `AlpineSetup`'s 4 methods and `hasCompleted` | 3 members | download, await, step chain, marker file, cancellation |
| `DictationController` | `TerminalDictation` with 8 methods reaching into `TerminalApp` | 5 methods and one state flow | microphone, model install, alias rewrite, correction store |
| `Workspace` | ~40 `remember` slots in one composable | one state flow, one action set | tab, selection, rename, font size, all dialogs |

`DictationController` takes its three dependencies as ports, so the failures worth testing are
testable: a chunk that arrives after Stop, a blank transcript, an insert that throws while the draft
must survive.

```kotlin
internal interface Transcriber {
    val installation: StateFlow<Installation>
    fun install(source: Uri?)
    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String
}
internal interface Recorder { suspend fun record(shouldStop: () -> Boolean, onChunk: (Chunk) -> Unit, onStarted: () -> Unit) }
internal interface Corrections {
    fun aliases(): Map<String, String>
    suspend fun save(correction: DictationCorrection)
}
```

`TerminalApp` then holds `TerminalGraph`, a composition root of about 60 lines, and Compose reads it
from a `CompositionLocal` instead of casting `applicationContext` at `FocusTerminal.kt:169`,
`TerminalDictation.kt:206` and `:235`.

## Order of work

Each step leaves a working app and shrinks one row of the table above.

1. **`Distros.ready()`.** Move the wait into `DistroStore` and delete the `installations.first { … }`
   poll. Removes the `field-leak`, and `AlpineSetup` keeps its two steps.
2. **`Presence`.** Move the `combine`, the idle delay and the summary out of `TerminalService`. Keep
   the notification strings in the adapter and diff them against the current ones on a device.
3. **`Shells` and `Mission`.** Delete the shell-factory overload, move `connectAlpineSsh` into the
   Alpine launcher, and turn `LocalShells.launch` into a launcher table. Removes the `tangle` edge
   from `TerminalApp` to `Sessions`.
4. **`DistroState`.** Delete `alpineReady` and its three re-derivations; the tabs read one map.
5. **`Feedback`, `TerminalInput`.** Delete both `perform` copies, the two error parameters, and the
   mirrored ctrl flag. Add a test for the control-character transform.
6. **`DictationController`.** Add tests for the state machine before moving the UI.
7. **`Workspace` and the four screens.** MainActivity falls to theme, system bars, clipboard, browser
   and activity results.
8. **`EnvironmentLauncher`.** Last, because the mount table is the riskiest part and it is easier to
   see the remaining cases once the callers are narrowed.

Two checks after each step: `deslop-please --lang kotlin` shows no new error for the touched files,
and `./gradlew :app:testDebugUnitTest` stays green.

## Kotlin specifics

- **A narrow interface is often one function.** Use `fun interface` for `SetupStep` and `Recorder`
  rather than a class with one method.
- **Outcomes are sealed interfaces, not exceptions.** `DistroState`, `ActionResult` and
  `DictationState` already follow this; keep it so callers must handle every case.
- **`internal` plus a Gradle split enforces the boundary.** Move `core/` into a `:core` JVM module
  with no Android dependency, and the compiler rejects a context or a Compose import that leaks in.
  That is stronger than a convention.
- **State flows one way.** An implementation exposes `StateFlow`; the UI reads it; commands are
  functions that take plain values. No callbacks with four parameters into a screen.
- **Inject the clock.** `SearchClock` (`SearchProducts.kt:94`) is the pattern; give
  `ForegroundPresence` and the reader keyboard restore the same treatment and test them with
  `runTest` instead of `Thread.sleep` or `withTimeoutOrNull(900)`.
- **`value class` for identifiers.** Already used for `SessionId` and `ScreenRevision`; reuse it for
  the search-side `SessionId` name clash at `SearchProducts.kt:12`.

## What not to do

- Do not split files to satisfy `long-file`. Line count is not the problem; `MainActivity` is 976
  lines because it holds five concerns, not because it is long.
- Do not add an interface with one implementation for its own sake. The measure is depth: the body
  must be bigger than the surface, and each port above removes at least one other public member.
- Do not move the notification text, permission strings, or dialog copy into the new modules. Keep
  copy in the Android adapter so the modules can be tested by comparing values, not sentences.

## Open questions

- Should `Distros.ready()` own the setup shell, or should `SetupStep` receive a `Shells` and open it?
  The first keeps progress reporting inside one module; the second keeps `Distros` free of terminals.
- The 24-session cap and the 2.5 s idle window are policy numbers with no test. Confirm they are
  intended before moving them.
