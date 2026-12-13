package dev.local.ghostterm.link

import org.junit.Assert.*
import org.junit.Test

class LinkStatusTest {
    @Test fun onlyAValidDiscoveryReplyCanConfirmMissingShells() {
        assertEquals(emptyList<String>(), runningIds(""))
        assertEquals(listOf("a", "b-c_2"), runningIds("a\nb-c_2"))
        for (bad in listOf("\n", "bad id", "a\n\nb", "a".repeat(65), (1..25).joinToString("\n"))) {
            assertThrows(IllegalArgumentException::class.java) { runningIds(bad) }
        }
    }

    @Test fun permanentFailuresStopRetrying() {
        for (detail in listOf("Host response: Device not authorized", "Device access revoked",
            "Session already attached", "Session unavailable", "Session ended",
            "Session limit reached", "Session ID already used", "host identity changed")) {
            assertFalse(detail, LinkStatus.failure(detail).retry)
        }
    }

    @Test fun transportFailuresBackOff() {
        assertTrue(LinkStatus.failure("Host unreachable").retry)
        assertTrue(LinkStatus.failure("connection reset").retry)
        assertTrue(LinkStatus.Offline.retry)
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L),
            (0..6).map(::retryMillis))
        assertEquals(30000L, retryMillis(Int.MAX_VALUE))
    }

    @Test fun closingAccessErasesTheSeedAndBlocksNewCalls() {
        val key = ByteArray(32) { 42 }
        val access = LinkAccess(key)
        access.close()
        assertTrue(key.all { it == 0.toByte() })
        assertThrows(IllegalStateException::class.java) { access.call("", "device", "") }
    }
}
