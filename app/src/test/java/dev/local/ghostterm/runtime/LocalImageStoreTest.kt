package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.input.OpenImage
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalImageStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val directory get() = File(temp.root, LocalImageStore.DIRECTORY)

    @Test fun publishesCompleteFilesAndReportsActualBytesForEachEnvironment() = runBlocking {
        val data = ByteArray(40000) { it.toByte() }
        for (env in Environment.entries) {
            val progress = mutableListOf<Long>()
            val store = LocalImageStore(temp.root, env)
            val path = store.store(OpenImage(data.inputStream(), "png")) { count ->
                assertTrue(directory.listFiles().orEmpty().any { it.extension == "part" })
                progress.add(count)
            }.value
            val file = File(directory, File(path).name)
            assertEquals(if (env == Environment.Android) file.absolutePath else "/mnt/pasted-images/${file.name}", path)
            assertTrue(path.endsWith(".png"))
            assertArrayEquals(data, file.readBytes())
            assertEquals(40000L, progress.last())
            assertTrue(progress.zipWithNext().all { it.first < it.second })
        }
        assertEquals(3, directory.listFiles().orEmpty().size)
    }

    @Test fun emptyOversizedAndCancelledCopiesLeaveNoPartialFiles() = runBlocking {
        val store = LocalImageStore(temp.root, Environment.Alpine)
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(buffer: ByteArray, off: Int, len: Int) = len
        }
        for (input in listOf(byteArrayOf().inputStream(), endless)) {
            val error = runCatching { store.store(OpenImage(input, "png")) {} }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        }
        val copy = launch { store.store(OpenImage(endless, "png")) { cancel() } }
        copy.join()
        assertTrue(copy.isCancelled)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun throttlesHighFrequencySmallChunksWhileReportingFirstIntervalAndFinal() = runBlocking {
        // 4 MiB delivered in 4 KiB chunks (1024 reads) at constant clock: throttled to ~5 ticks.
        val totalBytes = 4 * 1024 * 1024
        val data = ByteArray(totalBytes) { (it * 13 % 251).toByte() }
        var nowMs = 1_000L
        val store = LocalImageStore(temp.root, Environment.Android, clock = { nowMs })
        val progress = mutableListOf<Long>()
        val chunked = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos >= data.size) -1 else data[pos++].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                val n = minOf(len, 4096, data.size - pos)
                System.arraycopy(data, pos, b, off, n)
                pos += n
                return n
            }
        }
        val path = store.store(OpenImage(chunked, "png!invalid")) { progress.add(it) }.value
        assertTrue("Invalid extension should fall back to .img", path.endsWith(".img"))
        assertArrayEquals(data, File(path).readBytes())
        assertEquals(4096L, progress.first())
        assertEquals(totalBytes.toLong(), progress.last())
        assertTrue(progress.zipWithNext().all { it.first < it.second })
        assertTrue("Expected <= 8 throttled progress calls for 4 MiB, got ${progress.size}", progress.size <= 8)

        // Slow trickling 200 KiB image (< 1 MiB) advances clock by 50 ms every 5 chunks -> emits intermediate ticks.
        val slowBytes = 200 * 1024
        val slowData = ByteArray(slowBytes) { (it % 199).toByte() }
        val slowProgress = mutableListOf<Long>()
        val slowStream = object : InputStream() {
            var pos = 0
            var reads = 0
            override fun read(): Int = if (pos >= slowData.size) -1 else slowData[pos++].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= slowData.size) return -1
                reads += 1
                if (reads % 5 == 0) nowMs += 50L
                val n = minOf(len, 4096, slowData.size - pos)
                System.arraycopy(slowData, pos, b, off, n)
                pos += n
                return n
            }
        }
        val slowPath = store.store(OpenImage(slowStream, "webp")) { slowProgress.add(it) }.value
        assertTrue(slowPath.endsWith(".webp"))
        assertArrayEquals(slowData, File(slowPath).readBytes())
        assertEquals(4096L, slowProgress.first())
        assertEquals(slowBytes.toLong(), slowProgress.last())
        assertTrue(slowProgress.zipWithNext().all { it.first < it.second })
        assertTrue("Slow stream should emit intermediate ticks via time gate, got ${slowProgress.size}", slowProgress.size >= 8)
    }

    @Test fun cancellationInterruptsBlockingReadAndDeletesPartFile() = runBlocking {
        val store = LocalImageStore(temp.root, Environment.Android)
        val readEntered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val blocking = object : InputStream() {
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readEntered.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    Thread.currentThread().interrupt()
                    throw e
                }
                return -1
            }
        }
        val job = launch(Dispatchers.IO) {
            store.store(OpenImage(blocking, "png")) {}
        }
        assertTrue(readEntered.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertTrue(interrupted.await(5, TimeUnit.SECONDS))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun sweepsStalePartFilesWithoutDeletingActiveOrSymlinkedEntries() = runBlocking {
        directory.mkdirs()
        val nowMs = 1_750_000_000_000L
        val stalePart = File(directory, "paste-abandoned.png.part").apply {
            writeBytes(ByteArray(32))
            setLastModified(nowMs - STALE_PART_AGE_MS - 60_000L)
        }
        val activePart = File(directory, "paste-active.png.part").apply {
            writeBytes(ByteArray(32))
            setLastModified(nowMs - 5_000L)
        }
        val completed = File(directory, "paste-done.png").apply {
            writeBytes(ByteArray(32))
            setLastModified(nowMs - STALE_PART_AGE_MS * 10)
        }
        val otherPart = File(directory, "unrelated.part").apply {
            writeBytes(ByteArray(32))
            setLastModified(nowMs - STALE_PART_AGE_MS * 10)
        }
        val externalTarget = temp.newFile("outside.part").apply {
            writeBytes(ByteArray(16))
            setLastModified(nowMs - STALE_PART_AGE_MS * 10)
        }
        val symlinkPart = File(directory, "paste-link.png.part")
        java.nio.file.Files.createSymbolicLink(symlinkPart.toPath(), externalTarget.toPath())

        val store = LocalImageStore(temp.root, Environment.Android, wallClock = { nowMs })
        val storedPath = store.store(OpenImage(byteArrayOf(1, 2, 3, 4).inputStream(), "png")) {}.value

        assertFalse("Stale .part should be swept", stalePart.exists())
        assertTrue("Active .part must not be deleted", activePart.exists())
        assertTrue("Completed image must remain", completed.exists())
        assertTrue("Non-paste .part must remain", otherPart.exists())
        assertTrue("Symlink .part must not be deleted", java.nio.file.Files.isSymbolicLink(symlinkPart.toPath()))
        assertTrue("Symlink target must remain intact", externalTarget.exists())
        assertTrue("Newly stored image should exist", File(storedPath).isFile)
    }

    @Test fun stalePartSweepThrottleUsesMonotonicClockAcrossBackwardsWallClockJump() = runBlocking {
        directory.mkdirs()
        var monoMs = 10_000L
        var wallMs = 1_750_000_000_000L
        val store = LocalImageStore(
            temp.root,
            Environment.Android,
            clock = { monoMs },
            wallClock = { wallMs },
        )

        // First store triggers initial sweep.
        store.store(OpenImage(byteArrayOf(1).inputStream(), "png")) {}

        // Wall clock jumps backwards by 2 hours, but monotonic clock advances past STALE_PART_AGE_MS.
        wallMs -= 2L * STALE_PART_AGE_MS
        monoMs += STALE_PART_AGE_MS
        val staleAfterJump = File(directory, "paste-stale-after-jump.png.part").apply {
            writeBytes(ByteArray(16))
            setLastModified(wallMs - STALE_PART_AGE_MS - 1_000L)
        }

        store.store(OpenImage(byteArrayOf(2).inputStream(), "png")) {}
        assertFalse("Monotonic throttle should still sweep after backwards wall-clock jump", staleAfterJump.exists())
    }
}
