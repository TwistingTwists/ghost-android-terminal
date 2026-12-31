# Review code quality in Ghost Terminal

Run this from the Android Terminal project root. Use it before a feature lands, after a
refactor, or when comparing releases. Start with the gates, then trace who owns the
decisions in each changed workflow. Report tool results and design findings separately.

## 1. Check the tools and the working tree

```sh
git status --short --branch
git rev-parse HEAD
export DESLOP_PLEASE="$(command -v deslop-please-kotlin)"
"$DESLOP_PLEASE" --version
"$DESLOP_PLEASE" --help 2>&1 | grep kotlin
semguard --version
just doctor
just slop
just guard-test
just guard
```

The Rust scan runs from `ghost-link/` with upstream `deslop-please` (tested with 0.3.0). Set `RUST_DESLOP_PLEASE` to override its path. The Kotlin fork based on 0.2.0 omits feature-gated Rust code from the module counts.

The Kotlin build of [deslop-please](https://github.com/deterministic-machines/deslop-please)
and a build without Kotlin support can both report 0.2.0. Check the language list and
the executable printed by `just slop`. A rejected language or an empty source scan leaves
the check unverified. Set `DESLOP_PLEASE` in the ignored `.env` for subsequent runs.
See [.env.example](../../.env.example) for the JDK and Android SDK paths. From another
worktree, use `just --dotenv-path /path/to/android-terminal/.env slop` and the same
option for other recipes.

| Gate | What counts as success |
| --- | --- |
| `just slop` | Kotlin and Rust scans both exit successfully with no diagnostics. |
| `just guard` | Both Android and Ghost Link report nonempty scans with no new warnings or errors. |
| `just check` | Release metadata, core tests, app unit tests, instrumentation compilation and both gates succeed. |
| `just check-device` | Android instrumentation reports `OK`. Check which optional tests actually ran. Use [paired mode](../workspace-navigation.md#device-checks) for the live Iroh test. |

## 2. Read the rules that apply here

```sh
semguard rules --packs
semguard rules
semguard check --no-server --no-cache --format full
```

[semguard.toml](../../semguard.toml) selects Kotlin and structure. Run `semguard rules`
for the installed severities, including disabled checks. Run `(cd ghost-link && semguard rules)`
for Rust. Enabling Rust at the Android root alone can skip the Cargo workspace.
Semguard 0.11.0 runs 52 rules at the root and 34 in Ghost Link. See
`ghost-link/semguard.toml` for Rust conventions still under manual review.

### Turn a design principle into a query

Start with a change that would violate the principle. Inspect its facts, then narrow the
query until it separates the violation from an accepted implementation. For example,
list flow creation sites and direct JNI loads from the project root.

```sh
semguard query 'kotlin:call(_, "MutableStateFlow", _, File, Line), contains(File, "/src/main/")'
semguard query 'kotlin:call(_, "System.loadLibrary", _, File, Line), contains(File, "/src/main/")'
semguard facts --file core/src/main/kotlin/dev/local/ghostterm/core/SessionStore.kt
```

A constructor call alone tells us little about ownership. The mutable flow rule joins
property, visibility, initializer and scope facts to identify who can write state.

| Design decision | What the local rule rejects |
| --- | --- |
| Keep the JVM core portable | `core-platform` rejects Android and AndroidX imports in core production code. |
| Keep service dependencies pointing inward | `runtime-ui` rejects imports of Compose, launcher and UI packages under runtime and I/O. |
| Give observers a read-only API | `mutable-flow-api` catches public or internal properties with a mutable flow type, direct factory or inferred sibling alias. Keep the writer private and expose a read-only flow. |
| Let backends load their libraries | `ui-native-load` flags direct System load calls in UI and launcher sources. |
| Keep testing tools in tests | `production-test-import` checks direct JUnit, Kotlin test, coroutine test and AndroidX test imports. |
| Keep waits cancellable | `no-production-sleep` and `rust/no-thread-sleep` catch direct thread sleeps. |
| Choose workers at the application boundary | `dispatcher-owner` rejects direct Dispatchers.IO and Default references outside AppDispatchers.kt in production. |
| Preserve structured concurrency | `detached-coroutine` flags passing NonCancellable directly to launch or async, including dispatcher sums. |
| Give a session one lifecycle | `session-phase` directs UI files importing SessionInfo to consume phase instead of exitCode or disconnected flags. |
| Keep visibility consistent with shutdown | `split-lifecycle` flags visible and closed boolean variables initialized with literals in the same class. |
| Share infrastructure | `ui-store-construction` keeps session, distro, configuration and Vault construction out of the UI tree. |
| Keep file access off the UI path | `ui-blocking-io` flags direct whole-file reads and writes in the UI tree. Review calls through helpers separately. |
| Give streams an owner | `unclosed-stream` finds direct readBytes, write or copyTo calls on newly opened file streams without use. |

Review indirect wrappers, renamed imports, custom getters and runtime behavior separately.
For each new rule, add a rejected and accepted example to `tools/test-semguard`.
Run `just guard-test` for the examples and `just guard` for the checkout.
Both run in `just check`.

### Other design checks

| Tool and rule | What to inspect |
| --- | --- |
| de-slop `module-cycle`, `tangle` | Trace the references in both directions. Identify the contract, value or policy that each side needs. |
| de-slop `field-leak`, `shallow-module` | Look for callers reading state, deciding policy and writing it back. Give the owner one operation that enforces the invariant. |
| de-slop `wide-directory`, `long-file`, `time-in-test` | Group by responsibility and use observable test conditions. Splitting a file alone can leave the same coupling. |
| Semguard `structure/no-module-cycles`, `structure/layer-order` | Check graph scope. Layer order needs declared layers. This release has no `.semguard/lib/layers.dl`, so verify direction explicitly. |
| `structure/large-types`, `wide-modules`, `long-files` | Review types above 40 members, modules above 15 entries and files above 2,000 lines. Identify distinct reasons to change before splitting. |
| `structure/duplicate-helpers`, `private-module-import`, `utils-dumping-ground` | Find copied decisions, private implementation imports and shared files without a clear owner. |
| `kotlin/function-size`, `deep-nesting` | Review functions above 150 lines or nesting deeper than four levels. Separate lifecycle decisions from rendering. |
| `kotlin/no-global-scope`, `dispatcher-owner`, `suspend-blocking-call`, `no-run-blocking-outside-main` | Identify the owner of cancellation, the execution context and the operations that can block it. |
| `kotlin/no-catch-generic`, `no-empty-catch`, `no-not-null-assertion`, `unsafe-cast`, `no-sleep-in-tests` | Verify error paths, nullable state and synchronization. |

Two project overrides need manual checks. For `kotlin/catch-cancellation`, trace
cancellation through broad catches and `runCatching`. For
`structure/no-test-code-in-production`, check actual imports and Gradle source sets
when a test double shares a method name with production code.

## 3. Compare the same code with the same tools

Choose the target and candidate explicitly. For a branch, set `target=origin/main`
and `candidate=HEAD` after fetching. For a release comparison, use the tags below.
The commands scan committed snapshots. Review uncommitted changes separately with
the working-tree gates.

```bash
target=v0.23.15
candidate=v0.23.16
base=$(git merge-base "$target" "$candidate")
head=$(git rev-parse "$candidate^{commit}")
out=$(mktemp -d)
printf 'base %s\nhead %s\n' "$base" "$head" | tee "$out/commits"
for rev in "$base" "$head"; do
    tree="$out/$rev"
    mkdir "$tree"
    git archive "$rev" | tar -x -C "$tree"
    (cd "$tree" && "$DESLOP_PLEASE" --lang kotlin --json) \
        >"$tree.deslop.json" 2>"$tree.deslop.err"
    echo "$?" >"$tree.deslop.exit"
    semguard check --root "$tree" --no-cache --no-server --format json \
        >"$tree.semguard.json" 2>"$tree.semguard.err"
    echo "$?" >"$tree.semguard.exit"
    semguard facts --root "$tree" --no-cache scc scc_member >"$tree.cycles"
done
echo "$out"
git diff "$base" "$head" -- semguard.toml .semguard/baseline.json
```

Use an absolute de-slop path. Calling Semguard from the original checkout with
`--root` also avoids activating a copied mise configuration. Inspect stderr and
exit codes first. Compare diagnostics by rule, file and symbol, allowing for line
movement. For a diverged target, also scan its tip when assessing the merge.

Read `counts`, `violations` and `gone` in each Semguard result. Report inherited
findings even if the delta is zero. Check the exact symbol and size for a changed
size allowance. A stale count allowance may absorb a new issue elsewhere.
Keep baseline cleanup separate. Review the complete diff of any baseline update
and rerun both gates. Never regenerate it just to silence a new warning.

## 4. Look for cycles the gates can miss

### Source files

```sh
semguard facts --no-cache scc scc_member
semguard facts --no-cache dep | rg 'WorkspaceScreen.kt|SessionDrawer.kt'
```

An SCC is a strongly connected component. Every member can reach every other
member. Match the group number to its members **within a scan**. Across revisions,
compare member paths, since group numbers can change. Distinguish recursive
functions, file dependencies inside a package and cycles between packages.
Check each reported edge in source. A recursive parser can be entirely appropriate.

For example, the workspace file group grew from two to six members in 0.23.16.
`WorkspaceScreen` renders `WorkspaceScaffold`, which renders `SessionDrawer`.
The drawer reaches back into the screen file for `drawerNotice` and `SectionLabel`.
Move the decision to the drawer model and the label to a UI component shared
by the screens. Keep the launcher responsible for choosing a session.

### Compiled production packages

Use JDK 21 and build the exact revision being reviewed. The class paths below
match this project's debug build. If a Gradle upgrade changes them, locate the
new outputs first. The filter includes only this project's Kotlin packages.

```sh
./gradlew :app:compileDebugKotlin :core:compileKotlin
app_classes=app/build/tmp/kotlin-classes/debug
core_classes=core/build/classes/kotlin/main
edges=$(mktemp)
"$JAVA_HOME/bin/jdeps" -verbose:package -filter:package "$app_classes" "$core_classes" >"$edges"
awk '$2 == "->" && $1 ~ /^dev\.local\.ghostterm(\.|$)/ && $3 ~ /^dev\.local\.ghostterm(\.|$)/ && $1 != $3 {
    if (seen[$3,$1]) print $3, "<->", $1
    seen[$1,$3] = 1
}' "$edges" | sort -u
"$JAVA_HOME/bin/jdeps" -verbose:class -filter:none "$app_classes" "$core_classes" \
    | rg 'LocalHistoryScreenKt|LinkedWorkspaceKt|OrderedTerminal'
```

If the JDK and SDK are only set inside `just`, run this block in a shell started
with `just --command bash` or export those paths first. Keep diagnostics for
missing project classes. Android and Kotlin libraries outside these two class
directories may appear as unresolved external dependencies.

The pair list finds direct mutual references. It misses longer cycles and
runtime callbacks. Generated classes and composition roots can also explain
legitimate edges. Trace a real caller and its reverse dependency before proposing
a change. A package cycle inside one Gradle module is different from a Gradle
build cycle.

## 5. Review one workflow end to end

| Ask | Evidence to collect |
| --- | --- |
| Who owns the operation? | Follow a UI action to the component that accepts, rejects or completes it. Look for multiple writers to the same mutable state. |
| Who owns its lifetime? | Check what starts, retries, cancels and disposes work on a drawer open, resize, session switch, background and reconnect. |
| What crosses the boundary? | Look for storage types in UI, transport code importing UI, global graph lookups, and callers parsing diagnostic strings to make decisions. |
| What happens on partial success? | Distinguish an unsent request from a lost acknowledgement. Test cancellation, duplicate actions and a late response after switching sessions. |
| What would falsify the design? | Exercise offline creation, the 599/600 dp boundary, system Back, hardware keys and IME restoration. Use OS-level gestures as well as Compose input for edge conflicts. |

Write each finding with severity, source locations in both directions, observable
impact, the smallest change in ownership and a regression test. Mark unverified
risks explicitly. Record the commit IDs, tool versions, scope, gate results and
remaining baseline debt separately. A review can end with no recommended change.

See the [deep-module design notes](../refactor-deep-modules.md) and
[workspace navigation contract](../workspace-navigation.md).

## Composing a native speech engine

A take uses the same Recorder and Transcriber contracts for every engine. The controller
owns recording, review, cancellation and retry. DictationEngines holds the selected engine
for the take. PhononModel serializes access to its handle. PhononNative selects the CPU
variant and translates linkage errors into the failure values the model already handles.
Keep JNI names and handles out of the UI and controller.

Treat the compiled bridge as a separate contract. Kotlin can append the module name to
an internal method even when its enclosing object is already internal. Keep the object
internal and the external method names stable. R8 keep rules preserve what Kotlin emits.
Semguard cannot check those names against C++ exports.

For each new variant, check compiled signatures in PhononNativeTest and call the raw
bindings in PhononBindingTest. Calling the adapter alone can hide a missing symbol
because a missing model also returns zero. Test the signed build with installed weights
to exercise a real handle, then test failure and retry through the controller.
