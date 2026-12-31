package dev.local.ghostterm.link.transport

import dev.local.ghostterm.io.AppDispatchers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Only the foreground Link UI owns an unlocked identity. Each call gets its own copy. */
internal class LinkAccess(
    private val seed: ByteArray,
    val biometric: Boolean = false,
    val io: CoroutineDispatcher = AppDispatchers().io,
    val recorder: LinkRecorder = LinkRecorder(),
    private val invokeNative: (ByteArray, String, LinkOp, String, Int, Int, Long) -> String = { s, t, o, a, d, c, sc ->
        LinkNative.invoke(s, t, o, a, d, c, sc)
    },
) : AutoCloseable {
    private var closed = false
    private val networkScope = CoroutineScope(SupervisorJob() + io.limitedParallelism(1))
    private val networkPending = AtomicBoolean(false)
    private val foregroundPending = AtomicReference<Boolean?>(null)
    private val foregroundScheduled = AtomicBoolean(false)
    private val recoveryPending = AtomicBoolean(false)
    @Volatile private var adaptiveRecovery = false
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val lifetime = LinkLifetime(
        open = {
            val handle = invokeNative(seed, "", LinkOp.Open, "", -1, -1, 0L).toLong()
            // A fresh scope starts with adaptive recovery off. Push the current setting
            // directly while the open lease is still held so a concurrently coalesced
            // recovery() dispatch can neither be lost nor reach the op after the scope defaults.
            pushRecovery(handle)
            handle
        },
        release = { invokeNative(ByteArray(32), "", LinkOp.Close, "", -1, -1, it) },
        schedule = { task, delay -> handler.postDelayed(task, delay) },
        cancel = { handler.removeCallbacks(it) },
    )
    fun networkKind(kind: NetworkKind) = recorder.network(kind)
    fun addressesChanged() {
        recorder.event(LinkEvent.AddressChanged)
        networkChanged()
    }

    // Android tracks the default network. Only the transport knows if a peer is reachable.
    fun updateRoute(handle: Long?) {
        recorder.event(LinkEvent.RouteChanged)
        recorder.network(if (handle == null) NetworkKind.NoDefault else NetworkKind.Unknown)
        networkChanged()
    }
    init { require(seed.size == 32) }

    fun call(ticket: String, operation: LinkOp, argument: String, data: Int = -1, control: Int = -1): String {
        return lifetime.useConnection { owner ->
            val copy = synchronized(this) {
                check(!closed)
                seed.copyOf()
            }
            val transferring = operation.transfers
            if (transferring) recorder.transfer(true)
            try {
                invokeNative(copy, ticket, operation, argument, data, control, owner)
            } finally {
                if (transferring) recorder.transfer(false)
                copy.fill(0)
            }
        }
    }

    /**
     * Dispatches [LinkOp.Network] off the caller (Main) thread on a single-threaded serialized
     * dispatcher, coalescing rapid bursts while an active JNI call is already running.
     */
    fun networkChanged() = dispatchLocal(networkPending) {
        lifetime.ifOpen { invokeNative(ByteArray(32), "", LinkOp.Network, "", -1, -1, it) }
    }

    /**
     * Tells the transport the link surface became visible again so an outstanding probe restarts
     * from the resume baseline. Latest-wins with [suspend] and a no-op before the scope opens.
     */
    fun resume() = requestForeground(true)

    /**
     * Tells the transport the link surface moved to the background so suspended time and a
     * later explicit resume never count as a stalled path. Latest-wins with [resume] and a
     * no-op before the scope opens.
     */
    fun suspend() = requestForeground(false)

    /**
     * Coalesces foreground/background transitions into one ordered worker that always delivers
     * the latest requested state, so rapid flapping can never leave Rust holding a stale value.
     */
    private fun requestForeground(visible: Boolean) {
        if (synchronized(this) { closed }) return
        foregroundPending.set(visible)
        scheduleForeground()
    }

    private fun scheduleForeground() {
        if (!foregroundScheduled.compareAndSet(false, true)) return
        networkScope.launch {
            while (true) {
                val visible = foregroundPending.getAndSet(null) ?: break
                if (synchronized(this@LinkAccess) { closed }) break
                val op = if (visible) LinkOp.Resume else LinkOp.Suspend
                lifetime.ifOpen { invokeNative(ByteArray(32), "", op, "", -1, -1, it) }
            }
            foregroundScheduled.set(false)
            // A transition that arrived after the loop's last check must not be lost.
            if (foregroundPending.get() != null && !synchronized(this@LinkAccess) { closed }) {
                scheduleForeground()
            }
        }
    }

    /** Pushes the adaptive stall-recovery switch ("1"/"0") to the active client scope. */
    fun recovery(enabled: Boolean) {
        adaptiveRecovery = enabled
        requestRecovery()
    }

    private fun pushRecovery(handle: Long) {
        val argument = if (adaptiveRecovery) "1" else "0"
        invokeNative(ByteArray(32), "", LinkOp.Recovery, argument, -1, -1, handle)
    }

    private fun requestRecovery() {
        dispatchLocal(recoveryPending) {
            lifetime.ifOpen { pushRecovery(it) }
        }
    }

    private fun dispatchLocal(pending: AtomicBoolean, action: () -> Unit) {
        if (synchronized(this) { closed }) return
        if (!pending.compareAndSet(false, true)) return
        networkScope.launch {
            while (pending.getAndSet(false)) {
                if (synchronized(this@LinkAccess) { closed }) return@launch
                action()
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        networkPending.set(false)
        foregroundPending.set(null)
        foregroundScheduled.set(false)
        recoveryPending.set(false)
        networkScope.cancel()
        recorder.clear()
        lifetime.close()
        seed.fill(0)
    }
}
