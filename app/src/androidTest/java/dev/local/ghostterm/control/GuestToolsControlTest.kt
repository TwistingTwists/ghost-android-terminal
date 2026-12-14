package dev.local.ghostterm.control

import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.launcher.terminalGraph
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestToolsControlTest {
    private val graph get() = InstrumentationRegistry.getInstrumentation().targetContext.terminalGraph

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
