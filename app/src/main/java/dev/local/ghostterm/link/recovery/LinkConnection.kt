package dev.local.ghostterm.link

import android.os.SystemClock
import androidx.compose.runtime.*
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.ui.terminal.TerminalServices
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Committed history gap warning owned by one logical [LinkConnection].
 *
 * A commit carrying both protocol gap bits (`0x03`) emits a single notice with both flags set.
 */
internal data class LinkGapNotice(
    val cursorLost: Boolean,
    val truncated: Boolean,
) {
    init {
        require(cursorLost || truncated) { "LinkGapNotice requires at least one gap bit" }
    }
}

/**
 * One logical shell owns its resume buffer, retry clock, and committed gap receipts across
 * transport attempts.
 *
 * Gap acceptance lock & episode state machine:
 * ```
 *   Open(activeTerminal = T, lastCommitted)
 *     --[acceptCommittedSync(other != T, _)]--> ignored (stale terminal)
 *     --[acceptCommittedSync(T, cursorLost)]--> emit 1 LinkGapNotice(true, bit1); lastCommitted = sync
 *     --[acceptCommittedSync(T, truncOnly)]---> emit iff lastCommitted is null or !last.truncated
 *                                               or (last.gen, last.offset) != (sync.gen, sync.offset);
 *                                               lastCommitted = sync
 *     --[acceptCommittedSync(T, clean)]-------> emit nothing; lastCommitted = sync (resets suppression)
 *     --[reconnect()]-------------------------> swap activeTerminal = T' under syncLock;
 *                                               close T outside syncLock; preserve lastCommitted & gapQueue
 *     --[close()]-----------------------------> Closed (isClosed = true, activeTerminal = null,
 *                                               lastCommitted = null) under syncLock;
 *                                               close gapQueue & active terminal outside syncLock
 * ```
 *
 * [lastCommitted] is independent of [gapQueue] dismissal so dismissing a warning never causes
 * an identical truncation refresh at the same `(generation, offset)` to re-emit.
 */
