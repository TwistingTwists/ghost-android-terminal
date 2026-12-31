package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.io.VerifiedCopy
import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 *     Absent / Failed -> Installing --[verified pair renamed]--> Installed
 *                            |--[cancel before rename]--------> Absent
 *                            +--[error]-----------------------> Failed
 *
 * Only the versioned directory is visible to inference. A cancellation racing the
 * rename observes the installed pair if activation already completed.
 */
internal class TinyAsrInstallation(
    private val root: File,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    private val recognizer: Asset,
    private val detector: Asset,
) {
    constructor(context: Context, scope: CoroutineScope, ioDispatcher: CoroutineDispatcher) : this(
        context.noBackupFilesDir, scope, ioDispatcher,
        Asset(
            "en-ru-uk.tzf", 38_257_705L,
            VerifiedCopy(33_400_935L, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
        ),
        Asset(
            "silero_vad.onnx", 2_204_103L,
            VerifiedCopy(1_936_861L, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
        ),
    )

    private companion object {
        const val BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/" +
            "0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/"
    }

    internal class Asset(
        val name: String,
        val size: Long,
        val copy: VerifiedCopy,
        val source: (File) -> VerifiedCopy.Source = { VerifiedCopy.Source.Https("$BASE$name.gz", it) },
    )

    private val destination = File(root, "tinyasr-en-v1")
    val asr = File(destination, recognizer.name)
    val vad = File(destination, detector.name)
    private val total = detector.copy.bytes + recognizer.copy.bytes
    private val runner = SingleFlight(scope, ioDispatcher)
    private val state = MutableStateFlow<ModelInstallation>(
        if (installed()) ModelInstallation.Installed else ModelInstallation.Absent,
    )
    val installation = state.asStateFlow()

    private fun installed() = asr.isFile && asr.length() == recognizer.size &&
        vad.isFile && vad.length() == detector.size

    @Synchronized fun install(source: Uri?) {
        if (source != null || state.value is ModelInstallation.Installing || state.value == ModelInstallation.Installed) return
        var result: ModelInstallation = ModelInstallation.Absent
        runner.launch(
            onStart = { state.value = ModelInstallation.Installing("Downloading TinyASR", total = total) },
            onError = { result = ModelInstallation.Failed(it.message ?: "Could not install TinyASR.") },
            onFinish = { state.value = if (installed()) ModelInstallation.Installed else result },
        ) {
            io { installPair() }
        }
    }

    fun cancelInstall() = runner.cancel()

    @Synchronized fun dismissFailure() {
        if (state.value is ModelInstallation.Failed) state.value = ModelInstallation.Absent
    }

    private suspend fun installPair() {
        val staging = File(root, "tinyasr-en-v1-download")
        check(staging.deleteRecursively() && staging.mkdirs()) { "Could not prepare the TinyASR download." }
        try {
            // Download the smaller file first to minimize repeat work on a retry.
            var completed = 0L
            for (asset in listOf(detector, recognizer)) {
                val archive = File(staging, "${asset.name}.gz")
                val partial = File(root, "tinyasr-en-v1-${asset.name}.part")
                asset.copy.stage(asset.source(partial), archive) {
                    state.value = ModelInstallation.Installing("Downloading TinyASR", completed + it, total)
                }
                completed += asset.copy.bytes
                if (completed == total) state.value = ModelInstallation.Installing("Installing TinyASR", completed, total)
                unpack(archive, File(staging, asset.name), asset.size)
                check(archive.delete()) { "Could not remove the TinyASR archive." }
            }
            currentCoroutineContext().ensureActive()
            check(destination.deleteRecursively() && staging.renameTo(destination)) { "Could not activate TinyASR." }
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun unpack(archive: File, target: File, expected: Long) {
        val buffer = ByteArray(65_536)
        GZIPInputStream(archive.inputStream().buffered()).use { input ->
            target.outputStream().use { output ->
                var remaining = expected
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    remaining -= count
                    check(remaining >= 0) { "Unexpected TinyASR model size." }
                    output.write(buffer, 0, count)
                }
                check(remaining == 0L) { "Incomplete TinyASR model." }
            }
        }
    }
}
