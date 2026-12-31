package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** A corrections store that records every save and hands them out in order. */
internal class TestCorrections(private val aliases: List<DictationAlias> = emptyList()) : Corrections {
    var failSave = false
    val saved = mutableListOf<DictationCorrection>()
    private val pending = Channel<DictationCorrection>(Channel.UNLIMITED)

    suspend fun next(): DictationCorrection = withTimeout(2_000) { pending.receive() }

    override suspend fun aliases() = aliases

    override suspend fun saveCorrection(correction: DictationCorrection) {
        check(!failSave) { "Database unavailable." }
        saved += correction
        pending.trySend(correction)
    }
}

internal suspend fun DictationController.awaitReadyReview(): DictationState.Review =
    state.filterIsInstance<DictationState.Review>().first { it.tail == ReviewTail.Ready }

internal val oneChunk = Recorder { _, emit, started ->
    started()
    emit(PcmChunk(shortArrayOf(1), 16_000))
}

internal class TestArchive : AudioArchive {
    var samples = 0
    var capture: AudioCapture? = null

    override fun open(recordingId: String, sampleRate: Int): AudioSink = object : AudioSink {
        override fun write(pcm: ShortArray) {
            samples += pcm.size
        }

        override fun close(): AudioCapture {
            val kept = AudioCapture("$recordingId.pcm", sampleRate, samples * 1_000L / sampleRate)
            capture = kept
            return kept
        }
    }
}
