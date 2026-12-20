package dev.local.ghostterm.control

import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.launcher.terminalGraph
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestToolsControlTest {
    private val graph get() = InstrumentationRegistry.getInstrumentation().targetContext.terminalGraph

    @Test
    fun disableRevokesTheClientWhileResyncIsStillWaiting() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val sessions = graph.sessions
        val id = sessions.open(Environment.Android)
        val blocked = object : Sessions by sessions {
            override fun attach(id: SessionId) = object : TerminalSession by sessions.attach(id) {
                override fun resync(): Resync {
                    entered.countDown()
                    try {
                        check(release.await(5, TimeUnit.SECONDS))
                        return Resync()
                    } finally {
                        finished.countDown()
                    }
                }
            }
        }
        val control = ControlServer(blocked, graph.distros, graph.config, {}) { emptyList() }
        try {
            control.enable()
            Socket("127.0.0.1", ControlServer.PORT).use { client ->
                client.soTimeout = 5_000
                val request = JSONObject().put("method", "session.resync").put("id", id.value)
                    .put("token", checkNotNull(control.token.value))
                client.getOutputStream().write((request.toString() + "\n").toByteArray())
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                control.disable()
                assertNull(control.token.value)
                assertEquals("Disable must finish before resync", 1L, finished.count)
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                val response = try {
                    client.getInputStream().read()
                } catch (_: SocketException) {
                    // A hard reset also proves the revoked client received no snapshot.
                    -1
                }
                assertEquals(-1, response)
            }
        } finally {
            release.countDown()
            control.disable()
            sessions.close(id)
        }
    }

    @Test
    fun normalizationIsOptInAndScopedToOneControlToken() = runBlocking {
        val control = graph.control
        val phrase = "cube " + UUID.randomUUID()
        val store = graph.dictationStore
        check(control.token.value == null)
        store.saveAlias(null, phrase, "kubectl")
        try {
            control.enable()
            val token = checkNotNull(control.token.value)
            fun request(text: Any, method: String = "dictation.normalize", key: String = token): JSONObject =
                Socket("127.0.0.1", ControlServer.PORT).use { client ->
                    client.soTimeout = 5000
                    val body = JSONObject().put("method", method).put("token", key).put("text", text)
                    client.getOutputStream().write((body.toString() + "\n").toByteArray())
                    JSONObject(client.getInputStream().bufferedReader().readLine())
                }
            assertFalse(request(phrase).getBoolean("ok"))
            assertTrue(request("version = 1", "config.validate").getJSONObject("result").getBoolean("valid"))
            assertFalse(request("[", "config.validate").getJSONObject("result").getBoolean("valid"))
            control.allowNormalization = true
            assertFalse(request(phrase, key = "invalid").getBoolean("ok"))
            assertFalse(request(42).getBoolean("ok"))
            assertFalse(request("a".repeat(8193)).getBoolean("ok"))
            val draft = request("  " + phrase.uppercase() + "\nget pods ")
            assertEquals("kubectl get pods", draft.getJSONObject("result").getString("text"))
            control.allowNormalization = false
            assertFalse(request(phrase).getBoolean("ok"))
            control.allowNormalization = true
            control.disable()
            control.enable()
            assertFalse(control.allowNormalization)
            assertFalse(request(phrase).getBoolean("ok"))
        } finally {
            control.disable()
            store.deleteAlias(phrase)
        }
    }
}
