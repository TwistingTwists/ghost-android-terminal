package dev.local.ghostterm.link

import android.os.SystemClock
import androidx.compose.runtime.*
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.terminal.TerminalServices
import dev.local.ghostterm.ui.terminal.SessionWork
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** One logical shell owns its resume buffer and retry clock across transport attempts. */
internal class LinkConnection(
    private val scope: CoroutineScope, private val access: LinkAccess, private val vault: Vault,
    private val cache: File, initial: Attach, private val work: SessionWork,
    clock: () -> Long = SystemClock::elapsedRealtime,
) : AutoCloseable {
    var attachment by mutableStateOf(initial)
        private set
    private val recorder = access.recorder
    fun bind(services: TerminalServices, images: GhostLinkImageStore?) = work.bind(session, images, services)
    private val resume = ResumeScreen()
    private val schedule = RetrySchedule(clock)
    private val foreground = MutableStateFlow(false)
    private var monitor: Job? = null
    private var shell by mutableStateOf(if (initial.create) ShellPhase.New else ShellPhase.AttachOnly)
    val pendingCreate get() = shell == ShellPhase.New
    private val closed get() = shell == ShellPhase.Closed
    var attempt by mutableIntStateOf(0)
        private set
    var recovery by mutableLongStateOf(0L)
        private set
    private var reader by mutableStateOf<ReaderMode>(
        if (initial.reading) ReaderMode.Holding(initial.cached) else ReaderMode.Following(initial.cached),
    )
    val pinned get() = reader is ReaderMode.Holding
    var session by mutableStateOf(RemoteTerminal(resume, null, cache))
        private set

    init { start() }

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
        val (host, remote) = attachment
        vault.begin(remote.id)
        val terminal = session
        // Only an offline skip can preserve create. A lost response may mean the shell already exists.
        if (access.observeRoute().value == null) terminal.offline() else {
            shell = shell.dispatch()
            terminal.start(access, host, remote, shell == ShellPhase.Dispatched)
        }
        monitor = scope.launch(start = CoroutineStart.LAZY) {
            launch { terminal.observeScroll().collect { if (it) pin() } }
            launch {
                combine(terminal.observe(), access.observeRoute(), terminal.observeSlow()) { status, route, slow ->
                    inputReady(status, route != null, slow)
                }.distinctUntilChanged().collect {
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
                        combine(foreground, access.observeRoute()) { visible, route ->
                            schedule.claim(visible, route != null)
                        }.first { it }
                        if (session === terminal) reconnect()
                    }
                    status != LinkStatus.Connecting -> schedule.stop()
                }
            }
        }
        monitor?.start()
    }

    fun retry(resumeLive: Boolean = false) {
        if (closed || shell == ShellPhase.Ended) return
        recorder.event(LinkEvent.ManualRetry)
        reconnect(resumeLive)
    }

    private fun reconnect(resumeLive: Boolean = false) {
        if (closed) return
        monitor?.cancel()
        val old = session
        if (old.observe().value == LinkStatus.Live) old.offline()
        val frame = old.frame.value.takeIf { it.rows.isNotEmpty() }
        val saved = reading()
        reader = if (resumeLive) ReaderMode.Following(saved) else reader.interrupted(saved, old.keepReading)
        work.resetInput()
        old.close()
        schedule.connecting()
        session = RemoteTerminal(resume, frame, cache)
        attempt++
        start()
    }

    override fun close() {
        if (closed) return
        schedule.stop()
        shell = ShellPhase.Closed
        monitor?.cancel()
        work.resetInput()
        session.close()
        resume.close()
        recorder.event(LinkEvent.Detached)
    }
}
