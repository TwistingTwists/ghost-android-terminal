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
import dev.local.ghostterm.io.appDispatchers
import dev.local.ghostterm.runtime.LocalImageStore
import dev.local.ghostterm.runtime.PtyShell
import dev.local.ghostterm.ui.terminal.TerminalPort
import dev.local.ghostterm.ui.terminal.TerminalView
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        val controller = PasteController(scope, context.appDispatchers.io, capabilities, ImageStore { data, progress ->
            storage.store(data, progress)
        }) { gate.capturePaste(input) }
        val paste = TerminalPaste(context.contentResolver, controller)
        val view = TerminalView(context).apply {
            bind(
                port = TerminalPort(
                    input = TerminalPort.Input(
                        onImage = paste.keyboardHandler,
                        onPaste = { paste.clipboard { clip } },
                    ),
                ),
            )
        }
        val info = EditorInfo()
        val ime = view.onCreateInputConnection(info)

        init { source.writeBytes(bytes) }

        fun pasteClip() { assertTrue(ime.performContextMenuAction(android.R.id.paste)) }
        fun keyboard() = ime.commitContent(InputContentInfo(uri, image.description, null), 0, null)
        suspend fun notice() = checkNotNull(controller.observe().first { it.notice != null }.notice)
        suspend fun outcome() = notice().result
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

    @Test fun shareStagesBeforeInsertionAndKeepsTheOriginalOnDecline() = scenario {
        val images = SharedImages(context.applicationContext as android.app.Application)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("image/png").putExtra(android.content.Intent.EXTRA_STREAM, uri)
        val bitmap = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        source.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        images.accept(intent)
        while (images.busy) delay(10)
        val original = requireNotNull(images.pending)
        images.accept(intent)
        while (images.busy) delay(10)
        assertNotNull(images.replacement)
        images.remove()
        images.paste(controller)
        assertSame(original, images.pending)
        images.replace(false)
        images.replace(true)
        assertSame(original, images.pending)
        val expected = source.readBytes()
        source.delete()
        assertTrue(writes.isEmpty())
        images.paste(controller)
        while (images.busy) delay(10)
        assertNull(images.pending)
        assertArrayEquals(expected, File(writes.single()).readBytes())
        withTimeout(5_000) { while (original.file.exists()) delay(10) }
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
        val copying = checkNotNull(controller.observe().first { it.active == PasteState.Copying(bytes.size.toLong()) }.active)
        assertEquals("| Copying 32 KiB", pasteLabel(copying, 0))
        assertEquals("/ Copying 32 KiB", pasteLabel(copying, 1))
        clip = ClipData.newPlainText("text", " after")
        pasteClip()
        assertTrue(writes.isEmpty())
        proceed.complete(Unit)
        assertEquals(PasteState.PathSent, outcome())
        while (writes.size < 2) yield()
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
        controller.observe().first { it.active is PasteState.Copying }
        assertTrue(keyboard())
        controller.close()
        assertNull(controller.observe().value.active)
        assertNull(controller.observe().value.notice)
        assertNull(controller.observeReceipt().value)
        assertTrue(writes.isEmpty())
        assertFalse(keyboard())
    }

    @Test fun typingFollowsThePathAndEnterRequiresAFreshPress() = scenario {
        val shell = PtyShell.open(
            SessionCommand(listOf("/system/bin/sh", "-c", "stty -echo; printf READY; cat"),
                mapOf("PATH" to "/system/bin")), Grid(160, 24),
        )
        val actual = mutableListOf<String>()
        val recording = object : TerminalSession by shell {
            override fun send(bytes: ByteArray) {
                actual.add(bytes.decodeToString())
                shell.send(bytes)
            }
            override fun key(key: TerminalKey, modifiers: KeyModifiers) {
                actual.add(key.name)
                shell.key(key, modifiers)
            }
        }
        val keys = TerminalInput(OrderedTerminal(recording, controller))
        view.bind(port = view.port.copy(input = view.port.input.copy(onInput = keys::type, onKey = keys::key)))
        val local = storage
        val proceed = CompletableDeferred<Unit>()
        storage = ImageStore { data, progress -> proceed.await(); local.store(data, progress) }
        try {
            shell.start {}
            shell.frame.first { "READY" in it.text() }
            input = PasteTarget { actual.add("path"); shell.paste(it) }
            pasteClip()
            ime.commitText(" after", 1)
            ime.performEditorAction(EditorInfo.IME_ACTION_DONE)
            ime.commitText("\n", 1)
            assertTrue(actual.isEmpty())
            assertEquals(PasteState.EnterBlocked, outcome())
            proceed.complete(Unit)
            while (actual.size < 2) yield()
            assertEquals(listOf("path", " after"), actual)
            ime.performEditorAction(EditorInfo.IME_ACTION_DONE)
            assertEquals(listOf("path", " after", "Enter"), actual)
            val line = files().single().absolutePath + " after"
            shell.frame.first { line in it.text().replace("\n", "") }
        } finally {
            shell.close()
        }
    }

    @Test fun failedImageSurvivesAFollowingSuccessfulTextPaste() = scenario {
        val proceed = CompletableDeferred<Unit>()
        storage = ImageStore { _, _ -> proceed.await(); throw IOException("disk full") }
        pasteClip()
        clip = ClipData.newPlainText("text", " next")
        pasteClip()
        proceed.complete(Unit)
        while (writes.isEmpty()) yield()
        assertEquals(listOf(" next"), writes)
        assertEquals(PasteState.Failed("disk full"), controller.observe().value.notice?.result)
    }

    @Test fun identicalFailuresHaveIndependentDismissals() = scenario {
        clip = null
        repeat(2) { pasteClip() }
        val first = notice()
        controller.dismiss(first)
        val second = notice()
        assertNotSame(first, second)
        assertEquals(first.result, second.result)
        controller.dismiss(first)
        assertSame(second, controller.observe().value.notice)
        controller.dismiss(second)
        assertNull(controller.observe().value.notice)
    }

    @Test fun cancellationClosesBlockedReadAndReleasesGrantOnce() = scenario {
        val reading = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        var grantsReleased = 0
        val stream = object : InputStream() {
            override fun read(): Int {
                reading.complete(Unit)
                // Model a provider that ignores thread interruption and wakes only on close.
                while (true) {
                    try {
                        check(closed.await(5, TimeUnit.SECONDS))
                        return -1
                    } catch (_: InterruptedException) {
                        continue
                    }
                }
            }
            override fun close() = closed.countDown()
        }
        controller.paste {
            PasteContent.Image {
                ImageSource({ OpenImage(stream, "png") }, { grantsReleased++; released.complete(Unit) })
            }
        }
        reading.await()
        assertTrue(files().single().name.endsWith(".part"))
        controller.close()
        withTimeout(2000) { released.await() }
        assertEquals(0L, closed.count)
        assertEquals(1, grantsReleased)
        assertNull(controller.observe().value.active)
        assertNull(controller.observe().value.notice)
        assertNull(controller.observeReceipt().value)
        assertTrue(files().isEmpty())
        assertTrue(writes.isEmpty())
    }
}
