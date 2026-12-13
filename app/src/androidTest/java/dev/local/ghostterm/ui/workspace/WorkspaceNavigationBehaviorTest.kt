package dev.local.ghostterm.ui.workspace

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.allViews
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.link.*
import dev.local.ghostterm.terminalGraph
import dev.local.ghostterm.ui.TerminalView
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test

class WorkspaceNavigationBehaviorTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val graph get() = context.terminalGraph
    private val window = WorkspaceWindow({ _, _, _ -> }, { null }, {}, { _, _ -> }, {}, {})
    private val dir by lazy { File(context.cacheDir, UUID.randomUUID().toString()) }
    private val vault by lazy { Vault(dir) }
    private var access: LinkAccess? = null
    private var localId: SessionId? = null
    private var mounted by mutableStateOf(true)
    private var exits = 0
    private val width = mutableStateOf(380.dp)
    private val host = Host("offline", "Laptop", "unused")
    private val remote = Remote("saved", "Work", host.id)

    @After fun release() {
        ui.runOnUiThread { mounted = false }
        ui.waitForIdle()
        localId?.let { graph.sessions.close(it) }
        access?.close()
        dir.deleteRecursively()
    }

    private fun render(content: @Composable (Workspace) -> Unit) {
        val workspace = ui.runOnUiThread {
            Workspace(graph.sessions, graph.distros, graph.control, graph.phoneStorage, graph.feedback, {}, {}, ui.activity.lifecycle, null)
        }
        ui.setContent { if (mounted) Box(Modifier.requiredWidth(width.value)) { content(workspace) } }
    }

    private fun local() {
        localId = graph.sessions.open(Environment.Android, title = "Phone")
        val app = graph
        render { workspace ->
            WorkspaceScreen(workspace, window, app.feedback) { state, session, navigation ->
                TerminalScreen(state, session, workspace, window, app.feedback, app.dictationEngines,
                    app.dictationStore, app.recorder, app.config, navigation)
            }
        }
    }

    private fun linked(attachment: Attach = Attach(host, remote, false, null), online: Boolean = false) {
        val owner = LinkAccess(vault.secret())
        access = owner
        if (!online) owner.updateRoute(null)
        owner.recorder.start()
        render { workspace ->
            CompositionLocalProvider(CurrentAccess provides owner) {
                var current by remember { mutableStateOf(attachment) }
                val shells = remember { mutableStateListOf(attachment.remote) }
                LinkedScreen(current, window, workspace, vault, listOf(attachment.host), shells,
                    local = { exits++ }, onPruned = {}) { next ->
                    if (next == null) exits++ else {
                        if (next.create) shells.add(next.remote)
                        current = next
                    }
                }
            }
        }
    }

    private fun back() {
        ui.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
    }

    private fun button(name: String) = ui.onNodeWithContentDescription(name)
    private fun text(name: String) = ui.onNodeWithText(name)
    private fun choose(name: String) = text(name).performScrollTo().performClick()
    private fun badge() = button("Sessions, 1").performClick()
    private fun drawer() = button("Dismiss switcher")
    private fun terminal() = ui.runOnUiThread { ui.activity.window.decorView.allViews.filterIsInstance<TerminalView>().single() }
    private fun swipe(start: Float) {
        ui.onRoot().performTouchInput { swipe(Offset(start, centerY), Offset(right - 5f, centerY)) }
    }

    @Test fun badgeAndNameOpenTheSameSessions() {
        local()
        badge()
        text("Ghost Link & saved history").assertExists()
        drawer().performClick()
        text("Phone").performClick()
        drawer().assertIsDisplayed()
        text("Terminal config").assertExists()
    }

    @Test fun onlyTheLeftEdgeOpensNavigation() {
        local()
        swipe(240f)
        drawer().assertDoesNotExist()
        swipe(4f)
        drawer().assertIsDisplayed()
    }

    @Test fun configFromDrawerAndOverflowKeepsTheTerminalMounted() {
        local()
        val original = terminal()
        badge()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        button("Terminal options").performClick()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        text("‹ Back").performClick()
        assertSame(original, terminal())
    }

    @Test fun dictationFromBothEntryPoints() {
        local()
        badge()
        choose("Dictation settings")
        text("Done").performClick()
        button("Terminal options").performClick()
        choose("Dictation settings")
        text("Done").assertIsDisplayed()
        back()
        button("Terminal options").assertIsDisplayed()
    }

    @Test fun backDismissesNavigationBeforeDetach() {
        linked()
        text("Sessions").performClick()
        drawer().assertIsDisplayed()
        back()
        drawer().assertDoesNotExist()
        assertEquals(0, exits)
        back()
        assertEquals(1, exits)
    }

    @Test fun fullscreenStillHasSettings() {
        local()
        button("Fullscreen").performClick()
        swipe(4f)
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        button("Terminal options").assertDoesNotExist()
    }

    @Test fun exitFullscreenRestoresTheSameSession() {
        local()
        val original = terminal()
        button("Fullscreen").performClick()
        swipe(4f)
        choose("Exit fullscreen")
        text("Phone").assertIsDisplayed()
        assertSame(original, terminal())
    }

    @Test fun restoredReaderKeepsItsPositionBehindSettings() {
        val page = ReadingPage(List(200) { "line $it" }, 60)
        val saved = SavedPage(remote.id, "Work", 1L, page)
        vault.resume(remote.id, true)
        linked(requireNotNull(vault.restore(listOf(host), listOf(remote), listOf(saved))))
        text("line 60").assertIsDisplayed()
        text("Sessions").performClick()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        text("line 60").assertIsDisplayed()
        assertEquals(60, page.row)
        assertEquals(0, exits)
    }

    @Test fun settingsBlockInputAndRestoreOnlyAnOpenKeyboard() {
        local()
        val view = terminal()
        fun ime() = ui.runOnUiThread {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        ui.runOnUiThread { view.performClick() }
        ui.waitUntil(5000) { ime() }
        badge()
        choose("Terminal config")
        ui.waitUntil(5000) { !ime() }
        ui.runOnIdle {
            assertFalse(view.isFocusable)
            view.onCreateInputConnection(EditorInfo()).commitText("echo LEAKED\r", 1)
        }
        back()
        ui.waitUntil(5000) { ime() }
        ui.runOnIdle {
            assertFalse(requireNotNull(view.frame).text().contains("LEAKED"))
            view.hideKeyboard()
        }
        ui.waitUntil(5000) { !ime() }
        badge()
        drawer().assertIsDisplayed()
        back()
        assertFalse(ime())
        ui.runOnIdle { assertTrue("Drawer should return hardware focus", view.hasFocus()) }
        badge()
        choose("Terminal config")
        text("Reload").assertExists()
        back()
        ui.runOnIdle { assertTrue("Settings should return hardware focus", view.hasFocus()) }
        assertFalse(ime())
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_Q)
        ui.waitUntil(3000) { ui.runOnUiThread { view.frame?.text()?.trimEnd()?.endsWith("q") == true } }
    }

    @Test fun widthThresholdChangesLayoutWithoutDuplicatingNavigation() {
        width.value = 599.dp
        linked()
        text("Settings").assertDoesNotExist()
        text("Sessions").performClick()
        drawer().assertExists()
        ui.runOnIdle { width.value = 600.dp }
        ui.onAllNodesWithText("Settings").assertCountEquals(1)
        drawer().assertDoesNotExist()
        ui.runOnIdle { width.value = 599.dp }
        text("Settings").assertDoesNotExist()
        assertEquals(0, exits)
    }

    @Test fun offlineWithNoLocalShellsCanManageThePhone() {
        assertTrue(graph.sessions.list.value.isEmpty())
        linked()
        text("Offline · waiting for network").assertExists()
        for (destination in listOf("Distros", "Control")) {
            text("Sessions").performClick()
            text("Attached").assertExists()
            choose(destination)
            text("‹ Terminal").assertIsDisplayed()
            back()
        }
        assertEquals(0, exits)
    }

    /** Pass an invitation from a disposable ghostd --emulator and approve only the logged test identity. */
    @Test fun pairedShellSurvivesSettingsAndReconnect() {
        val invite = InstrumentationRegistry.getArguments().getString("invite")
        assumeNotNull(invite)
        val parts = requireNotNull(invite).split(".")
        val key = vault.secret()
        val target = Host(LinkNative.call(key, parts[1], "host", "", -1, -1), "Mac", parts[1])
        val device = LinkNative.call(key, "", "device", "", -1, -1)
        android.util.Log.i("NavigationTest", "Device $device")
        check(LinkNative.call(key, target.ticket, "pair", parts[2], -1, -1) == "paired")
        val shell = Remote(UUID.randomUUID().toString(), "Live shell", target.id, privateHistory = true)
        vault.remember(target)
        vault.remember(shell)
        linked(Attach(target, shell, true, null), online = true)
        ui.waitUntil(25_000) { ui.onAllNodesWithContentDescription("Sessions, 1").fetchSemanticsNodes().isNotEmpty() }
        val view = terminal()
        fun pid(label: String): String {
            ui.waitForIdle()
            ui.waitUntil(5000) { ui.runOnUiThread { terminal().isFocusable && terminal().hasWindowFocus() } }
            ui.runOnUiThread { terminal().onInput("echo $label-\$\$\r") }
            val pattern = Regex("$label-([0-9]+)")
            fun output() = ui.runOnUiThread { pattern.find(terminal().frame?.text().orEmpty()) }
            ui.waitUntil(8000) { output() != null }
            return requireNotNull(output()).groupValues[1]
        }
        val original = pid("BEFORE")
        badge()
        text("Attached").assertExists()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        text("Live shell").performClick()
        choose("Dictation settings")
        text("Done").performClick()
        button("Terminal options").performClick()
        choose("Terminal config")
        text("‹ Back").performClick()
        assertSame(view, terminal())
        assertEquals(original, pid("AFTER"))
        button("Fullscreen").performClick()
        swipe(4f)
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        button("Terminal options").assertDoesNotExist()
        swipe(4f)
        choose("Exit fullscreen")
        assertEquals(original, pid("RESTORED"))
        val recording = requireNotNull(access).recorder.report()
        assertEquals(1, Regex("Creating").findAll(recording).count())
        assertFalse("Detached" in recording || "Attaching" in recording)
        assertEquals(0, exits)
        button("Terminal options").performClick()
        choose("Reconnect")
        swipe(4f)
        drawer().assertExists()
        back()
        ui.waitUntil(25_000) { requireNotNull(access).recorder.report().lines().count { " Live" in it } >= 2 }
        assertEquals(original, pid("RECONNECTED"))

        button("Fullscreen").performClick()
        swipe(4f)
        text("+ New").performClick()
        text("Start shell").performClick()
        fun awaitLive(count: Int) {
            ui.waitUntil(25_000) { requireNotNull(access).recorder.report().lines().count { " Live" in it } >= count }
            ui.waitForIdle()
            button("Terminal options").assertDoesNotExist()
            swipe(4f)
            text("Exit fullscreen").assertExists()
        }
        awaitLive(3)
        text("Live shell").performClick()
        awaitLive(4)
        choose("Exit fullscreen")
        assertEquals(original, pid("SWITCHED"))
    }
}
