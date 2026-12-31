package dev.local.ghostterm.ui.workspace

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.GuardedSelection
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.config.ScrollOnInput
import dev.local.ghostterm.launcher.terminalGraph
import dev.local.ghostterm.runtime.NativeVtBackend
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.vt.LiveVt
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Each scroll_on_input mode through the saved setting, a real swipe, the native VT and a keyboard-sized resize. */
internal class ScrollOnInputTest : WorkspaceNavigationFixture() {
    /** A shell that echoes. Output goes to the native VT and replies go nowhere. */
    private class EchoSession(fd: Int) : TerminalSession, AutoCloseable {
        private val vt = LiveVt.open(fd, Grid(40, 20, 8, 16), NativeVtBackend)
        private val latest = MutableStateFlow(checkNotNull(vt.frame()))
        private var grid: Grid? = null
        override val frame get() = latest
        override val frames = 0L
        private fun publish() { vt.frame()?.let { latest.value = it } }

        @Synchronized fun print(text: String) { vt.feed(text.encodeToByteArray()); publish() }
        override fun send(bytes: ByteArray) = print(bytes.decodeToString())
        override fun key(key: TerminalKey, modifiers: KeyModifiers) = print("\r\n")
        override fun paste(text: String) = true.also { print(text) }
        @Synchronized override fun resize(grid: Grid) {
            if (grid == this.grid) return
            this.grid = grid
            vt.resize(grid)
            publish()
        }
        @Synchronized override fun scroll(lines: Int) { vt.scroll(lines); publish() }
        @Synchronized override fun moveHistory(expected: Frame, lines: Int, allowed: () -> Boolean): Frame? {
            if (latest.value !== expected || !allowed()) return null
            return vt.moveHistory(expected, lines)?.also { latest.value = it }
        }
        override fun scrollAt(lines: Int, x: Float, y: Float) = scroll(lines)
        override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
        override fun resync() = Resync()
        override val selection = GuardedSelection(
            lock = this, onScreen = { latest.value }, apply = { _, _, _ -> false },
            applyRange = { false }, readText = { null }, publish = {},
        )
        override fun close() = vt.close()
    }

    private lateinit var fd: ParcelFileDescriptor
    private lateinit var session: EchoSession
    private var keyboard by mutableStateOf(false)
    private val services get() = context.terminalGraph

