package dev.local.ghostterm.ui.workspace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import dev.local.ghostterm.core.Foreground
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.launcher.terminalGraph
import dev.local.ghostterm.link.*
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.reader.ReaderStateKey
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.link.CurrentAccess
import dev.local.ghostterm.ui.link.LinkedScreen
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.ui.terminal.TerminalView
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

internal abstract class WorkspaceNavigationFixture {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    protected val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val graph get() = context.terminalGraph
    protected var copied: String? = null
    private val window = WorkspaceWindow({ _, text, _ -> copied = text }, { null }, {}, {})
    private val dir by lazy { File(context.cacheDir, UUID.randomUUID().toString()) }
    protected val vault by lazy { Vault(dir) }
    protected var access: LinkAccess? = null
    private var localId: SessionId? = null
    protected lateinit var connection: LinkConnection
    protected var showLinked by mutableStateOf(true)
    private var mounted by mutableStateOf(true)
    protected var exits = 0
    protected var localDestination: WorkspaceTab? = null
    protected val width = mutableStateOf(380.dp)
    protected val host = Host("offline", "Laptop", "x".repeat(4097))
    protected val remote = Remote("saved", "Work", host.id)

    @After fun release() {
        ui.runOnUiThread { mounted = false }
        ui.waitForIdle()
        localId?.let { graph.sessions.close(it) }
        access?.close()
        dir.deleteRecursively()
    }

    private fun render(sessions: Sessions = graph.sessions, content: @Composable (Workspace) -> Unit) {
        val workspace = ui.runOnUiThread {
            Workspace(
                sessions, graph.distros, graph.control, graph.phoneStorage, {}, {}, ui.activity.lifecycle, null,
                androidx.lifecycle.ViewModelProvider(ui.activity)[SetupRequests::class.java], graph.dispatchers,
            )
        }
        ui.setContent {
            CompositionLocalProvider(LocalHistoryStore provides vault, LocalTerminalServices provides graph) {
                if (mounted) Box(Modifier.requiredWidth(width.value)) { content(workspace) }
            }
        }
    }

    /** An isolated empty session store: this phone has no local shells to fall back on. */
    protected class EmptySessions : Sessions {
        override val list = MutableStateFlow<List<SessionInfo>>(emptyList())
        val opened = mutableListOf<Environment>()
        val closed = mutableListOf<SessionId>()

        override fun open(environment: Environment, mission: Mission, title: String?, grid: Grid, command: SessionCommand?): SessionId {
            opened += environment
            return SessionId(UUID.randomUUID().toString())
        }

        override fun attach(id: SessionId): TerminalSession = error("No local shell should be attached.")
        override fun rename(id: SessionId, title: String) = error("No local shell should be renamed.")
        override fun close(id: SessionId) { closed += id }
    }

