package dev.local.ghostterm.runtime.dictation

import android.content.Context
import android.net.Uri
import android.os.Build
import dev.local.ghostterm.core.dictation.DictationEngineTag
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.core.dictation.Transcriber
import dev.local.ghostterm.core.dictation.resolveDictationLanguage
import dev.local.ghostterm.runtime.BundledMiskal
import dev.local.ghostterm.runtime.DictationModel
import dev.local.ghostterm.runtime.MiskalModel
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.PhononModel
import dev.local.ghostterm.runtime.TinyAsrInstallation
import dev.local.ghostterm.runtime.TinyAsrModel
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** What the settings screen and the microphone dialogs call one speech engine. */
internal data class DictationEngineInfo(
    val id: String,
    val label: String,
    val shortLabel: String,
    val summary: String,
    /** Optional engines can be selected only when their weights are available. */
    val optional: Boolean,
    /** The download size, shown on the action that starts the download. */
    val downloadSize: String? = null,
    val supportsLocalFile: Boolean = true,
) {
    val setupMessage: String get() = "Download $label to transcribe speech on this device."

    val setupTitle: String get() = "Set up $label"
    val installFailedTitle: String get() = "Could not install $label"
    val downloadAction: String get() = downloadSize?.let { "Download $it" } ?: "Download"
    val retryAction: String get() = downloadSize?.let { "Retry $it" } ?: "Retry"
}

internal data class DictationEngine(
    val info: DictationEngineInfo,
    val model: DictationModel,
)

/**
 * The shipped engines. Phonon is the default everywhere; optional engines require verified weights.
 */
internal object DictationEngineCatalog {
    const val PhononId = "phonon"

    val phonon = DictationEngineInfo(
        id = PhononId,
        label = "Phonon 2.5",
        shortLabel = "Phonon",
        summary = "Offline default. English-only or multilingual.",
        optional = false,
        downloadSize = "183 MB",
    )

    val tinyAsr = DictationEngineInfo(
        id = "tinyasr-en",
        label = "TinyASR English",
        shortLabel = "TinyASR",
        summary = "English only. Live offline preview with a second pass when you stop.",
        optional = true,
        downloadSize = "35.3 MB",
        supportsLocalFile = false,
    )

    val miskal = DictationEngineInfo(
        id = "miskal-en-lm",
        label = "Miskal EN-LM",
        shortLabel = "Miskal",
        summary = "English only. Runs offline on the CPU without a download.",
        optional = true,
    )
}

/**
 * Resolves which engine a take should use.
 *
 * Phonon is the fallback and is always selectable, because the first-use flow can install it.
 * An optional engine only becomes active when the user selected it *and* it is ready on disk; a
 * saved optional choice that is no longer installed falls back instead of breaking dictation.
 */
internal fun resolveDictationEngine(
    preferred: String?,
    ready: Set<String>,
    known: Set<String>,
    fallback: String = DictationEngineCatalog.PhononId,
): String = when {
    preferred == null -> fallback
    preferred == fallback -> preferred
    preferred in known && preferred in ready -> preferred
    else -> fallback
}

/** Whether the settings row may switch to [info] with the installation it has right now. */
internal fun canSelectDictationEngine(info: DictationEngineInfo, installed: Boolean): Boolean =
    !info.optional || installed

internal enum class PhononBackend(val preference: String) {
    Cpp("cpp"),
    Zig("zig"),
}

/**
 * Owns the engines, the saved choice and each take's hold on its engine.
 *
 *     Closed --[visible and selected, or held]--> Open
 *     Closed <--[hidden or deselected, no holds]-- Open
 *     Cpp <--[select while no Phonon take is held, Android 10+]--> Zig
 *     Either --[first Phonon hold]--> Locked --[last release]--> Same backend
 *
 * An engine finishes the final chunk even when the app backgrounds. Installation failures
 * leave the previous choice available for the next recording.
 */
