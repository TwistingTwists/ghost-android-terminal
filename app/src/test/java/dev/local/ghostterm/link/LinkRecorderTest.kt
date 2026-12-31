package dev.local.ghostterm.link

import dev.local.ghostterm.link.transport.FailureKind
import dev.local.ghostterm.link.transport.LinkEvent
import dev.local.ghostterm.link.transport.LinkFailure
import dev.local.ghostterm.link.transport.LinkMetrics
import dev.local.ghostterm.link.transport.LinkRecorder
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.NetworkKind
import dev.local.ghostterm.link.transport.linkError
import org.junit.Assert.*
import org.junit.Test

class LinkRecorderTest {
    private var now = 100_000L
    private val recorder = LinkRecorder { now }

    @Test fun transferSamplesStaySeparateAcrossHandover() {
        recorder.start()
        recorder.battery(4000000, false)
        recorder.network(NetworkKind.Wifi)
        val normal = requireNotNull(recorder.input())
        now += 10
        recorder.echo(normal)
        recorder.transfer(true)
        recorder.network(NetworkKind.Cellular)
        val transfer = requireNotNull(recorder.input())
        now += 22
        recorder.echo(transfer)
        recorder.transfer(false)
        val report = recorder.report()
        assertTrue(report.contains("4000000 µAh"))
        assertTrue(report.contains("Network Cellular"))
        assertTrue(report.contains("Input to echo (n=1) p50=10ms p95=10ms max=10ms"))
        assertTrue(report.contains("During transfer, input to echo (n=1) p50=22ms p95=22ms"))
    }

    @Test fun offByDefaultAndBoundedUntilCleared() {
        recorder.network(NetworkKind.Wifi)
        assertNull(recorder.input())
        recorder.event(LinkEvent.Live)
        assertEquals("", recorder.report())
        recorder.start()
        assertTrue(recorder.report().contains("+0ms Started · Wifi"))
        repeat(300) { recorder.event(LinkEvent.AddressChanged) }
        recorder.stop()
        val stopped = recorder.report()
        assertTrue(stopped.contains("46 older events omitted"))
        assertEquals(256, stopped.lines().count { it.startsWith("+") })
        recorder.event(LinkEvent.Live)
        recorder.network(NetworkKind.Cellular)
        assertEquals(stopped, recorder.report())
        recorder.clear()
        assertEquals("", recorder.report())
    }

    @Test fun failedDialsShareOneOutageAndNoInputCrossesIt() {
        recorder.start()
        val pending = requireNotNull(recorder.input())
        now += 80
        recorder.failed(LinkStatus.Interrupted, FailureKind.Reset)
        recorder.retry(0)
        now += 250
        recorder.failed(LinkStatus.Unreachable, null)
        recorder.retry(1000)
        now += 1200
        recorder.event(LinkEvent.Live)
        recorder.echo(pending)
        val report = recorder.report()
        assertTrue(report.contains("Outages 1 · Retries scheduled 2"))
        assertTrue(report.contains("Interrupted · Reset"))
        assertTrue(report.contains("Recovered in 1450ms"))
        assertFalse(report.contains("Input to echo"))
        recorder.failed(LinkStatus.Interrupted, FailureKind.Closed)
        recorder.event(LinkEvent.Detached)
        recorder.event(LinkEvent.Live)
        assertEquals(1, recorder.report().lines().count { "Recovered" in it })
    }

    @Test fun noFreeTextOrPerKeyLogAndOnlyRecentDelays() {
        recorder.start()
        val secret = "alice@host /private/path password"
        recorder.path(LinkMetrics(sync = secret, ms = 20, packets = 80, lost = 3))
        repeat(257) { index ->
            val ticket = requireNotNull(recorder.input())
            now += if (index == 0) 999L else 10L
            recorder.echo(ticket)
        }
        recorder.failed(LinkStatus.Interrupted, FailureKind.classify(LinkFailure(9, secret).linkError()))
        val report = recorder.report()
        assertTrue(report.contains("Interrupted · Reset"))
        assertFalse(report.contains(secret))
        assertTrue(report.contains("Unknown rtt=20ms"))
        assertTrue(report.contains("sent=80 lost=3"))
        assertTrue(report.contains("n=256) p50=10ms p95=10ms max=10ms"))
        assertEquals(3, report.lines().count { it.startsWith("+") })
        recorder.start()
        assertFalse(recorder.report().contains("Input to echo"))
    }

