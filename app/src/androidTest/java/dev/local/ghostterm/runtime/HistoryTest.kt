package dev.local.ghostterm.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SessionCommand
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryTest {
    @Test fun retainsRowsOnBothSidesOfViewportAndRefreshesExplicitly() = runBlocking {
        val command = "for i in 1 2 3 4 5 6 7 8 9; do echo line\$i; done; echo READY; read x; echo NEW; read x"
        val shell = PtyShell.open(SessionCommand(listOf("/system/bin/sh", "-c", command)), Grid(40, 5))
        try {
            shell.start { }
            withTimeout(8000) { shell.frame.first { "READY" in it.text() } }
            shell.scroll(-3)
            val before = shell.frame.value.text()
            val history = requireNotNull(shell.history)
            history.freeze()
            val page = requireNotNull(history.observe().value)
            assertEquals(before.lines().first(), page.lines[page.row])
            assertTrue(page.lines.joinToString(), "line1" in page.lines && "READY" in page.lines)
            assertEquals(before, shell.frame.value.text())
            shell.scroll(0)
            shell.send("\n".encodeToByteArray())
            withTimeout(8000) { shell.frame.first { "NEW" in it.text() } }
            assertFalse(page.lines.contains("NEW"))
            assertTrue(history.refresh())
            assertNull(history.observe().value)
            shell.hold()
            assertNotNull(history.observe().value)
            assertFalse(history.refresh())
        } finally {
            shell.close()
        }
    }
}
