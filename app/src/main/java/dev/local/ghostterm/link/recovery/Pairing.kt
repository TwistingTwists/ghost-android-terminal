package dev.local.ghostterm.link

import androidx.compose.runtime.*
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    scope: CoroutineScope, private val access: LinkAccess, private val vault: Vault,
) : AutoCloseable {
    private val runner = SingleFlight(scope, terminalIo)
    private var state by mutableStateOf<PairingState>(PairingState.Editing())
    val code get() = state.code
    val error get() = state.error
    val complete get() = state == PairingState.Complete
    val waiting get() = state is PairingState.Requesting

    fun edit(value: String) {
        state = state.edit(value)
    }

    fun pair(host: Host, token: String) {
        val request = state.start() ?: return
        runner.launch(
            onStart = { state = request },
            onSuccess = { state = PairingState.Complete },
            onCancel = { state = PairingState.Editing(request.code) },
            onError = { state = PairingState.Failed(request.code, it.message ?: "Could not pair") },
        ) {
            io {
                access.call(host.ticket, "pair", token, -1, -1)
                currentCoroutineContext().ensureActive()
                vault.remember(host)
            }
        }
    }

    override fun close() {
        state = PairingState.Closed
        runner.close()
    }
}
