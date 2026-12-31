package dev.local.ghostterm.runtime

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import dev.local.ghostterm.core.dictation.AudioArchive
import dev.local.ghostterm.core.dictation.AudioSink
import dev.local.ghostterm.core.dictation.PcmChunk
import dev.local.ghostterm.core.dictation.Recorder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class DictationRecorder(
    private val archive: AudioArchive,
    private val io: CoroutineDispatcher,
) : Recorder {
    private companion object {
        const val MAX_SECONDS = 120
    }

    private val microphone = Mutex()

    override fun audio(recordingId: String, sampleRate: Int): AudioSink = archive.open(recordingId, sampleRate)

    override suspend fun record(
        shouldStop: () -> Boolean,
        onChunk: (PcmChunk) -> Unit,
        onStarted: () -> Unit,
    ): Unit = withContext(io) {
        microphone.withLock {
            val input = checkNotNull(sequenceOf(16_000, 48_000, 44_100).firstNotNullOfOrNull(::open)) {
                "The microphone could not be opened."
            }
            try {
                input.startRecording()
                check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The microphone could not start." }
                withContext(Dispatchers.Main) { onStarted() }
                val chunks = DictationChunks(input.sampleRate)
                val buffer = ShortArray(input.sampleRate / 50)
                val deadline = SystemClock.elapsedRealtime() + MAX_SECONDS * 1_000L
                while (!shouldStop() && SystemClock.elapsedRealtime() < deadline) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer, 0, minOf(buffer.size, chunks.remaining), AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0) { "Microphone capture stopped unexpectedly." }
                    if (count == 0) {
                        delay(10)
                    } else {
                        chunks.append(buffer, count)?.let { onChunk(PcmChunk(it, input.sampleRate)) }
                    }
                }
                chunks.finish()?.let { onChunk(PcmChunk(it, input.sampleRate)) }
            } finally {
                try {
                    if (input.recordingState == AudioRecord.RECORDSTATE_RECORDING) input.stop()
                } finally {
                    input.release()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(rate: Int): AudioRecord? {
        val channels = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, channels, encoding)
        if (minimum <= 0) return null
        val input = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channels, encoding, minimum * 2)
        if (input.state == AudioRecord.STATE_INITIALIZED) return input
        input.release()
        return null
    }
}
