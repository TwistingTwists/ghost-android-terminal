package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object MiskalNative {
    init { System.loadLibrary("ghostterm") }
    external fun open(model: String, tokenizer: String, options: String): Long
    external fun transcribe(handle: Long, pcm: ShortArray, sampleRate: Int): ByteArray
    external fun close(handle: Long)
}

/**
 * The registry keeps visibility true until the last take releases its hold.
 *
 *     Closed --[visible preload or decode]--> Open --[hidden, decode finished]--> Closed
 *     Closed --[load failed]--> Closed
 *
 * Opening, decoding and closing share one lock. A queued close rechecks visibility in case
 * another take acquired the model while the old take was finishing.
 */
internal class MiskalModel(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val open: suspend () -> Session,
) : DictationModel {
    interface Session : AutoCloseable {
        fun transcribe(pcm: ShortArray, sampleRate: Int): String
    }

    override val installation = MutableStateFlow<ModelInstallation>(ModelInstallation.Installed).asStateFlow()
    override fun install(source: Uri?) = Unit
    override fun cancelInstall() = Unit
    override fun dismissFailure() = Unit

    private val lock = Mutex()
    @Volatile private var visible = false
    private var session: Session? = null

    override fun setVisible(visible: Boolean) {
        this.visible = visible
        if (visible) return
        scope.launch(ioDispatcher) {
            lock.withLock {
                if (!this@MiskalModel.visible) {
                    val current = session
                    session = null
                    current?.close()
                }
            }
        }
    }

    private suspend fun sessionLocked(): Session = session ?: open().also { session = it }

    override fun preload() {
        scope.launch(ioDispatcher) {
            lock.withLock {
                if (!visible) return@withLock
                try {
                    sessionLocked()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The first chunk retries and reports a persistent error through the controller.
                }
            }
        }
    }

    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = withContext(ioDispatcher) {
        lock.withLock {
            ensureVisible()
            val current = sessionLocked()
            ensureVisible()
            val text = current.transcribe(pcm, sampleRate)
            ensureVisible()
            text
        }
    }

    private suspend fun ensureVisible() {
        currentCoroutineContext().ensureActive()
        if (!visible) throw CancellationException("Dictation is no longer visible.")
    }
}

/** One verified private copy per process. The decoder takes paths, not asset streams. */
internal class BundledMiskal(private val context: Context) {
    private val directory = File(context.noBackupFilesDir, "miskal-en-lm")
    private val model = File(directory, "miskal-en.fry")
    private val tokenizer = File(directory, "spm-en-1024-v1.model")
    private val lm = File(directory, "miskal-en-lm.tlm")
    private var prepared = false

    private suspend fun extract(file: File, bytes: Long, hash: String) {
        file.delete()
        VerifiedCopy(bytes, hash).stage(VerifiedCopy.Source.Local { context.assets.open("miskal/${file.name}") }, file)
    }

    suspend fun open(): MiskalModel.Session {
        if (!prepared) {
            check(directory.isDirectory || directory.mkdirs()) { "Could not prepare Miskal EN-LM." }
            extract(model, 5_854_208, "4e33219daf775b16fc2ea7decd5d8c689e833d67d9ad525382e9876e75b1030e")
            extract(tokenizer, 15_934, "277660be595c3c99abecbcc7b5375507920cf76a6a6d7f765389cd3331f74d4f")
            extract(lm, 1_881_486, "f1fb40d83faffa30197b8da262674967e274bce09cd88d2cea32729e2ae0053f")
        }
        val options = JSONObject().put("preset", "en").put("lm", lm.absolutePath).put("threads", 3)
        currentCoroutineContext().ensureActive()
        prepared = false
        val handle = MiskalNative.open(model.absolutePath, tokenizer.absolutePath, options.toString())
        check(handle != 0L) { "Could not load Miskal EN-LM." }
        prepared = true
        return object : MiskalModel.Session {
            override fun transcribe(pcm: ShortArray, sampleRate: Int): String =
                MiskalNative.transcribe(handle, pcm, sampleRate).decodeToString()

            override fun close() = MiskalNative.close(handle)
        }
    }
}
