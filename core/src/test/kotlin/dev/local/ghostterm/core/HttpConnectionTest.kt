package dev.local.ghostterm.core

import java.net.HttpURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every download pins an `https` URL, so a connection that is not an HTTP one means the URL is not
 * the one this code was written for. That has to fail as a readable error rather than as a cast
 * exception naming two library types.
 */
class HttpConnectionTest {
    @Test
    fun aPinnedHttpsUrlOpensAnHttpConnection() {
        // Opening a connection does no I/O, so this needs no network.
        assertTrue(httpConnection("https://example.test/weights") is HttpURLConnection)
    }

    @Test
    fun aUrlThatIsNotHttpSaysSoInsteadOfThrowingACastException() {
        val failure = assertThrows(IllegalStateException::class.java) {
            httpConnection("file:///tmp/weights")
        }

        assertEquals("Download did not open an HTTP connection for file:///tmp/weights.",
            failure.message)
    }
}
