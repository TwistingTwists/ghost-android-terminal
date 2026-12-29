package dev.local.ghostterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalSessionHeader
import dev.local.ghostterm.ui.theme.ObsidianTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SidebarToggleTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun topBarLeftmostIconTogglesTabletSidebarWithoutSeparateCloseCross() {
        var width by mutableStateOf(640.dp)
        var fullscreen by mutableStateOf(false)
        var mounts = 0
        val pane = TerminalPane(SessionId("s1"), "Shell 1")

        ui.setContent {
            ObsidianTheme {
                Box(Modifier.wrapContentWidth(Alignment.Start, unbounded = true).requiredWidth(width)) {
                    WorkspaceScaffold(
                        title = "Sessions",
                        create = null,
                        rows = { dismiss -> TextButton(onClick = dismiss) { Text("Sidebar item") } },
                        management = {},
                        fullscreen = fullscreen,
                        setFullscreen = { fullscreen = it },
                        tab = WorkspaceTab.Sessions,
                        show = {},
                    ) { navigation ->
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose {}
                        }
                        TerminalSessionHeader(
                            session = pane,
                            navigation = SessionNavigation(
                                count = 1,
                                add = null,
                                choose = navigation.openDrawer,
                                step = {},
                                rename = {},
                                open = navigation.toggleDrawer,
                                context = null,
                                readHistory = {},
                            ),
                            onFullscreen = { fullscreen = true },
                            onOpenMenu = {},
                            onDetach = {},
                            actions = emptyList(),
                        )
                    }
                }
            }
        }

        // Tablet wide layout starts pinned with no separate close cross in the sidebar.
        ui.onNodeWithText("Sidebar item").assertIsDisplayed()
        ui.onNodeWithText("✕").assertDoesNotExist()
        ui.onNodeWithContentDescription("Dismiss switcher").assertDoesNotExist()

        // Tapping the leftmost top-bar icon hides the left pane on tablet.
        ui.onNodeWithContentDescription("Sessions, 1").assertIsDisplayed().performClick()
        ui.onNodeWithText("Sidebar item").assertDoesNotExist()

        // Hidden choice survives rotating narrow -> wide without remounting content.
        ui.runOnIdle { width = 360.dp }
        ui.onNodeWithContentDescription("Sessions, 1").performClick()
        ui.onNodeWithContentDescription("Dismiss switcher").assertIsDisplayed()
        ui.runOnIdle { width = 640.dp }
        ui.onNodeWithText("Sidebar item").assertDoesNotExist()

        // Tapping the leftmost top-bar icon again brings the left pane back.
        ui.onNodeWithContentDescription("Sessions, 1").performClick()
        ui.onNodeWithText("Sidebar item").assertIsDisplayed()
        ui.onNodeWithText("✕").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, mounts) }
    }
}
