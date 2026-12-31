package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkRetry
import dev.local.ghostterm.link.transport.linkError
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Narrow I/O port for observing incoming file offers from a paired host. */
internal interface HostOfferSource {
    suspend fun watch(host: Host, all: Boolean, onOffers: (List<FileOffer>) -> Unit)
    suspend fun list(host: Host): List<FileOffer>
}

/** Narrow blocking stream/control pipe abstraction so [LinkHostOfferSource] is JVM-testable. */
internal interface WatchChannel : AutoCloseable {
    fun inputStream(): InputStream
    fun <T> withRemoteFd(block: (Int) -> T): T
    fun shutdown()
}

private class SocketWatchChannel(private val pair: SocketPair) : WatchChannel {
    override fun inputStream(): InputStream = pair.inputStream()
    override fun <T> withRemoteFd(block: (Int) -> T): T =
        checkNotNull(pair.claimRemote()).use { block(it.fd) }
    override fun shutdown() = pair.shutdown()
    override fun close() = pair.close()
}

/**
 * Live [HostOfferSource] backed by [LinkAccess.io].
 * Uses elastic I/O dispatchers (without a low fixed parallelism cap) and separates [listDispatcher]
 * from [watchDispatcher] so long-lived watch streams across >8 paired hosts never starve additional
 * hosts or deadlock [list] polls.
 */
internal class LinkHostOfferSource(
    private val access: LinkAccess,
    private val watchDispatcher: CoroutineDispatcher = access.io,
    private val workerDispatcher: CoroutineDispatcher = access.io,
    private val listDispatcher: CoroutineDispatcher = access.io,
    private val openChannel: () -> WatchChannel = { SocketWatchChannel(SocketPair()) },
) : HostOfferSource {
    override suspend fun watch(host: Host, all: Boolean, onOffers: (List<FileOffer>) -> Unit) {
        val op = if (all) LinkOp.FileWatchAll else LinkOp.FileWatch
        withContext(watchDispatcher) {
            openChannel().use { data ->
                openChannel().use { stop ->
                    coroutineScope {
                        val owner = coroutineContext.job
                        val abort = Job(owner)
                        abort.invokeOnCompletion {
                            stop.shutdown()
                            data.shutdown()
                        }
                        try {
                            ensureActive()
                            val reply = async(workerDispatcher) {
                                data.withRemoteFd { streamFd ->
                                    stop.withRemoteFd { signalFd ->
                                        try {
                                            access.call(host.ticket, op, "", streamFd, signalFd)
                                        } catch (failure: IOException) {
                                            owner.ensureActive()
                                            throw failure
                                        }
                                    }
                                }
                            }
                            readOfferFrames(data, onOffers)
                            reply.await()
                        } catch (failure: IOException) {
                            ensureActive()
                            throw failure
                        } finally {
                            abort.cancel()
                        }
                    }
                }
            }
        }
    }

    override suspend fun list(host: Host): List<FileOffer> = withContext(listDispatcher) {
        parseFileOffers(access.call(host.ticket, LinkOp.FileList, ""))
    }

    private suspend fun readOfferFrames(data: WatchChannel, onOffers: (List<FileOffer>) -> Unit) {
        DataInputStream(BufferedInputStream(data.inputStream(), WATCH_BUFFER_BYTES)).use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val len = try {
                    input.readInt()
                } catch (_: EOFException) {
                    break
                }
                if (len == 0) {
                    onOffers(emptyList())
                    continue
                }
                if (len < 0 || len > MAX_OFFER_FRAME_BYTES) {
                    throw IOException("Invalid offer frame length: $len")
                }
                val bytes = ByteArray(len)
                input.readFully(bytes)
                onOffers(parseFileOffers(bytes.decodeToString()))
            }
        }
    }

    companion object {
        internal const val MAX_OFFER_FRAME_BYTES = 512 * 1024
        private const val WATCH_BUFFER_BYTES = 8 * 1024
    }
}

internal enum class WatchMode {
    StreamAll,
    StreamSingle,
    PollSingle,
}

