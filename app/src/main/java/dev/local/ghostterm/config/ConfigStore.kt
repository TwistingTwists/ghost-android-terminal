package dev.local.ghostterm.config

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.local.ghostterm.core.config.DevicesConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The canonical file, handed to the guest as `~/.config/ghost-terminal/app/terminal.toml`. */
internal const val TERMINAL_CONFIG_FILE = "terminal.toml"

/** The canonical directory. The guest binds this directory, not the file, to survive replacement. */
internal const val TERMINAL_CONFIG_DIR = "config"

/** Where the app keeps its own copies. Outside the bound directory so the guest cannot edit them. */
private const val CONFIG_HISTORY_DIR = "config-history"

/**
 * The Android shell around [ConfigEngine].
 *
 * The engine owns validate-before-activate and the accepted history. This class adds the places
 * Android needs: the file watcher (the directory, so an editor, an import, `config.set` or the
 * guest replacing the file is one change), the content-resolver import/export, and the editor's
 * FileProvider URI. Every one of those paths still ends in the engine's single validation and
 * atomic replace.
 */
internal class ConfigStore(
    private val context: Context,
    directory: ConfigDirectory,
    codec: ConfigCodec = CoreConfigCodec,
    historyStore: ConfigHistory = ConfigHistory(File(context.filesDir, CONFIG_HISTORY_DIR)),
) {
    constructor(context: Context, scope: CoroutineScope, root: File, historyStore: ConfigHistory) :
        this(context, ConfigDirectory(scope, root), historyStore = historyStore)

    private val engine = ConfigEngine(
        files = directory.files(TERMINAL_CONFIG_FILE),
        codec = codec,
        historyStore = historyStore,
    )
    val file: File get() = engine.file

    init {
        directory.watch(file) { engine.reload() }
        engine.start()
    }

    fun observe(): StateFlow<ConfigState> = engine.observe()

    fun observeDeviceNames(): StateFlow<DevicesConfig> = engine.observeDeviceNames()

    fun state(): ConfigState = engine.state()

    /** Reads the file again. Called by the watcher and by the screen's Reload action. */
    fun reload(): ConfigState = engine.reload()

    /** Validates a staged candidate, or the current file, without changing anything. */
    fun validate(text: String? = null): ConfigValidation = engine.validate(text)

    fun set(key: String, valueLiteral: String): ConfigState = engine.set(key, valueLiteral)

    fun setDeviceName(deviceId: String, name: String?): ConfigState = engine.setDeviceName(deviceId, name)

    fun reset(): ConfigState = engine.reset()

    fun rollback(version: ConfigVersion): ConfigState = engine.rollback(version)

    fun importText(text: String): ConfigState = engine.importText(text)

    /** Reads a copy picked through the system file picker, then imports it. */
    fun importFrom(uri: Uri): ConfigState = engine.importText(readDocument(uri))

    fun exportTo(uri: Uri) {
        val bytes = state().text.toByteArray()
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalArgumentException("The chosen file could not be opened.")
        stream.use { it.write(bytes) }
    }

    /** A content URI for the editor and share sheets. The provider is declared in the manifest. */
    fun shareUri(): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    private fun readDocument(uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("The chosen file could not be opened.")
        return stream.use { it.bufferedReader().readText() }
    }
}
