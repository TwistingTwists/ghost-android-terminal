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

private const val MAX_PENDING_ECHOES = 64

private sealed interface RecorderPhase {
    data object Idle : RecorderPhase
    data class Recording(
        val startedAt: Long,
        val outageSince: Long? = null,
    ) : RecorderPhase
    data object Stopped : RecorderPhase
}

/** Only fixed labels, relative times and numeric counters cross this boundary.
 * One unlocked Ghost Link view owns the buffer, including across reattachments.
 */
internal class LinkRecorder(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    @Volatile private var phase: RecorderPhase = RecorderPhase.Idle
    val recording: Boolean get() = phase is RecorderPhase.Recording
    /** Changes whenever recording starts, stops or clears so echo state can drop stale batches. */
    @Volatile var epoch: Long = 0L
        private set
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
    private val pending = LinkedHashMap<Long, PendingEcho>()
    private var nextTicket = 0L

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
        pending.clear()
        epoch++
        phase = RecorderPhase.Stopped
    }

    @Synchronized fun clear() {
        epoch++
        phase = RecorderPhase.Idle
        events.clear()
        omitted = 0
        drops = 0
        retries = 0
        delays.fill(0)
        samples = 0
        transferSamples = 0
        transferDelays.fill(0)
        pending.clear()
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
            pending.clear()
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
        pending.clear()
        phase = current.copy(outageSince = nextOutage)
        val detail = cause?.let { " · $it" }.orEmpty()
        append(current, "${status.name}$detail", now)
    }

    @Synchronized fun retry(delayMs: Long) {
        val current = phase as? RecorderPhase.Recording ?: return
        retries++
        append(current, "Retry scheduled after ${delayMs}ms")
    }

    @Synchronized fun ping(rttMs: Long, deadlineMs: Long) {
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

    /**
     * Starts timing one input character and returns its ticket, or null when not recording.
     * The caller heuristically matches the echo locally (see LinkEchoMatcher) and calls [echo]
     * only when the expected cell changed to the typed character; the sample is a heuristic.
     */
    @Synchronized fun input(): Long? {
        if (phase !is RecorderPhase.Recording) return null
        val ticket = nextTicket++
        pending[ticket] = PendingEcho(sentAt = clock(), duringTransfer = transfers > 0)
        while (pending.size > MAX_PENDING_ECHOES) {
            pending.remove(pending.keys.first())
        }
        return ticket
    }

    /** Completes exactly [ticket]'s echo sample; no content or keys are retained here. */
    @Synchronized fun echo(ticket: Long) {
        if (phase !is RecorderPhase.Recording) return
        val match = pending.remove(ticket) ?: return
        val elapsed = clock() - match.sentAt
        if (match.duringTransfer) transferDelays[transferSamples++ % transferDelays.size] = elapsed
        else delays[samples++ % delays.size] = elapsed
    }

    /** Drops an outstanding echo ticket without recording a sample. */
    @Synchronized fun abandon(ticket: Long) {
        pending.remove(ticket)
    }

    @Synchronized fun report(): String {
        if (events.isEmpty()) return ""
        val recent = delays.copyOf(minOf(samples, delays.size)).sorted()
        return buildString {
            appendLine("Ghost Link · Outages $drops · Retries scheduled $retries")
            if (recent.isNotEmpty()) {
                fun percentile(p: Int) = recent[(recent.size * p - 1) / 100]
                appendLine("Input to echo (n=${recent.size}) " +
                    "p50=${percentile(50)}ms p95=${percentile(95)}ms max=${recent.last()}ms")
            }
            if (transferSamples > 0) {
                val times = transferDelays.copyOf(minOf(transferSamples, transferDelays.size)).sorted()
                appendLine("During transfer, input to echo (n=${times.size}) " +
                    "p50=${times[(times.size - 1) / 2]}ms p95=${times[(times.size * 95 - 1) / 100]}ms")
            }
            if (omitted > 0) appendLine("$omitted older events omitted")
            events.forEach { appendLine(it) }
        }
    }
}
