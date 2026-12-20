package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

private class FakePairingPort : PairingPort {
    var device = "device-1234567890"
    val validTickets = mutableMapOf(
        "ticket1" to "host-1234567890ab",
        "ticket2" to "host-2234567890ab",
        "ticket3" to "host-3234567890ab",
        "ticket4" to "host-4234567890ab",
        "stale" to "host-stale-000000",
        "fresh" to "host-fresh-000000",
    )
    val claimedCodes = mutableListOf<String>()
    val pairCalls = mutableListOf<Pair<String, String>>()
    val remembered = mutableListOf<Host>()

    var onClaimCode: suspend (String) -> String = { error("Unexpected claimCode($it)") }
    var onPairHost: suspend (String, String) -> Unit = { _, _ -> }
    var onRememberHost: suspend (Host) -> Unit = { remembered += it }

    override fun deviceId(): String = device

    override fun parseInvitationHost(ticket: String): String =
        validTickets[ticket] ?: throw IOException("Invalid address")

    override fun validateCode(code: String): String {
        val normalized = code.trim().lowercase().replace(Regex("[\\s-]+"), "-")
        if (normalized in setOf("able-zonal", "baker-yodel")) return normalized
        throw IOException("Invalid pairing code")
    }

    override suspend fun claimCode(code: String): String {
        claimedCodes += code
        return onClaimCode(code)
    }

    override suspend fun pairHost(ticket: String, token: String) {
        pairCalls += ticket to token
        onPairHost(ticket, token)
    }

    override suspend fun rememberHost(host: Host) {
        onRememberHost(host)
    }
}

class PairingTest {
    private fun CoroutineScope.dispatcher(): CoroutineDispatcher =
        requireNotNull(coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)