internal class DictationEngines(
    val engines: List<DictationEngine>,
    private val scope: CoroutineScope,
    private val readPreference: () -> String? = { null },
    private val writePreference: (String) -> Unit = {},
    private val readLanguage: () -> String? = { null },
    private val writeLanguage: (String) -> Unit = {},
    private val onLanguageApplied: (DictationLanguage) -> Unit = {},
    val zigSupported: Boolean = false,
    savedBackend: String? = null,
    private val writeBackend: (String) -> Unit = {},
    private val setZigEnabled: (Boolean) -> Unit = {},
) {
    internal companion object {
        const val PREFERENCES = "dictation-engines"
        const val PREFERENCE_ENGINE = "engine"
        const val PREFERENCE_BACKEND = "phonon_backend"
        const val PREFERENCE_LANGUAGE = "phonon_language"
    }

    init {
        require(engines.map { it.info.id }.distinct().size == engines.size) {
            "Dictation engines need distinct ids."
        }
    }

    val phonon: DictationEngine = engines.first { it.info.id == DictationEngineCatalog.PhononId }

    private val knownIds: Set<String> = engines.mapTo(mutableSetOf()) { it.info.id }
    private val visible = MutableStateFlow(false)
    private val lock = Any()
    private val held = mutableMapOf<String, Int>()
    private val opened = mutableMapOf<String, Boolean>()

    /** The engine the next take uses: the saved choice when it is ready, otherwise Phonon. */
    private val activeState = MutableStateFlow(effective(readPreference()?.takeIf { it in knownIds }))
    val active: StateFlow<DictationEngine> = activeState.asStateFlow()

    private val backendState = MutableStateFlow(
        if (zigSupported && savedBackend == PhononBackend.Zig.preference) PhononBackend.Zig else PhononBackend.Cpp,
    )
    val phononBackend: StateFlow<PhononBackend> = backendState.asStateFlow()
    private val phononHeldState = MutableStateFlow(false)
    val phononHeld: StateFlow<Boolean> = phononHeldState.asStateFlow()

    /** Language mode for Phonon 2.5 decoding, defaulting to English-only. */
    private val languageState = MutableStateFlow(resolveDictationLanguage(readLanguage()))
    val phononLanguage: StateFlow<DictationLanguage> = languageState.asStateFlow()

    init {
        synchronized(lock) {
            setZigEnabled(backendState.value == PhononBackend.Zig)
            // Make the default (or a repaired saved choice) explicit on disk so a restart and the
            // device-side checks see the same value the terminal is already using.
            if (readPreference() !in knownIds) writePreference(activeState.value.info.id)
            if (readLanguage() != languageState.value.configName) {
                writeLanguage(languageState.value.configName)
            }
        }
        scope.launch {
            combine(engines.map { it.model.installation }) { Unit }.collect {
                synchronized(lock) { reconcileLocked() }
            }
        }
    }

    /**
     * The engine a new take latches, plus a hold that keeps it visible until the take releases it.
     * A selection made while that take is running can open the new engine without hiding the one
     * that is still transcribing.
     */
    fun transcriber(): Transcriber {
        val engine = synchronized(lock) {
            val chosen = effective(activeState.value.info.id)
            holdLocked(chosen.info.id)
            chosen
        }
        val tag = DictationEngineTag(engine.info.id, engine.info.shortLabel, engine.info.optional)
        return HeldTranscriber(tag, engine.model) {
            synchronized(lock) { releaseLocked(engine.info.id) }
        }
    }

    /**
     * Switches engines when the choice is allowed. Phonon is always allowed; an optional engine
     * only after it is installed. Returns false when the request was ignored.
     */
    fun select(id: String): Boolean = synchronized(lock) {
        val chosen = engines.firstOrNull { it.info.id == id } ?: return@synchronized false
        if (!usable(chosen)) return@synchronized false
        // Update the visible choice before returning so the settings row never shows the old one.
        activeState.value = chosen
        writePreference(id)
        // The old engine stays visible while a take still holds it; this only opens the new one.
        applyVisibilityLocked()
        true
    }

    /** Back to the shipped engine, for a failure dialog that must leave dictation working. */
    fun useDefault(): Boolean = select(DictationEngineCatalog.PhononId)

    /** A take may still be finishing on Phonon behind a newly selected engine. */
    fun selectPhononBackend(backend: PhononBackend): Boolean = synchronized(lock) {
        if (backend == backendState.value) return@synchronized true
        if (DictationEngineCatalog.PhononId in held) return@synchronized false
        if (backend == PhononBackend.Zig && !zigSupported) return@synchronized false
        // SharedPreferences.apply and the model flag are nonblocking. No native work under lock.
        writeBackend(backend.preference)
        setZigEnabled(backend == PhononBackend.Zig)
        backendState.value = backend
        true
    }

    /** Sets Phonon 2.5's decoding language mode for the next dictation take. */
    fun setPhononLanguage(language: DictationLanguage) {
        // Persist outside `lock` so disk I/O never deadlocks with file watchers and failures leave state untouched.
        writeLanguage(language.configName)
        synchronized(lock) {
            val resolved = readLanguage()?.let(::resolveDictationLanguage) ?: language
            languageState.value = resolved
            onLanguageApplied(resolved)
        }
    }

    /** Applies an external language update (for example from `dictation.toml`) without rewriting disk. */
    fun syncPhononLanguage(language: DictationLanguage) = synchronized(lock) {
        languageState.value = language
        onLanguageApplied(language)
    }

    fun install(id: String, source: Uri? = null) = engine(id).model.install(source)

    fun cancelInstall(id: String) = engine(id).model.cancelInstall()

    fun dismissFailure(id: String) = engine(id).model.dismissFailure()

    fun setVisible(visible: Boolean) = synchronized(lock) {
        this.visible.value = visible
        applyVisibilityLocked()
    }

    private fun engine(id: String): DictationEngine = engines.first { it.info.id == id }

    private fun usable(engine: DictationEngine): Boolean =
        !engine.info.optional || engine.model.installation.value == ModelInstallation.Installed

    private fun effective(id: String?): DictationEngine =
        engines.firstOrNull { it.info.id == id }?.takeIf(::usable) ?: phonon

    /**
     * Selection, installation fallback and visibility all change under [lock], so a background
     * installation update cannot overwrite a newer tap and two visibility passes cannot interleave.
     */
    private fun reconcileLocked() {
        // Reinstalling an optional engine still requires an explicit selection.
        val resolved = effective(activeState.value.info.id)
        if (resolved != activeState.value) {
            activeState.value = resolved
            writePreference(resolved.info.id)
        }
        applyVisibilityLocked()
    }

    private fun holdLocked(id: String) {
        held[id] = (held[id] ?: 0) + 1
        applyVisibilityLocked()
    }

    private fun releaseLocked(id: String) {
        val remaining = (held[id] ?: 0) - 1
        if (remaining > 0) held[id] = remaining else held.remove(id)
        applyVisibilityLocked()
    }

    /**
     * Opens the selected engine and every engine a take still holds, and closes the rest. The
     * bookkeeping makes repeated selection updates cheap for a model whose visibility is costly.
     */
    private fun applyVisibilityLocked() {
        phononHeldState.value = DictationEngineCatalog.PhononId in held
        val shown = visible.value
        val activeId = effective(activeState.value.info.id).info.id
        for (engine in engines) {
            val open = (shown && engine.info.id == activeId) || engine.info.id in held
            if (opened[engine.info.id] == open) continue
            opened[engine.info.id] = open
            engine.model.setVisible(open)
        }
    }
}

