package dev.local.ghostterm.link

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.ui.link.PreviewDialog
import dev.local.ghostterm.ui.theme.ObsidianTheme
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TunnelsTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun duplicateHostPortsHaveIndependentBrowserActionsAndLogins() = runBlocking {
        val mac = Host("abc", "Mac", "ticket-a")
        val linux = Host("xyz", "Linux", "ticket-b")
        var copied = ""
        var opened: Uri? = null
        val window = WorkspaceWindow({ _, text, _ -> copied = text }, { null }, { opened = it }, {}, {}, {})
        val tunnels = PreviewController { _, _, request, ready, _ ->
            val port = if (request.host == mac) 8791 else 8792
            ready(0, "code-$port", Uri.parse("http://${request.host.id}.localhost:$port/"))
            AutoCloseable {}
        }
        LinkAccess(ByteArray(32)).use { access ->
            for (host in listOf(mac, linux)) {
                tunnels.request(host)
                tunnels.start(this, access, "8791")
            }
            ui.setContent { ObsidianTheme { PreviewDialog(tunnels, access, window, { error("unexpected start") }) { error("unexpected start") } } }
            ui.onNodeWithText("2 active").assertIsDisplayed()
            ui.onNodeWithText("8792").assertIsDisplayed()
            ui.onNodeWithText("code-", substring = true).assertDoesNotExist()
            ui.onAllNodesWithText("Show browser login")[0].performClick()
            ui.onNodeWithText("code-8792", substring = true).assertExists()
            ui.onNodeWithText("code-8791", substring = true).assertDoesNotExist()
            ui.onNodeWithText("Copy password").performClick()
            assertEquals("code-8792", copied)
            ui.onAllNodesWithText("Copy URL")[0].performClick()
            assertEquals("http://xyz.localhost:8792/", copied)
            ui.onAllNodesWithText("Stop")[0].performClick()
            ui.onNodeWithText("1 active").assertExists()
            ui.onNodeWithText("Open").performClick()
            assertEquals("http://abc.localhost:8791/", opened.toString())
            ui.onNodeWithText("Done").performClick()
            ui.runOnIdle {
                assertEquals(mac, tunnels.tunnels.single().request.host)
                assertNull(tunnels.current)
                tunnels.close()
            }
        }
    }
}