/**
 * Per-host incoming offer observation lifecycle owned by [OfferWatcher].
 *
 * ```
 *   Stopped(mode) --[visible]--> Streaming(attempt, StreamAll, job, retry, receivedFrame)
 *                                  |   |   |
 *     [Unsupported]----------------+   |   +--[Denied]--> Revoked (terminal)
 *         |                            +--[error/EOF]--> Backoff(StreamAll, retry, timer) --[timer]--> Streaming(StreamAll)
 *         v
 *   Streaming(attempt, StreamSingle, job, retry, receivedFrame)
 *     |   |   |
 *     |   |   +--[Denied]-----> Revoked (terminal)
 *     |   +--[error/EOF]------> Backoff(StreamSingle, retry, timer) --[timer]--> Streaming(StreamSingle)
 *     +--[Unsupported]
 *         |
 *         v
 *   Polling(attempt, job, retry) --[ok]--> Backoff(PollSingle, 30s timer) --[timer]--> Polling
 *     |              |
 *     |              +--[error]--> Backoff(PollSingle, retry, timer) --[timer]--> Polling
 *     +--[Unsupported]--> Unsupported (terminal)
 *     +--[Denied]-------> Revoked (terminal)
 *
 *   Streaming(mode) / Polling / Backoff(mode) --[setVisible(false)]--> Stopped(mode)
 *   Any --[forgetHost / removed / close()]--> Closed (terminal)
 * ```
 */
internal sealed interface HostWatchState {
    data class Stopped(val mode: WatchMode = WatchMode.StreamAll) : HostWatchState
    data class Streaming(
        val attemptId: Long,
        val mode: WatchMode,
        val job: Job,
        val retry: LinkRetry,
        val receivedFrame: Boolean = false,
    ) : HostWatchState
    data class Polling(
        val attemptId: Long,
        val job: Job,
        val retry: LinkRetry,
    ) : HostWatchState
    data class Backoff(
        val attemptId: Long,
        val mode: WatchMode,
        val retry: LinkRetry,
        val timer: AutoCloseable? = null,
    ) : HostWatchState
    data object Unsupported : HostWatchState
    data object Revoked : HostWatchState
    data object Closed : HostWatchState
}

/**
 * Foreground-gated watcher for incoming file offers across all paired hosts.
 *
 * Prefers multi-offer streaming (`file-watch-all`), downgrades to single-offer streaming
 * (`file-watch`) and then 30-second single-offer polling (`file-list`) when an older host returns
 * [LinkError.Unsupported], marks hosts terminally [HostWatchState.Unsupported] or
 * [HostWatchState.Revoked] when appropriate, and deduplicates unchanged offer lists.
 */