    @Suppress("DEPRECATION") // Match the manifest soft input mode on API 30.
    protected fun configureWindowForIme() {
        ui.runOnUiThread {
            ui.activity.enableEdgeToEdge()
            ui.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    /** IME visibility can lead the layout pass, so wait until height reaches its target and stops moving. */
    protected fun awaitImeSettled(view: TerminalView, visible: Boolean, height: (Int) -> Boolean) {
        var previous: Pair<Int, Int>? = null
        var stable = 0
        ui.waitUntil(5000) {
            val current = ui.runOnUiThread {
                val root = androidx.core.view.ViewCompat.getRootWindowInsets(view)
                if (root?.isVisible(WindowInsetsCompat.Type.ime()) != visible || (visible && !view.hasFocus())) return@runOnUiThread null
                val insets = root.getInsets(WindowInsetsCompat.Type.ime())
                view.height to insets.bottom
            }
            stable = if (current != null && height(current.first) && current == previous) stable + 1 else 0
            previous = current
            stable >= 5
        }
        ui.waitForIdle()
    }

    protected fun localShell() = graph.sessions.attach(requireNotNull(localId))

    protected fun local(sessions: Sessions = graph.sessions) {
        localId = graph.sessions.open(Environment.Android, title = "Phone")
        render(sessions) { workspace ->
            WorkspaceScreen(workspace, window) { state, session, navigation ->
                TerminalScreen(state, session, workspace, window, navigation)
            }
        }
    }

    protected fun linked(
        attachment: Attach = Attach(host, remote, false, null),
        hosts: List<Host> = listOf(attachment.host),
        sessions: Sessions = EmptySessions(),
    ) {
        val owner = LinkAccess(vault.secret())
        access = owner
        owner.updateRoute(null)
        owner.recorder.start()
        render(sessions) { workspace ->
            CompositionLocalProvider(CurrentAccess provides owner, CurrentPreview provides remember(owner) { PreviewController() }) {
                var current by remember { mutableStateOf(attachment) }
                val shells = remember { mutableStateListOf(attachment.remote) }
                val scope = rememberCoroutineScope()
                val work = remember(current.remote.id) { SessionWork(scope) }
                val link = remember(work) { LinkConnection(scope, owner, vault, context.cacheDir, current, work) }
                DisposableEffect(link) {
                    onDispose {
                        link.close()
                        work.close()
                    }
                }
                SideEffect { connection = link; link.update(current) }
                if (showLinked) LinkedScreen(link, window, workspace, vault, hosts, shells,
                    local = { localDestination = workspace.observe().value.tab; exits++ }, onPruned = {}) { next ->
                    if (next == null) exits++ else {
                        if (next.create) shells.add(next.remote)
                        current = next
                    }
                }
            }
        }
    }

    protected fun back() {
        ui.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
    }

    protected fun button(name: String) = ui.onNodeWithContentDescription(name)
    protected fun text(name: String) = ui.onNodeWithText(name)
    protected fun choose(name: String) = text(name).performScrollTo().performClick()
    protected fun badge() = button("Sessions, 1").performClick()
    protected fun drawer() = button("Dismiss switcher")
    protected fun terminal() = ui.runOnUiThread { ui.activity.window.decorView.allViews.filterIsInstance<TerminalView>().single() }
    protected fun swipe(start: Float) {
        ui.onRoot().performTouchInput { swipe(Offset(start, centerY), Offset(right - 5f, centerY)) }
    }
}

internal class WorkspaceNavigationBehaviorTest : WorkspaceNavigationFixture() {
    // A forced 380 dp viewport can start *inside* the system gesture area or miss it entirely.
    private fun usePhoneWidth() {
        val metrics = context.resources.displayMetrics
        width.value = (metrics.widthPixels / metrics.density).dp
        assumeTrue("Requires a phone with a modal drawer", width.value < PermanentDrawerWidth)
    }

    private fun systemSwipe(offsetDp: Int) {
        ui.waitForIdle()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val (end, y) = ui.runOnUiThread {
            val content = requireNotNull(ui.activity.findViewById<View>(android.R.id.content))
            val origin = IntArray(2)
            content.getLocationOnScreen(origin)
            val center = origin[1] + content.height / 2
            content.width * 2 / 3 to center + (offsetDp * context.resources.displayMetrics.density).toInt()
        }
        val command = "input swipe 5 $y $end $y 340"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun checkSystemSwipes() {
        for (offset in listOf(-64, 0, 64)) {
            systemSwipe(offset)
            drawer().assertIsDisplayed()
            drawer().performClick()
            drawer().assertDoesNotExist()
            assertEquals(0, exits)
        }
    }

    @Test fun systemEdgeSwipesOpenLocalDrawer() {
        usePhoneWidth()
        local()
        button("Fullscreen").performClick()
        val view = terminal()
        ui.runOnIdle { view.hideKeyboard() }
        ui.waitUntil(5000) { ui.runOnUiThread {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == false
        } }
        checkSystemSwipes()
        button("Open sidebar").assertIsDisplayed()
        systemSwipe(-144)
        drawer().assertDoesNotExist()
    }

    @Test fun systemEdgeSwipesOpenLinkedDrawer() {
        usePhoneWidth()
        linked()
        checkSystemSwipes()
        ui.waitUntil(5000) { ui.onAllNodesWithText(LinkStatus.Invalid.message).fetchSemanticsNodes().isNotEmpty() }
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

    @Test fun selectionReservesTheLeftEdgeUntilCleared() {
        usePhoneWidth()
        local()
        val view = terminal()
        ui.waitUntil(5000) { ui.runOnUiThread { view.frame?.rows?.isNotEmpty() == true } }
        ui.runOnIdle { assertTrue(view.selection.begin(requireNotNull(view.frame), 0, 0)) }
        swipe(4f)
        drawer().assertDoesNotExist()
        ui.runOnIdle { view.selection.clear() }
        swipe(4f)
        drawer().assertIsDisplayed()
    }

    @Test fun fontSizeSurvivesANewWorkspaceWithoutSavedState() {
        ui.runOnUiThread {
            val graph = context.terminalGraph
            var preference = 13f
            val setups = androidx.lifecycle.ViewModelProvider(ui.activity)[SetupRequests::class.java]
            fun coldStart() = Workspace(
                EmptySessions(), graph.distros, graph.control, graph.phoneStorage, {}, {},
                ui.activity.lifecycle, null, setups, graph.dispatchers, initialFontSize = preference,
                saveFontSize = { preference = it },
            )
            val first = coldStart()
            first.resizeFont(17.5f)
            first.resizeFont(Float.NaN)
            first.resizeFont(27f)
            assertEquals(17.5f, coldStart().observe().value.fontSize, 0f)
        }
    }

    @Test fun onlyTheLeftEdgeOpensNavigation() {
        usePhoneWidth()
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
        button("Open sidebar").assertIsDisplayed().performClick()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        button("Terminal options").assertDoesNotExist()
    }

    @Test fun exitFullscreenRestoresTheSameSession() {
        usePhoneWidth()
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
        fun reader() = ui.onNode(SemanticsMatcher.keyIsDefined(ReaderStateKey)).fetchSemanticsNode().config[ReaderStateKey]
        val original = reader()
        assertSame(page, original.page)

        // A real drag, so the anchor is no longer the restored line.
        ui.onNode(hasScrollAction()).performTouchInput { swipeUp(durationMillis = 400L) }
        ui.waitUntil(8000) { ui.runOnUiThread { page.row > 60 } }
        ui.waitForIdle()
        val row = page.row
        val offset = page.offset
        assertTrue("The reader must scroll away from its restored anchor", row > 60)
        text("line 60").assertDoesNotExist()
        fun linePosition() = text(page.lines[row + 1]).assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
        val position = linePosition()

        text("Sessions").performClick()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        text("line 60").assertDoesNotExist()
        assertSame("Settings must keep the reader mounted", original, reader())
        assertEquals(position, linePosition(), 1f)
        assertEquals("Settings must not move the scrolled line", row, page.row)
        assertEquals("Settings must not drop the scrolled offset", offset, page.offset)

        ui.runOnIdle { width.value = 600.dp }
        text("Settings").assertExists()
        // The reader's Sessions button also controls the pinned sidebar on wide screens.
        text("Sessions").performClick()
        text("Settings").assertDoesNotExist()
        text("Sessions").performClick()
        text("Settings").assertExists()
        ui.runOnIdle { width.value = 599.dp }
        text("Sessions").assertExists()
        assertSame("Changing drawer layout must keep the reader mounted", original, reader())
        assertEquals(0, exits)
    }

    @Test fun settingsBlockInputAndRestoreOnlyAnOpenKeyboard() {
        configureWindowForIme()
        local()
        val view = terminal()
        fun ime() = ui.runOnUiThread {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        fun typed() = ui.runOnUiThread { view.frame?.text()?.trimEnd().orEmpty() }
        fun key(code: Int) = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(code)
        ui.waitForIdle()
        val fullHeight = ui.runOnIdle { view.height }
        ui.runOnUiThread { view.performClick() }
        awaitImeSettled(view, true) { it < fullHeight }
        ui.waitUntil(5000) { ui.runOnUiThread { view.hasFocus() } }

        badge()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        awaitImeSettled(view, false) { it == fullHeight }
        ui.runOnIdle {
            assertFalse("Settings must take hardware focus", view.hasFocus())
            assertFalse("Settings must make the terminal unfocusable", view.isFocusable)
            view.onCreateInputConnection(EditorInfo()).commitText("echo LEAKED\r", 1)
        }
        key(KeyEvent.KEYCODE_Q)
        ui.waitForIdle()
        assertFalse("A key sent behind settings must not reach the terminal", typed().endsWith("q"))
        back()
        ui.waitUntil(5000) { ime() }
        ui.waitUntil(5000) { ui.runOnUiThread { view.hasFocus() } }
        ui.runOnIdle {
            assertFalse(requireNotNull(view.frame).text().contains("LEAKED"))
            view.hideKeyboard()
        }
        assertFalse("Settings must not forward keys", typed().endsWith("q"))
        awaitImeSettled(view, false) { it == fullHeight }
        ui.runOnIdle { assertTrue("A hidden keyboard must still return hardware focus", view.hasFocus()) }

        badge()
        ui.waitForIdle()
        ui.runOnIdle {
            assertFalse("The drawer must take hardware focus", view.hasFocus())
            assertFalse("The drawer must make the terminal unfocusable", view.isFocusable)
        }
        key(KeyEvent.KEYCODE_E)
        ui.waitForIdle()
        back()
        ui.waitUntil(5000) { ui.runOnUiThread { view.hasFocus() } }
        awaitImeSettled(view, false) { it == fullHeight }
        assertFalse("Drawer must not open the hidden keyboard", ime())
        assertFalse("The drawer must not forward keys", typed().endsWith("e"))
        badge()
        choose("Terminal config")
        text("Reload").assertExists()
        back()
        ui.waitUntil(5000) { ui.runOnUiThread { view.hasFocus() } }
        awaitImeSettled(view, false) { it == fullHeight }
        assertFalse("Settings must not open the hidden keyboard", ime())
        key(KeyEvent.KEYCODE_Q)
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

    @Test fun sidebarChoiceSurvivesRotationAndFullscreenWithoutRemountingContent() {
        width.value = 640.dp
        var fullscreen by mutableStateOf(false)
        var mounts = 0
        ui.setContent {
            Box(Modifier.wrapContentWidth(androidx.compose.ui.Alignment.Start, unbounded = true).requiredWidth(width.value)) {
                WorkspaceScaffold(
                    title = "Sessions", create = null,
                    rows = { dismiss -> TextButton(onClick = dismiss) { Text("Select session") } },
                    management = {}, fullscreen = fullscreen, setFullscreen = { fullscreen = it },
                    tab = WorkspaceTab.Sessions, show = {},
                ) { navigation ->
                    DisposableEffect(Unit) {
                        mounts++
                        onDispose {}
                    }
                    TextButton(onClick = navigation.drawerButton) {
                        Text(if (navigation.drawerVisible) "Hide sidebar" else "Show sidebar")
                    }
                }
            }
        }
        val row = text("Select session")
        val hide = text("Hide sidebar")
        val show = text("Show sidebar")
        // Pinned sidebar has no separate close cross; top-bar toggle collapses it.
        button("Dismiss switcher").assertDoesNotExist()
        text("✕").assertDoesNotExist()
        row.assertIsDisplayed().performClick()
        hide.assertIsDisplayed().performClick()
        row.assertDoesNotExist()
        show.assertIsDisplayed()
        ui.runOnIdle { width.value = 360.dp }
        show.performClick()
        drawer().assertIsDisplayed()
        ui.runOnIdle { width.value = 640.dp }
        drawer().assertDoesNotExist()
        row.assertDoesNotExist()
        show.assertIsDisplayed().performClick()
        row.assertIsDisplayed()
        hide.assertIsDisplayed()
        ui.runOnIdle { fullscreen = true }
        show.performClick()
        drawer().performClick()
        ui.runOnIdle { fullscreen = false }
        row.assertIsDisplayed()
        hide.assertIsDisplayed()
        ui.runOnIdle { width.value = 360.dp }
        show.performClick()
        drawer().performClick()
        ui.runOnIdle { width.value = 640.dp }
        row.assertIsDisplayed()
        hide.assertIsDisplayed().performClick()
        row.assertDoesNotExist()
        show.assertIsDisplayed().performClick()
        row.assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, mounts) }
    }

    @Test fun permanentSidebarIsVisibleAndClickableAtWideWidth() {
        var opened = false
        ui.setContent {
            CompositionLocalProvider(LocalTerminalServices provides context.terminalGraph) {
                Box(Modifier.wrapContentWidth(androidx.compose.ui.Alignment.Start, unbounded = true).requiredWidth(600.dp)) {
                    WorkspaceScaffold(
                        title = "Ghost Link", create = null,
                        rows = { TextButton(onClick = { opened = true }) { Text("Wide sidebar action") } },
                        management = {}, fullscreen = false, setFullscreen = {},
                        tab = WorkspaceTab.Sessions, show = {},
                    ) { Box(Modifier.fillMaxSize()) }
                }
            }
        }
        text("Wide sidebar action").assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue("Closed modal drawer must not cover permanent sidebar", opened) }
    }

    @Test fun offlineWithNoLocalShellsCanManageThePhone() {
        val shells = EmptySessions()
        linked(sessions = shells, hosts = listOf(host, Host("other", "Desktop", "unused")))
        ui.waitUntil(5000) { ui.onAllNodesWithText(LinkStatus.Invalid.message).fetchSemanticsNodes().isNotEmpty() }
        val recorder = requireNotNull(access).recorder
        fun report() = recorder.report()
        fun attempts() = listOf("Creating", "Attaching", "Detached", "Live").associateWith {
            Regex(it).findAll(report()).count()
        }
        fun retries() = Regex("Retry scheduled").findAll(report()).count()
        // A malformed ticket is a permanent failure. Navigating must not trigger another dial.
        assertEquals(0, retries())
        for (destination in listOf("Distros", "About", "Dictation settings", "Terminal config")) {
            val before = attempts()
            val scheduled = retries()
            text("Sessions").performClick()
            text("Attached").assertExists()
            if (destination == "Distros") text("Control").assertDoesNotExist()
            val actions = ui.onAllNodesWithText("+ New").assertCountEquals(2)
            actions[0].assertIsEnabled()
            actions[1].assertIsEnabled()
            choose(destination)
            when (destination) {
                "Dictation settings" -> text("Done").performClick()
                "Terminal config" -> { text("Reload").assertIsDisplayed(); back() }
                "About" -> {
                    text("Ghost Terminal").assertIsDisplayed()
                    text("Detach and manage on phone").assertDoesNotExist()
                    repeat(DeveloperMode.REQUIRED_TAPS) { text("Ghost Terminal").performClick() }
                    text("Developer mode enabled").assertIsDisplayed()
                    back()
                }
                else -> {
                    text("Detach and manage on phone").assertExists()
                    text("Mount phone storage").assertDoesNotExist()
                    text("Enable control").assertDoesNotExist()
                    text("Disable control").assertDoesNotExist()
                    text("‹ Terminal").assertIsDisplayed()
                    back()
                }
            }
            text(LinkStatus.Invalid.message).assertExists()
            assertEquals("$destination must not touch the connection", before, attempts())
            assertEquals("$destination must not retry the link", scheduled, retries())
        }
        val beforeControl = attempts()
        val retriesBeforeControl = retries()
        text("Sessions").performClick()
        choose("Control")
        text("Detach and manage on phone").assertExists()
        text("Enable control").assertDoesNotExist()
        text("Disable control").assertDoesNotExist()
        text("‹ Terminal").assertIsDisplayed()
        back()
        text(LinkStatus.Invalid.message).assertExists()
        assertEquals("Control must not touch the connection", beforeControl, attempts())
        assertEquals("Control must not retry the link", retriesBeforeControl, retries())
        assertEquals(1, attempts()["Attaching"])
        assertEquals(0, exits)
        text("Sessions").performClick()
        choose("Distros")
        choose("Detach and manage on phone")
        ui.runOnIdle {
            assertEquals(1, exits)
            assertEquals(WorkspaceTab.Distros, localDestination)
        }
        assertTrue("No local shell may open while offline", shells.opened.isEmpty())
        assertTrue("No session may be closed", shells.closed.isEmpty())
    }

    /** Pass an invitation from a disposable ghostd --emulator and approve only the logged test identity. */
    @Test fun pairedShellSurvivesSettingsAndReconnect() {
        val invite = InstrumentationRegistry.getArguments().getString("invite")
        assumeNotNull(invite)
        val parts = requireNotNull(invite).split(".")
        val key = vault.secret()
        val target = Host(LinkNative.invoke(key, parts[1], LinkOp.Host, "", -1, -1), "Mac", parts[1])
        val device = LinkNative.invoke(key, "", LinkOp.Device, "", -1, -1)
        android.util.Log.i("NavigationTest", "Device $device")
        check(LinkNative.invoke(key, target.ticket, LinkOp.Pair, parts[2], -1, -1) == "paired")
        val shell = Remote(UUID.randomUUID().toString(), "Live shell", target.id, privateHistory = true)
        vault.remember(target)
        vault.remember(shell)
        linked(Attach(target, shell, true, null))
        val owner = requireNotNull(access)
        ui.waitUntil(25_000) { ui.onAllNodesWithContentDescription("Sessions, 1").fetchSemanticsNodes().isNotEmpty() }
        val view = terminal()
        fun pid(label: String): String {
            ui.waitForIdle()
            ui.waitUntil(5000) { ui.runOnUiThread { terminal().isFocusable && terminal().hasWindowFocus() } }
            ui.runOnUiThread { terminal().port.input.onInput("echo $label-\$\$\r") }
            val pattern = Regex("$label-([0-9]+)")
            fun output() = ui.runOnUiThread { pattern.find(terminal().frame?.text().orEmpty()) }
            // A remount can repaint between the successful poll and a second frame read.
            var observed: String? = null
            ui.waitUntil(8000) {
                observed = output()?.groupValues?.get(1)
                observed != null
            }
            return requireNotNull(observed)
        }
        val original = pid("BEFORE")
        ui.runOnIdle { view.hideKeyboard() }
        awaitImeSettled(view, visible = false) { it > 0 }
        back()
        text("Stay").assertIsDisplayed().performClick()
        assertEquals(0, exits)
        assertEquals(original, pid("STAYED"))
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
        button("Open sidebar").assertIsDisplayed().performClick()
        choose("Terminal config")
        text("Reload").assertIsDisplayed()
        back()
        button("Terminal options").assertDoesNotExist()
        swipe(4f)
        choose("Exit fullscreen")
        assertEquals(original, pid("RESTORED"))
        ui.runOnIdle { showLinked = false }
        ui.waitForIdle()
        ui.runOnIdle { showLinked = true }
        ui.waitForIdle()
        val remounted = terminal()
        assertNotSame(view, remounted)
        awaitImeSettled(remounted, visible = true) { it > 0 }
        assertEquals(original, pid("REMOUNTED"))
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

        // Drop in background. No default-network callback should be required to resume.
        ui.runOnIdle { showLinked = false }
        ui.runOnIdle { connection.session.offline() }
        ui.waitUntil(5000) { "Retry scheduled" in owner.recorder.report() }
        ui.runOnIdle {
            assertEquals(1, connection.attempt)
            showLinked = true
        }
        ui.waitUntil(25_000) { owner.recorder.report().lines().count { " Live" in it } >= 3 }
        assertEquals(original, pid("RECOVERED"))
        ui.runOnIdle { assertEquals(2, connection.attempt) }
        button("Fullscreen").performClick()
        swipe(4f)
        text("+ New").performClick()
        // Keep the default network absent through create, reconnect and switch.
        text("New remote shell").assertExists()
        assertEquals(listOf(shell.id), vault.remotes().map { it.id })
        assertEquals(1, Regex("Creating").findAll(owner.recorder.report()).count())
        text("Start shell").assertIsEnabled().performClick()
        fun awaitLive(count: Int) {
            ui.waitUntil(25_000) { requireNotNull(access).recorder.report().lines().count { " Live" in it } >= count }
            ui.waitForIdle()
            button("Terminal options").assertDoesNotExist()
            swipe(4f)
            text("Exit fullscreen").assertExists()
        }
        awaitLive(4)
        assertEquals(2, Regex("Creating").findAll(owner.recorder.report()).count())
        text("Live shell").performClick()
        awaitLive(5)
        choose("Exit fullscreen")
        assertEquals(original, pid("SWITCHED"))
    }

    @Test fun readerSuspendsForegroundQueriesAndLiveSamplesAgain() {
        val sessions = context.terminalGraph.sessions
        val queries = AtomicInteger()
        local(object : Sessions by sessions {
            override fun attach(id: SessionId): TerminalSession = object : TerminalSession by sessions.attach(id) {
                override fun foreground() = Foreground("process-" + queries.incrementAndGet(), null)
            }
        })
        ui.waitUntil(5000) { queries.get() > 0 }
        val view = terminal()
        ui.waitUntil(5000) { ui.runOnUiThread { view.frame != null } }
        button("Terminal options").performClick()
        choose("Reader")
        text("Live").assertIsDisplayed()
        val count = queries.get()
        ui.mainClock.advanceTimeBy(6000)
        ui.waitForIdle()
        assertEquals(count, queries.get())
        text("Live").performClick()
        ui.waitUntil(5000) { queries.get() > count }
    }

    @Test fun readerKeepsPaintedGridWhileOutputAdvancesAndYieldsBackToDrawer() {
        usePhoneWidth()
        local()
        val view = terminal()
        val shell = localShell()
        fun send(command: String) = ui.runOnUiThread { shell.send((command + "\r").encodeToByteArray()) }
        send("printf '\\033[32m\u250C\u2500\u2500\u2510\\n\u2502\u754C\u2502\\n\u2514\u2500\u2500\u2518\\033[0m\\n'")
        ui.waitUntil(5000) { ui.runOnUiThread { view.frame?.text()?.lines()?.any { it == "\u2502\u754C\u2502" } == true } }
        val stale = ui.runOnUiThread { view.onCreateInputConnection(EditorInfo()) }
        button("Terminal options").performClick()
        val before = ui.runOnUiThread { requireNotNull(view.frame) }
        val grid = ui.runOnUiThread { requireNotNull(view.measureGrid()) }
        val row = before.text().lines().indexOf("│界│")
        assertTrue(row > 0)
        fun diagram() = ui.runOnUiThread {
            val image = Bitmap.createBitmap(grid.cellWidth * 4, grid.cellHeight * 3, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.translate(0f, -(row - 1) * grid.cellHeight.toFloat())
            view.draw(canvas)
            image
        }
        val expected = diagram()
        Canvas(expected).drawColor(0x14808080)
        choose("Reader")
        text("Live").assertIsDisplayed()
        button("Terminal options").assertDoesNotExist()
        assertSame(view, terminal())
        assertTrue("Only the gray tint may change the diagram", expected.sameAs(diagram()))
        ui.runOnIdle {
            assertSame(before, view.frame)
            assertEquals(grid.cellWidth, requireNotNull(view.measureGrid()).cellWidth)
            assertFalse(stale.commitText("LEAKED", 1))
            assertFalse(view.onCreateInputConnection(EditorInfo()).commitText("LEAKED", 1))
        }
        // Simulate output arriving independently of the read-only UI.
        send("echo AFTER-\$\$")
        val marker = Regex("AFTER-[0-9]+")
        ui.waitUntil(5000) { marker.containsMatchIn(shell.frame.value.text()) }
        text("Copy").performClick()
        ui.runOnIdle {
            assertSame(before, view.frame)
            assertEquals(before.text(), copied)
        }
        swipe(4f)
        drawer().assertIsDisplayed()
        back()
        drawer().assertDoesNotExist()
        text("Live").assertIsDisplayed()
        back()
        button("Terminal options").assertIsDisplayed()
        ui.waitUntil(5000) { ui.runOnUiThread { marker.containsMatchIn(view.frame?.text().orEmpty()) } }
        ui.runOnIdle {
            assertFalse(requireNotNull(view.frame).text().contains("LEAKED"))
            assertFalse(stale.commitText("LEAKED", 1))
        }
    }
}
