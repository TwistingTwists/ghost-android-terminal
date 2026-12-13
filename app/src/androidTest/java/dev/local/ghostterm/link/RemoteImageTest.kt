package dev.local.ghostterm.link

import android.content.ClipData
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.ui.input.TerminalPaste
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Pass imageInvite from a disposable emulator-mode daemon. No saved pairing or clipboard edits. */
class RemoteImageTest {
    @Test fun pairedPaste() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val invite = args.getString("imageInvite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val host = Host(LinkNative.call(key, parts[1], "host", "", -1, -1), "Test", parts[1])
        val device = LinkNative.call(key, "", "device", "", -1, -1)
        android.util.Log.i("RemoteImageTest", "Device $device")
        val remote = Remote(UUID.randomUUID().toString(), "image", host.id)
        LinkAccess(key).use { access ->
            assertEquals("paired", access.call(host.ticket, "pair", parts[2]))
            RemoteTerminal().use { session ->
                session.start(access, host, remote, true)
                withTimeout(25000) {
                    assertEquals(LinkStatus.Live, session.observe().first { it != LinkStatus.Connecting })
                    val store = session.observeImages().value
                    if (args.getString("legacy") == "true") {
                        assertNull(store)
                        assertTrue(session.paste("echo legacy"))
                        session.send(byteArrayOf(13))
                        session.frame.first { f -> f.text().lines().any { it.trim() == "legacy" } }
                    } else {
                        pasteImage(session, checkNotNull(store))
                    }
                }
            }
        }
    }

    private suspend fun pasteImage(session: RemoteTerminal, store: ImageStore) = coroutineScope {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("image-", ".png", File(context.filesDir, "config").apply { mkdirs() })
        try {
            val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(256 * 256) { kotlin.random.Random.nextInt() or 0xff000000.toInt() }
            bitmap.setPixels(pixels, 0, 256, 0, 0, 256, 256)
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val hash = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", source)
            val clip = ClipData.newUri(context.contentResolver, "screenshot", uri)
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val slow = ImageStore { image, progress ->
                val delayed = object : java.io.FilterInputStream(image.stream) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!started.complete(Unit)) runBlocking { withTimeout(8000) { resume.await() } }
                        return super.read(b, off, len)
                    }
                }
                store.store(OpenImage(delayed, image.extension), progress)
            }
            PasteController(this, Dispatchers.IO, PasteCapabilities.TextAndImages, slow, session::capturePaste).use { controller ->
                assertTrue(TerminalPaste(context.contentResolver, controller).clipboard { clip })
                controller.observe().first { it.active is PasteState.Uploading }
                // Type through the PTY while the independent transfer is paused.
                session.send("stty -echo; printf 'WAIT%s\\n' ING; read -r p extra; test \"\$extra\" = next && shasum -a 256 < \"\$p\"; stty echo\r".encodeToByteArray())
                session.frame.first { "WAITING" in it.text() }
                val ordered = OrderedTerminal(session, controller)
                ordered.send(" next".encodeToByteArray())
                ordered.send(byteArrayOf(13))
                val skipped = checkNotNull(controller.observe().value.notice)
                assertEquals(PasteState.EnterBlocked, skipped.result)
                resume.complete(Unit)
                controller.observe().first { it.active == null }
                assertSame(skipped, controller.observe().value.notice)
                controller.dismiss(skipped)
                assertEquals(PasteState.PathSent, controller.observe().value.notice?.result)
                delay(200)
                assertFalse(hash in session.frame.value.text())
                ordered.send(byteArrayOf(13))
                session.frame.first { hash in it.text() }
            }
        } finally {
            source.delete()
        }
    }
}
