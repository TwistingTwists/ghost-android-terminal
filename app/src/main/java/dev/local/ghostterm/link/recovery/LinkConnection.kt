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
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.FeedbackNotice
import dev.local.ghostterm.core.FeedbackTone
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.CommittedSync
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkEvent
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.ui.terminal.TerminalServices
import java.io.File
import java.lang.ref.WeakReference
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
 * Gap acceptance, retry validation, and episode state machine:
 * ```
 *   Open(activeTerminal = T, shell, lastCommitted)
 *     --[acceptCommittedSync(other != T, _)]--> ignored (stale terminal)
 *     --[acceptCommittedSync(T, cursorLost)]--> emit 1 LinkGapNotice(true, bit1); lastCommitted = sync
 *     --[acceptCommittedSync(T, truncOnly)]---> emit iff lastCommitted is null or !last.truncated
 *                                               or (last.gen, last.offset) != (sync.gen, sync.offset);
 *                                               lastCommitted = sync
 *     --[acceptCommittedSync(T, clean)]-------> emit nothing; lastCommitted = sync (resets suppression)
 *     --[retry(other != T) / Connecting /
 *        Ended / Closed]----------------------> returns false (active terminal untouched)
 *     --[retry(T) / auto-retry(T)]------------> swap activeTerminal = T' atomically under syncLock;
 *                                               close T outside syncLock; preserve lastCommitted & gapQueue
 *     --[close()]-----------------------------> Closed (shell = Closed, activeTerminal = null,
 *                                               lastCommitted = null) under syncLock;
 *                                               close gapQueue, feedback & active terminal outside syncLock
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
    wallClock: () -> Long = System::currentTimeMillis,
    private val createTerminal: (ResumeScreen, Frame?, File, (RemoteTerminal, CommittedSync) -> Unit) -> RemoteTerminal =
        { res, prev, dir, onSync -> RemoteTerminal(res, prev, dir, onSync) },
) : AutoCloseable {
    var attachment by mutableStateOf(initial)
        private set
    private val recorder = access.recorder
    fun bind(services: TerminalServices, images: GhostLinkImageStore?) =
        work.bind(session, images, services, feedbackQueue)
    private val resume = ResumeScreen()
    private val schedule = RetrySchedule(clock)
    private val foreground = MutableStateFlow(false)
    private val syncLock = Any()
    private var activeTerminal: RemoteTerminal? = null
    private var lastCommitted: CommittedSync? = null
    private val readingStamp = ReadingStamp(wallClock)
    private val gapQueue = NoticeQueue<LinkGapNotice>(
        clock = gapClock,
        parentScope = scope,
        scheduler = gapScheduler,
    )
    private val feedbackQueue = Feedback(
        clock = gapClock,
        parentScope = scope,
        scheduler = gapScheduler,
    )
    private var monitor: Job? = null
    private var shell: ShellPhase = if (initial.create) ShellPhase.New else ShellPhase.AttachOnly
    private val closed get() = synchronized(syncLock) { shell == ShellPhase.Closed }
    var attempt by mutableIntStateOf(0)
        private set
    var recovery by mutableLongStateOf(0L)
        private set
    private var reader by mutableStateOf<ReaderMode>(
        if (initial.reading) ReaderMode.Holding(initial.cached) else ReaderMode.Following(initial.cached),
    )
    val pinned get() = reader is ReaderMode.Holding
    var session by mutableStateOf(createTerminal(resume, null, cache, ::acceptCommittedSync))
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

    fun observeFeedback(): StateFlow<NoticeReceipt<FeedbackNotice>?> = feedbackQueue.observe()
    fun reportFeedback(message: String, tone: FeedbackTone = FeedbackTone.Error): NoticeId? =
        feedbackQueue.report(message, tone)

    /**
     * Thread-safe entry point invoked by [RemoteTerminal] after a snapshot commits.
     * Never reads or writes Compose snapshot state so IO reader threads stay isolated from UI state.
     */
    fun acceptCommittedSync(terminal: RemoteTerminal, sync: CommittedSync) {
        synchronized(syncLock) {
            if (shell == ShellPhase.Closed || activeTerminal !== terminal) return
            val emit = shouldEmitLinkGap(lastCommitted, sync)
            lastCommitted = sync
            if (emit) {
                gapQueue.post(
                    LinkGapNotice(
                        cursorLost = sync.cursorLost,
                        truncated = sync.historyTruncated,
                    ),
                    LINK_GAP_NOTICE_DURATION_MS,
                )
            }
        }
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
            SavedPage(remote.id, "${remote.label} · ${host.label}", readingStamp.at(it), it)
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
        val wasVisible = foreground.value
        foreground.value = value
        if (value && !wasVisible) access.resume()
        if (!value && wasVisible) access.suspend()
        recorder.event(if (value) LinkEvent.Foreground else LinkEvent.Background)
    }

    private fun start() {
        val (terminal, create) = synchronized(syncLock) {
            if (shell == ShellPhase.Ended || shell == ShellPhase.Closed) return
            val current = activeTerminal ?: return
            // A lost acknowledgement can mean the host already created the shell.
            shell = shell.dispatch()
            current to (shell == ShellPhase.Dispatched)
        }
        val (host, remote) = attachment
        vault.begin(remote.id)
        startTerminal(terminal, access, host, remote, create)
        monitor = scope.launch(start = CoroutineStart.LAZY) {
            launch { terminal.observeScroll().collect { if (it) pin() } }
            launch {
                terminal.observe().map { it == LinkStatus.Live }.distinctUntilChanged().collect {
                    recorder.event(if (it) LinkEvent.InputResumed else LinkEvent.InputPaused)
                }
            }
            terminal.observe().collectLatest { status ->
                val stillActive = synchronized(syncLock) {
                    if (shell == ShellPhase.Closed || activeTerminal !== terminal) return@synchronized false
                    shell = shell.observe(status)
                    true
                }
                if (!stillActive) return@collectLatest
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
                        val swapped = synchronized(syncLock) {
                            if (activeTerminal !== terminal ||
                                shell == ShellPhase.Ended || shell == ShellPhase.Closed
                            ) {
                                null
                            } else {
                                swapTerminalLocked()
                            }
                        } ?: return@collectLatest
                        finishReconnect(swapped.first, swapped.second, resumeLive = false)
                    }
                }
            }
        }
        monitor?.start()
    }

    fun retry(resumeLive: Boolean = false): Boolean {
        val current = synchronized(syncLock) { activeTerminal } ?: return false
        return retry(expected = current, resumeLive = resumeLive)
    }

    /**
     * Validates a manual retry atomically against the captured [expected] terminal so a stale
     * action invoked after automatic recovery cannot tear down a replacement, ended, closed,
     * or actively connecting session.
     */
    fun retry(expected: RemoteTerminal, resumeLive: Boolean = false): Boolean {
        val swapped = synchronized(syncLock) {
            val expectedStatus = expected.observe().value
            if (activeTerminal !== expected ||
                shell == ShellPhase.Ended ||
                shell == ShellPhase.Closed ||
                expectedStatus == LinkStatus.Connecting ||
                expectedStatus == LinkStatus.Ended ||
                expectedStatus == LinkStatus.Unavailable
            ) {
                return false
            }
            swapTerminalLocked() ?: return false
        }
        recorder.event(LinkEvent.ManualRetry)
        finishReconnect(swapped.first, swapped.second, resumeLive)
        return true
    }

    private fun swapTerminalLocked(): Pair<RemoteTerminal?, RemoteTerminal>? {
        if (shell == ShellPhase.Closed) return null
        val previous = activeTerminal
        val frame = previous?.frame?.value?.takeIf { it.rows.isNotEmpty() }
        val next = createTerminal(resume, frame, cache, ::acceptCommittedSync)
        activeTerminal = next
        return previous to next
    }

    private fun finishReconnect(old: RemoteTerminal?, replacement: RemoteTerminal, resumeLive: Boolean) {
        monitor?.cancel()
        if (old != null) {
            val saved = reading()
            if (old.observe().value == LinkStatus.Live) old.offline()
            reader = if (resumeLive) ReaderMode.Following(saved) else reader.interrupted(saved, old.keepReading)
        }
        work.resetInput()
        old?.close()
        if (closed) {
            replacement.close()
            return
        }
        schedule.connecting()
        attempt++
        session = replacement
        start()
    }

    override fun close() {
        val old = synchronized(syncLock) {
            if (shell == ShellPhase.Closed) return
            shell = ShellPhase.Closed
            val current = activeTerminal
            activeTerminal = null
            lastCommitted = null
            current
        }
        readingStamp.clear()
        gapQueue.close()
        feedbackQueue.close()
        schedule.stop()
        monitor?.cancel()
        work.resetInput()
        old?.close()
        resume.close()
        recorder.event(LinkEvent.Detached)
    }
}

private const val LINK_GAP_NOTICE_DURATION_MS = 6_000L

/** Stamps one wall-clock capture time per frozen [ReadingPage] identity without retaining it. */
private class ReadingStamp(private val now: () -> Long) {
    private var page: WeakReference<ReadingPage>? = null
    private var time: Long = 0L

    @Synchronized fun at(target: ReadingPage): Long {
        if (page?.get() === target) return time
        return now().also {
            page = WeakReference(target)
            time = it
        }
    }

    @Synchronized fun clear() {
        page = null
        time = 0L
    }
}

private fun shouldEmitLinkGap(previous: CommittedSync?, sync: CommittedSync): Boolean {
    if (sync.cursorLost) return true
    if (!sync.historyTruncated) return false
    if (previous == null) return true
    return !previous.historyTruncated ||
        previous.generation != sync.generation ||
        previous.offset != sync.offset
}

internal inline fun LinkConnection.perform(
    fallback: String = "Terminal action failed.",
    tone: FeedbackTone = FeedbackTone.Error,
    action: () -> Unit,
) {
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        reportFeedback(error.message ?: fallback, tone)
    }
}
