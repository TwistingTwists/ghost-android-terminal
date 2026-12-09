package dev.local.ghostterm.runtime

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object DictationRecorder {
    data class Recording(val pcm: ShortArray, val sampleRate: Int, val finalSpan: DictationAudioSpan)
    data class Preview(val pcm: ShortArray, val sampleRate: Int, val span: DictationAudioSpan)

    private const val MAX_SECONDS = 60
    private val microphone = Mutex()

    suspend fun record(
        shouldStop: () -> Boolean,
        onPreview: (Preview) -> Unit,
        onStarted: () -> Unit,
    ): Recording = withContext(Dispatchers.IO) {
        markDictation("record_worker")
        microphone.withLock {
            markDictation("capture_open_begin")
            val input = checkNotNull(sequenceOf(16_000, 48_000, 44_100).firstNotNullOfOrNull(::open)) {
                "The microphone could not be opened."
            }
            markDictation("capture_open_end")
            try {
                input.startRecording()
                markDictation("audio_started")
                check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "The microphone could not start." }
                withContext(Dispatchers.Main) { onStarted() }
                val samples = ShortArray(input.sampleRate * MAX_SECONDS)
                val chunk = ShortArray(input.sampleRate / 50)
                val windows = DictationPreviewWindows(input.sampleRate)
                val deadline = SystemClock.elapsedRealtime() + MAX_SECONDS * 1_000L
                var size = 0
                var hadSignal = false
                while (size < samples.size && !shouldStop() && SystemClock.elapsedRealtime() < deadline) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(chunk, 0, minOf(chunk.size, samples.size - size), AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0) { "Microphone capture stopped unexpectedly." }
                    if (count > 0 && size == 0) markDictation("first_pcm")
                    if (!hadSignal && (0 until count).any { chunk[it] != 0.toShort() }) {
                        hadSignal = true
                        markDictation("first_nonzero_pcm")
                    }
                    chunk.copyInto(samples, size, endIndex = count)
                    size += count
                    windows.capture(chunk, count, size)?.let { span ->
                        onPreview(Preview(samples.copyOfRange(span.start, span.end), input.sampleRate, span))
                    }
                    if (count == 0) delay(10)
                }
                markDictation("pcm_final frames=$size rate=${input.sampleRate} quiet_ms=${windows.quietMillis(size)} quiet_rms=${windows.quietRms()}")
                Recording(samples.copyOf(size), input.sampleRate, windows.finalSpan(size))
            } finally {
                try {
                    if (input.recordingState == AudioRecord.RECORDSTATE_RECORDING) input.stop()
                } finally {
                    input.release()
                    markDictation("recorder_released")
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
