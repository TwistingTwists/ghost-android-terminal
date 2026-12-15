package dev.local.ghostterm.link

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LinkRetentionTest {
    @Test fun recreationKeepsOneOfflineAttemptUntilExplicitDetachAndLock() {
        val host = Host("a".repeat(64), "Test", "unused")
        val remote = Remote(UUID.randomUUID().toString(), "Shell", host.id)
        val request = Attach(host, remote, true, null)
        lateinit var first: LinkConnection
        lateinit var terminal: RemoteTerminal
        lateinit var transfer: HostTransfer
        lateinit var approval: Pairing
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                val links = ViewModelProvider(it)[LinkWorkspace::class.java]
                links.unlock(LinkAccess(ByteArray(32)).apply { updateRoute(null) })
                links.select(request)
                first = requireNotNull(links.connection)
                terminal = first.session
                transfer = links.transfer(host)
                approval = links.pairing()
                first.visible(true)
                first.visible(false)
            }
            scenario.recreate()
            scenario.onActivity {
                val links = ViewModelProvider(it)[LinkWorkspace::class.java]
                assertSame(first, links.connection)
                links.select(request.copy(remote = remote.copy(label = "Renamed")))
                assertSame(terminal, links.connection?.session)
                assertEquals("Renamed", first.attachment.remote.label)
                assertTrue(first.pendingCreate)
                assertEquals(0, first.attempt)
                assertSame(transfer, links.transfer(host))
                assertSame(approval, links.pairing())
                links.select(null)
                assertNull(links.connection)
                assertNotNull(links.access)
                links.lock()
                assertNull(links.access)
                first.retry()
                assertEquals(0, first.attempt)
            }
        }
    }
}