internal class LinkConnection(
    private val scope: CoroutineScope,
    private val access: LinkAccess,
    private val vault: Vault,
    private val cache: File,
    initial: Attach,
    private val work: SessionWork,
    clock: () -> Long = SystemClock::elapsedRealtime,
    gapClock: () -> Long = ::monotonicMillis,
    gapScheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
    private val startTerminal: (RemoteTerminal, LinkAccess, Host, Remote, Boolean) -> Unit =
        { terminal, acc, host, remote, create -> terminal.start(acc, host, remote, create) },
) : AutoCloseable {
    var attachment by mutableStateOf(initial)
        private set
    private val recorder = access.recorder
    fun bind(services: TerminalServices, images: GhostLinkImageStore?) = work.bind(session, images, services)
    private val resume = ResumeScreen()
    private val schedule = RetrySchedule(clock)
    private val foreground = MutableStateFlow(false)
    private val syncLock = Any()
    private var activeTerminal: RemoteTerminal? = null
    private var isClosed = false
    private var lastCommitted: CommittedSync? = null
    private val gapQueue = NoticeQueue<LinkGapNotice>(
        clock = gapClock,
        parentScope = scope,
        scheduler = gapScheduler,
    )
    private var monitor: Job? = null
    private var shell by mutableStateOf(if (initial.create) ShellPhase.New else ShellPhase.AttachOnly)
    private val closed get() = shell == ShellPhase.Closed
    var attempt by mutableIntStateOf(0)
        private set
    var recovery by mutableLongStateOf(0L)
        private set
    private var reader by mutableStateOf<ReaderMode>(
        if (initial.reading) ReaderMode.Holding(initial.cached) else ReaderMode.Following(initial.cached),
    )
    val pinned get() = reader is ReaderMode.Holding
    var session by mutableStateOf(RemoteTerminal(resume, null, cache, ::acceptCommittedSync))
        private set

    init {
        synchronized(syncLock) {
            activeTerminal = session
        }
        start()
    }

    fun observeGap(): StateFlow<NoticeReceipt<LinkGapNotice>?> = gapQueue.observe()
    fun presentGap(id: NoticeId, token: PresentationToken): Boolean = gapQueue.present(id, token)
    fun hideGap(token: PresentationToken) = gapQueue.hide(token)
    fun dismissGap(id: NoticeId) = gapQueue.dismiss(id)

    /**
     * Thread-safe entry point invoked by [RemoteTerminal] after a snapshot commits.
     * Never reads or writes Compose snapshot state so IO reader threads stay isolated from UI state.
     */
    fun acceptCommittedSync(terminal: RemoteTerminal, sync: CommittedSync) {
        synchronized(syncLock) {
            if (isClosed || activeTerminal !== terminal) return
            val emit = shouldEmitGapLocked(sync)
            lastCommitted = sync
            if (emit) {
                gapQueue.post(
                    LinkGapNotice(
                        cursorLost = sync.cursorLost,
                        truncated = sync.historyTruncated,
                    ),
                    GAP_NOTICE_DURATION_MS,
                )
            }
        }
    }

    private fun shouldEmitGapLocked(sync: CommittedSync): Boolean {
        if (sync.cursorLost) return true
        if (!sync.historyTruncated) return false
        val previous = lastCommitted ?: return true
        return !previous.historyTruncated ||
            previous.generation != sync.generation ||
            previous.offset != sync.offset
    }

    fun matches(next: Attach) = attachment.remote.id == next.remote.id && attachment.host.id == next.host.id
    fun update(next: Attach) {
        require(matches(next))
        attachment = next
    }

    fun reading(): SavedPage? {
        val previous = reader.copy
        if (pinned && previous != null) return previous
        val (host, remote) = attachment
        return session.history.observe().value?.let {
            SavedPage(remote.id, "${remote.label} · ${host.label}", System.currentTimeMillis(), it)
        } ?: previous.takeUnless { session.observe().value == LinkStatus.Live }
    }

    fun pin() { reader = ReaderMode.Holding(reader.copy) }

    fun returnLive() {
        reader = ReaderMode.Following()
        session.scroll(0)
        session.history.dismiss()
    }

    fun visible(value: Boolean) {
        if (closed) return
        foreground.value = value
        recorder.event(if (value) LinkEvent.Foreground else LinkEvent.Background)
    }

    private fun start() {
        val terminal = synchronized(syncLock) {
            if (isClosed) return
            activeTerminal ?: return
        }
        val (host, remote) = attachment
        vault.begin(remote.id)
        // A lost acknowledgement can mean the host already created the shell.
        shell = shell.dispatch()
        startTerminal(terminal, access, host, remote, shell == ShellPhase.Dispatched)
        monitor = scope.launch(start = CoroutineStart.LAZY) {
            launch { terminal.observeScroll().collect { if (it) pin() } }
            launch {
                terminal.observe().map { it == LinkStatus.Live }.distinctUntilChanged().collect {
                    recorder.event(if (it) LinkEvent.InputResumed else LinkEvent.InputPaused)
                }
            }
            terminal.observe().collectLatest { status ->
                shell = shell.observe(status)
                when {
                    status == LinkStatus.Live -> {
                        reader = reader.live()
                        terminal.observeSlow().collect { slow ->
                            schedule.live(slow)
                            recovery = schedule.recoveryMs
                        }
                    }
                    status.retry -> {
                        recorder.retry(schedule.failed(status))
                        while (true) {
                            val remaining = schedule.remaining()
                            if (remaining == 0L) break
                            delay(remaining)
                        }
                        foreground.first { schedule.claim(it) }
                        if (synchronized(syncLock) { !isClosed && activeTerminal === terminal }) {
                            reconnect()
                        }
                    }
                }
            }
        }
        monitor?.start()
    }

    fun retry(resumeLive: Boolean = false) {
        if (synchronized(syncLock) { isClosed } || shell == ShellPhase.Ended || session.observe().value == LinkStatus.Connecting) return
        recorder.event(LinkEvent.ManualRetry)
        reconnect(resumeLive)
    }

    private fun reconnect(resumeLive: Boolean = false) {
        val (old, replacement) = synchronized(syncLock) {
            if (isClosed) return
            val previous = activeTerminal
            val frame = previous?.frame?.value?.takeIf { it.rows.isNotEmpty() }
            val next = RemoteTerminal(resume, frame, cache, ::acceptCommittedSync)
            activeTerminal = next
            previous to next
        }
        monitor?.cancel()
        if (old != null) {
            val saved = reading()
            if (old.observe().value == LinkStatus.Live) old.offline()
            reader = if (resumeLive) ReaderMode.Following(saved) else reader.interrupted(saved, old.keepReading)
        }
        work.resetInput()
        old?.close()
        if (synchronized(syncLock) { isClosed }) {
            replacement.close()
            return
        }
        schedule.connecting()
        session = replacement
        attempt++
        start()
    }

    override fun close() {
        val old = synchronized(syncLock) {
            if (isClosed) return
            isClosed = true
            val current = activeTerminal
            activeTerminal = null
            lastCommitted = null
            current
        }
        gapQueue.close()
        schedule.stop()
        shell = ShellPhase.Closed
        monitor?.cancel()
        work.resetInput()
        old?.close()
        resume.close()
        recorder.event(LinkEvent.Detached)
    }

    companion object {
        const val GAP_NOTICE_DURATION_MS = 6_000L
    }
}
