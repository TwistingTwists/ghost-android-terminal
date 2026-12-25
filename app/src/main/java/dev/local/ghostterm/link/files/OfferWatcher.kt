package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkRetry
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.linkError
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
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
    suspend fun watch(host: Host, onOffer: (FileOffer?) -> Unit)
    suspend fun list(host: Host): FileOffer?
}

/**
 * Live [HostOfferSource] using dedicated bounded watch dispatchers derived from [LinkAccess.io].
 * Keeps long-lived watch streams isolated from file transfer workers without hardcoding `Dispatchers.IO`.
 */
internal class LinkHostOfferSource(
    private val access: LinkAccess,
    private val watchDispatcher: CoroutineDispatcher = access.io.limitedParallelism(MAX_CONCURRENT_WATCHES),
    private val workerDispatcher: CoroutineDispatcher = access.io.limitedParallelism(MAX_CONCURRENT_WATCHES),
    private val openPair: () -> SocketPair = ::SocketPair,
) : HostOfferSource {
    override suspend fun watch(host: Host, onOffer: (FileOffer?) -> Unit) {
        withContext(watchDispatcher) {
            openPair().use { data ->
                openPair().use { stop ->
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
                                checkNotNull(data.claimRemote()).use { stream ->
                                    checkNotNull(stop.claimRemote()).use { signal ->
                                        try {
                                            access.call(host.ticket, LinkOp.FileWatch, "", stream.fd, signal.fd)
                                        } catch (failure: IOException) {
                                            owner.ensureActive()
                                            throw failure
                                        }
                                    }
                                }
                            }
                            readOfferFrames(data, onOffer)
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

    override suspend fun list(host: Host): FileOffer? = withContext(watchDispatcher) {
        access.call(host.ticket, LinkOp.FileList, "")
            .takeIf { it.isNotEmpty() }
            ?.let { FileOffer(it, sending = false) }
    }

    private suspend fun readOfferFrames(data: SocketPair, onOffer: (FileOffer?) -> Unit) {
        DataInputStream(BufferedInputStream(data.inputStream(), WATCH_BUFFER_BYTES)).use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val len = try {
                    input.readInt()
                } catch (_: EOFException) {
                    break
                }
                if (len == 0) {
                    onOffer(null)
                    continue
                }
                if (len < 0 || len > MAX_OFFER_FRAME_BYTES) {
                    throw IOException("Invalid offer frame length: $len")
                }
                val bytes = ByteArray(len)
                input.readFully(bytes)
                onOffer(FileOffer(bytes.decodeToString(), sending = false))
            }
        }
    }

    companion object {
        internal const val MAX_CONCURRENT_WATCHES = 8
        internal const val MAX_OFFER_FRAME_BYTES = 8192
        private const val WATCH_BUFFER_BYTES = 8 * 1024
    }
}

internal enum class WatchMode {
    Stream,
    Poll,
}

/**
 * Per-host incoming offer observation lifecycle owned by [OfferWatcher].
 *
 * ```
 *   Stopped(mode) --[visible]--> Streaming(attempt, job, retry, receivedFrame)
 *                                  |   |   |
 *     [Unsupported]----------------+   |   +--[Denied]--> Revoked (terminal)
 *         |                            +--[error/EOF]--> Backoff(Stream, retry, timer) --[timer]--> Streaming
 *         v
 *   Polling(attempt, job, retry) --[ok]--> Backoff(Poll, 30s timer) --[timer]--> Polling
 *     |              |
 *     |              +--[error]--> Backoff(Poll, retry, timer) --[timer]--> Polling
 *     +--[Unsupported]--> Unsupported (terminal)
 *     +--[Denied]-------> Revoked (terminal)
 *
 *   Streaming / Polling / Backoff --[setVisible(false)]--> Stopped(mode)
 *   Any --[forgetHost / removed / close()]--> Closed (terminal)
 * ```
 */
internal sealed interface HostWatchState {
    data class Stopped(val mode: WatchMode = WatchMode.Stream) : HostWatchState
    data class Streaming(
        val attemptId: Long,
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
 * Prefers streaming push (`file-watch`), falls back to 30-second polling (`file-list`) when an
 * older host returns [LinkError.Unsupported], marks hosts terminally [HostWatchState.Unsupported]
 * or [HostWatchState.Revoked] when appropriate, and deduplicates unchanged offers.
 */
internal class OfferWatcher(
    private val scope: CoroutineScope,
    private val source: HostOfferSource,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: () -> Long = ::monotonicMillis,
    private val scheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
    private val onOffer: (Host, FileOffer?) -> Unit,
) : AutoCloseable {
    private class HostSlot(
        var host: Host,
        var state: HostWatchState = HostWatchState.Stopped(),
        var hasDelivered: Boolean = false,
        var lastDelivered: FileOffer? = null,
    )

    private val lock = Any()
    private val nextAttemptId = AtomicLong(0L)
    private val slots = mutableMapOf<String, HostSlot>()
    private var visible = false
    private var closed = false

    internal fun stateOf(hostId: String): HostWatchState? = synchronized(lock) { slots[hostId]?.state }

    fun setVisible(visible: Boolean) {
        val jobsToCancel = mutableListOf<Job>()
        val timersToClose = mutableListOf<AutoCloseable>()
        val jobsToStart = mutableListOf<Job>()
        synchronized(lock) {
            if (closed || this.visible == visible) return
            this.visible = visible
            if (!visible) {
                for (slot in slots.values) {
                    when (val current = slot.state) {
                        is HostWatchState.Streaming -> {
                            jobsToCancel += current.job
                            slot.state = HostWatchState.Stopped(WatchMode.Stream)
                        }
                        is HostWatchState.Polling -> {
                            jobsToCancel += current.job
                            slot.state = HostWatchState.Stopped(WatchMode.Poll)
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
                if (existing == null) {
                    val slot = HostSlot(host)
                    slots[id] = slot
                    if (visible) jobsToStart += startSlotLocked(slot, WatchMode.Stream, LinkRetry())
                } else if (existing.host.ticket != host.ticket) {
                    collectResources(existing.state, jobsToCancel, timersToClose)
                    existing.host = host
                    existing.state = HostWatchState.Stopped(WatchMode.Stream)
                    if (visible) jobsToStart += startSlotLocked(existing, WatchMode.Stream, LinkRetry())
                } else if (existing.host != host) {
                    existing.host = host
                }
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
            closed = true
            visible = false
            for (slot in slots.values) {
                collectResources(slot.state, jobsToCancel, timersToClose)
                slot.state = HostWatchState.Closed
            }
            slots.clear()
        }
        jobsToCancel.forEach { it.cancel() }
        timersToClose.forEach { it.close() }
    }

    private fun startSlotLocked(slot: HostSlot, mode: WatchMode, retry: LinkRetry): Job {
        val attemptId = nextAttemptId.incrementAndGet()
        val host = slot.host
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            when (mode) {
                WatchMode.Stream -> runStream(host, attemptId)
                WatchMode.Poll -> runPoll(host, attemptId)
            }
        }
        slot.state = when (mode) {
            WatchMode.Stream -> HostWatchState.Streaming(attemptId, job, retry, receivedFrame = false)
            WatchMode.Poll -> HostWatchState.Polling(attemptId, job, retry)
        }
        return job
    }

    private suspend fun runStream(host: Host, attemptId: Long) {
        try {
            source.watch(host) { offer ->
                deliverOffer(host.id, attemptId, offer, fromStream = true)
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
            val offer = source.list(host)
            deliverOffer(host.id, attemptId, offer, fromStream = false)
            onPollFinished(host.id, attemptId, error = null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onPollFinished(host.id, attemptId, error = error)
        }
    }

    private fun deliverOffer(hostId: String, attemptId: Long, offer: FileOffer?, fromStream: Boolean) {
        val targetHost = synchronized(lock) {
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
            if (slot.hasDelivered && slot.lastDelivered == offer) return
            slot.hasDelivered = true
            slot.lastDelivered = offer
            slot.host
        }
        onOffer(targetHost, offer)
    }

    private fun onStreamEnded(hostId: String, attemptId: Long, error: Exception?) {
        var pollJob: Job? = null
        var backoffSchedule: Pair<Long, Long>? = null
        synchronized(lock) {
            if (closed) return
            val slot = slots[hostId] ?: return
            val current = slot.state as? HostWatchState.Streaming ?: return
            if (current.attemptId != attemptId) return
            when (error?.linkError()) {
                LinkError.Unsupported -> {
                    if (visible) {
                        pollJob = startSlotLocked(slot, WatchMode.Poll, LinkRetry())
                    } else {
                        slot.state = HostWatchState.Stopped(WatchMode.Poll)
                    }
                }
                LinkError.Denied -> {
                    slot.state = HostWatchState.Revoked
                }
                else -> {
                    if (!visible) {
                        slot.state = HostWatchState.Stopped(WatchMode.Stream)
                    } else {
                        val delayMs = current.retry.disconnected(clock())
                        val backoffAttempt = nextAttemptId.incrementAndGet()
                        slot.state = HostWatchState.Backoff(backoffAttempt, WatchMode.Stream, current.retry)
                        backoffSchedule = backoffAttempt to delayMs
                    }
                }
            }
        }
        pollJob?.start()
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
                        slot.state = HostWatchState.Stopped(WatchMode.Poll)
                    } else {
                        val (delayMs, nextRetry) = if (error == null) {
                            POLL_INTERVAL_MS to LinkRetry()
                        } else {
                            current.retry.disconnected(clock()) to current.retry
                        }
                        val backoffAttempt = nextAttemptId.incrementAndGet()
                        slot.state = HostWatchState.Backoff(backoffAttempt, WatchMode.Poll, nextRetry)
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
