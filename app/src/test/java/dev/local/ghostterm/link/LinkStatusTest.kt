package dev.local.ghostterm.link

import dev.local.ghostterm.ui.workspace.WorkspaceNavigation
import dev.local.ghostterm.ui.workspace.WorkspaceTab
import org.junit.Assert.*
import org.junit.Test

class LinkStatusTest {
    @Test fun onlyAnUnsentCreateCanCreate() {
        val sent = ShellPhase.New.observe(LinkStatus.Offline).dispatch()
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
        val recovering = resolveLinkedView(LinkStatus.Interrupted, true, false, false, 1, false, false, true, false, copy)
        assertTrue(recovering is LinkedView.Live)
        assertEquals(copy, (recovering as LinkedView.Live).recoveryCopy)
        val disconnectedWhileReading = resolveLinkedView(LinkStatus.Interrupted, true, false, false, 1, true, false, true, false, copy)
        assertTrue(disconnectedWhileReading is LinkedView.Reading)
        assertFalse((disconnectedWhileReading as LinkedView.Reading).live)
        val reconnectedUnread = resolveLinkedView(LinkStatus.Live, true, false, true, 1, true, false, true, false, copy)
        assertTrue(reconnectedUnread is LinkedView.Reading)
        assertTrue((reconnectedUnread as LinkedView.Reading).newOutput)
        val ended = resolveLinkedView(LinkStatus.Ended, true, false, false, 1, false, false, false, false, null)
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
        assertThrows(IllegalStateException::class.java) { progress.advance(1) }
        assertThrows(IllegalStateException::class.java) { progress.prepare(11, frame(5)) }
        progress.abortReplay()
        first.engine.close()
        val retry = progress.prepare(11, frame(5))
        val live = retry.engine.attach(7)
        assertFalse(retry.engine.isOpen)
        progress.replayed()
        progress.advance(3)
        assertEquals(8L, progress.observeMetrics().value.local)
        assertTrue(progress.park(live, dev.local.ghostterm.core.Grid(80, 24)))
        assertFalse(live.isOpen)
        assertThrows(IllegalStateException::class.java) { progress.advance(1) }
        assertThrows(IllegalStateException::class.java) { progress.prepare(11, frame(8)) }
        val second = LinkProgress(resume) { cols, rows -> dev.local.ghostterm.vt.DetachedVt.create(cols, rows, backend) }
        val delta = second.prepare(12, frame(10, payload = byteArrayOf(1, 2)))
        assertTrue(delta.engine.isOpen)
        second.replayed()
        assertTrue(second.observeUnread().value)
        assertEquals(listOf(11L), destroyed)
        delta.engine.close()
        assertEquals(listOf(11L, 12L), destroyed)
    }

    @Test fun discoveryFollowsTheVisibleShellList() {
        fun screen(wide: Boolean, open: Boolean = false, tab: WorkspaceTab = WorkspaceTab.Sessions) =
            WorkspaceNavigation(false, {}, wide, open, tab, {}, {})
        assertFalse(screen(false).shouldCheckShortcuts(online = true, reading = false))
        assertTrue(screen(false, open = true).shouldCheckShortcuts(online = true, reading = true))
        assertTrue(screen(true).shouldCheckShortcuts(online = true, reading = false))
        assertFalse(screen(true).shouldCheckShortcuts(online = false, reading = false))
        assertFalse(screen(true).shouldCheckShortcuts(online = true, reading = true))
        assertFalse(screen(true, tab = WorkspaceTab.Config).shouldCheckShortcuts(online = true, reading = false))
    }

    @Test fun onlyAValidDiscoveryReplyCanConfirmMissingShells() {
        assertEquals(emptyList<String>(), runningIds(""))
        assertEquals(listOf("a", "b-c_2"), runningIds("a\nb-c_2"))
        for (bad in listOf("\n", "bad id", "a\n\nb", "a".repeat(65), (1..25).joinToString("\n"))) {
            assertThrows(IllegalArgumentException::class.java) { runningIds(bad) }
        }
    }

    @Test fun permanentFailuresStopRetrying() {
        for (detail in listOf("Host response: Device not authorized", "Device access revoked",
            "Session already attached", "Session unavailable", "Session ended",
            "Session limit reached", "Session ID already used", "host identity changed")) {
            assertFalse(detail, LinkStatus.failure(detail).retry)
        }
    }

    @Test fun retryNeedsOneElapsedDeadlineAndBothGates() {
        var clock = 0L
        val schedule = RetrySchedule { clock }
        assertFalse(schedule.claim(true, true))
        assertEquals(0L, schedule.failed(LinkStatus.Interrupted))
        assertTrue(schedule.claim(true, true))
        assertFalse(schedule.claim(true, true))
        assertEquals(1000L, schedule.failed(LinkStatus.Unreachable))
        clock = 999
        assertEquals(1L, schedule.remaining())
        assertFalse(schedule.claim(true, true))
        clock++
        assertFalse(schedule.claim(false, true))
        assertFalse(schedule.claim(true, false))
        assertTrue(schedule.claim(true, true))
        schedule.live(false)
        assertEquals(1000L, schedule.recoveryMs)
        schedule.live(true)
        assertEquals(RecoveryPhase.Degraded, schedule.phase)
        schedule.failed(LinkStatus.Offline)
        schedule.connecting()
        assertTrue(schedule.phase is RecoveryPhase.Connecting)
        assertEquals(1000L, schedule.phase.since)
        schedule.stop()
        assertFalse(schedule.claim(true, true))
        schedule.live(false)
        schedule.connecting()
        assertEquals(RecoveryPhase.Stopped, schedule.phase)
        assertThrows(IllegalStateException::class.java) { schedule.failed(LinkStatus.Offline) }
        assertThrows(IllegalArgumentException::class.java) { schedule.failed(LinkStatus.Denied) }
    }

    @Test fun transportFailuresBackOff() {
        assertTrue(LinkStatus.failure("Host unreachable").retry)
        assertTrue(LinkStatus.failure("connection reset").retry)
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

    @Test fun neitherSlowRepliesNorRouteHintsAloneBlockInput() {
        assertTrue(inputReady(LinkStatus.Live, available = true, slow = true))
        assertTrue(inputReady(LinkStatus.Live, available = false, slow = false))
        assertFalse(inputReady(LinkStatus.Live, available = false, slow = true))
        for (status in LinkStatus.entries.filterNot { it == LinkStatus.Live }) {
            assertFalse(inputReady(status, available = true, slow = false))
        }
    }

    @Test fun closingAccessErasesTheSeedAndBlocksNewCalls() {
        val key = ByteArray(32) { 42 }
        val access = LinkAccess(key)
        access.close()
        assertTrue(key.all { it == 0.toByte() })
        assertThrows(IllegalStateException::class.java) { access.call("", "device", "") }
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
}
