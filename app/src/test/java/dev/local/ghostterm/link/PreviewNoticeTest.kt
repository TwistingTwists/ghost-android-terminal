package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PreviewNoticeTest {
    private val mac = Host("host-1", "Mac", "ticket")
    private val other = Host("host-2", "Mac", "other-ticket")
    private class FakeTransport(
        val ready: (Long, String, String) -> Unit,
        val ended: (String) -> Unit,
    ) {
        var closes = 0
    }

    private val transports = mutableListOf<FakeTransport>()
    private val controller = PreviewRegistry<String> { _, _, _, ready, ended ->
        val transport = FakeTransport(ready, ended)
        transports += transport
        AutoCloseable { transport.closes++ }
    }

    @Test fun retryKeepsTheOtherHostsDraftAndRejectsStaleClicks() = runBlocking {
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(other, "9000", "/dev")
            controller.start(this, access, "9000")
            val failed = controller.tunnels.single()
            transports.single().ended("offline")
            controller.request(mac, "3000", "/work")
            repeat(2) { controller.retry(this, access, failed) }
            assertEquals(PreviewRequest(mac, "3000", "/work"), controller.current)
            assertEquals(PreviewRequest(other, "9000", "/dev"), controller.tunnels.single().request)
            assertEquals(2, transports.size)
            controller.close()
        }
    }

    @Test fun independentHostsAndPortsSurviveSwitchesAndForget() = runBlocking {
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(mac)
            controller.start(this, access, "6078")
            val first = controller.tunnels.first()
            controller.hide()
            controller.request(other)
            controller.start(this, access, "6078")
            val second = controller.tunnels.first()
            controller.request(mac)
            controller.start(this, access, "6079")
            val third = controller.tunnels.first()

            transports[1].ready(0, "code-2", "url-2")
            transports[0].ready(1800, "code-1", "url-1")
            assertEquals("url-1", first.url)
            assertNotNull(first.until)
            assertEquals("code-2", second.code)
            assertNull(second.until)
            assertNull(third.url)
            controller.forget(mac.id)
            assertNull(controller.current)
            assertEquals(listOf(second), controller.tunnels)
            assertEquals(listOf(1, 0, 1), transports.map { it.closes })
            transports[2].ready(0, "stale", "stale")
            transports[0].ended("Disconnected")
            assertNull(first.code)
            assertNull(third.url)
            assertEquals("url-2", second.url)
            controller.close()
            controller.close()
            assertTrue(controller.tunnels.isEmpty())
            assertEquals(listOf(1, 1, 1), transports.map { it.closes })
            assertNull(second.code)
        }
    }

    @Test fun duplicateRequestsReuseTheSameAttemptAndUpdatePathOnlyAfterConfirmation() = runBlocking {
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(mac)
            controller.start(this, access, "0")
            controller.start(this, access, "65536")
            assertTrue(controller.tunnels.isEmpty())
            controller.start(this, access, "06078")
            controller.start(this, access, "6078")
            val entry = controller.tunnels.single()
            transports.single().ready(0, "secret", "url")
            controller.request(mac, "6078", "/new?q=x#part")
            assertEquals("/", entry.path)
            controller.start(this, access, "6078")
            assertSame(entry, controller.tunnels.single())
            assertEquals("/new?q=x#part", entry.path)
            assertEquals(1, transports.size)
        }
    }

    @Test fun browserErrorLivesOnActiveServingAttemptAndIgnoresStaleAttempts() = runBlocking {
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(mac)
            controller.start(this, access, "6078")
            val first = controller.tunnels.single()
            first.reportBrowserError("before ready")
            assertNull(first.browserError)
            transports[0].ready(1800, "secret-code-1", "http://127.0.0.1:6078/?token=xyz")
            first.reportBrowserError("No browser available")
            assertEquals("No browser available", first.browserError)
            transports[0].ended("Preview stopped")
            assertEquals("Preview stopped", first.failure)
            assertNull(first.browserError)
            assertNull(first.url)
            assertNull(first.code)
            controller.start(this, access, "6078")
            val second = controller.tunnels.single()
            assertNotSame(first, second)
            transports[1].ready(0, "secret-code-2", "url-2")
            transports[0].ended("stale failure")
            transports[0].ready(0, "old secret", "stale ready")
            first.reportBrowserError("stale browser error")
            controller.stop(first)
            assertNull(second.browserError)
            assertEquals("url-2", second.url)
            second.reportBrowserError("Browser crashed")
            assertEquals("Browser crashed", second.browserError)
            controller.hide()
            assertNull(second.browserError)
            controller.request(mac)
            assertNull(second.browserError)
            second.reportBrowserError("Browser crashed")
            controller.close()
            assertNull(second.browserError)
            assertNull(second.url)
        }
    }

    @Test fun synchronousFailureReleasesHandleAndDoesNotAffectEarlierTunnel() = runBlocking {
        var closed = 0
        val panel = PreviewRegistry<String> { _, _, request, ready, ended ->
            if (request.host == mac) ready(0, "code", "original") else ended("Phone port 6078 is busy")
            AutoCloseable { closed++ }
        }
        LinkAccess(ByteArray(32)).use { access ->
            panel.request(mac)
            panel.start(this, access, "6078")
            panel.request(other)
            panel.start(this, access, "6078")
            assertEquals("Phone port 6078 is busy", panel.tunnels.first().failure)
            assertEquals("original", panel.tunnels.last().url)
            assertEquals(1, closed)
            panel.close()
            assertEquals(2, closed)
        }
    }

    @Test fun updateHostsUpdatesCurrentDraftAndActiveTunnelsWithoutRestartingOrMutatingClosed() = runBlocking {
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(mac, "6078", "/app")
            controller.start(this, access, "6078")
            val active = controller.tunnels.single()
            transports.single().ready(0, "code", "http://127.0.0.1:6078/")

            val renamed = mac.copy(label = "Work Mac", defaultLabel = "Mac", hasLocalName = true)
            controller.updateHosts(listOf(renamed))
            assertEquals("Work Mac", controller.current?.host?.label)
            assertEquals("Work Mac", active.request.host.label)
            assertEquals("Mac", active.request.host.defaultLabel)
            assertTrue(active.request.host.hasLocalName)
            assertEquals(1, transports.size)
            assertEquals(0, transports.single().closes)

            controller.stop(active)
            active.updateHost(mac)
            assertEquals("Work Mac", active.request.host.label)
            controller.close()
        }
    }
}
