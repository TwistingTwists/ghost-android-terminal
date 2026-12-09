package dev.local.ghostterm.core.dictation

/** Where one recording's samples were kept, relative to the app's dictation archive. */
data class AudioCapture(val file: String, val sampleRate: Int, val durationMillis: Long)

/** The audio kept for one recording: append samples as they arrive, then close once. */
interface AudioSink {
    fun write(pcm: ShortArray)

    /** Closes the archive and returns its capture only if all samples were saved. */
    fun close(): AudioCapture?

    companion object {
        val Discard: AudioSink = object : AudioSink {
            override fun write(pcm: ShortArray) = Unit
            override fun close(): AudioCapture? = null
        }
    }
}

/** Opens the archive a recorder writes into. The default keeps no audio. */
fun interface AudioArchive {
    fun open(recordingId: String, sampleRate: Int): AudioSink

    companion object {
        val None: AudioArchive = AudioArchive { _, _ -> AudioSink.Discard }
    }
}
