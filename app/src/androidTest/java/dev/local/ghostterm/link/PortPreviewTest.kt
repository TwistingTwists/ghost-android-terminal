package dev.local.ghostterm.link

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import java.io.FileInputStream
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PortPreviewTest {
    @Test fun remoteUrlsRequireConfirmation() {
        val controller = PreviewController()
        val host = Host("mac", "Mac", "ticket")
        assertTrue(controller.intercept(host, Uri.parse("http://0.0.0.0:3000/dev")))
        assertEquals(PreviewRequest(host, "3000", "/dev"), controller.current)
        assertFalse(controller.intercept(host, Uri.parse("http://localhost.example:6078/")))
        assertFalse(controller.intercept(host, Uri.parse("http://localhost@other.test/")))
        assertTrue(controller.intercept(host, Uri.parse("http://127.0.0.1:6078/a%20b?q=x#section")))
        assertEquals(PreviewRequest(host, "6078", "/a%20b?q=x#section"), controller.current)
        controller.close()
        assertNull(controller.current)
    }

    @Test fun reusedPreviewKeepsTheAssignedOriginAndUsesTheConfirmedPath() = kotlinx.coroutines.runBlocking {
        var starts = 0
        var stops = 0
        val controller = PreviewController { _, _, _, publish, _ ->
            starts++
            publish(0, "code", Uri.parse("http://unique.localhost:6079/"))
            AutoCloseable { stops++ }
        }
        val host = Host("host", "Test", "ticket")
        LinkAccess(ByteArray(32)).use { access ->
            controller.request(host)
            controller.start(this, access, "6078")
            controller.hide()
            val entry = controller.tunnels.single()
            assertTrue(controller.intercept(host, Uri.parse("http://localhost:6078/a%20b?q=x#section")))
            assertEquals("http://unique.localhost:6079/", entry.browserUrl().toString())
            controller.start(this, access, "6078")
            assertEquals(1, starts)
            assertEquals("http://unique.localhost:6079/a%20b?q=x#section", entry.browserUrl().toString())
            controller.close()
            assertNull(entry.browserUrl())
            assertEquals(1, stops)
        }
    }

    @Test fun pairedPreview() {
        val invite = InstrumentationRegistry.getArguments().getString("previewInvite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val phone = LinkNative.invoke(key, "", LinkOp.Device, "", -1, -1)
        android.util.Log.i("PortPreviewTest", "Device $phone")
        LinkAccess(key).use { access ->
            assertEquals("paired", access.call(parts[1], LinkOp.Pair, parts[2]))
            val channel = ParcelFileDescriptor.createSocketPair()
            val task = FutureTask {
                channel[1].use { access.call(parts[1], LinkOp.Preview, "6078/test?q=x#frag", control = it.fd) }
            }
            Thread(task).start()
            val uri = channel[0].use { end ->
                val line = FileInputStream(end.fileDescriptor).bufferedReader().readLine()
                check(line != null) { "Preview failed: ${task.get()}" }
                val (_, pin, url) = line.split(" ", limit = 3)
                val target = Uri.parse(url)
                assertEquals("/test?q=x#frag", url.substringAfter(requireNotNull(target.authority)))
                val auth = Base64.encodeToString("ghost:$pin".toByteArray(), Base64.NO_WRAP)
                fun fetch(header: String) = Socket("127.0.0.1", target.port).use { socket ->
                    socket.soTimeout = 8000
                    val req = "GET /test?q=x HTTP/1.1\r\nHost: ${target.authority}\r\n$header\r\n"
                    socket.getOutputStream().write(req.toByteArray())
                    socket.getInputStream().bufferedReader().readText()
                }
                assertTrue(fetch("").startsWith("HTTP/1.1 401"))
                assertTrue(fetch("Authorization: Basic $auth\r\n").contains("gt20-ok"))
                target
            }
            task.get(5, TimeUnit.SECONDS)
            assertTrue(runCatching { Socket("127.0.0.1", uri.port).close() }.isFailure)
        }
    }
}
