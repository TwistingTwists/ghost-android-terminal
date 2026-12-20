package dev.local.ghostterm.link

import android.content.ClipData
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkStatus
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
        val host = Host(LinkNative.invoke(key, parts[1], LinkOp.Host, "", -1, -1), "Test", parts[1])
        val device = LinkNative.invoke(key, "", LinkOp.Device, "", -1, -1)
        android.util.Log.i("RemoteImageTest", "Device $device")
        val remote = Remote(UUID.randomUUID().toString(), "image", host.id)
        LinkAccess(key).use { access ->
            assertEquals("paired", access.call(host.ticket, LinkOp.Pair, parts[2]))
            RemoteTerminal(cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir).use { session ->
                session.start(access, host, remote, true)
                withTimeout(if (args.getString("load") == "true") 120000L else 25000L) {
                    assertEquals(LinkStatus.Live, session.observe().first { it != LinkStatus.Connecting })
                    val store = session.observeImages().value
                    if (args.getString("legacy") == "true") {
                        assertNull(store)
                        assertTrue(session.paste("echo legacy"))
                        session.send(byteArrayOf(13))
                        session.frame.first { f -> f.text().lines().any { it.trim() == "legacy" } }
                    } else {
                        pasteImage(session, checkNotNull(store))
                        if (args.getString("load") == "true") measureTransfer(session, access, host)
                    }
                }
            }
        }
    }

    private suspend fun measureTransfer(session: RemoteTerminal, access: LinkAccess, host: Host) = coroutineScope {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("load-", ".bin", context.cacheDir)
        try {
            java.io.RandomAccessFile(source, "rw").use { it.setLength(100L * 1024 * 1024) }
            val offer = access.call(host.ticket, LinkOp.FileInspect, "$source\nload.bin")
            session.send("stty -echo; echo R'EA'DY; while read -r x; do [ \"\$x\" = done ] && break; echo \"\$x-END\"; done; stty echo\r".encodeToByteArray())
            session.frame.first { "READY" in it.text() }
            suspend fun sample(label: String) {
                val times = mutableListOf<Long>()
                repeat(24) { i ->
                    val marker = "$label-$i-END"
                    val before = android.os.SystemClock.elapsedRealtime()
                    session.send("$label-$i\r".encodeToByteArray())
                    session.frame.first { marker in it.text() }
                    times.add(android.os.SystemClock.elapsedRealtime() - before)
                }
                times.sort()
                android.util.Log.i("RemoteImageTest", "$label marker n=24 p50=${times[11]}ms p95=${times[22]}ms")
            }
            access.recorder.start()
            sample("IDLE")
            val started = CompletableDeferred<Unit>()
            val transfer = async(Dispatchers.IO) {
                transferBytes(access, host, LinkOp.FilePut, "$source\n$offer") {
                    if (it > 0) started.complete(Unit)
                }
            }
            started.await()
            sample("LOAD")
            assertTrue("Transfer finished before the sample", transfer.isActive)
            assertEquals("saved", transfer.await())
            access.recorder.stop()
            session.send("done\r".encodeToByteArray())
            android.util.Log.i("RemoteImageTest", access.recorder.report())
        } finally {
            source.delete()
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
                controller.observe().first { it.active is PasteState.Uploading || it.active is PasteState.Copying }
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
