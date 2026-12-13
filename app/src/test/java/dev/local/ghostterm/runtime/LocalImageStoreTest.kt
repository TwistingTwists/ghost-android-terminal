package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.input.OpenImage
import java.io.File
import java.io.InputStream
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
}
