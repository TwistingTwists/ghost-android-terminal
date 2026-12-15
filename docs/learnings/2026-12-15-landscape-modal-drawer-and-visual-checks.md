# Landscape Modal Drawer Occlusion and Visual Verification

- **Date:** 2026-12-15
- **Releases:** `0.23.27` (missed), `0.23.28` (fixed)
- **Commits:** `34c9a95`, `d420b19`, `1823f6e`

## What went wrong

1. **Blank permanent sidebar in landscape:** `WorkspaceScaffold` placed a `300.dp` permanent `SessionDrawer` beside `ModalNavigationDrawer(Modifier.weight(1f))` without `.clipToBounds()`. Material3 offsets a closed `ModalDrawerSheet` to `x = -drawerWidth` (`-300.dp`), which landed directly on top of the permanent sidebar (`x = 1..301dp`). Because `if (visible)` hid the sheet's content, the closed sheet painted a solid blank `#171c20` rectangle over the sidebar and swallowed touches.
2. **Duplicate start cutout inset:** The permanent sidebar padded only `systemBarsPadding()` (ignoring the landscape camera cutout), while the right pane still applied `WindowInsets.safeDrawing` on the Start edge, leaving a dead margin beside the divider.
3. **Ghost Link Hub layout & color:** `darkColorScheme` omitted `surfaceContainerHighest`, so Material3 `Card` rendered in default purple-grey (`#36343B`). `HostCard` stacked four single-button rows vertically (overflowing landscape height), and `Hub` applied `.safeDrawingPadding()` before `.verticalScroll()`, slicing content above the navigation bar.

## Why tests and smoke checks missed it

- `just check-device` runs in portrait (`411dp < 600dp`), never exercising the permanent sidebar on real pixels.
- The wide-width test forced `requiredWidth(600.dp)` inside a portrait window (centering the left sidebar off-screen) and only asserted `text("Settings").assertExists()`. Compose `assertExists()` inspects the semantics tree—not rendered pixels or z-order occlusion—so it passed while the sidebar was 100% covered.
- Removing `ModalDrawerSheet` conditionally inside `drawerContent` broke `ModalNavigationDrawer`'s `AnchoredDraggableState` across `599dp -> 600dp -> 599dp` transitions; `.clipToBounds()` on `ModalNavigationDrawer` is the right fix because it clips both drawing and hit-testing while keeping drawer anchors intact.
- Release smoke testing only checked portrait cold launch and never captured landscape screenshots or rendered a paired `HostCard`.

## Rules to keep

- **Clip drawers beside sibling panes:** Always put `.clipToBounds()` on `ModalNavigationDrawer` when it shares a `Row` with a permanent sidebar, and keep `ModalDrawerSheet` composed inside `drawerContent` so anchors stay valid across width changes.
- **Split edge insets cleanly:** Let the permanent sidebar consume `Vertical + Start` of `WindowInsets.safeDrawing`, and apply `.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))` to the sibling content pane.
- **Scroll before safe-area padding:** Put `.verticalScroll(...)` *before* `.safeDrawingPadding()` / `.windowInsetsPadding(...)` so scrolling content is never hard-clipped above the navigation bar.
- **Theme the full surface-container ramp:** Always set `surfaceContainer`, `surfaceContainerLow`, `surfaceContainerHigh`, and `surfaceContainerHighest` together in `darkColorScheme`.
- **Verify pixels and real clicks, not only `assertExists()`:** Test actual clicks on visible permanent-sidebar controls (`wrapContentWidth(Alignment.Start, unbounded = true)` when forcing wide width in a portrait test) and visually inspect landscape + portrait emulator screenshots before shipping UI changes.
