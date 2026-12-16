package dev.local.ghostterm.io

import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SocketPairTest {
    @Test fun closeBeforeClaimIsIdempotentAndRejectsClaim() {
        val pair = SocketPair()
        pair.close()
        pair.close()
        assertNull(pair.claimRemote())
    }

    @Test fun closeUnblocksBlockedReader() {
        val pair = SocketPair()
        val remote = requireNotNull(pair.claimRemote())
        val entered = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            entered.countDown()
            runCatching { pair.inputStream().read() }
            unblocked.countDown()
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        pair.close()
        assertTrue("close() must unblock reader via SHUT_RDWR", unblocked.await(2, TimeUnit.SECONDS))
        worker.join(2000)
        remote.close()
    }

    @Test fun socketPairFlowEmitsAndClosesOnCancel() = runBlocking {
        val remoteClosed = CountDownLatch(1)
        val flow = socketPairFlow<String>(
            workerName = "test-socket-flow",
            io = Dispatchers.IO,
            worker = { fd ->
                val dup = ParcelFileDescriptor.fromFd(fd)
                try {
                    FileOutputStream(dup.fileDescriptor).write("hello\n".encodeToByteArray())
                    // Block reading until collector cancels and closes the peer end.
                    runCatching { java.io.FileInputStream(dup.fileDescriptor).read() }
                } finally {
                    dup.close()
                    remoteClosed.countDown()
                }
            },
            read = { input, emit ->
                val reader = input.bufferedReader()
                reader.readLine()?.let(emit)
                runCatching { reader.read() }
            },
        )
        assertEquals("hello", flow.first())
        assertTrue("worker must unwind after collector cancels", remoteClosed.await(2, TimeUnit.SECONDS))
    }
}
