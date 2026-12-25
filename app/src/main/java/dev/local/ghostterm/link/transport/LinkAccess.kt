package dev.local.ghostterm.link.transport

import dev.local.ghostterm.io.AppDispatchers
import kotlinx.coroutines.CoroutineDispatcher

/** Only the foreground Link UI owns an unlocked identity. Each call gets its own copy. */
internal class LinkAccess(
    private val seed: ByteArray,
    val biometric: Boolean = false,
    val io: CoroutineDispatcher = AppDispatchers().io,
    val recorder: LinkRecorder = LinkRecorder(),
) : AutoCloseable {
    private var closed = false
    private val handler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val lifetime = LinkLifetime(
        open = { LinkNative.invoke(seed, "", LinkOp.Open, "", -1, -1).toLong() },
        release = { LinkNative.invoke(ByteArray(32), "", LinkOp.Close, "", -1, -1, it) },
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
                LinkNative.invoke(copy, ticket, operation, argument, data, control, owner)
            } finally {
                if (transferring) recorder.transfer(false)
                copy.fill(0)
            }
        }
    }

    fun networkChanged() = lifetime.ifOpen {
        LinkNative.invoke(ByteArray(32), "", LinkOp.Network, "", -1, -1, it)
    }

    @Synchronized override fun close() {
        closed = true
        recorder.clear()
        lifetime.close()
        seed.fill(0)
    }
}
