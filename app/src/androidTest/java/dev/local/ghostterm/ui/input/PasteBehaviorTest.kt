package dev.local.ghostterm.ui.input

import android.content.ClipData
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputContentInfo
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.*
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.runtime.LocalImageStore
import dev.local.ghostterm.runtime.PtyShell
import dev.local.ghostterm.ui.TerminalView
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * App-level paste contract. Drive Android's input connection and a content URI through the real
 * adapter, controller and private store. Substitute the clipboard read to preserve device contents.
 * The first case uses a real PTY. Other cases capture writes or inject a specific failure.
 */
@RunWith(AndroidJUnit4::class)
class PasteBehaviorTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private inner class Screen(scope: CoroutineScope, capabilities: PasteCapabilities) : AutoCloseable {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "paste-").toFile()
        val source = File.createTempFile("paste-", ".png", File(context.filesDir, "config").apply { mkdirs() })
        val bytes = ByteArray(33000) { it.toByte() }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", source)
        val image = ClipData.newUri(context.contentResolver, "screenshot", uri)
        var clip: ClipData? = image
        val writes = mutableListOf<String>()
        val gate = InputGate()
        var input = PasteTarget { writes.add(it) }
        var storage: ImageStore = LocalImageStore(root, Environment.Android)
        val controller = PasteController(scope, terminalIo, capabilities, ImageStore { data, progress ->
            storage.store(data, progress)
        }) { gate.capturePaste(input) }
        val paste = TerminalPaste(context.contentResolver, controller)
        val view = TerminalView(context).apply {
            onImage = paste.keyboardHandler
            onPaste = { paste.clipboard { clip } }
        }
        val info = EditorInfo()
        val ime = view.onCreateInputConnection(info)

        init { source.writeBytes(bytes) }

        fun pasteClip() { assertTrue(ime.performContextMenuAction(android.R.id.paste)) }
        fun keyboard() = ime.commitContent(InputContentInfo(uri, image.description, null), 0, null)
        suspend fun outcome(): PasteState = controller.observe().first { it is PasteState.Finished }
        fun files() = File(root, LocalImageStore.DIRECTORY).listFiles().orEmpty()

        override fun close() {
            controller.close()
            source.delete()
            root.deleteRecursively()
        }
    }

    private fun scenario(
        capabilities: PasteCapabilities = PasteCapabilities.TextAndImages,
        test: suspend Screen.() -> Unit,
    ) = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            withTimeout(10000) { Screen(this, capabilities).use { it.test() } }
        }
    }

    @Test fun clipboardPathReachesTheShellWithoutExecutingIt() = scenario {
        val shell = PtyShell.open(
            SessionCommand(listOf("/system/bin/sh", "-c", "stty -echo; printf READY; cat"),
                mapOf("PATH" to "/system/bin")), Grid(120, 24),
        )
        try {
            shell.start {}
            shell.frame.first { "READY" in it.text() }
            input = PasteTarget(shell::paste)
            pasteClip()
            assertEquals(PasteState.PathSent, outcome())
            val saved = files().single()
            assertArrayEquals(bytes, saved.readBytes())
            assertFalse(shell.frame.value.text().contains(saved.name))
            shell.send(byteArrayOf(13))
            shell.frame.first { saved.name in it.text() }
            assertTrue(shell.frame.value.text().replace("\n", "").contains(saved.absolutePath))
        } finally {
            shell.close()
        }
    }

    @Test fun keyboardOffersImagesAndPastesTheirExactBytes() = scenario {
        assertTrue(info.contentMimeTypes.orEmpty().contains("image/*"))
        assertTrue(keyboard())
        assertEquals(PasteState.PathSent, outcome())
        assertArrayEquals(bytes, File(writes.single()).readBytes())
    }

    @Test fun textOnlySessionsDeclineImagesAndKeepTextPaste() = scenario(PasteCapabilities.TextOnly) {
        assertTrue(info.contentMimeTypes.orEmpty().isEmpty())
        assertFalse(keyboard())
        pasteClip()
        assertEquals(PasteState.Failed("This session supports text paste only."), outcome())
        assertTrue(files().isEmpty())
        clip = ClipData.newPlainText("text", "one line")
        pasteClip()
        assertEquals(listOf("one line"), writes)
    }

    @Test fun keyboardShortcutUsesTheSameClipboardPath() = scenario {
        clip = ClipData.newPlainText("text", "hello")
        val event = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0,
            KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
        assertTrue(view.onKeyDown(event.keyCode, event))
        assertEquals(listOf("hello"), writes)
    }

    @Test fun emptyClipboardExplainsWhyNothingWasSent() = scenario {
        clip = null
        pasteClip()
        assertEquals(PasteState.Failed("The clipboard is empty."), outcome())
        assertTrue(writes.isEmpty())
    }

    @Test fun failingCopyLeavesNoPartialFileOrTerminalInput() = scenario {
        source.writeBytes(byteArrayOf())
        pasteClip()
        assertEquals(PasteState.Failed("The pasted image is empty."), outcome())
        assertTrue(files().isEmpty())
        assertTrue(writes.isEmpty())
    }

    @Test fun rapidKeyboardAndClipboardPastesStayOrderedWhileTheSpinnerMoves() = scenario {
        val local = storage
        val proceed = CompletableDeferred<Unit>()
        storage = ImageStore { data, progress ->
            local.store(data) { count -> progress(count) }.also { proceed.await() }
        }
        assertTrue(keyboard())
        val copying = controller.observe().first { it == PasteState.Copying(bytes.size.toLong()) }
        assertEquals("| Copying 32 KiB", pasteLabel(copying, 0))
        assertEquals("/ Copying 32 KiB", pasteLabel(copying, 1))
        clip = ClipData.newPlainText("text", " after")
        pasteClip()
        assertTrue(writes.isEmpty())
        proceed.complete(Unit)
        controller.observe().first { it == PasteState.Idle }
        assertEquals(listOf(files().single().absolutePath, " after"), writes)
    }

    @Test fun disconnectAndReconnectNeverInsertAnOldPath() = scenario {
        val local = storage
        val proceed = CompletableDeferred<Unit>()
        storage = ImageStore { data, progress -> proceed.await(); local.store(data, progress) }
        pasteClip()
        gate.close()
        gate.reopen()
        proceed.complete(Unit)
        assertEquals(PasteState.SavedOnly, outcome())
        assertTrue(files().single().exists())
        assertTrue(writes.isEmpty())
    }

    @Test fun partialWriteIsReportedAsUnconfirmedAndNeverRetried() = scenario {
        input = PasteTarget { writes.add(it); throw IOException("interrupted") }
        pasteClip()
        assertEquals(PasteState.PathUnconfirmed, outcome())
        assertEquals(1, writes.size)
    }

    @Test fun leavingTheScreenCancelsActiveAndWaitingPastes() = scenario {
        storage = ImageStore { _, progress -> progress(1); awaitCancellation() }
        pasteClip()
        controller.observe().first { it is PasteState.Copying }
        assertTrue(keyboard())
        controller.close()
        assertEquals(PasteState.Cancelled, outcome())
        assertTrue(writes.isEmpty())
        assertFalse(keyboard())
    }
}
