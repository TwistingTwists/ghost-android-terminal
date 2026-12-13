package dev.local.ghostterm.link

import android.os.SystemClock

internal enum class NetworkKind { Unknown, Offline, Wifi, Cellular, Ethernet, VPN, Other }
internal enum class LinkEvent {
    Foreground, Background, AddressChanged, RouteChanged, Creating, Attaching, Live,
    HeartbeatLate, HeartbeatBack, ManualRetry, Detached, InputPaused, InputResumed,
}

internal enum class FailureKind {
    Timeout, Reset, Closed, Read, Write, Other;

    companion object {
        fun classify(detail: String): FailureKind = when {
            "timed out" in detail || "timeout" in detail || "did not respond" in detail -> Timeout
            "reset" in detail -> Reset
            "closed" in detail || "end of file" in detail -> Closed
            else -> Other
        }
    }
}

/** Only fixed labels, relative times and numeric counters cross this boundary.
 * One unlocked Ghost Link view owns the buffer, including across reattachments.
 */
internal class LinkRecorder(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    @Volatile var recording = false
        private set
    private var startedAt = 0L
    private val events = ArrayDeque<String>()
    private var omitted = 0
    private var droppedAt: Long? = null
    private var network = NetworkKind.Unknown
    private var drops = 0
    private var retries = 0
    private var pendingInput: Long? = null
    private val delays = LongArray(256)
    private var samples = 0
    private var transfers = 0
    private var duringTransfer = false
    private val transferDelays = LongArray(256)
    private var transferSamples = 0

    @Synchronized fun transfer(active: Boolean) {
        transfers = (transfers + if (active) 1 else -1).coerceAtLeast(0)
        if (recording) append("Active transfers $transfers")
    }

    @Synchronized fun battery(charge: Int, charging: Boolean) {
        if (recording && charge > 0) append("Device charge $charge µAh · charging=$charging")
    }

    @Synchronized fun start() {
        clear()
        startedAt = clock()
        recording = true
        append("Started · $network")
    }

    @Synchronized fun stop() {
        if (recording) append("Stopped")
        recording = false
        pendingInput = null
    }

    @Synchronized fun clear() {
        recording = false
        events.clear()
        omitted = 0
        droppedAt = null
        drops = 0
        retries = 0
        pendingInput = null
        delays.fill(0)
        samples = 0
        transferSamples = 0
        transferDelays.fill(0)
    }

    private fun append(line: String, now: Long = clock()) {
        if (events.size == 256) {
            events.removeFirst()
            omitted++
        }
        events.addLast("+${now - startedAt}ms $line")
    }

    @Synchronized fun network(kind: NetworkKind) {
        if (network == kind) return
        network = kind
        if (recording) append("Network $kind")
    }

    @Synchronized fun event(event: LinkEvent) {
        if (!recording) return
        val now = clock()
        if (event == LinkEvent.Live) {
            droppedAt?.let { append("Recovered in ${now - it}ms", now) }
            droppedAt = null
        }
        if (event == LinkEvent.ManualRetry || event == LinkEvent.Detached) pendingInput = null
        if (event == LinkEvent.Detached) {
            droppedAt = null
        }
        append(event.name, now)
    }

    @Synchronized fun failed(status: LinkStatus, cause: FailureKind?) {
        if (!recording) return
        pendingInput = null
        val now = clock()
        if (status.retry && droppedAt == null) {
            droppedAt = now
            drops++
        }
        val detail = cause?.let { " · $it" }.orEmpty()
        append("${status.name}$detail", now)
    }

    @Synchronized fun retry(delayMs: Long) {
        if (!recording) return
        retries++
        append("Retry scheduled after ${delayMs}ms")
    }

    @Synchronized fun path(metrics: LinkMetrics) {
        if (!recording) return
        val path = when (metrics.route) {
            "Relay" -> "Relay"
            "Direct" -> "Direct"
            else -> "Unknown"
        }
        val rtt = metrics.ms?.let { "${it}ms" } ?: "unknown"
        append("$path rtt=$rtt direct=${metrics.direct} relay=${metrics.relays} " +
            "sent=${metrics.packets} lost=${metrics.lost}")
    }

    // Aggregate response times only. Background output may arrive before a real echo.
    @Synchronized fun input() {
        if (recording && pendingInput == null) {
            pendingInput = clock()
            duringTransfer = transfers > 0
        }
    }

    @Synchronized fun output() {
        val sent = pendingInput ?: return
        pendingInput = null
        if (duringTransfer) transferDelays[transferSamples++ % transferDelays.size] = clock() - sent
        else delays[samples++ % delays.size] = clock() - sent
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
