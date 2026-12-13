package dev.local.ghostterm.ui.workspace

import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.performClick
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.core.Grid
import org.junit.Assert.assertEquals
import org.junit.Test

internal class KeyboardGridTest : WorkspaceNavigationFixture() {
    @Suppress("DEPRECATION") // Match the manifest soft input mode on API 30.
    @Test fun overflowSettingsRestoreShellDimensionsWithKeyboard() {
        // Match MainActivity's edge-to-edge and adjustResize window on older APIs.
        ui.runOnUiThread {
            ui.activity.enableEdgeToEdge()
            ui.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        local()
        val view = terminal()
        fun awaitKeyboard(visible: Boolean) {
            ui.waitUntil(5000) {
                ui.runOnUiThread {
                    ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == visible &&
                        (!visible || view.hasFocus())
                }
            }
            ui.waitForIdle()
        }
        ui.runOnUiThread { view.performClick() }
        awaitKeyboard(true)
        button("Terminal options").performClick()
        choose("Terminal config")
        awaitKeyboard(false)
        back()
        awaitKeyboard(true)

        // Sample the view without forwarding a resize that could mask a stale PTY.
        val grid = ui.runOnIdle {
            val resize = view.onGrid
            lateinit var measured: Grid
            view.onGrid = { measured = it }
            try { view.reportGrid() } finally { view.onGrid = resize }
            measured
        }
        ui.runOnUiThread { view.onInput("echo SIZE-\$(stty size)\r") }
        val size = Regex("SIZE-([0-9]+) ([0-9]+)")
        fun result() = ui.runOnUiThread { size.find(view.frame?.text().orEmpty())?.value }
        ui.waitUntil(5000) { result() != null }
        assertEquals("SIZE-${grid.rows} ${grid.columns}", result())
    }
}
