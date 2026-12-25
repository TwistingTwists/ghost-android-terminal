package dev.local.ghostterm.link.transport

import dev.local.ghostterm.io.AppDispatchers
import java.util.concurrent.atomic.AtomicBoolean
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
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val lifetime = LinkLifetime(
        open = { invokeNative(seed, "", LinkOp.Open, "", -1, -1, 0L).toLong() },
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
    fun networkChanged() {
        if (synchronized(this) { closed }) return
        if (!networkPending.compareAndSet(false, true)) return
        networkScope.launch {
            while (networkPending.getAndSet(false)) {
                if (synchronized(this@LinkAccess) { closed }) return@launch
                lifetime.ifOpen {
                    invokeNative(ByteArray(32), "", LinkOp.Network, "", -1, -1, it)
                }
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        networkPending.set(false)
        networkScope.cancel()
        recorder.clear()
        lifetime.close()
        seed.fill(0)
    }
}
