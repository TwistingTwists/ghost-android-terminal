package dev.local.ghostterm.link.transport

import android.os.SystemClock

internal enum class NetworkKind { Unknown, NoDefault, Wifi, Cellular, Ethernet, VPN, Other }
internal enum class LinkEvent {
    Foreground, Background, AddressChanged, RouteChanged, Creating, Attaching, Live,
    HeartbeatLate, HeartbeatBack, ManualRetry, Detached, InputPaused, InputResumed,
    PingSent, PathSlow, PathStalled, PathCoalesced, PathCleared, InboundResumed,
}

internal enum class FailureKind {
    Timeout, Reset, Closed, Read, Write, Other;

    companion object {
        fun classify(error: LinkError): FailureKind = when (error) {
            LinkError.Timeout -> Timeout
            LinkError.Reset -> Reset
            LinkError.Closed -> Closed
            else -> Other
        }
    }
}

private data class PendingEcho(
    val sentAt: Long,
    val duringTransfer: Boolean,
)

private sealed interface RecorderPhase {
    data object Idle : RecorderPhase
    data class Recording(
        val startedAt: Long,
        val outageSince: Long? = null,
        val pending: PendingEcho? = null,
    ) : RecorderPhase
    data object Stopped : RecorderPhase
}

/** Only fixed labels, relative times and numeric counters cross this boundary.
 * One unlocked Ghost Link view owns the buffer, including across reattachments.
 */
internal class LinkRecorder(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    @Volatile private var phase: RecorderPhase = RecorderPhase.Idle
    val recording: Boolean get() = phase is RecorderPhase.Recording
    private val events = ArrayDeque<String>()
    private var omitted = 0
    private var network = NetworkKind.Unknown
    private var drops = 0
    private var retries = 0
    private val delays = LongArray(256)
    private var samples = 0
    private var transfers = 0
    private val transferDelays = LongArray(256)
    private var transferSamples = 0

    @Synchronized fun transfer(active: Boolean) {
        transfers = (transfers + if (active) 1 else -1).coerceAtLeast(0)
        val current = phase as? RecorderPhase.Recording ?: return
        append(current, "Active transfers $transfers")
    }

    @Synchronized fun battery(charge: Int, charging: Boolean) {
        val current = phase as? RecorderPhase.Recording ?: return
        if (charge > 0) append(current, "Device charge $charge µAh · charging=$charging")
    }

    @Synchronized fun start() {
        clear()
        val started = RecorderPhase.Recording(startedAt = clock())
        phase = started
        append(started, "Started · $network", started.startedAt)
    }

    @Synchronized fun stop() {
        val current = phase as? RecorderPhase.Recording ?: return
        append(current, "Stopped")
        phase = RecorderPhase.Stopped
    }

    @Synchronized fun clear() {
        phase = RecorderPhase.Idle
        events.clear()
        omitted = 0
        drops = 0
        retries = 0
        delays.fill(0)
        samples = 0
        transferSamples = 0
        transferDelays.fill(0)
    }

    private fun append(current: RecorderPhase.Recording, line: String, now: Long = clock()) {
        if (events.size == 256) {
            events.removeFirst()
            omitted++
        }
        events.addLast("+${now - current.startedAt}ms $line")
    }

    @Synchronized fun network(kind: NetworkKind) {
        if (network == kind) return
        network = kind
        val current = phase as? RecorderPhase.Recording ?: return
        append(current, "Network $kind")
    }

    @Synchronized fun event(event: LinkEvent) {
        var current = phase as? RecorderPhase.Recording ?: return
        val now = clock()
        if (event == LinkEvent.Live) {
            current.outageSince?.let { append(current, "Recovered in ${now - it}ms", now) }
            current = current.copy(outageSince = null)
        }
        if (event == LinkEvent.ManualRetry || event == LinkEvent.Detached) {
            current = current.copy(pending = null)
        }
        if (event == LinkEvent.Detached) {
            current = current.copy(outageSince = null)
        }
        phase = current
        append(current, event.name, now)
    }

    @Synchronized fun failed(status: LinkStatus, cause: FailureKind?) {
        val current = phase as? RecorderPhase.Recording ?: return
        val now = clock()
        val nextOutage = if (status.retry && current.outageSince == null) {
            drops++
            now
        } else {
            current.outageSince
        }
        phase = current.copy(outageSince = nextOutage, pending = null)
        val detail = cause?.let { " · $it" }.orEmpty()
        append(current, "${status.name}$detail", now)
    }

    @Synchronized fun retry(delayMs: Long) {
        val current = phase as? RecorderPhase.Recording ?: return
        retries++
        append(current, "Retry scheduled after ${delayMs}ms")
    }

    @Synchronized fun ping(rttMs: Int, deadlineMs: Int) {
        val current = phase as? RecorderPhase.Recording ?: return
        val rtt = if (rttMs > 0) "${rttMs}ms" else "unknown"
        append(current, "${LinkEvent.PingSent.name} rtt=$rtt deadline=${deadlineMs}ms")
    }

    @Synchronized fun path(metrics: LinkMetrics) {
        val current = phase as? RecorderPhase.Recording ?: return
        val path = metrics.route.name
        val rtt = metrics.ms?.let { "${it}ms" } ?: "unknown"
        append(current, "$path rtt=$rtt direct=${metrics.direct} relay=${metrics.relays} " +
            "sent=${metrics.packets} lost=${metrics.lost}")
    }

    // Aggregate response times only. Background output may arrive before a real echo.
    @Synchronized fun input() {
        val current = phase as? RecorderPhase.Recording ?: return
        if (current.pending == null) {
            phase = current.copy(pending = PendingEcho(sentAt = clock(), duringTransfer = transfers > 0))
        }
    }

    @Synchronized fun output() {
        val current = phase as? RecorderPhase.Recording ?: return
        val pending = current.pending ?: return
        phase = current.copy(pending = null)
        val elapsed = clock() - pending.sentAt
        if (pending.duringTransfer) transferDelays[transferSamples++ % transferDelays.size] = elapsed
        else delays[samples++ % delays.size] = elapsed
    }

    @Synchronized fun report(): String {
        if (events.isEmpty()) return ""
        val recent = delays.copyOf(minOf(samples, delays.size)).sorted()
        return buildString {
            appendLine("Ghost Link · Outages $drops · Retries scheduled $retries")
            if (recent.isNotEmpty()) {
                fun percentile(p: Int) = recent[(recent.size * p - 1) / 100]
                appendLine("Input to next output (approx, n=${recent.size}) " +
                    "p50=${percentile(50)}ms p95=${percentile(95)}ms max=${recent.last()}ms")
            }
            if (transferSamples > 0) {
                val times = transferDelays.copyOf(minOf(transferSamples, transferDelays.size)).sorted()
                appendLine("During transfer, input to next output (approx, n=${times.size}) " +
                    "p50=${times[(times.size - 1) / 2]}ms p95=${times[(times.size * 95 - 1) / 100]}ms")
            }
            if (omitted > 0) appendLine("$omitted older events omitted")
            events.forEach { appendLine(it) }
        }
    }
}
