package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.dictation.AudioArchive
import dev.local.ghostterm.core.dictation.AudioCapture
import dev.local.ghostterm.core.dictation.AudioSink
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Keeps emitted recording chunks as raw mono PCM16 at the rate the microphone opened. Each engine
 * resamples to the rate it needs, so the archive records exactly what the device captured and can
 * be replayed through any engine.
 */
internal class DictationAudio(private val directory: File) : AudioArchive {
    override fun open(recordingId: String, sampleRate: Int): AudioSink {
        directory.mkdirs()
        val file = File(directory, "$recordingId.pcm")
        return try {
            PcmSink(file, sampleRate)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }
}

private class PcmSink(private val file: File, private val sampleRate: Int) : AudioSink {
    private val output = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
    private var scratch = ByteArray(0)
    private var bytes = 0L
    private var failed = false

    override fun write(pcm: ShortArray) {
        val needed = pcm.size * 2
        if (scratch.size < needed) scratch = ByteArray(needed)
        var at = 0
        for (sample in pcm) {
            scratch[at++] = (sample.toInt() and 0xFF).toByte()
            scratch[at++] = (sample.toInt() shr 8).toByte()
        }
        try {
            output.write(scratch, 0, needed)
            bytes += needed
        } catch (error: Exception) {
            failed = true
            throw error
        }
    }

    override fun close(): AudioCapture? {
        val closed = runCatching { output.close() }
        if (failed || closed.isFailure || bytes == 0L || file.length() != bytes) {
            file.delete()
            return null
        }
        return AudioCapture(file.name, sampleRate, bytes * 1_000 / (2L * sampleRate))
    }
}
