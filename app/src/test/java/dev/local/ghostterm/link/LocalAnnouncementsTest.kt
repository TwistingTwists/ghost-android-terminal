package dev.local.ghostterm.link

import dev.local.ghostterm.ui.link.multicastLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalAnnouncementsTest {
    @Test fun missingOrDeniedWifiDoesNotPreventNextForegroundAcquisition() {
        assertNull(multicastLease { null })
        assertNull(multicastLease { throw SecurityException() })
        assertNull(multicastLease { throw UnsupportedOperationException() })
        var releases = 0
        val lease = multicastLease { AutoCloseable { releases++ } }
        assertEquals(0, releases)
        lease?.close()
        assertEquals(1, releases)
    }
}
