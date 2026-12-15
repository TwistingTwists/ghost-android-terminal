package dev.local.ghostterm.link

import androidx.compose.runtime.*
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

/** Keep the invitation in memory only and allow one outstanding approval per unlock. */
internal class Pairing(
    private val scope: CoroutineScope, private val access: LinkAccess, private val vault: Vault,
) : AutoCloseable {
    var code by mutableStateOf("")
        private set
    var error by mutableStateOf("")
        private set
    var complete by mutableStateOf(false)
        private set
    private var job by mutableStateOf<Job?>(null)
    val waiting get() = job != null

    fun edit(value: String) {
        if (waiting) return
        code = value.take(4500)
        error = ""
    }

    fun pair(host: Host, token: String) {
        if (waiting || complete) return
        error = ""
        job = scope.launch {
            try {
                withContext(terminalIo) {
                    access.call(host.ticket, "pair", token, -1, -1)
                    ensureActive()
                    vault.remember(host)
                }
                complete = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "Could not pair"
            } finally {
                job = null
            }
        }
    }

    override fun close() {
        job?.cancel()
        code = ""
    }
}