    @Test fun adaptivePathEventsAreFixedLabelsAndCoverPingAndTransitions() {
        recorder.start()
        now += 10
        recorder.ping(42L, 3_000L)
        now += 5
        recorder.ping(0L, 6_000L)
        recorder.ping(70_000L, 120_000L)
        recorder.event(LinkEvent.PathSlow)
        recorder.event(LinkEvent.PathStalled)
        recorder.event(LinkEvent.PathCoalesced)
        recorder.event(LinkEvent.PathCleared)
        recorder.event(LinkEvent.InboundResumed)
        val report = recorder.report()
        assertTrue(report.contains("+10ms PingSent rtt=42ms deadline=3000ms"))
        assertTrue(report.contains("+15ms PingSent rtt=unknown deadline=6000ms"))
        assertTrue(report.contains("+15ms PingSent rtt=70000ms deadline=120000ms"))
        for (event in listOf("PathSlow", "PathStalled", "PathCoalesced", "PathCleared", "InboundResumed")) {
            assertTrue("Expected $event in report:\n$report", report.contains("+15ms $event"))
        }
        // Off by default and after clear: ping does not record free text or values.
        recorder.clear()
        recorder.ping(42L, 3_000L)
        assertEquals("", recorder.report())
        recorder.start()
        recorder.stop()
        recorder.ping(42L, 3_000L)
        assertFalse(recorder.report().contains("PingSent"))
    }

    @Test fun manualRetryDetachStopAndClearDropPendingEchoes() {
        recorder.start()
        val retried = requireNotNull(recorder.input())
        recorder.event(LinkEvent.ManualRetry)
        recorder.echo(retried)
        assertFalse(recorder.report().contains("Input to echo"))

        val detached = requireNotNull(recorder.input())
        recorder.event(LinkEvent.Detached)
        recorder.echo(detached)
        assertFalse(recorder.report().contains("Input to echo"))

        val stopped = requireNotNull(recorder.input())
        recorder.stop()
        recorder.echo(stopped)
        assertFalse(recorder.report().contains("Input to echo"))

        recorder.start()
        val cleared = requireNotNull(recorder.input())
        recorder.clear()
        recorder.echo(cleared)
        assertEquals("", recorder.report())
    }

    @Test fun stopAndClearDropPendingEchoTransferFlagAndOutageState() {
        recorder.start()
        recorder.transfer(true)
        val ticket = requireNotNull(recorder.input())
        now += 15
        recorder.failed(LinkStatus.Interrupted, FailureKind.Reset)
        recorder.echo(ticket)
        recorder.stop()

        // Late callbacks while Stopped cannot mutate report or leave stale state.
        now += 50
        recorder.echo(ticket)
        recorder.event(LinkEvent.Live)
        val stopped = recorder.report()
        assertFalse(stopped.contains("Recovered"))
        assertFalse(stopped.contains("During transfer"))

        // After transfer ends and a new recording starts, neither outageSince nor duringTransfer leaks.
        recorder.transfer(false)
        recorder.start()
        recorder.event(LinkEvent.Live)
        val freshTicket = requireNotNull(recorder.input())
        now += 12
        recorder.echo(freshTicket)
        val fresh = recorder.report()
        assertFalse(fresh.contains("Recovered"))
        assertTrue(fresh.contains("Input to echo (n=1) p50=12ms"))
        assertFalse(fresh.contains("During transfer"))

        // clear() resets active phase to Idle and drops pending echo & outage.
        recorder.failed(LinkStatus.Interrupted, FailureKind.Timeout)
        recorder.clear()
        assertFalse(recorder.recording)
        assertEquals("", recorder.report())
        recorder.echo(freshTicket)
        assertEquals("", recorder.report())
    }
}
