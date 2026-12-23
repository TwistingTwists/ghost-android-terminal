package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.config.ConfigHistory
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.launcher.terminalGraph
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.notices.TerminalNoticeOverlay
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalServices
import dev.local.ghostterm.ui.terminal.TerminalView
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class KeyboardGridTest : WorkspaceNavigationFixture() {
    private class FakeClock(var nowMs: Long = 100L) {
        operator fun invoke(): Long = nowMs
    }

    private class ManualScheduler : NoticeScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    private fun noticeCandidate(
        queue: NoticeQueue<String>,
        receipt: NoticeReceipt<String>,
        onPresent: (() -> Unit)? = null,
    ): NoticeCandidate = NoticeCandidate(
        id = receipt.id,
        admittedAtMs = receipt.admittedAtMs,
        source = NoticeSourceOrder.GAP,
        text = receipt.value,
        tone = NoticeTone.Warning,
        omitted = receipt.omitted,
        dismiss = { queue.dismiss(receipt.id) },
        present = { id, token ->
            onPresent?.invoke()
            queue.present(id, token)
        },
        hide = { token -> queue.hide(token) },
    )

    private fun openRecordingSession(): Triple<SessionId, SessionInfo, Pair<TerminalSession, CopyOnWriteArrayList<Grid>>> {
        val sessions = context.terminalGraph.sessions
        val id = sessions.open(Environment.Android, title = "Phone")
        val delegate = sessions.attach(id)
        val resizes = CopyOnWriteArrayList<Grid>()
        var lastGrid: Grid? = null
        val wrapped = object : TerminalSession by delegate {
            override fun resize(grid: Grid) {
                if (grid != lastGrid) {
                    lastGrid = grid
                    resizes.add(grid)
                }
                delegate.resize(grid)
            }
        }
        val info = SessionInfo(id, Environment.Android, "Phone")
        return Triple(id, info, wrapped to resizes)
    }

    private fun awaitKeyboard(view: TerminalView, visible: Boolean) {
        ui.waitUntil(5000) {
            ui.runOnUiThread {
                ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == visible &&
                    (!visible || view.hasFocus())
            }
        }
        ui.waitForIdle()
    }

    private fun baseNavigation() = SessionNavigation(
        count = 1,
        add = null,
        choose = {},
        step = {},
        rename = {},
        open = {},
        context = null,
        readHistory = {},
    )

    @Test fun overflowSettingsRestoreShellDimensionsWithKeyboard() {
        configureWindowForIme()
        local()
        val view = terminal()
        ui.runOnUiThread { view.performClick() }
        awaitKeyboard(view, true)
        button("Terminal options").performClick()
        choose("Terminal config")
        awaitKeyboard(view, false)
        back()
        awaitKeyboard(view, true)

        // Sample the view without forwarding a resize that could mask a stale PTY.
        val grid = ui.runOnIdle { requireNotNull(view.measureGrid()) }
        ui.runOnUiThread { view.port.input.onInput("echo SIZE-\$(stty size)\r") }
        val size = Regex("SIZE-([0-9]+) ([0-9]+)")
        fun result() = ui.runOnUiThread { size.find(view.frame?.text().orEmpty())?.value }
        ui.waitUntil(5000) { result() != null }
        assertEquals("SIZE-${grid.rows} ${grid.columns}", result())
    }

    @Test fun noticesAddZeroPtyResizesAcrossRotationImeAndFullscreen() {
        configureWindowForIme()
        val sessions = context.terminalGraph.sessions
        val (id, info, sessionAndResizes) = openRecordingSession()
        val (wrapped, resizes) = sessionAndResizes
        val metrics = context.resources.displayMetrics
        val fullW = (metrics.widthPixels / metrics.density).toInt().coerceAtLeast(320)
        val fullH = (metrics.heightPixels / metrics.density).toInt().coerceAtLeast(480)
        val rotatedW = (fullW - 60).coerceAtLeast(240)
        val rotatedH = (fullH * 6 / 10).coerceAtLeast(280)

        var boxSize by mutableStateOf<Pair<Dp, Dp>>(fullW.dp to fullH.dp)
        var fullscreen by mutableStateOf(false)
        var liveChips by mutableStateOf<List<LiveChip>>(emptyList())
        var notices by mutableStateOf<List<NoticeCandidate>>(emptyList())
        val queue = NoticeQueue<String>(clock = FakeClock()::invoke, scheduler = ManualScheduler())

        try {
            ui.setContent {
                val services = context.terminalGraph
                val binding = remember { services.localWork.bind(info, wrapped, services) }
                val nav = remember(fullscreen) {
                    WorkspaceNavigation(
                        fullscreen = fullscreen,
                        changeFullscreen = { fullscreen = it },
                        permanent = false,
                        drawerOpen = false,
                        tab = WorkspaceTab.Sessions,
                        openDrawer = {},
                        navigate = {},
                    )
                }
                CompositionLocalProvider(LocalTerminalServices provides services) {
                    Box(Modifier.size(boxSize.first, boxSize.second)) {
                        FocusTerminal(
                            info = TerminalPane(info),
                            binding = binding,
                            showKeyboardOnOpen = false,
                            onKeyboardRequested = {},
                            fontSize = 13f,
                            onFontSizeChange = {},
                            workspace = nav,
                            navigation = baseNavigation(),
                            onClose = {},
                            onNewSession = null,
                            onCopy = {},
                            onPaste = { null },
                            onOpenLink = {},
                            onSystemBars = {},
                            liveChips = liveChips,
                            notices = notices,
                        )
                    }
                }
            }
            val view = terminal()
            ui.waitUntil(5000) { ui.runOnUiThread { view.frame != null } }
            ui.waitForIdle()

            fun runDeterministicResizeSequence(): Pair<List<Grid>, Grid> {
                val initial = ui.runOnIdle { requireNotNull(view.measureGrid()) }
                resizes.clear()
                ui.runOnIdle { boxSize = rotatedW.dp to rotatedH.dp }
                ui.waitUntil(5000) { ui.runOnUiThread { view.measureGrid() != initial } }
                ui.waitForIdle()

                ui.runOnIdle { boxSize = fullW.dp to fullH.dp }
                ui.waitUntil(5000) { ui.runOnUiThread { view.measureGrid() == initial } }
                ui.waitForIdle()

                ui.runOnIdle { fullscreen = true }
                ui.waitForIdle()

                ui.runOnIdle { fullscreen = false }
                ui.waitForIdle()

                return resizes.toList() to ui.runOnIdle { requireNotNull(view.measureGrid()) }
            }

            fun runImeSettledGrids(): Pair<Grid, Grid> {
                val fullHeight = ui.runOnIdle { view.height }
                resizes.clear()
                ui.runOnUiThread { view.performClick() }
                awaitImeSettled(view, true) { it < fullHeight }
                val shown = ui.runOnIdle { requireNotNull(view.measureGrid()) }
                ui.waitUntil(5000) { resizes.lastOrNull() == shown }
                assertEquals("Only the open keyboard grid should reach the PTY", listOf(shown), resizes.toList())
                resizes.clear()
                ui.runOnUiThread { view.hideKeyboard() }
                awaitImeSettled(view, false) { it == fullHeight }
                val hidden = ui.runOnIdle { requireNotNull(view.measureGrid()) }
                ui.waitUntil(5000) { resizes.lastOrNull() == hidden }
                assertEquals("Only the closed keyboard grid should reach the PTY", listOf(hidden), resizes.toList())
                return shown to hidden
            }

            val (baselineCalls, baselineGrid) = runDeterministicResizeSequence()
            assertTrue("Expected real PTY resizes during geometry sequence", baselineCalls.isNotEmpty())
            val baselineIme = runImeSettledGrids()

            // Show a live chip and a real receipt before running the identical geometry sequence.
            val receiptId = requireNotNull(queue.post("History trimmed", 6_000L))
            val receipt = requireNotNull(queue.observe().value)
            resizes.clear()
            ui.runOnIdle {
                liveChips = listOf(
                    LiveChip(
                        key = "xfer-1",
                        text = "Uploading 12 KiB",
                        tone = NoticeTone.Progress,
                        source = NoticeSourceOrder.TRANSFER,
                        isTransfer = true,
                    ),
                )
                notices = listOf(noticeCandidate(queue, receipt))
            }
            ui.onNodeWithText("Uploading 12 KiB").assertIsDisplayed()
            ui.onNodeWithText("History trimmed").assertIsDisplayed()
            assertEquals("Showing notices must trigger zero PTY resizes", emptyList<Grid>(), resizes.toList())

            val (withNoticeCalls, withNoticeGrid) = runDeterministicResizeSequence()
            assertEquals("Notices must add zero PTY resize calls", baselineCalls.size, withNoticeCalls.size)
            assertEquals("PTY resize sequence must match with and without notices", baselineCalls, withNoticeCalls)
            assertEquals("Final grid must match", baselineGrid, withNoticeGrid)

            val withNoticeIme = runImeSettledGrids()
            assertEquals("Settled IME grids must match with and without notices", baselineIme, withNoticeIme)

            // Updating live chips and dismissing the receipt while stationary adds zero resizes.
            resizes.clear()
            ui.runOnIdle {
                liveChips = listOf(
                    LiveChip(
                        key = "xfer-1",
                        text = "Uploading 64 KiB",
                        tone = NoticeTone.Progress,
                        source = NoticeSourceOrder.TRANSFER,
                        isTransfer = true,
                    ),
                )
            }
            ui.onNodeWithText("Uploading 64 KiB").assertIsDisplayed()
            ui.onNodeWithContentDescription("Dismiss notice").performClick()
            ui.waitForIdle()
            assertEquals(receiptId, receipt.id)
            assertEquals("Updating and dismissing notices must trigger zero resizes", emptyList<Grid>(), resizes.toList())
        } finally {
            queue.close()
            sessions.close(id)
        }
    }

    @Test fun noticesPreserveFocusPoliteAnnouncementsAndPassThrough() {
        val sessions = context.terminalGraph.sessions
        val (id, info, sessionAndResizes) = openRecordingSession()
        val (wrapped, resizes) = sessionAndResizes
        var liveChips by mutableStateOf<List<LiveChip>>(emptyList())
        var sessionState by mutableStateOf(info)
        var drawerOpen by mutableStateOf(false)
        var fullscreen by mutableStateOf(false)
        val presentCalls = AtomicInteger(0)
        val queue = NoticeQueue<String>(clock = FakeClock()::invoke, scheduler = ManualScheduler())
        val configScope = CoroutineScope(SupervisorJob())
        val configDir = File(context.cacheDir, "cfg-${UUID.randomUUID()}")
        val historyDir = File(context.cacheDir, "cfg-hist-${UUID.randomUUID()}")
        val isolatedConfig = ConfigStore(
            context = context,
            scope = configScope,
            root = configDir,
            historyStore = ConfigHistory(historyDir),
        )
        isolatedConfig.set("bar.fullscreen", "\"hidden\"")

        try {
            val baseServices = context.terminalGraph
            val services = object : TerminalServices by baseServices {
                override val config: ConfigStore = isolatedConfig
            }
            ui.setContent {
                val binding = remember { services.localWork.bind(info, wrapped, services) }
                val currentReceipt by queue.observe().collectAsStateWithLifecycle()
                val currentNotices = remember(currentReceipt) {
                    currentReceipt?.let { listOf(noticeCandidate(queue, it) { presentCalls.incrementAndGet() }) }.orEmpty()
                }
                val nav = remember(fullscreen, drawerOpen) {
                    WorkspaceNavigation(
                        fullscreen = fullscreen,
                        changeFullscreen = { fullscreen = it },
                        permanent = false,
                        drawerOpen = drawerOpen,
                        tab = WorkspaceTab.Sessions,
                        openDrawer = { drawerOpen = true },
                        navigate = {},
                    )
                }
                CompositionLocalProvider(LocalTerminalServices provides services) {
                    FocusTerminal(
                        info = TerminalPane(sessionState),
                        binding = binding,
                        showKeyboardOnOpen = false,
                        onKeyboardRequested = {},
                        fontSize = 13f,
                        onFontSizeChange = {},
                        workspace = nav,
                        navigation = baseNavigation(),
                        onClose = {},
                        onNewSession = {},
                        onCopy = {},
                        onPaste = { null },
                        onOpenLink = {},
                        onSystemBars = {},
                        liveChips = liveChips,
                        notices = currentNotices,
                    )
                }
            }
            val view = terminal()
            ui.waitUntil(5000) { ui.runOnUiThread { view.frame != null } }
            ui.runOnUiThread { view.requestFocus() }
            ui.waitUntil(5000) { ui.runOnUiThread { view.hasFocus() } }
            val stableGrid = ui.runOnIdle { requireNotNull(view.measureGrid()) }
            resizes.clear()

            // Show live reconnect status (through SessionOverlay.toLiveChip) + receipt chip.
            queue.post("Saved notice", 6_000L)
            ui.runOnIdle {
                sessionState = info.copy(disconnected = true, attempt = 2, lastError = "reset")
                liveChips = listOf(
                    LiveChip(
                        key = "xfer-live",
                        text = "Copying 8 KiB",
                        tone = NoticeTone.Progress,
                        source = NoticeSourceOrder.TRANSFER,
                        isTransfer = true,
                    ),
                )
            }
            ui.onNodeWithText("Reconnecting… attempt 2").assertIsDisplayed()
            ui.onNodeWithText("Copying 8 KiB").assertIsDisplayed()
            ui.onNodeWithText("Saved notice").assertIsDisplayed()

            // Receipt uses polite live region; live chips stay silent.
            val politeMatcher = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            ui.onNode(
                hasText("Saved notice") and hasAnyAncestor(politeMatcher),
                useUnmergedTree = true,
            ).assertExists()
            ui.onNode(
                hasText("Copying 8 KiB") and hasAnyAncestor(politeMatcher),
                useUnmergedTree = true,
            ).assertDoesNotExist()
            ui.onNode(
                hasText("Reconnecting… attempt 2") and hasAnyAncestor(politeMatcher),
                useUnmergedTree = true,
            ).assertDoesNotExist()

            // Showing notices never steals hardware focus or resizes the terminal.
            assertTrue("Hardware focus must stay in terminal", ui.runOnUiThread { view.hasFocus() })
            assertEquals(stableGrid, ui.runOnIdle { requireNotNull(view.measureGrid()) })
            assertEquals(0, resizes.size)

            // Hidden rail in fullscreen keeps the top-start sidebar button unobstructed.
            ui.runOnIdle { fullscreen = true }
            val sidebarBounds = ui.onNodeWithContentDescription("Open sidebar").assertIsDisplayed().getUnclippedBoundsInRoot()
            val noticeBounds = ui.onNodeWithText("Saved notice").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(
                "Notice must clear top-start sidebar button ($noticeBounds vs $sidebarBounds)",
                noticeBounds.left >= sidebarBounds.right || noticeBounds.top >= sidebarBounds.bottom,
            )

            // Drawer open hides notices and pauses presentation.
            val presentedBeforeDrawer = presentCalls.get()
            ui.runOnIdle { drawerOpen = true }
            ui.onNodeWithText("Saved notice").assertDoesNotExist()
            ui.onNodeWithText("Copying 8 KiB").assertDoesNotExist()
            assertEquals(presentedBeforeDrawer, presentCalls.get())
            ui.runOnIdle { drawerOpen = false }
            ui.onNodeWithText("Saved notice").assertIsDisplayed()
            assertTrue("Presentation should resume after drawer closes", presentCalls.get() > presentedBeforeDrawer)

            // Reader mode pauses notices until returning to live view.
            ui.runOnIdle { fullscreen = false }
            ui.waitForIdle()
            ui.onNodeWithContentDescription("Terminal options").performClick()
            ui.onNodeWithText("Reader").performClick()
            ui.onNodeWithText("Live").assertIsDisplayed()
            ui.onNodeWithText("Saved notice").assertDoesNotExist()
            ui.onNodeWithText("Live").performClick()
            ui.onNodeWithText("Saved notice").assertIsDisplayed()

            // Tapping outside the chip passes through directly to TerminalView.
            val tapCount = AtomicInteger(0)
            val rootView = ui.activity.window.decorView.findViewById<android.view.View>(android.R.id.content)
            val tapOffset = ui.runOnUiThread {
                val orig = view.port
                view.bind(
                    port = orig.copy(
                        viewport = orig.viewport.copy(
                            onTap = { _, _, _ -> tapCount.incrementAndGet(); true },
                        ),
                    ),
                )
                val rootLoc = IntArray(2)
                val viewLoc = IntArray(2)
                rootView.getLocationOnScreen(rootLoc)
                view.getLocationOnScreen(viewLoc)
                val x = (viewLoc[0] - rootLoc[0]) + view.width / 2f
                val y = (viewLoc[1] - rootLoc[1]) + view.height * 0.75f
                Offset(x, y)
            }
            val noticeBottomPx = with(ui.density) {
                ui.onNodeWithText("Saved notice").getUnclippedBoundsInRoot().bottom.toPx()
            }
            assertTrue("Tap target must sit below the notice chip", tapOffset.y > noticeBottomPx + 8f)
            ui.onRoot().performTouchInput { click(tapOffset) }
            ui.waitForIdle()
            assertEquals("Tap outside notice must reach TerminalView", 1, tapCount.get())
            assertTrue("Tapping outside notice must keep focus in terminal", ui.runOnUiThread { view.hasFocus() })

            // Dismissing notice keeps grid, resize count, and hardware focus intact.
            resizes.clear()
            ui.onNodeWithContentDescription("Dismiss notice").performClick()
            ui.onNodeWithText("Saved notice").assertDoesNotExist()
            assertTrue("Dismissing notice must keep focus in terminal", ui.runOnUiThread { view.hasFocus() })
            assertEquals(stableGrid, ui.runOnIdle { requireNotNull(view.measureGrid()) })
            assertEquals(0, resizes.size)
        } finally {
            queue.close()
            configScope.cancel()
            configDir.deleteRecursively()
            historyDir.deleteRecursively()
            sessions.close(id)
        }
    }

    @Test fun overlayPausesWhenRoomIsTooSmallForCutoutAndTranscriptClearance() {
        val queue = NoticeQueue<String>(clock = FakeClock()::invoke, scheduler = ManualScheduler())
        var presentCount = 0
        var roomSize by mutableStateOf(180.dp to 120.dp)
        try {
            queue.post("Cleared warning", 6_000L)
            val receipt = requireNotNull(queue.observe().value)
            ui.setContent {
                Box(Modifier.size(roomSize.first, roomSize.second)) {
                    TerminalNoticeOverlay(
                        liveChips = emptyList(),
                        receipts = listOf(noticeCandidate(queue, receipt) { presentCount++ }),
                        eligible = true,
                        reserveTopStart = true,
                        reserveBottomCenter = true,
                        respectBottomCutout = true,
                    )
                }
            }
            ui.waitForIdle()
            assertFalse("Receipt must pause when reserved clearance leaves insufficient room", presentCount > 0)
            ui.onNodeWithText("Cleared warning").assertDoesNotExist()

            ui.runOnIdle { roomSize = 360.dp to 240.dp }
            ui.onNodeWithText("Cleared warning").assertIsDisplayed()
            assertEquals(1, presentCount)
        } finally {
            queue.close()
        }
    }
}
