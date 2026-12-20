package dev.local.ghostterm.io

import android.os.ParcelFileDescriptor
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class TransferChannelTest {
    @Test fun secondAllocationFailureReleasesTheFirstPairAndAllowsRetry() = runBlocking {
        val first = SocketPair()
        var attempts = 0
        val channel = TransferChannel(openPair = {
            when (++attempts) {
                1 -> first
                2 -> throw IOException("no descriptors")
                else -> SocketPair()
            }
        }) { data, _ ->
            ParcelFileDescriptor.fromFd(data).use {
                DataOutputStream(FileOutputStream(it.fileDescriptor)).writeLong(42L)
            }
            "saved"
        }
        val failure = runCatching { channel.receive { fail("No stream expected") } }.exceptionOrNull()
        assertEquals("no descriptors", failure?.message)
        assertNull(first.claimRemote())
        assertThrows(IllegalStateException::class.java) { first.setLocalNonBlocking() }

        val progress = mutableListOf<Long>()
        assertEquals("saved", channel.receive { progress.add(it.readLong()) })
        assertEquals(listOf(42L), progress)
    }

    @Test fun cancellationWakesTheWorkerAndBackpressuredWriter() = runBlocking {
        val connected = CompletableDeferred<Unit>()
        val writing = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val transfer = launch {
            TransferChannel { _, signal ->
                ParcelFileDescriptor.fromFd(signal).use {
                    connected.complete(Unit)
                    // Never drain the data socket. The writer must be woken by cancellation.
                    assertEquals(-1, FileInputStream(it.fileDescriptor).read())
                }
                stopped.complete(Unit)
                throw IOException("Transfer cancelled")
            }.send { output ->
                val chunk = ByteArray(64 * 1024)
                output.writeByte(1)
                writing.complete(Unit)
                while (true) output.write(chunk)
            }
        }
        withTimeout(5000) {
            connected.await()
            writing.await()
            transfer.cancelAndJoin()
            stopped.await()
        }
    }
}