    @Before fun open() {
        fd = ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY)
        session = EchoSession(fd.fd)
    }

    @After fun close() {
        services.config.set("terminal.scroll_on_input", ScrollOnInput.Stay.configName)
        session.close()
        fd.close()
    }

    private fun Frame.top() = rows.first().joinToString("") { it.text }.trim()
    private fun shown() = ui.runOnIdle { requireNotNull(terminal().frame) }
    private fun Frame.live() = scrollBounds?.let { it.offset == it.maxOffset } == true

    private fun mount() {
        val info = SessionInfo(SessionId("scroll-${UUID.randomUUID()}"), Environment.Android, "Phone")
        ui.setContent {
            val services = services
            val binding = remember { services.localWork.bind(info, session, services) }
            val workspace = WorkspaceNavigation(
                fullscreen = false, changeFullscreen = {}, permanent = false, drawerOpen = false,
                tab = WorkspaceTab.Sessions, openDrawer = {}, navigate = {},
            )
            CompositionLocalProvider(LocalTerminalServices provides services) {
                Box(Modifier.fillMaxSize().padding(bottom = if (keyboard) 260.dp else 0.dp)) {
                    FocusTerminal(
                        info = TerminalPane(info), binding = binding, showKeyboardOnOpen = false,
                        onKeyboardRequested = {}, fontSize = 13f, onFontSizeChange = {}, workspace = workspace,
                        navigation = SessionNavigation(
                            count = 1, add = {}, choose = {}, step = {}, rename = {}, open = {},
                            context = null, readHistory = {},
                        ),
                        onClose = {}, onNewSession = {}, onCopy = {}, onPaste = { null },
                        onOpenLink = {}, onSystemBars = {},
                    )
                }
            }
        }
        ui.waitUntil(5000) { ui.runOnUiThread { terminal().frame != null && terminal().measureGrid() != null } }
        session.print((1..300).joinToString("\r\n", postfix = "\r\n$ ") { "line $it" })
        ui.waitForIdle()
    }

    /** Drag straight on the view: injected Compose swipes reach an embedded view only once on apksim. */
    private fun swipeToHistory(rows: Int = 12) {
        val started = SystemClock.uptimeMillis()
        fun touch(action: Int, step: Int) {
            ui.runOnUiThread {
                val view = terminal()
                val y = view.height * .2f + step * view.height * .6f / rows
                val event = MotionEvent.obtain(started, started + step * 40L, action, view.width / 2f, y, 0)
                try { view.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            ui.waitForIdle()
        }
        touch(MotionEvent.ACTION_DOWN, 0)
        for (step in 1..rows) touch(MotionEvent.ACTION_MOVE, step)
        touch(MotionEvent.ACTION_UP, rows)
        // A frame can be stable between two animation ticks while the final row is pending.
        ui.waitUntil(5000) {
            ui.runOnUiThread {
                val view = terminal()
                !view.historyInMotion && view.frame === session.frame.value
            }
        }
        ui.waitForIdle()
    }

    private fun type(text: String) {
        ui.runOnUiThread { terminal().port.input.onInput(text) }
        ui.waitForIdle()
    }

    private fun choose(mode: ScrollOnInput) {
        services.config.set("terminal.scroll_on_input", mode.configName)
        ui.waitForIdle()
    }

    private fun readThenType(mode: ScrollOnInput, openKeyboard: Boolean): Frame {
        mount()
        choose(mode)
        swipeToHistory()
        val reading = shown()
        assertTrue("swipe must leave live output", !reading.live())
        if (openKeyboard) ui.runOnIdle { keyboard = true }
        ui.waitForIdle()
        type("x")
        return reading
    }

    private fun assertBackReturnsToScrollableHistory(reading: Frame) {
        assertTrue("typing must jump to live", shown().live())
        ui.onNodeWithText("Back to reading", substring = true).assertIsDisplayed().performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Back to reading", substring = true).fetchSemanticsNodes().isEmpty() }
        ui.waitForIdle()
        assertEquals("the same row must be on top", reading.top(), shown().top())
        swipeToHistory()
        assertNotEquals("history must still scroll", reading.top(), shown().top())
    }

    @Test fun stayKeepsReadingWhenTheKeyboardOpens() {
        val reading = readThenType(ScrollOnInput.Stay, openKeyboard = true)
        assertEquals(reading.top(), shown().top())
        swipeToHistory()
        assertNotEquals("history must still scroll", reading.top(), shown().top())
    }

    @Test fun followJumpsToLive() {
        readThenType(ScrollOnInput.Follow, openKeyboard = false)
        assertTrue(shown().live())
    }

    @Test fun followJumpsToLiveAfterTheKeyboardOpens() {
        readThenType(ScrollOnInput.Follow, openKeyboard = true)
        assertTrue(shown().live())
    }

    @Test fun backReturnsToHistory() =
        assertBackReturnsToScrollableHistory(readThenType(ScrollOnInput.Back, openKeyboard = false))

    @Test fun backReturnsToHistoryAfterTheKeyboardOpens() =
        assertBackReturnsToScrollableHistory(readThenType(ScrollOnInput.Back, openKeyboard = true))

    @Test fun backShowsLiveWhenClosingTheKeyboardAlreadyRevealedTheRow() {
        mount()
        ui.runOnIdle { keyboard = true }
        ui.waitForIdle()
        choose(ScrollOnInput.Back)
        ui.runOnUiThread { session.scroll(-3) }
        ui.waitForIdle()
        type("x")
        ui.runOnIdle { keyboard = false }
        ui.waitForIdle()
        ui.onNodeWithText("Back to reading", substring = true).performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("Back to reading", substring = true).fetchSemanticsNodes().isEmpty() }
        assertTrue("the row is on the live screen, so nothing should freeze", shown().live())
    }

    @Test fun changingModeWhileReadingAppliesToTheNextInput() {
        readThenType(ScrollOnInput.Stay, openKeyboard = false)
        assertTrue(!shown().live())
        choose(ScrollOnInput.Follow)
        type("y")
        assertTrue(shown().live())
    }
}
