# Workspace navigation for local and Ghost Link terminals

## Outcome

An attached terminal keeps the same navigation as a local one. The session badge,
session name and left-edge swipe open the same sidebar. The sidebar holds session
actions, Terminal config, Dictation settings, Distros and Control. The overflow
menu opens the same settings destinations. Fullscreen pins an **Open sidebar** button to the start of
the shortcut bar. When the bar is hidden, the button floats at the top left.
The drawer includes **Exit fullscreen**.

Opening or closing settings must preserve the attachment, terminal contents and
reader position. Connection health can pause terminal input. It must never gate
navigation. Back dismisses the topmost settings surface or drawer before acting on
the terminal. An explicit switch or detach can change the attachment. Background
biometric locking and ended-session cleanup keep their existing behavior.

Distros and Control describe this phone. While linked, both show status only.
Choosing "Detach and manage on phone" opens the same destination in the local
workspace. Only that workspace can start a local shell, request phone storage
or change local services. Back from either status page keeps the link open.

## Ownership

The launcher assembles the application graph and provides the settings, feedback
and dictation services used by both terminal surfaces. The manifest keeps
`.ui.MainActivity` as the launcher alias for existing shortcuts. The workspace
owns the screen and navigation state. Terminal controls and input adapters have
no dependency on the workspace or Ghost Link.

Ghost Link supplies the action that opens the library and implements the shared
reader’s `HistoryStore`. Local history can save a page or change its privacy
without access to pairing keys, the host list or remote shell management.

| Owner | Decisions and boundaries |
| --- | --- |
| WorkspaceScaffold | One layout for a sliding sidebar on phones and in fullscreen, and a collapsible 300 dp column at widths of 600 dp or more outside fullscreen. A 14 dp wide, 192 dp high strip centered on the left edge opens the drawer. The rest of the edge stays available to Android Back. Interior drags stay with the terminal. |
| WorkspaceNavigation | One destination at a time. The drawer owns its animation. Its actual visibility and the active destination determine keyboard suppression. |
| SessionDrawer | Shared appearance, settings and management actions. Each session provider supplies its rows and creation actions. |
| WorkspaceScreen and TerminalScreen | Local session list, pin, close, duplicate, guest readiness and launcher behavior. |
| LinkedScreen | Own the connection above the live, reconnect and reader branches. Supply host groups, switch, create, rename, detach and connection-specific tools. |
| FocusTerminal | Render terminal input, output and terminal options. Request settings from the common navigation owner. |
| LinkGate and Hub | Unlock, pairing, host management and restoration stay outside the sidebar. |

Keep the terminal composed behind settings. An overlay must take focus and prevent
input reaching the shell. Changing a destination or drawer width must never call
start, close, retry or detach. Active input, history and scrollback have different
lifetimes from navigation. No Iroh protocol change is needed.

Ghost Link treats default network changes as transport hints. A phone can host
a reachable Mac on a hotspot without a default network. Pairing, creating,
attaching, refreshing and retrying remain available. A live terminal accepts
input while the transport is healthy or briefly delayed. If it drops, the
foreground session retries after backoff. After dispatch, retries attach to the
same ID because the host may already have created the shell.

LinkedScreen checks saved shortcuts once when the session list becomes visible
or the app returns to the foreground. Leaving the list open does
not trigger polling. Settings and reading pause permanent sidebar checks.
Opening the drawer over a reader explicitly requests the list again.

## Acceptance cases

Keep the app-level cases together in WorkspaceNavigationBehaviorTest.kt.
Verify the critical path with an isolated paired Iroh shell as well as UI tests.

1. The session badge and title open the same drawer locally and while linked.
2. A swipe from the center of the left edge opens it. Interior swipes stay in the terminal.
3. Terminal config is reachable from drawer and overflow.
4. Dictation settings are reachable from both entry points.
5. Back returns to the same session and dismisses the drawer before detaching.
6. Opening settings preserves the live attachment and shell PID.
7. Fullscreen keeps the drawer and settings reachable.
8. Exit fullscreen restores the header without changing sessions.
9. Offline, reconnect and pinned reading views keep navigation and reader position.
10. Opening settings hides terminal input. Closing restores the previous keyboard state.
11. At 600 dp and wider, toggle the column with the leftmost top-bar button (with no separate × in the pinned sidebar). Rotate to a narrow layout and back. The column stays hidden until the top-bar button or edge swipe restores it. Changing layouts keeps a single terminal mounted.
12. A restored linked session works even when there are no local shells.
13. With no default network, confirming a new shell dispatches one create.
    A disconnected background session retries on foreground and keeps its PID.

## Device checks

Run `just check-device` for the standard suite. The invalid ticket case checks all four
settings destinations against the connection recorder without a host.

On a portrait phone emulator, run the suite once with gesture navigation and
once with three-button navigation. The two `systemEdgeSwipes` tests inject
Android shell swipes from x=5 at the vertical center and 64 dp above and below
it, in a local fullscreen shell and on the disconnected linked screen. The band fits
within Android’s 200 dp exclusion limit. The local test checks that a swipe
144 dp above center leaves the drawer closed. With gesture navigation, also swipe
above the band with the keyboard down and check that Back exits fullscreen.
With three buttons, the same swipe should leave fullscreen active.

For live coverage, start a disposable host on the Mac from the app root. Use a
booted ARM64 emulator and the release builds of ghostd and ghostctl.

```sh
export ANDROID_SERIAL=emulator-5554
export GHOST_LINK_HOME="$(mktemp -d /tmp/nav-link.XXXXXXXX)"
echo "$GHOST_LINK_HOME"
ghost-link/target/release/ghostd --emulator &
daemon=$!
just check-device paired
```

The paired mode runs the standard suite, then sends a fresh invitation only to
the live navigation test. In a second terminal, export `GHOST_LINK_HOME` with the printed
path and use the same emulator. Compare the full device ID printed by
`adb -s emulator-5554 logcat -d -s NavigationTest:I` with the pending ID from
`ghost-link/target/release/ghostctl list`. Approve only the matching test ID
with `ghost-link/target/release/ghostctl approve DEVICE_ID`. The second test
run checks the PID, attachment events, reconnect and fullscreen switches.
Stop the disposable daemon with `kill "$daemon"` in the first terminal.

## Delivery

Land the contract first, then the shared workspace, the linked session adapter and
device verification. Review the complete diff for correctness, regressions and
lifecycle issues. Fix confirmed P0 and P1 findings in follow-up commits.
