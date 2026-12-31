package dev.local.ghostterm.runtime

import android.net.Uri
import dev.local.ghostterm.core.dictation.TranscriptionStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object TinyAsrNative {
    init { System.loadLibrary("ghosttinyasr") }
    external fun open(asr: String, vad: String): Long
    external fun close(model: Long)
    external fun start(model: Long): Long
    external fun push(session: Long, pcm: FloatArray): ByteArray
    external fun stop(session: Long)
    external fun finalPass(model: Long, pcm: FloatArray): ByteArray
}

/**
 *     Cold --[first audio]--> Warm --[hidden with no live sessions]--> Cold
 *     New --[first audio]--> Streaming --[finish]--> Finished
 *     New / Streaming / Finished --[close, including cancellation]--> Closed
 *
 * The registry keeps a selected model warm. A stream independently pins its model
 * until the native session is freed, even when cancellation races an engine switch.
 * Native calls and handle changes share one lock, never held by the UI.
 */
internal class TinyAsrModel(
    private val files: TinyAsrInstallation,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) : DictationModel {
    override val installation = files.installation
    override fun install(source: Uri?) = files.install(source)
    override fun cancelInstall() = files.cancelInstall()
    override fun dismissFailure() = files.dismissFailure()

    private val lock = Mutex()
    private var model = 0L
    private var sessions = 0
    @Volatile private var visible = false

    override fun setVisible(visible: Boolean) {
        this.visible = visible
        if (!visible) scope.launch(io) { lock.withLock { closeIfIdle() } }
    }

    private fun closeIfIdle() {
        if (!visible && sessions == 0 && model != 0L) {
            TinyAsrNative.close(model)
            model = 0L
        }
    }

    private fun modelLocked(): Long {
        if (model == 0L) {
            check(installation.value == ModelInstallation.Installed) { "Download TinyASR English first." }
            model = TinyAsrNative.open(files.asr.path, files.vad.path)
        }
        return model
    }

    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = withContext(io) {
        val samples = TinyAsrAudio().convert(pcm, sampleRate)
        lock.withLock {
            try {
                tinyAsrText(TinyAsrNative.finalPass(modelLocked(), samples))
            } finally {
                closeIfIdle()
            }
        }
    }

    override fun openStream(): TranscriptionStream = Take()

    private inner class Take : TranscriptionStream {
        private val audio = TinyAsrAudio()
        private val preview = TinyAsrPreview()
        private var session = 0L
        private var ended = false

        override suspend fun push(pcm: ShortArray, sampleRate: Int): String? = withContext(io) {
            lock.withLock {
                check(!ended)
                val frame = audio.append(pcm, sampleRate)
                if (frame.isEmpty()) return@withLock null
                if (session == 0L) {
                    session = TinyAsrNative.start(modelLocked())
                    sessions++
                }
                preview.update(TinyAsrNative.push(session, frame))
            }
        }

        override suspend fun finish(): String = withContext(io) {
            lock.withLock {
                check(!ended)
                ended = true
                if (session == 0L) return@withLock ""
                // Streaming hypotheses can change. Re-decode the entire take, including its tail.
                tinyAsrText(TinyAsrNative.finalPass(model, audio.recording()))
            }
        }

        override suspend fun close() = withContext(io) {
            lock.withLock {
                ended = true
                if (session != 0L) {
                    TinyAsrNative.stop(session)
                    session = 0L
                    sessions--
                }
                closeIfIdle()
            }
        }
    }
}
