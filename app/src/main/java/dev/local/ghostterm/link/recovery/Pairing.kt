package dev.local.ghostterm.link

import androidx.compose.runtime.*
import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Host pairing approval lifecycle (one in-memory invitation or code per unlock).
 *
 * ```
 *   Editing(code) --[resolveCode()]--> Resolving(code, attemptId) --[claimed]--> Resolved(code, hostId,
 *     ^    |                            |       |                                  ticket, token, fromCode)
 *     |    +<--[cancel / edit()]--------+       |                                      |    ^
 *     |                                     [failure]                                  |    |
 *     |                                         v                                      v    |
 *     +<---[edit()]------------------ Failed(code, error, resolved?) <-----------------+    |
 *     |                                 |                                                   |
 *     |                                 +-----[pair() if !fromCode]------------------------>+
 *     |                                                                                     |
 *     +<---[cancel if fromCode]------ Requesting(resolved, attemptId) <---------------------+
 *                                       |
 *                                   [approved]
 *                                       v
 *                               Saving(resolved, attemptId)
 *                                       |
 *                                    [saved]
 *                                       v
 *                                    Complete
 *
 *   [Cancel / Back / close()] from any state --> Closed (terminal; cancels active work & clears invitation)
 * ```
 */
internal sealed interface PairingState {
    val code: String get() = ""
    val error: String get() = ""

    data class Editing(override val code: String = "") : PairingState
    data class Resolving(override val code: String, val attemptId: Long = 0L) : PairingState
    data class Resolved(
        override val code: String,
        val hostId: String,
        val ticket: String,
        val token: String,
        val fromCode: Boolean,
    ) : PairingState

    data class Requesting(val resolved: Resolved, val attemptId: Long = 0L) : PairingState {
        override val code: String get() = resolved.code
    }

    data class Saving(val resolved: Resolved, val attemptId: Long = 0L) : PairingState {
        override val code: String get() = resolved.code
    }

    data object Complete : PairingState
    data class Failed(
        override val code: String,
        override val error: String,
        val resolved: Resolved? = null,
    ) : PairingState {
        init {
            require(resolved == null || !resolved.fromCode) {
                "Consumed two-word pairing code cannot be retried"
            }
        }
    }

    data object Closed : PairingState

    fun edit(value: String): PairingState = when (this) {
        is Editing, is Resolving, is Resolved, is Failed -> Editing(value.take(4500))
        is Requesting, is Saving, Complete, Closed -> this
    }

    fun startResolve(normalizedCode: String, attemptId: Long = 0L): Resolving? = when (this) {
        is Editing -> Resolving(normalizedCode, attemptId)
        is Failed -> if (resolved == null) Resolving(normalizedCode, attemptId) else null
        is Resolving, is Resolved, is Requesting, is Saving, Complete, Closed -> null
    }

    fun startPair(attemptId: Long = 0L): Requesting? = when (this) {
        is Resolved -> Requesting(this, attemptId)
        is Failed -> resolved?.let { Requesting(it, attemptId) }
        is Editing, is Resolving, is Requesting, is Saving, Complete, Closed -> null
    }
}

internal interface PairingPort {
    fun deviceId(): String
    fun parseInvitationHost(ticket: String): String
    fun validateCode(code: String): String
    suspend fun claimCode(code: String): String
    suspend fun pairHost(ticket: String, token: String)
    suspend fun rememberHost(host: Host)
}

