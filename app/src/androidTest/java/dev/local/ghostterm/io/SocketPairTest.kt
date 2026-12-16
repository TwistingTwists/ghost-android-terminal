package dev.local.ghostterm.io

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SocketPairTest {
    @Test fun claimRemoteIsExclusiveAndCloseIsIdempotent() {
        val pair = SocketPair()
        val first = requireNotNull(pair.claimRemote())
        assertNull(pair.claimRemote())
        pair.setLocalNonBlocking()
        val flags = ParcelFileDescriptor.fromFd(pair.localFd).use { Os.fcntlInt(it.fileDescriptor, OsConstants.F_GETFL, 0) }
        assertTrue(flags and OsConstants.O_NONBLOCK != 0)
        pair.close()
        pair.close()
        assertThrows(IllegalStateException::class.java) { pair.setLocalNonBlocking() }
        first.close()
    }

    @Test fun closeBeforeClaimRejectsClaim() {
        val pair = SocketPair()
        pair.close()
        assertNull(pair.claimRemote())
    }

    @Test fun closeUnblocksBlockedReader() {
        val pair = SocketPair()
        val remote = requireNotNull(pair.claimRemote())
        val firstByteRead = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val worker = thread(isDaemon = true) {
            val input = pair.inputStream()
            // Read one handshake byte so we know the stream is live, then block on the next read().
            if (input.read() == 'x'.code) {
                firstByteRead.countDown()
                runCatching { input.read() }
            }
            unblocked.countDown()
        }
        FileOutputStream(remote.fileDescriptor).write('x'.code)
        assertTrue(firstByteRead.await(2, TimeUnit.SECONDS))
        // Wait for the worker thread to enter the blocking syscall inside native read().
        for (attempt in 0 until 200) {
            if (!worker.isAlive || worker.stackTrace.any { it.methodName == "read" }) break
            Thread.yield()
        }
        pair.close()
        assertTrue("close() must unblock reader via SHUT_RDWR", unblocked.await(2, TimeUnit.SECONDS))
        worker.join(2000)
        remote.close()
    }

    @Test fun socketPairFlowEmitsAllAndCompletesOnEof() = runBlocking {
        val events = socketPairFlow<String>(
            workerName = "test-socket-eof",
            io = Dispatchers.IO,
            worker = { fd ->
                ParcelFileDescriptor.fromFd(fd).use { dup ->
                    FileOutputStream(dup.fileDescriptor).write("one\ntwo\n".encodeToByteArray())
                }
            },
            read = { input, emit ->
                input.bufferedReader().forEachLine(emit)
            },
        )
        repeat(2) { assertEquals(listOf("one", "two"), events.toList()) }
    }

    @Test fun socketPairFlowPropagatesReaderException() = runBlocking {
        val thrown = runCatching {
            socketPairFlow<String>(
                workerName = "test-socket-err",
                io = Dispatchers.IO,
                worker = { fd ->
                    ParcelFileDescriptor.fromFd(fd).use { dup ->
                        FileOutputStream(dup.fileDescriptor).write("boom\n".encodeToByteArray())
                    }
                },
                read = { _, _ -> throw IllegalStateException("parse failed") },
            ).toList()
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals("parse failed", thrown?.message)
    }

    @Test fun socketPairFlowCancelsWorkerOnEarlyCancel() = runBlocking {
        val remoteClosed = CountDownLatch(1)
        val flow = socketPairFlow<String>(
            workerName = "test-socket-cancel",
            io = Dispatchers.IO,
            worker = { fd ->
                ParcelFileDescriptor.fromFd(fd).use { dup ->
                    FileOutputStream(dup.fileDescriptor).write("hello\n".encodeToByteArray())
                    runCatching { FileInputStream(dup.fileDescriptor).read() }
                }
                remoteClosed.countDown()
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
