package dev.local.ghostterm.link

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewNoticeTest {
    private val host = Host("host-1", "Mac", "ticket")

    private class FakeTransport {
        lateinit var ready: (Long, String, String) -> Unit
        lateinit var ended: (String) -> Unit
        var closes = 0
    }

    @Test
    fun browserErrorLivesOnActiveServingAttemptAndIgnoresStaleAttempts() = runBlocking {
        val transports = mutableListOf<FakeTransport>()
        val machine = PreviewMachine<String>(
            open = { _, _, _, ready, ended ->
                val t = FakeTransport().apply {
                    this.ready = ready
                    this.ended = ended
                }
                transports += t
                AutoCloseable { t.closes += 1 }
            },
            portOf = { 6078 },
        )

        LinkAccess(ByteArray(32)).use { access ->
            machine.request(host)
            machine.start(this, access, "6078")
            assertNull(machine.currentAttempt)
            assertNull(machine.browserError)

            transports[0].ready(1800, "secret-code-1", "http://127.0.0.1:6078/?token=xyz")
            val firstAttempt = requireNotNull(machine.currentAttempt)
            machine.reportBrowserError(firstAttempt, "No browser available")
            assertEquals("No browser available", machine.browserError)
            assertFalse(requireNotNull(machine.browserError).contains("secret-code-1"))
            assertFalse(requireNotNull(machine.browserError).contains("http://"))

            // End attempt 1 -> clears browserError.
            transports[0].ended("Preview stopped")
            assertNull(machine.browserError)
            assertNull(machine.currentAttempt)
            machine.reportBrowserError(firstAttempt, "late stale error")
            assertNull(machine.browserError)

            // Retry -> new attempt does not inherit old error and rejects stale attempt ID.
            machine.start(this, access, "6078")
            assertNull(machine.browserError)
            transports[1].ready(1800, "secret-code-2", "http://127.0.0.1:6078/")
            val secondAttempt = requireNotNull(machine.currentAttempt)
            assertNotSame(firstAttempt, secondAttempt)
            assertNull(machine.browserError)

            machine.reportBrowserError(firstAttempt, "stale from attempt 1")
            assertNull(machine.browserError)

            machine.reportBrowserError(secondAttempt, "Browser crashed")
            assertEquals("Browser crashed", machine.browserError)

            // Clearing error for current attempt succeeds.
            machine.reportBrowserError(secondAttempt, null)
            assertNull(machine.browserError)
        }
    }

    @Test
    fun browserErrorClearedOnHideAndClose() = runBlocking {
        lateinit var ready: (Long, String, String) -> Unit
        val machine = PreviewMachine<String>(
            open = { _, _, _, publish, _ ->
                ready = publish
                AutoCloseable {}
            },
            portOf = { 6078 },
        )

        LinkAccess(ByteArray(32)).use { access ->
            machine.request(host)
            machine.start(this, access, "6078")
            ready(1800, "pw-999", "http://127.0.0.1:6078/")
            val attempt = requireNotNull(machine.currentAttempt)

            machine.reportBrowserError(attempt, "No browser available")
            assertEquals("No browser available", machine.browserError)

            // Hiding clears browserError and keeps it cleared when re-shown.
            machine.hide()
            assertTrue(machine.hidden)
            assertNull(machine.browserError)
            machine.request(host)
            assertFalse(machine.hidden)
            assertNull(machine.browserError)

            // Setting again and closing clears both browserError and active attempt.
            machine.reportBrowserError(attempt, "No browser available")
            assertNotNull(machine.browserError)
            machine.close()
            assertNull(machine.browserError)
            assertNull(machine.currentAttempt)
            machine.reportBrowserError(attempt, "after close")
            assertNull(machine.browserError)
        }
    }
}
