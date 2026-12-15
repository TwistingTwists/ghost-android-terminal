package dev.local.ghostterm.link

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class FilesTest {
    @Test fun onlyOffersAndPausedCopiesCanTransfer() {
        val hash = "a".repeat(64)
        val file = FileOffer("""{"name":"sample","size":4,"hash":"$hash"}""", false)
        assertNull(TransferState.Idle().start())
        val offered = TransferState.Offered(file)
        val copying = requireNotNull(offered.start())
        assertNull(copying.start())
        assertTrue(copying.interrupted(offered) is TransferState.Paused)
        assertSame(offered, TransferState.Checking.interrupted(offered))
        assertNull(TransferState.Verified(file).start())
        assertNull(TransferState.Failed("retry export", TransferState.Verified(file)).start())
        assertEquals(copying, TransferState.Paused(file).start())
        assertTrue(runCatching { TransferState.Verified(file.copy(sending = true)) }.isFailure)
    }

    @Test fun pairedResume() = runBlocking {
        val invite = InstrumentationRegistry.getArguments().getString("filesInvite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, java.util.UUID.randomUUID().toString())
        val key = Vault(context).secret()
        val host = Host(LinkNative.call(key, parts[1], "host", "", -1, -1), "Test", parts[1])
        LinkAccess(key).use { access ->
            try {
                android.util.Log.i("FilesTest", "Device " + access.call("", "device", ""))
                assertEquals("paired", access.call(host.ticket, "pair", parts[2]))
                val files = LinkFiles(access, host, root)
                val offer = withTimeout(30000) {
                    var item = files.offered()
                    while (item == null) {
                        delay(250)
                        item = files.offered()
                    }
                    item
                }
                val dir = File(root, "transfers/${host.id}")
                val first = launch(Dispatchers.IO) {
                    val attempt = currentCoroutineContext()
                    files.transfer(offer) { if (it >= offer.size * 4 / 10) attempt.cancel() }
                }
                first.join()
                assertTrue(first.isCancelled)
                val resumed = LinkFiles(access, host, root)
                assertEquals(offer, resumed.pending())
                val offset = File(dir, "received.part").length()
                assertTrue(offset in 1 until offer.size)
                var start = -1L
                resumed.transfer(offer) { if (start < 0) start = it }
                assertEquals(offset, start)
                android.util.Log.i("FilesTest", "Resumed at $start of ${offer.size}")
                val received = File(dir, "received")
                assertEquals(offer.size, received.length())
                received.copyTo(File(dir, "source"))
                File(dir, "pending").delete()
                resumed.transfer(offer.copy(sending = true)) {}
                assertNull(resumed.pending())
            } finally {
                root.deleteRecursively()
            }
        }
    }
}