    @Test fun ghost1InvitationAutoResolvesPairsAndRemembersHost() = runBlocking {
        val port = FakePairingPort()
        val pairStarted = CompletableDeferred<Unit>()
        val pairGate = CompletableDeferred<Unit>()
        val rememberGate = CompletableDeferred<Unit>()
        port.onPairHost = { _, _ ->
            pairStarted.complete(Unit)
            pairGate.await()
        }
        port.onRememberHost = { host ->
            rememberGate.await()
            port.remembered += host
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()
        assertEquals(port.device, pairing.deviceId)

        pairing.edit("ghost1.bad.token")
        assertNull(pairing.resolved)
        assertTrue(pairing.invalidInvitation)
        assertFalse(pairing.canLookupCode)

        pairing.edit("ghost1.ticket1.token1")
        assertFalse(pairing.invalidInvitation)
        assertFalse(pairing.canLookupCode)
        assertFalse(pairing.resolving)
        assertEquals(
            PairingState.Resolved("ghost1.ticket1.token1", "host-1234567890ab", "ticket1", "token1", fromCode = false),
            pairing.resolved,
        )

        pairing.pair("  Work Mac  ")
        assertTrue(pairing.waiting)
        assertNotNull(pairing.resolved)
        pairStarted.await()
        assertEquals(listOf("ticket1" to "token1"), port.pairCalls)

        pairGate.complete(Unit)
        yield()
        assertTrue(pairing.waiting)
        assertTrue(pairing.saving)
        rememberGate.complete(Unit)
        yield()

        assertTrue(pairing.complete)
        assertFalse(pairing.waiting)
        assertNull(pairing.resolved)
        assertEquals(listOf(Host("host-1234567890ab", "Work Mac", "ticket1")), port.remembered)
    }

    @Test fun twoWordCodeStaysInEditingUntilResolveCodeThenPairsWithDefaultLabel() = runBlocking {
        val port = FakePairingPort()
        val claimStarted = CompletableDeferred<Unit>()
        val claimGate = CompletableDeferred<String>()
        port.onClaimCode = {
            claimStarted.complete(Unit)
            claimGate.await()
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()

        pairing.edit("ABLE zonal")
        assertNull(pairing.resolved)
        assertFalse(pairing.resolving)
        assertFalse(pairing.invalidInvitation)
        assertTrue(pairing.canLookupCode)

        pairing.resolveCode()
        assertTrue(pairing.resolving)
        assertFalse(pairing.canLookupCode)
        assertEquals("able-zonal", pairing.code)
        claimStarted.await()
        assertEquals(listOf("able-zonal"), port.claimedCodes)

        claimGate.complete("ghost1.ticket2.token2")
        yield()

        assertFalse(pairing.resolving)
        assertEquals(
            PairingState.Resolved("able-zonal", "host-2234567890ab", "ticket2", "token2", fromCode = true),
            pairing.resolved,
        )

        pairing.pair("   ")
        yield()
        assertTrue(pairing.complete)
        assertEquals(listOf("ticket2" to "token2"), port.pairCalls)
        assertEquals(listOf(Host("host-2234567890ab", "host-2234567", "ticket2")), port.remembered)
    }

    @Test fun failedClaimAndConsumedCodeFailureDoNotAllowBlindPairRetry() = runBlocking {
        val port = FakePairingPort()
        var failClaim = true
        port.onClaimCode = {
            if (failClaim) throw IOException("No active pairing code found")
            "ghost1.ticket3.token3"
        }
        var failPair = true
        port.onPairHost = { _, _ ->
            if (failPair) throw IOException("Timed out waiting for approval")
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()

        pairing.edit("able-zonal")
        pairing.resolveCode()
        yield()
        assertFalse(pairing.resolving)
        assertNull(pairing.resolved)
        assertEquals("No active pairing code found", pairing.error)
        assertTrue(pairing.canLookupCode)

        failClaim = false
        pairing.resolveCode()
        yield()
        assertNotNull(pairing.resolved)
        assertEquals("", pairing.error)

        pairing.pair("Linux")
        yield()
        assertFalse(pairing.waiting)
        assertEquals("Timed out waiting for approval", pairing.error)
        assertNull(pairing.resolved)
        pairing.pair("Ignored retry")
        assertEquals(1, port.pairCalls.size)

        // Direct ghost1. invitations retain resolved state on failure so the user can retry approval.
        pairing.edit("ghost1.ticket4.token4")
        pairing.pair("Retry Mac")
        yield()
        assertEquals("Timed out waiting for approval", pairing.error)
        assertNotNull(pairing.resolved)

        failPair = false
        pairing.pair("Retry Mac")
        yield()
        assertTrue(pairing.complete)
        assertEquals(3, port.pairCalls.size)
        assertEquals(listOf(Host("host-4234567890ab", "Retry Mac", "ticket4")), port.remembered)

        val consumed = PairingState.Resolved("able-zonal", "host-3", "ticket3", "token3", fromCode = true)
        assertThrows(IllegalArgumentException::class.java) {
            PairingState.Failed("able-zonal", "err", consumed)
        }
        Unit
    }

    @Test fun cancellingResolveAbortsActiveClaimAllowsImmediateRetryAndIgnoresStaleReply() = runBlocking {
        val port = FakePairingPort()
        var attempt = 0
        var firstJobCancelled = false
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<String>()
        port.onClaimCode = {
            attempt++
            if (attempt == 1) {
                val abort = Job(currentCoroutineContext().job)
                abort.invokeOnCompletion { cause ->
                    if (cause is CancellationException) firstJobCancelled = true
                }
                firstStarted.complete(Unit)
                try {
                    firstGate.await()
                } catch (cancelled: CancellationException) {
                    // Simulate a native reply arriving on the cancellation boundary: stale result must be ignored.
                    withContext(NonCancellable) {
                        yield()
                    }
                    throw cancelled
                } finally {
                    abort.complete()
                }
                "ghost1.stale.tok"
            } else {
                secondStarted.complete(Unit)
                secondGate.await()
            }
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()

        pairing.edit("able-zonal")
        pairing.resolveCode()
        firstStarted.await()
        assertTrue(pairing.resolving)

        pairing.cancelResolve()
        assertTrue(firstJobCancelled)
        assertFalse(pairing.resolving)
        assertNull(pairing.resolved)
        assertTrue(pairing.canLookupCode)

        // Immediate re-trigger on the same turn must not be rejected while attempt 1 unwinds.
        pairing.resolveCode()
        assertTrue(pairing.resolving)
        secondStarted.await()
        secondGate.complete("ghost1.fresh.tok")
        yield()

        assertFalse(pairing.resolving)
        assertEquals("host-fresh-000000", pairing.resolved?.hostId)

        // Editing during an active resolve cancels it and switches back to Editing.
        val thirdStarted = CompletableDeferred<Unit>()
        val thirdGate = CompletableDeferred<String>()
        var thirdCancelled = false
        port.onClaimCode = {
            val abort = Job(currentCoroutineContext().job)
            abort.invokeOnCompletion { cause ->
                if (cause is CancellationException) thirdCancelled = true
            }
            thirdStarted.complete(Unit)
            try {
                thirdGate.await()
            } finally {
                abort.complete()
            }
        }
        pairing.edit("baker-yodel")
        pairing.resolveCode()
        thirdStarted.await()
        pairing.edit("able-zonal")
        assertTrue(thirdCancelled)
        assertFalse(pairing.resolving)
        assertEquals("able-zonal", pairing.code)
        assertNull(pairing.resolved)
        assertTrue(pairing.canLookupCode)
    }

    @Test fun staleUncheckedCompletionAfterCancelCannotOverwriteNextAttempt() = runBlocking {
        val port = FakePairingPort()
        var attempt = 0
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<String>()
        val secondStarted = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<String>()
        port.onClaimCode = {
            attempt++
            if (attempt == 1) {
                firstStarted.complete(Unit)
                withContext(NonCancellable) { firstGate.await() }
            } else {
                secondStarted.complete(Unit)
                secondGate.await()
            }
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()

        pairing.edit("able-zonal")
        pairing.resolveCode()
        firstStarted.await()

        pairing.cancelResolve()
        pairing.resolveCode()
        secondStarted.await()

        firstGate.complete("ghost1.stale.tok")
        yield()
        assertTrue(pairing.resolving)
        assertNull(pairing.resolved)

        secondGate.complete("ghost1.fresh.tok")
        yield()
        assertFalse(pairing.resolving)
        assertEquals("host-fresh-000000", pairing.resolved?.hostId)
    }

    @Test fun cancellingApprovalSuppressesLateSuccessEvenAfterNewPairingCompletes() = runBlocking {
        val port = FakePairingPort()
        val waiting = CompletableDeferred<Unit>()
        val lateApproval = CompletableDeferred<Unit>()
        port.onPairHost = { ticket, _ ->
            if (ticket == "stale") {
                waiting.complete(Unit)
                withContext(NonCancellable) { lateApproval.await() }
            }
        }
        val old = Pairing(this, port, dispatcher())
        old.edit("ghost1.stale.token")
        old.pair("Old")
        old.pair("Duplicate")
        waiting.await()
        old.close()
        old.close()
        val next = Pairing(this, port, dispatcher())
        next.edit("ghost1.fresh.token")
        next.pair("New")
        yield()
        lateApproval.complete(Unit)
        yield()
        assertFalse(old.complete)
        assertTrue(next.complete)
        assertEquals(listOf("stale", "fresh"), port.pairCalls.map { it.first })
        assertEquals(listOf("New"), port.remembered.map { it.label })
    }

    @Test fun closeIsTerminalAndCancelsInFlightWork() = runBlocking {
        val port = FakePairingPort()
        val claimStarted = CompletableDeferred<Unit>()
        val claimGate = CompletableDeferred<String>()
        var claimCancelled = false
        port.onClaimCode = {
            val abort = Job(currentCoroutineContext().job)
            abort.invokeOnCompletion { cause ->
                if (cause is CancellationException) claimCancelled = true
            }
            claimStarted.complete(Unit)
            try {
                claimGate.await()
            } finally {
                abort.complete()
            }
        }
        val pairing = Pairing(this, port, dispatcher())
        yield()

        pairing.edit("able-zonal")
        pairing.resolveCode()
        claimStarted.await()

        pairing.close()
        assertTrue(claimCancelled)
        assertEquals("", pairing.code)
        assertNull(pairing.resolved)
        assertFalse(pairing.resolving)
        assertFalse(pairing.waiting)
        assertFalse(pairing.canLookupCode)

        val callsBefore = port.claimedCodes.size + port.pairCalls.size
        pairing.edit("ghost1.ticket1.token1")
        pairing.edit("able-zonal")
        pairing.resolveCode()
        pairing.pair("Mac")
        yield()
        assertEquals("", pairing.code)
        assertNull(pairing.resolved)
        assertEquals(callsBefore, port.claimedCodes.size + port.pairCalls.size)

        // Closing while Requesting cancels pairHost and prevents rememberHost/Complete.
        val scope = CoroutineScope(SupervisorJob() + dispatcher())
        val pairPort = FakePairingPort()
        val pairStarted = CompletableDeferred<Unit>()
        val pairGate = CompletableDeferred<Unit>()
        var pairCancelled = false
        pairPort.onPairHost = { _, _ ->
            val abort = Job(currentCoroutineContext().job)
            abort.invokeOnCompletion { cause ->
                if (cause is CancellationException) pairCancelled = true
            }
            pairStarted.complete(Unit)
            try {
                pairGate.await()
            } finally {
                abort.complete()
            }
        }
        val second = Pairing(scope, pairPort, dispatcher())
        yield()
        second.edit("ghost1.ticket1.token1")
        second.pair("Mac")
        pairStarted.await()

        second.close()
        yield()
        assertTrue(pairCancelled)
        assertFalse(second.complete)
        assertFalse(second.waiting)
        assertNull(second.resolved)
        assertTrue(pairPort.remembered.isEmpty())
        scope.cancel()
    }
}
