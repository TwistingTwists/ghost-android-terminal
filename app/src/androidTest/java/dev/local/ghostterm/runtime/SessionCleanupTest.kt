package dev.local.ghostterm.runtime

import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.launcher.terminalGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionCleanupTest {
    @Test fun killedAndExitedShellsDisappearWhileTheirNeighborStillTakesInput() = runBlocking {
        val sessions = InstrumentationRegistry.getInstrumentation().targetContext.terminalGraph.sessions
        val before = sessions.list.value.map { it.id }
        val survivor = sessions.open(Environment.Android)
        try {
            for (command in listOf("exit", "kill -9 \$\$")) {
                val id = sessions.open(Environment.Android)
                try {
                    sessions.attach(id).send("$command\r".encodeToByteArray())
                    withTimeout(10_000) { sessions.list.first { rows -> rows.none { it.id == id } } }
                    assertEquals(before + survivor, sessions.list.value.map { it.id })
                } finally { sessions.close(id) }
            }
            val live = sessions.attach(survivor)
            live.send("echo STILL-\$((2 + 3))\r".encodeToByteArray())
            withTimeout(10_000) { live.frame.first { "STILL-5" in it.text() } }
            Unit
        } finally { sessions.close(survivor) }
    }
}
