package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.dictation.AudioArchive
import dev.local.ghostterm.core.dictation.AudioCapture
import dev.local.ghostterm.core.dictation.AudioSink
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Keeps every recording as raw mono PCM16 at the rate the microphone opened, which is the sample
 * Phonon 2.5 consumed: it resamples anything above 16 kHz itself and reads 16-bit mono in.
 */
internal class DictationAudio(private val directory: File) : AudioArchive {
    override fun open(recordingId: String, sampleRate: Int): AudioSink {
        directory.mkdirs()
        return PcmSink(File(directory, "$recordingId.pcm"), sampleRate)
    }
}

private class PcmSink(private val file: File, private val sampleRate: Int) : AudioSink {
    private val output = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
    private var scratch = ByteArray(0)
    private var bytes = 0L

    override fun write(pcm: ShortArray) {
        val needed = pcm.size * 2
        if (scratch.size < needed) scratch = ByteArray(needed)
        var at = 0
        for (sample in pcm) {
            scratch[at++] = (sample.toInt() and 0xFF).toByte()
            scratch[at++] = (sample.toInt() shr 8).toByte()
        }
        output.write(scratch, 0, needed)
        bytes += needed
    }

    override fun close(): AudioCapture? {
        runCatching { output.close() }
        if (bytes == 0L) {
            file.delete()
            return null
        }
        return AudioCapture(file.name, sampleRate, bytes * 1_000 / (2L * sampleRate))
    }
}
