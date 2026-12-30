package dev.local.ghostterm.launcher

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.system.Os
import dev.local.ghostterm.config.ConfigDirectory
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.config.TERMINAL_CONFIG_DIR
import dev.local.ghostterm.config.DictationConfigStore
import dev.local.ghostterm.config.TerminalAppearance
import dev.local.ghostterm.config.nightMode
import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.core.config.DictationConfig
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.resolveDictationLanguage
import dev.local.ghostterm.core.DistroStore
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.ForegroundPresence
import dev.local.ghostterm.core.PresenceSummary
import dev.local.ghostterm.core.SessionStore
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.distroRoot
import dev.local.ghostterm.link.DeviceNameStore
import dev.local.ghostterm.link.LinkLibrary
import dev.local.ghostterm.link.LinkLibraryOwner
import dev.local.ghostterm.io.AppDispatchers
import dev.local.ghostterm.io.DispatcherOwner
import dev.local.ghostterm.runtime.BackgroundServices
import dev.local.ghostterm.runtime.DictationAudio
import dev.local.ghostterm.runtime.DictationRecorder
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.LocalShells
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.runtime.ThemeNative
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.dictation.newDictationEngines
import dev.local.ghostterm.runtime.guestBootstrap
import dev.local.ghostterm.ui.terminal.LocalSessionWork
import dev.local.ghostterm.ui.terminal.TerminalServices
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private interface TerminalGraphOwner {
    val graph: TerminalGraph
}

internal val Context.terminalGraph: TerminalGraph
    get() = (applicationContext as? TerminalGraphOwner)?.graph
        ?: error("The application class does not provide a terminal graph.")

internal class TerminalGraph(context: Context, override val dispatchers: AppDispatchers = AppDispatchers()) : TerminalServices {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val distroDirectory = File(context.filesDir, "distros")
    val phoneStorage = PhoneStorage(context)

    // Created before any session can start: the canonical files must exist for the guest bind and
    // the bar, and the config watchers own every edit from here on.
    private val configDirectory = ConfigDirectory(scope, File(context.filesDir, TERMINAL_CONFIG_DIR))
    override val config = ConfigStore(context, configDirectory)
    override val lightTerminal =
        TerminalAppearance(config.observe(), nightMode(context), scope, apply = ThemeNative::setLight).light
    val dictationConfig: DictationConfigStore = DictationConfigStore(
        directory = configDirectory,
        seedConfig = {
            val prefs = context.getSharedPreferences(
                DictationEngines.PREFERENCES,
                Context.MODE_PRIVATE,
            )
            val savedLang = resolveDictationLanguage(
                prefs.getString(DictationEngines.PREFERENCE_LANGUAGE, null),
            )
            DictationConfig(language = savedLang, aliases = readLegacySqliteAliases(context))
        },
    )
    private val shells = LocalShells(context, { distroRoot(distroDirectory, it) }, phoneStorage)
    private val localDistros = DistroStore(distroDirectory, scope, guestBootstrap(shells), Os::chmod)
    val distros: Distros = localDistros
    private val deviceNames = object : DeviceNameStore {
        override val current get() = config.observeDeviceNames()
        override fun set(deviceId: String, name: String?) {
            config.setDeviceName(deviceId, name)
        }
    }
    val library = LinkLibrary(context, dispatchers.io, deviceNames)
    val sessions: Sessions = SessionStore(
        shells,
        scope = CoroutineScope(SupervisorJob() + dispatchers.io),
        onExplicitClose = { id ->
            library.vault.deletePage(id.value)
        },
    )
    val control = ControlServer(sessions, distros, config, localDistros::installArchive) { dictationStore.readAliases() }
    val backgroundServices = shells.backgroundServices().values
    val presence = ForegroundPresence(
        scope, sessions, distros, control,
        combine(backgroundServices.map { it.status }) { statuses ->
            when {
                BackgroundServices.Status.Starting in statuses -> PresenceSummary.Services(PresenceSummary.ServiceStatus.Starting)
                BackgroundServices.Status.Running in statuses -> PresenceSummary.Services(PresenceSummary.ServiceStatus.Running)
                else -> null
            }
        },
        start = { context.startForegroundService(Intent(context, TerminalService::class.java)) },
    )
    override val localWork = LocalSessionWork(CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate), sessions) {
        dev.local.ghostterm.runtime.LocalImageStore(context.filesDir, it)
    }
    private val dictationAudio = File(context.noBackupFilesDir, "dictation-audio")
    override val dictationStore by lazy { DictationStore(context, dictationAudio, dictationConfig, dispatchers.io) }
    override val dictationEngines by lazy {
        val observedLanguage = dictationConfig.observe()
            .map { it.active.language }
            .stateIn(scope, SharingStarted.Eagerly, dictationConfig.current().language)
        newDictationEngines(
            context = context,
            scope = scope,
            ioDispatcher = dispatchers.io,
            readLanguageConfig = { dictationConfig.current().language.configName },
            writeLanguageConfig = { language ->
                if (dictationConfig.current().language != language) dictationConfig.setLanguage(language)
            },
            observeLanguageConfig = observedLanguage,
        )
    }
    override val recorder = DictationRecorder(DictationAudio(dictationAudio))
}

/** One-time read of pre-TOML SQLite aliases so upgrading users keep existing aliases in `dictation.toml`. */
private fun readLegacySqliteAliases(context: Context): List<DictationAlias> {
    val dbFile = context.getDatabasePath("dictation.db")
    if (!dbFile.isFile) return emptyList()
    return runCatching {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT phrase, replacement FROM aliases ORDER BY phrase", null).use { rows ->
                buildList {
                    while (rows.moveToNext()) add(DictationAlias(rows.getString(0), rows.getString(1)))
                }
            }
        }
    }.getOrDefault(emptyList())
}

internal class TerminalApp : Application(), TerminalGraphOwner, LinkLibraryOwner, DispatcherOwner {
    override val dispatchers get() = graph.dispatchers
    override val library get() = graph.library
    override val graph by lazy { TerminalGraph(this) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var visibleActivities = 0

            override fun onActivityResumed(activity: Activity) {
                if (graph.backgroundServices.any { it.enabled }) graph.presence.request()
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (++visibleActivities == 1) graph.dictationEngines.setVisible(true)
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (--visibleActivities == 0) graph.dictationEngines.setVisible(false)
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
