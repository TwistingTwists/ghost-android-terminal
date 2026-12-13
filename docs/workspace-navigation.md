# Workspace navigation for local and Ghost Link terminals

## Outcome

An attached terminal keeps the same navigation as a local one. The session badge,
session name and left-edge swipe open the same sidebar. The sidebar holds session
actions, Terminal config, Dictation settings, Distros and Control. The overflow
menu opens the same settings destinations. Fullscreen keeps an exit in the drawer.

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

| Owner | Decisions and boundaries |
| --- | --- |
| WorkspaceScaffold | One layout for a sliding sidebar on phones and in fullscreen, and a permanent 300 dp column at widths of 600 dp or more outside fullscreen. The left edge belongs to navigation. Interior drags stay with the terminal. |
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

## Acceptance cases

Keep the app-level cases together in WorkspaceNavigationBehaviorTest.kt.
Verify the critical path with an isolated paired Iroh shell as well as UI tests.

1. The session badge and title open the same drawer locally and while linked.
2. A left-edge swipe opens it. Interior swipes stay in the terminal.
3. Terminal config is reachable from drawer and overflow.
4. Dictation settings are reachable from both entry points.
5. Back returns to the same session and dismisses the drawer before detaching.
6. Opening settings preserves the live attachment and shell PID.
7. Fullscreen keeps the drawer and settings reachable.
8. Exit fullscreen restores the header without changing sessions.
9. Offline, reconnect and pinned reading views keep navigation and reader position.
10. Opening settings hides terminal input. Closing restores the previous keyboard state.
11. Widths immediately below and at 600 dp select the correct layout without a second drawer.
12. A restored linked session works even when there are no local shells.

## Delivery

Land the contract first, then the shared workspace, the linked session adapter and
device verification. Review the complete diff for correctness, regressions and
lifecycle issues. Fix confirmed P0 and P1 findings in follow-up commits.
