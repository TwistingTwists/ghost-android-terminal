package dev.local.ghostterm.link

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.CommittedSync
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkProgress
import dev.local.ghostterm.link.transport.LinkRetry
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.link.transport.SyncHeader
import dev.local.ghostterm.link.transport.linkError
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.link.linkedConnectionChip
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.sessionHeaderSubtitle
import dev.local.ghostterm.ui.workspace.WorkspaceNavigation
import dev.local.ghostterm.ui.workspace.WorkspaceTab
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class LinkStatusTest {
    @Test fun onlyAnUnsentCreateCanCreate() {
        val sent = ShellPhase.New.dispatch()
        assertEquals(ShellPhase.Dispatched, sent)
        assertEquals(ShellPhase.AttachOnly, sent.observe(LinkStatus.Interrupted).dispatch())
        assertEquals(ShellPhase.AttachOnly, sent.dispatch())
        assertEquals(ShellPhase.Attached, sent.observe(LinkStatus.Live))
        assertThrows(IllegalStateException::class.java) { sent.observe(LinkStatus.Ended).dispatch() }
        assertThrows(IllegalStateException::class.java) { ShellPhase.Closed.dispatch() }
    }

    @Test fun aReconnectCannotUnpinScrollback() {
        val following = ReaderMode.Following()
        assertEquals(following, following.interrupted(null, false).live())
        val held = following.interrupted(null, true)
        assertTrue(held is ReaderMode.Holding)
        assertEquals(held, held.interrupted(null, false).live())

        val copy = dev.local.ghostterm.reader.SavedPage("id", "Shell", 1L, dev.local.ghostterm.core.ReadingPage(listOf("hi"), 0))
        val recovering = resolveLinkedView(LinkStatus.Interrupted, false, 1, false, false, true, false, copy)
        assertTrue(recovering is LinkedView.Live)
        assertEquals(copy, (recovering as LinkedView.Live).recoveryCopy)
        val disconnectedWhileReading = resolveLinkedView(LinkStatus.Interrupted, false, 1, true, false, true, false, copy)
        assertTrue(disconnectedWhileReading is LinkedView.Reading)
        assertFalse((disconnectedWhileReading as LinkedView.Reading).live)
        val reconnectedUnread = resolveLinkedView(LinkStatus.Live, true, 1, true, false, true, false, copy)
        assertTrue(reconnectedUnread is LinkedView.Reading)
        assertTrue((reconnectedUnread as LinkedView.Reading).newOutput)
        val ended = resolveLinkedView(LinkStatus.Ended, false, 1, false, false, false, false, null)
        assertTrue(ended is LinkedView.Disconnected)
        assertFalse((ended as LinkedView.Disconnected).canRetry)
    }

    @Test fun parserRequiresSnapshotBeforeLiveOutput() {
        var nextEngine = 10L
        val destroyed = mutableListOf<Long>()
        val backend = object : dev.local.ghostterm.vt.VtBackend {
            override fun create(fd: Int, columns: Int, rows: Int): Long = ++nextEngine
            override fun destroy(handle: Long) { destroyed.add(handle) }
            override fun attach(handle: Long, fd: Int) {}
            override fun consume(handle: Long): Int = 0
            override fun feed(handle: Long, bytes: ByteArray) {}
            override fun send(handle: Long, bytes: ByteArray) {}
            override fun key(handle: Long, key: dev.local.ghostterm.core.TerminalKey, modifiers: dev.local.ghostterm.core.KeyModifiers) {}
            override fun bracketedPaste(handle: Long): Boolean = false
            override fun resize(handle: Long, grid: dev.local.ghostterm.core.Grid) {}
            override fun scroll(handle: Long, lines: Int) {}
            override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
            override fun tapInput(handle: Long, x: Float, y: Float, modifiers: dev.local.ghostterm.core.KeyModifiers): Boolean = false
            override fun selectCell(handle: Long, column: Int, row: Int, edit: dev.local.ghostterm.core.SelectionEdit): Boolean = false
            override fun selectRange(handle: Long, range: dev.local.ghostterm.core.CellRange): Boolean = false
            override fun selectionText(handle: Long): String? = null
            override fun frame(handle: Long): dev.local.ghostterm.core.Frame? = null
            override fun events(handle: Long): Int = 0
            override fun resync(handle: Long): Int = 0
            override fun counters(handle: Long): LongArray = LongArray(2)
            override fun primary(handle: Long): Boolean = true
            override fun history(handle: Long, before: Boolean): List<String> = emptyList()
            override fun redraw(handle: Long) {}
        }
        val resume = ResumeScreen()
        val progress = LinkProgress(resume) { cols, rows -> dev.local.ghostterm.vt.DetachedVt.create(cols, rows, backend) }
        assertThrows(IllegalStateException::class.java) { progress.replayed() }
        assertThrows(IllegalStateException::class.java) { progress.advance(1) }
        assertThrows(IllegalArgumentException::class.java) { progress.prepare(99, byteArrayOf()) }
        val gen = "A".repeat(43)
        fun frame(offset: Long, cols: Short = 80, rows: Short = 24, payload: ByteArray = byteArrayOf()): ByteArray =
            java.nio.ByteBuffer.allocate(SyncHeader.SIZE + payload.size)
                .put(0).putLong(offset).put(gen.toByteArray()).putShort(cols).putShort(rows).put(payload).array()
        val first = progress.prepare(11, frame(5))
        assertEquals("Connecting", progress.observeMetrics().value.sync)
        assertNull(progress.observeMetrics().value.local)
        assertThrows(IllegalStateException::class.java) { progress.advance(1) }
        assertThrows(IllegalStateException::class.java) { progress.prepare(11, frame(5)) }
        progress.abortReplay()
        assertEquals("Connecting", progress.observeMetrics().value.sync)
        assertNull(progress.observeMetrics().value.local)
        first.engine.close()
        val retry = progress.prepare(11, frame(5))
        val live = retry.engine.attach(7)
        assertFalse(retry.engine.isOpen)
        val committed = progress.replayed()
        assertEquals(CommittedSync(gen, 5L, 0), committed)
        progress.advance(3)
        assertEquals(8L, progress.observeMetrics().value.local)
        assertTrue(progress.park(live, dev.local.ghostterm.core.Grid(80, 24)))
        assertFalse(live.isOpen)
        assertThrows(IllegalStateException::class.java) { progress.advance(1) }
        assertThrows(IllegalStateException::class.java) { progress.prepare(11, frame(8)) }
        val second = LinkProgress(resume) { cols, rows -> dev.local.ghostterm.vt.DetachedVt.create(cols, rows, backend) }
        val delta = second.prepare(12, frame(10, payload = byteArrayOf(1, 2)))
        assertTrue(delta.engine.isOpen)
        assertFalse(second.observeUnread().value)
        assertEquals(CommittedSync(gen, 10L, 0), second.replayed())
        assertTrue(second.observeUnread().value)
        assertEquals(listOf(11L), destroyed)
        delta.engine.close()
        assertEquals(listOf(11L, 12L), destroyed)
    }

    @Test fun discoveryFollowsTheVisibleShellList() {
        fun screen(wide: Boolean, open: Boolean = false, tab: WorkspaceTab = WorkspaceTab.Sessions) =
            WorkspaceNavigation(false, {}, wide, open, tab, {}, {})
        assertFalse(screen(false).sessionsVisible(reading = false))
        assertTrue(screen(false, open = true).sessionsVisible(reading = true))
        assertTrue(screen(true).sessionsVisible(reading = false))
        assertFalse(screen(true).sessionsVisible(reading = true))
        assertFalse(screen(true, tab = WorkspaceTab.Config).sessionsVisible(reading = false))
    }

    @Test fun onlyAValidDiscoveryReplyCanConfirmMissingShells() {
        assertEquals(emptyList<String>(), runningIds(""))
        assertEquals(listOf("a", "b-c_2"), runningIds("a\nb-c_2"))
        for (bad in listOf("\n", "bad id", "a\n\nb", "a".repeat(65), (1..25).joinToString("\n"))) {
            assertThrows(IllegalArgumentException::class.java) { runningIds(bad) }
        }
    }

    @Test fun permanentFailuresStopRetrying() {
        val permanent = mapOf(
            1 to LinkStatus.Denied, 2 to LinkStatus.Busy, 3 to LinkStatus.Unavailable,
            4 to LinkStatus.Ended, 5 to LinkStatus.Limit, 6 to LinkStatus.Invalid,
        )
        for ((code, expected) in permanent) {
            val status = LinkStatus.failure(LinkFailure(code, "transport timeout").linkError())
            assertEquals(expected, status)
            assertFalse(status.retry)
        }
        val unknown = LinkFailure(999, "Session ended")
        assertEquals(LinkStatus.Interrupted, LinkStatus.failure(unknown.linkError()))
    }

    @Test fun retryNeedsOneElapsedDeadlineAndForegroundVisibility() {
        var clock = 0L
        val schedule = RetrySchedule { clock }
        assertFalse(schedule.claim(true))
        assertEquals(0L, schedule.failed(LinkStatus.Interrupted))
        assertTrue(schedule.claim(true))
        assertFalse(schedule.claim(true))
        assertEquals(1000L, schedule.failed(LinkStatus.Unreachable))
        clock = 999
        assertEquals(1L, schedule.remaining())
        assertFalse(schedule.claim(true))
        clock++
        assertFalse(schedule.claim(false))
        assertTrue(schedule.phase is RecoveryPhase.WaitingForForeground)
        assertTrue(schedule.claim(true))
        schedule.live(false)
        assertEquals(1000L, schedule.recoveryMs)
        schedule.live(true)
        assertEquals(RecoveryPhase.Degraded, schedule.phase)
        schedule.failed(LinkStatus.Offline)
        schedule.connecting()
        assertTrue(schedule.phase is RecoveryPhase.Connecting)
        assertEquals(1000L, schedule.phase.since)
        schedule.stop()
        assertFalse(schedule.claim(true))
        schedule.live(false)
        schedule.connecting()
        assertEquals(RecoveryPhase.Stopped, schedule.phase)
        assertThrows(IllegalStateException::class.java) { schedule.failed(LinkStatus.Offline) }
        assertThrows(IllegalArgumentException::class.java) { schedule.failed(LinkStatus.Denied) }
    }

    @Test fun transportFailuresBackOff() {
        assertTrue(LinkStatus.failure(LinkError.Unreachable).retry)
        assertTrue(LinkStatus.failure(LinkError.Reset).retry)
        assertTrue(LinkStatus.Offline.retry)
        val retry = LinkRetry()
        assertEquals(listOf(0L, 1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L),
            (0L..7L).map { retry.disconnected(it * 31_000) })
    }

    @Test fun flappingConnectionsDoNotResetBackoff() {
        val retry = LinkRetry()
        assertEquals(0L, retry.disconnected(0))
        retry.healthChanged(100, slow = false)
        assertEquals(1000L, retry.disconnected(200))
        retry.healthChanged(1500, slow = false)
        assertEquals(2000L, retry.disconnected(16499))
        retry.healthChanged(19000, slow = false)
        retry.healthChanged(20000, slow = true)
        assertEquals(4000L, retry.disconnected(40000))
        retry.healthChanged(44000, slow = false)
        assertEquals(0L, retry.disconnected(59000))
    }

    @Test fun closingAccessErasesTheSeedAndBlocksNewCalls() {
        val key = ByteArray(32) { 42 }
        val access = LinkAccess(key)
        access.close()
        assertTrue(key.all { it == 0.toByte() })
        assertThrows(IllegalStateException::class.java) { access.call("", LinkOp.Device, "") }
    }

    @Test fun pairingCannotEditWhileRequestingOrAfterClose() {
        val edited = PairingState.Editing().edit("ghost1.ticket.token")
        assertEquals("ghost1.ticket.token", edited.code)
        assertNull(edited.startPair())
        val resolved = PairingState.Resolved(edited.code, "host-1", "ticket", "token", fromCode = false)
        val pending = requireNotNull(resolved.startPair())
        assertSame(pending, pending.edit("ignored"))
        assertNull(pending.startPair())
        assertNull(pending.startResolve("able-zonal"))
        val saving = PairingState.Saving(resolved, attemptId = 1L)
        assertSame(saving, saving.edit("ignored"))
        assertNull(saving.startPair())
        assertNull(saving.startResolve("able-zonal"))
        val retryableFailure = PairingState.Failed(pending.code, "timeout", resolved)
        assertNotNull(retryableFailure.startPair())
        assertEquals("next", retryableFailure.edit("next").code)
        val codeFailure = PairingState.Failed("able-zonal", "timeout")
        assertNull(codeFailure.startPair())
        assertNotNull(codeFailure.startResolve("able-zonal"))
        assertSame(PairingState.Complete, PairingState.Complete.edit("ignored"))
        assertNull(PairingState.Complete.startPair())
        assertSame(PairingState.Closed, PairingState.Closed.edit("ignored"))
        assertNull(PairingState.Closed.startPair())
    }

    @Test fun linkDraftTransitionsPreserveOnlyValidNonEmptyText() {
        val tools = LinkTools()
        assertEquals(DraftState.Empty, tools.state)
        tools.edit("ignored while closed")
        assertEquals(DraftState.Empty, tools.state)
        tools.open()
        assertEquals(DraftState.Editing(""), tools.state)
        tools.dismiss()
        assertEquals(DraftState.Empty, tools.state)
        tools.open()
        tools.edit("ls -la")
        tools.edit("bad\u0007bell")
        assertEquals(DraftState.Editing("ls -la"), tools.state)
        tools.dismiss()
        assertEquals(DraftState.Ready("ls -la"), tools.state)
        tools.open()
        assertEquals(DraftState.Editing("ls -la"), tools.state)
        tools.clear()
        assertEquals(DraftState.Empty, tools.state)
    }

    @Test fun linkedConnectionChipProjectsStatesWithoutAttemptCountOrOverridingScreens() {
        val copy = SavedPage("id", "Shell", 1L, ReadingPage(listOf("hi"), 0))
        var retried = 0
        val onRetry = { retried++; Unit }

        // Initial connect with no frame -> Disconnected screen stays authoritative.
        val initialNoFrame = resolveLinkedView(LinkStatus.Connecting, false, 0, false, false, false, false, null)
        assertTrue(initialNoFrame is LinkedView.Disconnected)
        assertNull(linkedConnectionChip(initialNoFrame, onRetry = onRetry))

        // Initial connect with retained frame -> Progress chip, no retry action.
        val initialWithFrame = resolveLinkedView(LinkStatus.Connecting, false, 0, false, false, true, false, copy)
        val initialChip = requireNotNull(linkedConnectionChip(initialWithFrame, onRetry = onRetry))
        assertEquals("link-connecting", initialChip.key)
        assertEquals("Connecting…", initialChip.text)
        assertEquals(NoticeTone.Progress, initialChip.tone)
        assertNull(initialChip.action)
        assertNull(initialChip.detail)

        // Retained-frame recovery in backoff/foreground wait -> Warning chip, simple label, NO attempt count.
        val recovering = resolveLinkedView(LinkStatus.Interrupted, false, 7, false, false, true, false, copy)
        val recoveringChip = requireNotNull(linkedConnectionChip(recovering, onRetry = onRetry))
        assertEquals("link-reconnecting", recoveringChip.key)
        assertEquals("Reconnecting…", recoveringChip.text)
        assertFalse(recoveringChip.text.contains("7"))
        assertNull(recoveringChip.detail)
        assertEquals(NoticeTone.Warning, recoveringChip.tone)
        assertEquals(NoticeSourceOrder.CONNECTION, recoveringChip.source)
        requireNotNull(recoveringChip.action).onClick()
        assertEquals(1, retried)

        // Active reconnect attempt with retained frame -> Progress chip, simple label, no retry button.
        val reconnecting = resolveLinkedView(LinkStatus.Connecting, false, 7, false, false, true, false, copy)
        val reconnectingChip = requireNotNull(linkedConnectionChip(reconnecting, onRetry = null))
        assertEquals("link-reconnecting", reconnectingChip.key)
        assertEquals("Reconnecting…", reconnectingChip.text)
        assertFalse(reconnectingChip.text.contains("7"))
        assertEquals(NoticeTone.Progress, reconnectingChip.tone)
        assertNull(reconnectingChip.action)

        // Background deadline -> foreground claim keeps schedule separate from chip label.
        var clock = 0L
        val schedule = RetrySchedule { clock }
        schedule.failed(LinkStatus.Offline)
        assertEquals(0L, schedule.remaining())
        assertFalse(schedule.claim(visible = false))
        assertTrue(schedule.phase is RecoveryPhase.WaitingForForeground)
        val fgWaitChip = requireNotNull(linkedConnectionChip(recovering, onRetry = onRetry))
        assertEquals("Reconnecting…", fgWaitChip.text)
        assertNotNull(fgWaitChip.action)
        assertTrue(schedule.claim(visible = true))
        assertTrue(schedule.phase is RecoveryPhase.Retrying)

        // No-frame disconnection & permanent failures -> Disconnected screen stays authoritative.
        for (status in listOf(
            LinkStatus.Offline,
            LinkStatus.Interrupted,
            LinkStatus.Unreachable,
            LinkStatus.Denied,
            LinkStatus.Busy,
            LinkStatus.Limit,
            LinkStatus.Invalid,
            LinkStatus.Ended,
            LinkStatus.Unavailable,
        )) {
            val view = resolveLinkedView(status, false, 3, false, false, false, false, null)
            assertTrue(status.name, view is LinkedView.Disconnected)
            assertNull(status.name, linkedConnectionChip(view, onRetry = onRetry))
        }

        // Pinned Reader (disconnected and reconnected with unread output) keeps its own UI.
        val readerOffline = resolveLinkedView(LinkStatus.Interrupted, false, 2, true, false, true, false, copy)
        assertTrue(readerOffline is LinkedView.Reading)
        assertNull(linkedConnectionChip(readerOffline, onRetry = onRetry))

        val readerUnread = resolveLinkedView(LinkStatus.Live, true, 2, true, false, true, false, copy)
        assertTrue(readerUnread is LinkedView.Reading)
        assertTrue((readerUnread as LinkedView.Reading).newOutput)
        assertNull(linkedConnectionChip(readerUnread, onRetry = onRetry))

        // Healthy -> clears chip completely.
        val healthy = resolveLinkedView(LinkStatus.Live, false, 2, false, false, true, false, null)
        assertTrue(healthy is LinkedView.Live)
        assertNull((healthy as LinkedView.Live).paused)
        assertNull(linkedConnectionChip(healthy, onRetry = onRetry))
    }

    @Test fun linkedConnectionChipSurfacesAdvisoryPathWarningsWithoutChangingRecoveryChips() {
        val slow = resolveLinkedView(LinkStatus.Live, false, 0, false, false, true, false, null, PathWarning.SlowReply)
        val slowChip = requireNotNull(linkedConnectionChip(slow))
        assertEquals("link-path-slow", slowChip.key)
        assertEquals("Slow reply", slowChip.text)
        assertEquals(NoticeTone.Progress, slowChip.tone)
        assertNull(slowChip.action)
        assertEquals(NoticeSourceOrder.CONNECTION, slowChip.source)

        val stalled = resolveLinkedView(LinkStatus.Live, false, 0, false, false, true, false, null, PathWarning.Stalled)
        val stalledChip = requireNotNull(linkedConnectionChip(stalled))
        assertEquals("link-path-stalled", stalledChip.key)
        assertEquals("Recovering path", stalledChip.text)
        assertEquals(NoticeTone.Warning, stalledChip.tone)
        assertNull(stalledChip.action)

        assertNull(linkedConnectionChip(resolveLinkedView(LinkStatus.Live, false, 0, false, false, true, false, null)))

        // Existing reconnect chip still takes priority while a path warning is set.
        val reconnecting = resolveLinkedView(LinkStatus.Interrupted, false, 2, false, false, true, false, null, PathWarning.Stalled)
        val chip = requireNotNull(linkedConnectionChip(reconnecting))
        assertEquals("link-reconnecting", chip.key)
        assertEquals("Reconnecting…", chip.text)
    }

    @Test fun manualRetryRejectsConnectingStaleAndClosedTerminals() {
        val tempDir = Files.createTempDirectory("link-retry-test").toFile()
        val scope = CoroutineScope(SupervisorJob())
        val nowMs = AtomicLong(1_000L)
        val started = AtomicInteger(0)
        val autoRetried = CountDownLatch(1)
        val access = LinkAccess(ByteArray(32) { 3 })
        val vault = Vault(tempDir)
        val work = SessionWork(scope)
        val host = Host("host-1", "Dev Box", "ticket-1")
        val remote = Remote("remote-1", "Shell", host.id)
        val connection = LinkConnection(
            scope = scope,
            access = access,
            vault = vault,
            cache = tempDir,
            initial = Attach(host, remote, create = false, cached = null),
            work = work,
            clock = { nowMs.get() },
            gapClock = { nowMs.get() },
            startTerminal = { _, _, _, _, _ ->
                if (started.incrementAndGet() == 3) autoRetried.countDown()
            },
        )
        try {
            val initial = connection.session
            // Actively connecting session must reject manual retry.
            assertEquals(LinkStatus.Connecting, initial.observe().value)
            assertFalse(connection.retry(initial))
            assertSame(initial, connection.session)
            assertEquals(0, connection.attempt)

            // Valid manual retry against current Offline terminal replaces it.
            initial.offline()
            assertTrue(connection.retry(initial))
            val second = connection.session
            assertNotSame(initial, second)
            assertEquals(1, connection.attempt)

            // Stale reference captured before recovery must return false and leave replacement intact.
            assertFalse(connection.retry(initial))
            assertSame(second, connection.session)
            assertEquals(1, connection.attempt)

            // Automatic retry races a stale menu/chip action: after auto-retry replaces `second`,
            // invoking retry(second) must return false without tearing down the replacement.
            connection.visible(true)
            second.offline()
            assertTrue(autoRetried.await(5, TimeUnit.SECONDS))
            val autoReplacement = connection.session
            assertNotSame(second, autoReplacement)
            val attemptAfterAuto = connection.attempt
            assertEquals(2, attemptAfterAuto)
            assertFalse(connection.retry(second))
            assertSame(autoReplacement, connection.session)
            assertEquals(attemptAfterAuto, connection.attempt)

            // Closed connection rejects retries even with the latest reference.
            connection.close()
            assertFalse(connection.retry(autoReplacement))
            assertEquals(attemptAfterAuto, connection.attempt)
        } finally {
            connection.close()
            access.close()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test fun draftInsertionRemainsGuardedWhenDisconnectedAndHeaderSuppressesDuplicateLiveStatus() {
        val tempDir = Files.createTempDirectory("link-draft-test").toFile()
        val terminal = RemoteTerminal(resume = null, previous = null, cache = tempDir)
        try {
            val tools = LinkTools()
            tools.open()
            tools.edit("echo hi")
            tools.dismiss()
            assertEquals(DraftState.Ready("echo hi"), tools.state)
            assertFalse(terminal.insertDraft("echo hi"))
            terminal.offline()
            assertFalse(terminal.insertDraft("echo hi"))
            // Draft text stays intact for later insertion once reconnected.
            assertEquals(DraftState.Ready("echo hi"), tools.state)
        } finally {
            terminal.close()
            tempDir.deleteRecursively()
        }

        val remotePane = TerminalPane(SessionId("r1"), "Shell", local = null, destination = "Shell · Dev")
        assertEquals("Dev Box", sessionHeaderSubtitle(remotePane, "Dev Box", showLocalStatus = false))
        assertEquals("Dev Box", sessionHeaderSubtitle(remotePane, "Dev Box", showLocalStatus = true))

        val reconnectingLocal = TerminalPane(
            SessionInfo(
                id = SessionId("l1"),
                environment = Environment.Alpine,
                title = "Local",
                disconnected = true,
            ),
        )
        assertNull(sessionHeaderSubtitle(reconnectingLocal, context = null, showLocalStatus = false))
        assertEquals("Reconnecting", sessionHeaderSubtitle(reconnectingLocal, context = null, showLocalStatus = true))

        val exitedLocal = TerminalPane(
            SessionInfo(
                id = SessionId("l2"),
                environment = Environment.Alpine,
                title = "Build",
                exitCode = 130,
            ),
        )
        assertNull(sessionHeaderSubtitle(exitedLocal, context = null, showLocalStatus = false))
        assertEquals("Exited (130)", sessionHeaderSubtitle(exitedLocal, context = null, showLocalStatus = true))
    }
}