internal class OfferWatcher(
    private val scope: CoroutineScope,
    private val source: HostOfferSource,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: () -> Long = ::monotonicMillis,
    private val scheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
    private val onOffers: (Host, List<FileOffer>) -> Unit,
) : AutoCloseable {
    private class HostSlot(
        var host: Host,
        var state: HostWatchState = HostWatchState.Stopped(),
        var lastDelivered: List<FileOffer>? = null,
    )

    private val lock = Any()
    private val nextAttemptId = AtomicLong(0L)
    private val slots = mutableMapOf<String, HostSlot>()
    private enum class Lifecycle { Hidden, Visible, Closed }

    private var lifecycle = Lifecycle.Hidden
    private val visible get() = lifecycle == Lifecycle.Visible
    private val closed get() = lifecycle == Lifecycle.Closed

    internal fun stateOf(hostId: String): HostWatchState? = synchronized(lock) { slots[hostId]?.state }

    fun setVisible(visible: Boolean) {
        val jobsToCancel = mutableListOf<Job>()
        val timersToClose = mutableListOf<AutoCloseable>()
        val jobsToStart = mutableListOf<Job>()
        synchronized(lock) {
            if (closed || this.visible == visible) return
            lifecycle = if (visible) Lifecycle.Visible else Lifecycle.Hidden
            if (!visible) {
                for (slot in slots.values) {
                    stopSlotLocked(slot, jobsToCancel, timersToClose)
                }
            } else {
                for (slot in slots.values) {
                    val stopped = slot.state as? HostWatchState.Stopped ?: continue
                    jobsToStart += startSlotLocked(slot, stopped.mode, LinkRetry())
                }
            }
        }
        jobsToCancel.forEach { it.cancel() }
        timersToClose.forEach { it.close() }
        jobsToStart.forEach { it.start() }
    }

    fun setHosts(hosts: List<Host>) {
        val jobsToCancel = mutableListOf<Job>()
        val timersToClose = mutableListOf<AutoCloseable>()
        val jobsToStart = mutableListOf<Job>()
        synchronized(lock) {
            if (closed) return
            val incoming = hosts.associateBy { it.id }
            val removedIds = slots.keys.filterNot { it in incoming }
            for (id in removedIds) {
                val slot = slots.remove(id) ?: continue
                collectResources(slot.state, jobsToCancel, timersToClose)
                slot.state = HostWatchState.Closed
            }
            for ((id, host) in incoming) {
                val existing = slots[id]
                if (existing != null && existing.host.ticket == host.ticket) {
                    existing.host = host
                    continue
                }
                // Each ticket must deliver its first snapshot, even if the previous
                // ticket queued the same offers just before it was replaced.
                if (existing != null) collectResources(existing.state, jobsToCancel, timersToClose)
                val slot = HostSlot(host)
                slots[id] = slot
                if (visible) jobsToStart += startSlotLocked(slot, WatchMode.StreamAll, LinkRetry())
            }
        }
        jobsToCancel.forEach { it.cancel() }
        timersToClose.forEach { it.close() }
        jobsToStart.forEach { it.start() }
    }

    fun forgetHost(hostId: String) {
        val jobsToCancel = mutableListOf<Job>()
        val timersToClose = mutableListOf<AutoCloseable>()
        synchronized(lock) {
            val slot = slots.remove(hostId) ?: return
            collectResources(slot.state, jobsToCancel, timersToClose)
            slot.state = HostWatchState.Closed
        }
        jobsToCancel.forEach { it.cancel() }
        timersToClose.forEach { it.close() }
    }

    override fun close() {
        val jobsToCancel = mutableListOf<Job>()
        val timersToClose = mutableListOf<AutoCloseable>()
        synchronized(lock) {
            if (closed) return
            lifecycle = Lifecycle.Closed
            for (slot in slots.values) {
                collectResources(slot.state, jobsToCancel, timersToClose)
                slot.state = HostWatchState.Closed
            }
            slots.clear()
        }
        jobsToCancel.forEach { it.cancel() }
        timersToClose.forEach { it.close() }
    }

    private fun stopSlotLocked(
        slot: HostSlot,
        jobsToCancel: MutableList<Job>,
        timersToClose: MutableList<AutoCloseable>,
    ) {
        when (val current = slot.state) {
            is HostWatchState.Streaming -> {
                jobsToCancel += current.job
                slot.state = HostWatchState.Stopped(current.mode)
            }
            is HostWatchState.Polling -> {
                jobsToCancel += current.job
                slot.state = HostWatchState.Stopped(WatchMode.PollSingle)
            }
            is HostWatchState.Backoff -> {
                current.timer?.let(timersToClose::add)
                slot.state = HostWatchState.Stopped(current.mode)
            }
            is HostWatchState.Stopped,
            HostWatchState.Unsupported,
            HostWatchState.Revoked,
            HostWatchState.Closed,
            -> Unit
        }
    }

    private fun startSlotLocked(slot: HostSlot, mode: WatchMode, retry: LinkRetry): Job {
        val attemptId = nextAttemptId.incrementAndGet()
        val host = slot.host
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            when (mode) {
                WatchMode.StreamAll -> runStream(host, attemptId, all = true)
                WatchMode.StreamSingle -> runStream(host, attemptId, all = false)
                WatchMode.PollSingle -> runPoll(host, attemptId)
            }
        }
        slot.state = when (mode) {
            WatchMode.StreamAll,
            WatchMode.StreamSingle,
            -> HostWatchState.Streaming(attemptId, mode, job, retry, receivedFrame = false)
            WatchMode.PollSingle -> HostWatchState.Polling(attemptId, job, retry)
        }
        return job
    }

    private suspend fun runStream(host: Host, attemptId: Long, all: Boolean) {
        try {
            source.watch(host, all) { offers ->
                deliverOffers(host.id, attemptId, offers, fromStream = true)
            }
            onStreamEnded(host.id, attemptId, error = null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onStreamEnded(host.id, attemptId, error = error)
        }
    }

    private suspend fun runPoll(host: Host, attemptId: Long) {
        try {
            val offers = source.list(host)
            deliverOffers(host.id, attemptId, offers, fromStream = false)
            onPollFinished(host.id, attemptId, error = null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onPollFinished(host.id, attemptId, error = error)
        }
    }

    private fun deliverOffers(hostId: String, attemptId: Long, offers: List<FileOffer>, fromStream: Boolean) {
        val (targetHost, snapshot) = synchronized(lock) {
            if (closed) return
            val slot = slots[hostId] ?: return
            val current = slot.state
            val matches = when (current) {
                is HostWatchState.Streaming -> fromStream && current.attemptId == attemptId
                is HostWatchState.Polling -> !fromStream && current.attemptId == attemptId
                else -> false
            }
            if (!matches) return
            if (current is HostWatchState.Streaming && !current.receivedFrame) {
                current.retry.healthChanged(clock(), slow = false)
                slot.state = current.copy(receivedFrame = true)
            }
            if (slot.lastDelivered == offers) return
            val snapshot = offers.toList()
            slot.lastDelivered = snapshot
            slot.host to snapshot
        }
        onOffers(targetHost, snapshot)
    }

    private fun onStreamEnded(hostId: String, attemptId: Long, error: Exception?) {
        var nextJob: Job? = null
        var backoffSchedule: Pair<Long, Long>? = null
        synchronized(lock) {
            if (closed) return
            val slot = slots[hostId] ?: return
            val current = slot.state as? HostWatchState.Streaming ?: return
            if (current.attemptId != attemptId) return
            when (error?.linkError()) {
                LinkError.Unsupported -> {
                    val downgraded = if (current.mode == WatchMode.StreamAll) {
                        WatchMode.StreamSingle
                    } else {
                        WatchMode.PollSingle
                    }
                    if (visible) {
                        nextJob = startSlotLocked(slot, downgraded, LinkRetry())
                    } else {
                        slot.state = HostWatchState.Stopped(downgraded)
                    }
                }
                LinkError.Denied -> {
                    slot.state = HostWatchState.Revoked
                }
                else -> {
                    if (!visible) {
                        slot.state = HostWatchState.Stopped(current.mode)
                    } else {
                        val delayMs = current.retry.disconnected(clock())
                        val backoffAttempt = nextAttemptId.incrementAndGet()
                        slot.state = HostWatchState.Backoff(backoffAttempt, current.mode, current.retry)
                        backoffSchedule = backoffAttempt to delayMs
                    }
                }
            }
        }
        nextJob?.start()
        backoffSchedule?.let { (backoffAttempt, delayMs) ->
            scheduleBackoff(hostId, backoffAttempt, delayMs)
        }
    }

    private fun onPollFinished(hostId: String, attemptId: Long, error: Exception?) {
        var backoffSchedule: Pair<Long, Long>? = null
        synchronized(lock) {
            if (closed) return
            val slot = slots[hostId] ?: return
            val current = slot.state as? HostWatchState.Polling ?: return
            if (current.attemptId != attemptId) return
            when (error?.linkError()) {
                LinkError.Unsupported -> slot.state = HostWatchState.Unsupported
                LinkError.Denied -> slot.state = HostWatchState.Revoked
                else -> {
                    if (!visible) {
                        slot.state = HostWatchState.Stopped(WatchMode.PollSingle)
                    } else {
                        val (delayMs, nextRetry) = if (error == null) {
                            POLL_INTERVAL_MS to LinkRetry()
                        } else {
                            current.retry.disconnected(clock()) to current.retry
                        }
                        val backoffAttempt = nextAttemptId.incrementAndGet()
                        slot.state = HostWatchState.Backoff(backoffAttempt, WatchMode.PollSingle, nextRetry)
                        backoffSchedule = backoffAttempt to delayMs
                    }
                }
            }
        }
        backoffSchedule?.let { (backoffAttempt, delayMs) ->
            scheduleBackoff(hostId, backoffAttempt, delayMs)
        }
    }

    private fun scheduleBackoff(hostId: String, backoffAttempt: Long, delayMs: Long) {
        var handle: AutoCloseable? = null
        var completed = false
        try {
            handle = scheduler.schedule(delayMs) { onBackoffFired(hostId, backoffAttempt) }
            completed = true
        } finally {
            val orphan = synchronized(lock) {
                val slot = slots[hostId]
                val active = slot?.state as? HostWatchState.Backoff
                when {
                    !completed -> {
                        if (!closed && slot != null && active != null && active.attemptId == backoffAttempt) {
                            slot.state = HostWatchState.Stopped(active.mode)
                        }
                        null
                    }
                    !closed && slot != null && active != null && active.attemptId == backoffAttempt -> {
                        slot.state = active.copy(timer = handle)
                        null
                    }
                    else -> handle
                }
            }
            orphan?.close()
        }
    }

    private fun onBackoffFired(hostId: String, backoffAttempt: Long) {
        val jobToStart: Job?
        val timerToClose: AutoCloseable?
        synchronized(lock) {
            if (closed || !visible) return
            val slot = slots[hostId] ?: return
            val active = slot.state as? HostWatchState.Backoff ?: return
            if (active.attemptId != backoffAttempt) return
            timerToClose = active.timer
            jobToStart = startSlotLocked(slot, active.mode, active.retry)
        }
        timerToClose?.close()
        jobToStart?.start()
    }

    private fun collectResources(
        state: HostWatchState,
        jobs: MutableList<Job>,
        timers: MutableList<AutoCloseable>,
    ) {
        when (state) {
            is HostWatchState.Streaming -> jobs += state.job
            is HostWatchState.Polling -> jobs += state.job
            is HostWatchState.Backoff -> state.timer?.let(timers::add)
            is HostWatchState.Stopped,
            HostWatchState.Unsupported,
            HostWatchState.Revoked,
            HostWatchState.Closed,
            -> Unit
        }
    }

    companion object {
        internal const val POLL_INTERVAL_MS = 30_000L
    }
}
