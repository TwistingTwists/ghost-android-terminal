package dev.local.ghostterm.link

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class LinkRetentionTest {
    @Test fun recreationKeepsOneDispatchedAttemptUntilExplicitDetachAndLock() {
        val host = Host("a".repeat(64), "Test", "x".repeat(4097))
        val remote = Remote(UUID.randomUUID().toString(), "Shell", host.id)
        val request = Attach(host, remote, true, null)
        lateinit var first: LinkConnection
        lateinit var terminal: RemoteTerminal
        lateinit var transfer: HostTransfer
        lateinit var approval: Pairing
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity {
                val links = ViewModelProvider(it)[LinkWorkspace::class.java]
                links.request(LockAction.Disable)
                assertEquals(AccessState.Locked, links.identity)
                links.request(LockAction.Open)
                val expired = requireNotNull(links.identity as? AccessState.Authorizing)
                links.background()
                links.request(LockAction.Open)
                links.unlock(expired, LinkAccess(ByteArray(32)))
                assertNull(links.access)
                val current = requireNotNull(links.identity as? AccessState.Authorizing)
                links.unlock(current, LinkAccess(ByteArray(32)).apply { updateRoute(null) })
                requireNotNull(links.access).recorder.start()
                links.select(request)
                first = requireNotNull(links.connection)
                terminal = first.session
                transfer = links.transfers.forHost(host)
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
                val events = requireNotNull(links.access).recorder.report()
                assertEquals(1, Regex("Creating").findAll(events).count())
                assertFalse("Attaching" in events)
                assertEquals(0, first.attempt)
                assertSame(transfer, links.transfers.forHost(host))
                assertSame(approval, links.pairing())
                links.select(null)
                assertNull(links.connection)
                assertNotNull(links.access)
                links.lock()
                assertNull(links.access)
                links.request(LockAction.Open)
                val request = requireNotNull(links.identity as? AccessState.Authorizing)
                links.unlock(request, LinkAccess(ByteArray(32), biometric = true))
                links.background()
                assertNull(links.access)
                first.retry()
                assertEquals(0, first.attempt)
            }
        }
    }
}