/** One take's hold on an engine. Release is idempotent because cancel and completion can race. */
private class HeldTranscriber(
    override val engine: DictationEngineTag,
    private val model: DictationModel,
    private val onRelease: () -> Unit,
) : Transcriber {
    private val released = AtomicBoolean()

    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String =
        model.transcribe(pcm, sampleRate)

    override fun preload() = model.preload()
    override fun openStream() = model.openStream()

    override fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/** The production graph: available models and their saved choice in app preferences. */
internal fun newDictationEngines(
    context: Context,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    readLanguageConfig: (() -> String?)? = null,
    writeLanguageConfig: ((DictationLanguage) -> Unit)? = null,
    observeLanguageConfig: StateFlow<DictationLanguage>? = null,
): DictationEngines {
    scope.launch(ioDispatcher) { removeRetiredDictationWeights(context.noBackupFilesDir) }
    val preferences = context.getSharedPreferences(
        DictationEngines.PREFERENCES,
        Context.MODE_PRIVATE,
    )
    val initial = resolveDictationLanguage(
        readLanguageConfig?.invoke() ?: preferences.getString(DictationEngines.PREFERENCE_LANGUAGE, null),
    )
    val language = AtomicReference(initial)
    val phonon = PhononModel(
        context,
        scope,
        ioDispatcher,
        englishOnly = { language.get() == DictationLanguage.English },
    )
    val tinyAsr = TinyAsrModel(TinyAsrInstallation(context, scope, ioDispatcher), scope, ioDispatcher)
    val engines = DictationEngines(
        engines = listOf(
            DictationEngine(DictationEngineCatalog.phonon, phonon),
            DictationEngine(DictationEngineCatalog.miskal, MiskalModel(scope, ioDispatcher, BundledMiskal(context)::open)),
            DictationEngine(DictationEngineCatalog.tinyAsr, tinyAsr),
        ),
        scope = scope,
        zigSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        savedBackend = preferences.all[DictationEngines.PREFERENCE_BACKEND] as? String,
        writeBackend = { preferences.edit().putString(DictationEngines.PREFERENCE_BACKEND, it).apply() },
        setZigEnabled = phonon::setZigEnabled,
        readPreference = { preferences.getString(DictationEngines.PREFERENCE_ENGINE, null) },
        writePreference = { preferences.edit().putString(DictationEngines.PREFERENCE_ENGINE, it).apply() },
        readLanguage = { readLanguageConfig?.invoke() ?: preferences.getString(DictationEngines.PREFERENCE_LANGUAGE, null) },
        writeLanguage = { saved ->
            val resolved = resolveDictationLanguage(saved)
            writeLanguageConfig?.invoke(resolved)
            preferences.edit().putString(DictationEngines.PREFERENCE_LANGUAGE, resolved.configName).apply()
        },
        onLanguageApplied = { resolved ->
            language.set(resolved)
            preferences.edit().putString(DictationEngines.PREFERENCE_LANGUAGE, resolved.configName).apply()
        },
    )
    if (observeLanguageConfig != null) {
        scope.launch {
            observeLanguageConfig.collect { engines.syncPhononLanguage(it) }
        }
    }
    return engines
}

/** Best-effort upgrade cleanup. Leave unrelated files and user-selected source archives alone. */
internal fun removeRetiredDictationWeights(root: File) {
    for ((id, name) in listOf("whistle" to "whistle.cact", "cohere-nano-redux" to "cohere-nano-redux.bin")) {
        for (directory in listOf(File(root, "$id-v1"), File(root, "$id-download"))) {
            File(directory, name).delete()
            directory.delete()
        }
        File(root, "$id-download.part").delete()
    }
}
