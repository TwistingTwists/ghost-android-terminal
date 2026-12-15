package dev.local.ghostterm.link

import androidx.compose.runtime.*
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

/**
 * Host pairing approval lifecycle (one in-memory invitation per unlock).
 *
 * ```
 *   Editing(code) --[pair()]--> Requesting(code) --[ok]--> Complete
 *      ^   |                        |
 *      |   +---[edit()]-------------+
 *      |                        [failure]
 *      |                            v
 *      +--------[edit()]-------- Failed(code, error) --[pair()]--> Requesting
 *
 *   [close()] from any state --> Closed (terminal; clears invitation)
 * ```
 */
internal sealed interface PairingState {
    val code: String get() = ""
    val error: String get() = ""
    data class Editing(override val code: String = "") : PairingState
    data class Requesting(override val code: String) : PairingState
    data object Complete : PairingState
    data class Failed(override val code: String, override val error: String) : PairingState
    data object Closed : PairingState

    fun edit(value: String): PairingState = when (this) {
        is Editing, is Failed -> Editing(value.take(4500))
        is Requesting, Complete, Closed -> this
    }

    fun start(): Requesting? = when (this) {
        is Editing, is Failed -> Requesting(code)
        is Requesting, Complete, Closed -> null
    }
}

/** Keep the invitation in memory only and allow one outstanding approval per unlock. */
internal class Pairing(
    private val scope: CoroutineScope, private val access: LinkAccess, private val vault: Vault,
) : AutoCloseable {
    private var state by mutableStateOf<PairingState>(PairingState.Editing())
    private var job: Job? = null
    val code get() = state.code
    val error get() = state.error
    val complete get() = state == PairingState.Complete
    val waiting get() = state is PairingState.Requesting

    fun edit(value: String) {
        state = state.edit(value)
    }

    fun pair(host: Host, token: String) {
        val request = state.start() ?: return
        state = request
        job = scope.launch {
            try {
                withContext(terminalIo) {
                    access.call(host.ticket, "pair", token, -1, -1)
                    ensureActive()
                    vault.remember(host)
                }
                if (state === request) state = PairingState.Complete
            } catch (cancelled: CancellationException) {
                if (state === request) state = PairingState.Editing(request.code)
                throw cancelled
            } catch (failure: Exception) {
                if (state === request) state = PairingState.Failed(request.code, failure.message ?: "Could not pair")
            } finally {
                job = null
            }
        }
    }

    override fun close() {
        state = PairingState.Closed
        job?.cancel()
        job = null
    }
}