private class LivePairingPort(
    private val access: LinkAccess,
    private val vault: Vault,
) : PairingPort {
    override fun deviceId(): String = access.call("", LinkOp.Device, "")

    override fun parseInvitationHost(ticket: String): String =
        LinkNative.invoke(ByteArray(32), ticket, LinkOp.Host, "", -1, -1)

    override fun validateCode(code: String): String =
        LinkNative.invoke(ByteArray(32), "", LinkOp.ValidateCode, code, -1, -1)

    override suspend fun claimCode(code: String): String = controlled("", LinkOp.ClaimCode, code)

    override suspend fun pairHost(ticket: String, token: String) {
        controlled(ticket, LinkOp.Pair, token)
    }

    private suspend fun controlled(ticket: String, operation: LinkOp, argument: String) = withContext(access.io) {
        SocketPair().use { pair ->
            // A child Job runs its completion handler immediately on cancellation even while JNI blocks.
            val abort = Job(coroutineContext.job)
            abort.invokeOnCompletion { pair.close() }
            try {
                currentCoroutineContext().ensureActive()
                val remote = pair.claimRemote() ?: throw CancellationException("Pairing cancelled")
                try {
                    remote.use { fd -> access.call(ticket, operation, argument, -1, fd.fd) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    throw failure
                }
            } finally {
                abort.cancel()
            }
        }
    }

    override suspend fun rememberHost(host: Host) {
        withContext(access.io) {
            vault.remember(host)
        }
    }
}

/** Keep the invitation in memory only and allow one outstanding approval per unlock. */
internal class Pairing(
    private val scope: CoroutineScope,
    private val port: PairingPort,
    private val ioDispatcher: CoroutineDispatcher = dev.local.ghostterm.io.AppDispatchers().io,
) : AutoCloseable {
    constructor(scope: CoroutineScope, access: LinkAccess, vault: Vault) :
        this(scope, LivePairingPort(access, vault), access.io)

    private var state by mutableStateOf<PairingState>(PairingState.Editing())
    private var deviceJob: Job? = null
    private var activeJob: Job? = null
    private var nextAttemptId = 0L

    var deviceId by mutableStateOf("")
        private set

    val code: String get() = state.code
    val error: String get() = state.error
    val complete: Boolean get() = state == PairingState.Complete
    val waiting: Boolean get() = state is PairingState.Requesting || state is PairingState.Saving
    val saving: Boolean get() = state is PairingState.Saving
    val resolving: Boolean get() = state is PairingState.Resolving
    val resolved: PairingState.Resolved?
        get() = when (val current = state) {
            is PairingState.Resolved -> current
            is PairingState.Requesting -> current.resolved
            is PairingState.Saving -> current.resolved
            is PairingState.Failed -> current.resolved
            is PairingState.Editing, is PairingState.Resolving, PairingState.Complete, PairingState.Closed -> null
        }
    val canLookupCode: Boolean
        get() = when (val current = state) {
            is PairingState.Editing -> normalizedCode(current.code) != null
            is PairingState.Failed -> current.resolved == null && normalizedCode(current.code) != null
            is PairingState.Resolving, is PairingState.Resolved, is PairingState.Requesting,
            is PairingState.Saving, PairingState.Complete, PairingState.Closed -> false
        }
    val invalidInvitation: Boolean
        get() = state is PairingState.Editing && state.code.trim().startsWith("ghost1.", ignoreCase = true)

    init {
        deviceJob = scope.launch {
            try {
                val id = withContext(ioDispatcher) { port.deviceId() }
                if (state != PairingState.Closed) deviceId = id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Leave deviceId blank; PairHost disables pairing until a device ID is ready.
            }
        }
    }

    fun edit(value: String) {
        val current = state
        val edited = current.edit(value)
        if (edited === current && current !is PairingState.Editing) return
        if (current is PairingState.Resolved && current.code == edited.code) return
        if (current is PairingState.Resolving) cancelActiveWork()
        state = parseInvitationOrNull(edited.code, edited.code, fromCode = false) ?: edited
    }

    fun cancelResolve() {
        val current = state as? PairingState.Resolving ?: return
        cancelActiveWork()
        state = PairingState.Editing(current.code)
    }

    fun resolveCode() {
        val current = state
        if (current !is PairingState.Editing && !(current is PairingState.Failed && current.resolved == null)) {
            return
        }
        if (current.code.isBlank()) return
        val normalized = normalizedCode(current.code)
        if (normalized == null) {
            state = PairingState.Failed(current.code, "Invalid pairing code")
            return
        }
        val attempt = ++nextAttemptId
        val next = current.startResolve(normalized, attempt) ?: return
        cancelActiveWork()
        state = next
        activeJob = scope.launch {
            try {
                val claimed = port.claimCode(normalized)
                currentCoroutineContext().ensureActive()
                val nextResolved = parseInvitation(claimed, normalized, fromCode = true)
                if (isActiveResolve(attempt)) {
                    activeJob = null
                    state = nextResolved
                }
            } catch (cancelled: CancellationException) {
                if (isActiveResolve(attempt)) {
                    activeJob = null
                    state = PairingState.Editing(normalized)
                }
                throw cancelled
            } catch (failure: Exception) {
                if (isActiveResolve(attempt)) {
                    activeJob = null
                    state = PairingState.Failed(normalized, failure.message ?: "Could not claim pairing code")
                }
            }
        }
    }

    fun pair(hostLabel: String) {
        val attempt = ++nextAttemptId
        val request = state.startPair(attempt) ?: return
        val target = request.resolved
        val host = Host(
            id = target.hostId,
            label = hostLabel.trim().ifEmpty { target.hostId.take(12) },
            ticket = target.ticket,
        )
        cancelActiveWork()
        state = request
        activeJob = scope.launch {
            try {
                port.pairHost(target.ticket, target.token)
                currentCoroutineContext().ensureActive()
                if (state != request) return@launch
                val savingState = PairingState.Saving(target, attempt)
                state = savingState
                port.rememberHost(host)
                if (state == savingState) {
                    activeJob = null
                    state = PairingState.Complete
                }
            } catch (cancelled: CancellationException) {
                if (isActivePair(attempt)) {
                    activeJob = null
                    state = if (target.fromCode) PairingState.Editing(target.code) else target
                }
                throw cancelled
            } catch (failure: Exception) {
                if (isActivePair(attempt)) {
                    activeJob = null
                    state = PairingState.Failed(
                        code = target.code,
                        error = failure.message ?: "Could not pair",
                        resolved = target.takeUnless { it.fromCode },
                    )
                }
            }
        }
    }

    override fun close() {
        state = PairingState.Closed
        deviceJob?.cancel()
        deviceJob = null
        cancelActiveWork()
    }

    private fun cancelActiveWork() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun isActiveResolve(attempt: Long): Boolean =
        (state as? PairingState.Resolving)?.attemptId == attempt

    private fun isActivePair(attempt: Long): Boolean = when (val current = state) {
        is PairingState.Requesting -> current.attemptId == attempt
        is PairingState.Saving -> current.attemptId == attempt
        else -> false
    }

    private fun normalizedCode(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("ghost1.", ignoreCase = true)) return null
        return try {
            port.validateCode(trimmed).takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseInvitationOrNull(raw: String, displayCode: String, fromCode: Boolean): PairingState.Resolved? =
        try {
            parseInvitation(raw, displayCode, fromCode)
        } catch (_: Exception) {
            null
        }

    private fun parseInvitation(raw: String, displayCode: String, fromCode: Boolean): PairingState.Resolved {
        val parts = raw.trim().split('.')
        require(parts.size == 3 && parts[0] == "ghost1") { "Invalid pairing invitation" }
        val ticket = parts[1]
        val token = parts[2]
        require(ticket.isNotEmpty() && ticket.all(::isInvitationChar)) { "Invalid invitation ticket" }
        require(token.length in 1..256 && token.all(::isInvitationChar)) { "Invalid invitation token" }
        val hostId = port.parseInvitationHost(ticket)
        require(hostId.isNotEmpty()) { "Invalid invitation host" }
        return PairingState.Resolved(
            code = displayCode,
            hostId = hostId,
            ticket = ticket,
            token = token,
            fromCode = fromCode,
        )
    }
}

private fun isInvitationChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'
