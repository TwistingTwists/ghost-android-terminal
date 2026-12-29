package dev.local.ghostterm.link

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.ui.link.PreviewDialog
import dev.local.ghostterm.ui.link.RenameDeviceDialog
import dev.local.ghostterm.ui.theme.ObsidianTheme
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DeviceRenameTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun renameDialogSavesTrimmedNameClearsOverrideAndRejectsBlank() {
        val rawHost = Host("abcdef0123456789abcdef01", "Mac", "ticket-a")
        var saved: String? = null
        var cleared = false
        var dismissed = false

        ui.setContent {
            ObsidianTheme {
                RenameDeviceDialog(
                    host = rawHost,
                    dismiss = { dismissed = true },
                    save = { saved = it },
                    clear = { cleared = true },
                )
            }
        }

        ui.onNodeWithText("Rename device").assertIsDisplayed()
        ui.onNodeWithText("Default name: Mac").assertIsDisplayed()
        ui.onNodeWithText("Clear local name").assertDoesNotExist()

        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.onNodeWithText("Save").assertIsNotEnabled()

        ui.onNode(hasSetTextAction()).performTextInput("  Work\nMacBook  ")
        ui.onNodeWithText("Save").assertIsEnabled().performClick()
        assertEquals("WorkMacBook", saved)
        assertTrue(!cleared && !dismissed)
    }

    @Test fun renameDialogShowsClearButtonWhenLocalNameIsSet() {
        val renamed = Host("abcdef0123456789abcdef01", "Mac", "ticket-a")
            .withLocalNames(DevicesConfig(mapOf("abcdef0123456789abcdef01" to "Studio")))
        var cleared = false

        ui.setContent {
            ObsidianTheme {
                RenameDeviceDialog(
                    host = renamed,
                    dismiss = {},
                    save = {},
                    clear = { cleared = true },
                )
            }
        }

        ui.onNodeWithText("Default name: Mac").assertIsDisplayed()
        ui.onNodeWithText("Clear local name").assertIsDisplayed().performClick()
        assertTrue(cleared)
    }

    @Test fun previewDialogReflectsLiveHostRenameWithoutRestartingTunnel() = runBlocking {
        val mac = Host("abc", "Mac", "ticket-a")
        val window = WorkspaceWindow({ _, _, _ -> }, { null }, {}, {})
        val tunnels = PreviewController { _, _, request, ready, _ ->
            ready(0, "code", Uri.parse("http://${request.host.id}.localhost:8791/"))
            AutoCloseable {}
        }
        LinkAccess(ByteArray(32)).use { access ->
            tunnels.request(mac)
            tunnels.start(this, access, "8791")
            ui.setContent {
                ObsidianTheme {
                    PreviewDialog(tunnels, access, window, { error("unexpected") }) { error("unexpected") }
                }
            }
            ui.onNodeWithText("Mac").assertIsDisplayed()
            val renamed = mac.withLocalNames(DevicesConfig(mapOf("abc" to "Desk Mac")))
            ui.runOnIdle { tunnels.updateHosts(listOf(renamed)) }
            ui.onNodeWithText("Desk Mac").assertIsDisplayed()
            ui.onNodeWithText("+  Add on Desk Mac").assertIsDisplayed()
            ui.runOnIdle { tunnels.close() }
        }
    }
}
