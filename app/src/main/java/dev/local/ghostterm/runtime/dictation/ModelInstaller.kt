package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.core.dictation.Transcriber
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface ModelInstallation {
    data object Absent : ModelInstallation
    data class Installing(val stage: String, val bytes: Long = 0, val total: Long? = null) : ModelInstallation
    data object Installed : ModelInstallation
    data class Failed(val message: String) : ModelInstallation
}

internal interface DictationModel : Transcriber {
    val installation: StateFlow<ModelInstallation>
    fun install(source: Uri? = null)
    fun cancelInstall()
    fun dismissFailure()

    /**
     * Tells the model whether the terminal is on screen. A model closes its native engine when
     * the app goes to the background and may reopen it on the next take. Models that do not keep
     * a native engine open can leave this alone.
     */
    fun setVisible(visible: Boolean) = Unit
}

/** Each engine owns a private scratch directory and decides how to activate its verified file. */
internal class ModelInstaller(
    private val context: Context,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    private val label: String,
    private val staging: File,
    private val fileName: String,
    private val url: String,
    private val copy: VerifiedCopy,
    private val installed: () -> Boolean,
    private val activate: suspend (File) -> Unit,
) {
    private val partial = File(staging.parentFile, "${staging.name}.part")
    private val runner = SingleFlight(scope, ioDispatcher)
    private val state = MutableStateFlow<ModelInstallation>(
        if (installed()) ModelInstallation.Installed else ModelInstallation.Absent,
    )
    val installation = state.asStateFlow()

    /**
     *     Absent or Failed -> Installing -> Installed
     *                            |    +--[error]--> Failed
     *                            +--[cancel]--> Absent
     *
     * Hiding the dialog has no effect. HTTPS retries reuse an incomplete prefix outside staging.
     * An engine may finish activation just as a cancellation arrives. Its installed file wins.
     */
    @Synchronized fun install(uri: Uri?) {
        if (state.value is ModelInstallation.Installing || state.value == ModelInstallation.Installed) return
        val stage = if (uri == null) "Downloading $label" else "Reading $label"
        var result: ModelInstallation = ModelInstallation.Absent
        runner.launch(
            onStart = { state.value = ModelInstallation.Installing(stage, total = copy.bytes) },
            onError = { result = ModelInstallation.Failed(it.message ?: "Could not install $label.") },
            onFinish = { state.value = if (installed()) ModelInstallation.Installed else result },
        ) {
            io {
                val source = if (uri == null) VerifiedCopy.Source.Https(url, partial) else VerifiedCopy.Source.Local {
                    checkNotNull(context.contentResolver.openInputStream(uri)) { "Could not open the $label model." }
                }
                if (staging.exists()) check(staging.deleteRecursively()) {
                    "Could not clear an interrupted $label download."
                }
                check(staging.mkdirs()) { "Could not prepare the $label download." }
                try {
                    val file = File(staging, fileName)
                    copy.stage(source, file) { state.value = ModelInstallation.Installing(stage, it, copy.bytes) }
                    currentCoroutineContext().ensureActive()
                    state.value = ModelInstallation.Installing("Installing $label")
                    activate(file)
                    partial.delete()
                } finally {
                    staging.deleteRecursively()
                }
            }
        }
    }

    fun cancel() = runner.cancel()

    @Synchronized fun dismissFailure() {
        if (state.value is ModelInstallation.Failed) state.value = ModelInstallation.Absent
    }
}
