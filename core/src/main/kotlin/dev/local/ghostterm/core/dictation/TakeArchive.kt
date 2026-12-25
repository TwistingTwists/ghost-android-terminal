package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CancellationException

/**
 * Explicit archive lifecycle for a single dictation take.
 *
 * ```text
 * Unopened --[write: open ok]--> Open(sink) --[close]--> Closed(capture?)
 *    |                              |
 *    +--[write: open throws]--> Failed --[close]--> Closed(null)
 *                                   ^
 *                    Open(sink) --[write throws: close sink]--> Failed
 * Closed(capture?) is terminal (write is ignored; close is idempotent).
 * ```
 */
internal sealed interface TakeArchiveState {
    data object Unopened : TakeArchiveState
    class Open(val sink: AudioSink) : TakeArchiveState
    data object Failed : TakeArchiveState
    data class Closed(val capture: AudioCapture?) : TakeArchiveState
}

internal class TakeArchive(private val openSink: (Int) -> AudioSink) {
    @Volatile
    var state: TakeArchiveState = TakeArchiveState.Unopened
        private set

    val capture: AudioCapture?
        get() = (state as? TakeArchiveState.Closed)?.capture

    fun write(pcm: ShortArray, sampleRate: Int) {
        when (val current = state) {
            TakeArchiveState.Unopened -> {
                val sink = try {
                    openSink(sampleRate)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    state = TakeArchiveState.Failed
                    return
                }
                state = TakeArchiveState.Open(sink)
                writeIntoOpen(sink, pcm)
            }
            is TakeArchiveState.Open -> writeIntoOpen(current.sink, pcm)
            TakeArchiveState.Failed, is TakeArchiveState.Closed -> Unit
        }
    }

    fun close(): AudioCapture? = when (val current = state) {
        is TakeArchiveState.Closed -> current.capture
        TakeArchiveState.Unopened, TakeArchiveState.Failed -> {
            state = TakeArchiveState.Closed(null)
            null
        }
        is TakeArchiveState.Open -> {
            val closed = closeSinkSafely(current.sink)
            state = TakeArchiveState.Closed(closed)
            closed
        }
    }

    private fun writeIntoOpen(sink: AudioSink, pcm: ShortArray) {
        try {
            sink.write(pcm)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state = TakeArchiveState.Failed
            closeSinkSafely(sink)
        }
    }

    private fun closeSinkSafely(sink: AudioSink): AudioCapture? = try {
        sink.close()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
