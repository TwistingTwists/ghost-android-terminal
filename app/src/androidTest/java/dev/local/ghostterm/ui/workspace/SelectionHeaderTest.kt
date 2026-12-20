package dev.local.ghostterm.ui.workspace

import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Foreground
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.launcher.terminalGraph
import dev.local.ghostterm.link.RemoteTerminal
import dev.local.ghostterm.ui.link.ConnectionBar
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalView
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SelectionHeaderTest : WorkspaceNavigationFixture() {
    private class RecordingSession(private val selectedText: String) : TerminalSession {
        private val state = MutableStateFlow(
            Frame(
                rows = listOf(
                    listOf(Cell("a", 0, 0, 0), Cell("b", 0, 0, 0)),
                    listOf(Cell("c", 0, 0, 0), Cell("d", 0, 0, 0)),
                ),
                background = 0xff101214.toInt(),
                cursor = null,
            ),
        )
        val resizes = CopyOnWriteArrayList<Grid>()
        private var lastGrid: Grid? = null
        override val frame: StateFlow<Frame> get() = state
        override val frames: Long = 0
        override fun foreground(): Foreground = Foreground("bash", "/workspace")
        override fun send(bytes: ByteArray) = Unit
        override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
        override fun paste(text: String): Boolean = true
        override fun resize(grid: Grid) {
            if (grid != lastGrid) {
                lastGrid = grid
                resizes += grid
            }
        }
        override val selection = dev.local.ghostterm.core.GuardedSelection(
            lock = this, onScreen = { frame.value }, apply = { _, _, edit -> edit != SelectionEdit.Clear },
            applyRange = { true }, readText = { selectedText }, publish = {},
        )
        override fun scroll(lines: Int) = Unit
        override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
        override fun resync(): Resync = Resync()
    }

    private class Scene(
        val pane: TerminalPane,
        val bindingInfo: SessionInfo,
        val session: RecordingSession,
    ) {
        var fontSize by mutableStateOf(13f)
        var fullscreen by mutableStateOf(false)
        var copied: String? = null
        var steps = 0
        var opens = 0
        var adds = 0
        var chooses = 0
        var fullscreenRequests = 0
        val resizes get() = session.resizes
    }

    private data class SceneGeometry(val location: List<Int>, val width: Int, val height: Int, val grid: Grid)

    private fun mount(scene: Scene, navigationContext: String? = null, statusBar: (@Composable () -> Unit)? = null) {
        ui.setContent {
            val services = this@SelectionHeaderTest.context.terminalGraph
            val binding = remember(scene.session) { services.localWork.bind(scene.bindingInfo, scene.session, services) }
            val workspace = WorkspaceNavigation(
                fullscreen = scene.fullscreen,
                changeFullscreen = { scene.fullscreenRequests++; scene.fullscreen = it },
                permanent = false,
                drawerOpen = false,
                tab = WorkspaceTab.Sessions,
                openDrawer = {},
                navigate = {},
            )
            CompositionLocalProvider(LocalTerminalServices provides services) {
                Box(Modifier.fillMaxSize()) {
                    FocusTerminal(
                        info = scene.pane,
                        binding = binding,
                        showKeyboardOnOpen = false,
                        onKeyboardRequested = {},
                        fontSize = scene.fontSize,
                        onFontSizeChange = {},
                        workspace = workspace,
                        navigation = SessionNavigation(
                            count = 1,
                            add = { scene.adds++ },
                            choose = { scene.chooses++ },
                            step = { scene.steps++ },
                            rename = {},
                            open = { scene.opens++ },
                            context = navigationContext,
                            readHistory = {},
                            statusBar = statusBar,
                        ),
                        onClose = {},
                        onNewSession = {},
                        onCopy = { scene.copied = it },
                        onPaste = { null },
                        onOpenLink = {},
                        onSystemBars = {},
                    )
                }
            }
        }
    }

    private fun awaitTerminal(view: TerminalView) {
        ui.waitUntil(5000) { ui.runOnUiThread { view.frame != null && view.width > 0 && view.height > 0 && view.measureGrid() != null } }
        ui.waitForIdle()
    }

    private fun snapshot(view: TerminalView): SceneGeometry = ui.runOnIdle {
        val location = IntArray(2)
        view.getLocationInWindow(location)
        SceneGeometry(location.toList(), view.width, view.height, requireNotNull(view.measureGrid()))
    }

    private fun assertStable(label: String, view: TerminalView, scene: Scene, before: SceneGeometry) {
        ui.waitForIdle()
        val after = snapshot(view)
        assertEquals("$label must keep terminal geometry", before, after)
        assertEquals("$label must send zero PTY resizes: ${scene.resizes}", emptyList<Grid>(), scene.resizes.toList())
    }

    private fun begin(view: TerminalView) {
        ui.runOnUiThread { check(view.selection.begin(requireNotNull(view.frame), 0, 1)) }
        ui.waitForIdle()
    }

    private fun move(view: TerminalView) {
        ui.runOnUiThread { check(view.selection.move(requireNotNull(view.selection.active), 1, 1, SelectionEdit.MoveEnd)) }
        ui.waitForIdle()
    }

    private fun cancelByBack(view: TerminalView) {
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitForIdle()
    }

    private fun assertNormalCycle(scene: Scene, view: TerminalView, expected: String, fullscreen: Boolean) {
        val before = snapshot(view)
        scene.resizes.clear()
        begin(view)
        if (!fullscreen) {
            ui.onNodeWithText("Copy selection").assertIsDisplayed()
            ui.onNodeWithText("Cancel").assertIsDisplayed()
            ui.onNodeWithText(scene.pane.title).assertDoesNotExist()
            ui.onNodeWithContentDescription("Fullscreen").assertDoesNotExist()
        }
        assertStable("begin", view, scene, before)

        move(view)
        assertStable("handle move", view, scene, before)

        if (fullscreen) {
            cancelByBack(view)
            assertTrue("Cancel must clear selection, not leave fullscreen", scene.fullscreen)
        } else {
            ui.onNodeWithText("Cancel").performClick()
            ui.waitForIdle()
            ui.onNodeWithText(scene.pane.title).assertIsDisplayed()
            ui.onNodeWithContentDescription("Fullscreen").assertIsDisplayed()
        }
        assertStable("cancel", view, scene, before)

        scene.copied = null
        begin(view)
        assertStable("repeat begin", view, scene, before)
        if (fullscreen) {
            ui.runOnUiThread { view.selection.copy(requireNotNull(view.selection.active)) }
            ui.waitForIdle()
        } else {
            ui.onNodeWithText("Copy selection").performClick()
            ui.waitForIdle()
            ui.onNodeWithText(scene.pane.title).assertIsDisplayed()
        }
        assertEquals("Copy must use the selected text", expected, scene.copied)
        assertStable("copy", view, scene, before)

        if (!fullscreen) {
            begin(view)
            scene.copied = null
            ui.runOnUiThread { view.selection.copy(requireNotNull(view.selection.active)) }
            ui.waitForIdle()
            assertEquals("Toolbar copy must match header copy", expected, scene.copied)
            ui.onNodeWithText("Copy selection").assertDoesNotExist()
            assertStable("action-mode copy", view, scene, before)
            ui.waitForIdle()
        }
        assertStable("repeat cancel", view, scene, before)
    }

    @Test fun localSelectionHeaderKeepsGeometrySubtitleAndZeroResizesAcrossFontAndFullscreen() {
        val id = SessionId("local-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("expected\nselection"))
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.waitUntil(5000) { ui.onAllNodesWithText("bash · /workspace").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()

        for (font in listOf(13f, 22f)) {
            for (fullscreen in listOf(false, true)) {
                ui.runOnIdle {
                    scene.fontSize = font
                    scene.fullscreen = fullscreen
                }
                ui.waitForIdle()
                if (!fullscreen) {
                    ui.onNodeWithText("bash · /workspace").assertIsDisplayed()
                }
                assertNormalCycle(scene, view, "expected\nselection", fullscreen)
                if (!fullscreen) {
                    ui.onNodeWithText("bash · /workspace").assertIsDisplayed()
                }
            }
        }
    }

    @Test fun selectionDoesNotLetTitleOrHiddenButtonsReceiveTouches() {
        val id = SessionId("touch-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("picked"))
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.waitForIdle()

        val fullscreen = ui.onNodeWithContentDescription("Fullscreen").getUnclippedBoundsInRoot()
        val add = ui.onNodeWithContentDescription("New session").getUnclippedBoundsInRoot()
        val headerY = with(ui.density) { (fullscreen.top.toPx() + fullscreen.bottom.toPx()) / 2f }
        val fullscreenCenter = with(ui.density) {
            Offset((fullscreen.left.toPx() + fullscreen.right.toPx()) / 2f, headerY)
        }
        val addCenter = with(ui.density) {
            Offset((add.left.toPx() + add.right.toPx()) / 2f, headerY)
        }

        val before = snapshot(view)
        scene.resizes.clear()
        begin(view)
        assertStable("begin", view, scene, before)

        val cancel = ui.onNodeWithText("Cancel").getUnclippedBoundsInRoot()
        val swipeStart = with(ui.density) { Offset(cancel.right.toPx() + 4.dp.toPx(), headerY) }
        val swipeEnd = with(ui.density) { Offset(fullscreen.left.toPx() - 4.dp.toPx(), headerY) }
        ui.onRoot().performTouchInput { swipe(swipeStart, swipeEnd) }
        ui.onRoot().performTouchInput { click(fullscreenCenter) }
        ui.onRoot().performTouchInput { click(addCenter) }
        ui.waitForIdle()

        assertEquals("Header swipe must not switch sessions while selecting", 0, scene.steps)
        assertEquals("Title gesture must not open the drawer while selecting", 0, scene.opens)
        assertEquals("Hidden fullscreen button must ignore touches while selecting", 0, scene.fullscreenRequests)
        assertEquals("Hidden add button must ignore touches while selecting", 0, scene.adds)
        assertEquals("Hidden add button must ignore long press while selecting", 0, scene.chooses)
        assertStable("hidden touches", view, scene, before)
        ui.onNodeWithText("Cancel").performClick()
        ui.waitForIdle()
    }

    @Test fun linkedSelectionHeaderKeepsConnectionBarHeightAndExpansion() {
        val id = SessionId("linked-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Work")
        val pane = TerminalPane(id, "Work", local = null, destination = "Work")
        val scene = Scene(pane, info, RecordingSession("remote\nselection"))
        val remote = RemoteTerminal()
        try {
            mount(scene, navigationContext = "Ghost Link · Laptop") {
                ConnectionBar(remote, debug = true, attempts = 0, recovery = 0)
            }
            val view = terminal()
            awaitTerminal(view)
            ui.waitUntil(5000) { ui.onAllNodesWithText("Connecting", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            assertNormalCycle(scene, view, "remote\nselection", fullscreen = false)

            ui.onNodeWithText("Connecting", substring = true).performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("Retries 0", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            val expanded = ui.onNodeWithText("Retries 0", substring = true).getUnclippedBoundsInRoot()
            assertTrue("Expanded connection bar must have height", expanded.bottom > expanded.top)

            val before = snapshot(view)
            scene.resizes.clear()
            begin(view)
            ui.onNodeWithText("Retries 0", substring = true).assertIsDisplayed()
            assertStable("expanded strip begin", view, scene, before)
            move(view)
            assertStable("expanded strip move", view, scene, before)
            ui.onNodeWithText("Cancel").performClick()
            ui.waitForIdle()
            ui.onNodeWithText("Retries 0", substring = true).assertIsDisplayed()
            assertStable("expanded strip cancel", view, scene, before)
        } finally {
            remote.close()
        }
    }

    @Test fun selectionHeaderKeepsGeometryWithKeyboardOpenAndClosed() {
        configureWindowForIme()
        val id = SessionId("ime-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("ime\nselection"))
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.waitUntil(5000) { ui.onAllNodesWithText("bash · /workspace").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()

        assertNormalCycle(scene, view, "ime\nselection", fullscreen = false)

        val fullHeight = ui.runOnIdle { view.height }
        ui.runOnUiThread { view.performClick() }
        awaitImeSettled(view, true) { it < fullHeight }
        assertNormalCycle(scene, view, "ime\nselection", fullscreen = false)

        ui.runOnUiThread { view.hideKeyboard() }
        awaitImeSettled(view, false) { it == fullHeight }
        assertNormalCycle(scene, view, "ime\nselection", fullscreen = false)
    }

    @Test fun linkedSelectionHeaderKeepsGeometryWithKeyboardAndLargeFont() {
        configureWindowForIme()
        val id = SessionId("linked-ime-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Work")
        val pane = TerminalPane(id, "Work", local = null, destination = "Work")
        val scene = Scene(pane, info, RecordingSession("remote\nime\nselection"))
        val remote = RemoteTerminal()
        try {
            mount(scene, navigationContext = "Ghost Link · Laptop") {
                ConnectionBar(remote, debug = true, attempts = 0, recovery = 0)
            }
            val view = terminal()
            awaitTerminal(view)
            ui.waitUntil(5000) { ui.onAllNodesWithText("Connecting", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            ui.runOnIdle { scene.fontSize = 26f }
            ui.waitForIdle()

            val fullHeight = ui.runOnIdle { view.height }
            ui.runOnUiThread { view.performClick() }
            awaitImeSettled(view, true) { it < fullHeight }

            val before = snapshot(view)
            scene.resizes.clear()
            begin(view)
            val root = ui.onRoot().getUnclippedBoundsInRoot()
            val copy = ui.onNodeWithText("Copy selection").assertIsDisplayed().getUnclippedBoundsInRoot()
            val cancel = ui.onNodeWithText("Cancel").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Copy selection must fit inside the header ($copy in $root)", copy.left >= root.left && copy.right <= root.right)
            assertTrue("Cancel must fit inside the header ($cancel in $root)", cancel.left >= root.left && cancel.right <= root.right)
            assertTrue("Cancel must stay beside Copy selection", cancel.left >= copy.right)

            // The hidden connection strip keeps its height and ignores touches while selecting.
            ui.onNodeWithText("Connecting", substring = true).performClick()
            ui.waitForIdle()
            ui.onNode(hasText("Retries 0", substring = true)).assertDoesNotExist()
            assertStable("large font begin and strip touch", view, scene, before)

            ui.onNodeWithText("Copy selection").performClick()
            ui.waitForIdle()
            assertEquals("remote\nime\nselection", scene.copied)
            ui.onNodeWithText("Copy selection").assertDoesNotExist()
            assertStable("large font copy", view, scene, before)

            assertNormalCycle(scene, view, "remote\nime\nselection", fullscreen = false)
            ui.runOnIdle { scene.fullscreen = true }
            ui.waitForIdle()
            assertNormalCycle(scene, view, "remote\nime\nselection", fullscreen = true)
            ui.runOnIdle { scene.fullscreen = false }
            ui.waitForIdle()

            ui.runOnUiThread { view.hideKeyboard() }
            awaitImeSettled(view, false) { it == fullHeight }
            assertNormalCycle(scene, view, "remote\nime\nselection", fullscreen = false)
        } finally {
            remote.close()
        }
    }

    @Test fun localSelectionHeaderHasNoBlankLinkedStrip() {
        val id = SessionId("local-strip-${UUID.randomUUID()}")
        val info = SessionInfo(id, Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("local"))
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.waitUntil(5000) { ui.onAllNodesWithText("bash · /workspace").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        val before = snapshot(view)
        scene.resizes.clear()
        begin(view)
        ui.onNode(hasText("Connecting", substring = true)).assertDoesNotExist()
        assertStable("local without strip", view, scene, before)
        ui.onNodeWithText("Cancel").performClick()
        ui.waitForIdle()
    }

    @Test fun fullscreenTerminalTopClearsStatusBarAndCutoutWhileImeShows() {
        configureWindowForIme()
        val info = SessionInfo(SessionId("fullscreen-ime-${UUID.randomUUID()}"), Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("fullscreen\nime"))
        scene.fullscreen = true
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.waitForIdle()

        val hiddenTop = snapshot(view).location[1]
        val fullHeight = ui.runOnIdle { view.height }
        val reserve = ui.runOnIdle {
            val root = ViewCompat.getRootWindowInsets(view)
            maxOf(
                root?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())?.top ?: 0,
                root?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())?.top ?: 0,
            )
        }
        assertEquals("Keyboard-hidden fullscreen must leave the terminal top unreserved", 0, hiddenTop)

        ui.runOnUiThread { view.performClick() }
        awaitImeSettled(view, true) { it < fullHeight }
        val openTop = snapshot(view).location[1]
        assertTrue(
            "Fullscreen terminal top $openTop must clear status bar and cutout $reserve while the IME shows",
            openTop >= reserve,
        )

        val before = snapshot(view)
        scene.resizes.clear()
        begin(view)
        assertTrue("First hold with the keyboard open must stay in fullscreen", ui.runOnIdle { scene.fullscreen })
        assertStable("fullscreen keyboard begin", view, scene, before)
        ui.onNodeWithText("Copy selection").assertDoesNotExist()
        scene.copied = null
        ui.runOnUiThread { view.selection.copy(requireNotNull(view.selection.active)) }
        ui.waitForIdle()
        assertEquals("fullscreen\nime", scene.copied)
        assertStable("fullscreen keyboard copy", view, scene, before)

        ui.runOnUiThread { view.hideKeyboard() }
        awaitImeSettled(view, false) { it == fullHeight }
        val closedTop = snapshot(view).location[1]
        assertEquals("Closing the keyboard must restore keyboard-hidden fullscreen geometry", hiddenTop, closedTop)
        assertEquals("Closing the keyboard must restore full height", fullHeight, ui.runOnIdle { view.height })
    }

    @Test fun fullscreenCancelBeforeToolbarKeepsSelectionAdjustable() {
        val info = SessionInfo(SessionId("cancel-${UUID.randomUUID()}"), Environment.Android, "Phone")
        val scene = Scene(TerminalPane(info), info, RecordingSession("picked"))
        scene.fullscreen = true
        mount(scene)
        val view = terminal()
        awaitTerminal(view)
        ui.runOnIdle {
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
            try {
                view.selection.onLongPress(event)
                check(view.selection.selected)
                event.action = MotionEvent.ACTION_CANCEL
                assertTrue(view.selection.onTouchEvent(event) {})
                assertTrue(view.selection.selected)
                assertTrue(scene.fullscreen)
                check(view.selection.move(requireNotNull(view.selection.active), 1, 1, SelectionEdit.MoveEnd))
                view.selection.onTouchEvent(event) {}
                assertTrue(view.selection.selected)
                view.selection.clear()
            } finally {
                event.recycle()
            }
        }
    }
}
