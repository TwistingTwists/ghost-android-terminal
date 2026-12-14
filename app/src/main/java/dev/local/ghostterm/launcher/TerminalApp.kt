package dev.local.ghostterm.launcher

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.system.Os
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.core.DistroStore
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.ForegroundPresence
import dev.local.ghostterm.core.PresenceSummary
import dev.local.ghostterm.core.SessionStore
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.distroRoot
import dev.local.ghostterm.link.Library
import dev.local.ghostterm.runtime.BackgroundServices
import dev.local.ghostterm.runtime.DictationAudio
import dev.local.ghostterm.runtime.DictationRecorder
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.LocalShells
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.runtime.dictation.newDictationEngines
import dev.local.ghostterm.runtime.guestBootstrap
import dev.local.ghostterm.ui.terminal.TerminalServices
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine

private interface TerminalGraphOwner {
    val graph: TerminalGraph
}

internal val Context.terminalGraph: TerminalGraph
    get() = (applicationContext as? TerminalGraphOwner)?.graph
        ?: error("The application class does not provide a terminal graph.")

internal class TerminalGraph(context: Context) : TerminalServices {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val distroDirectory = File(context.filesDir, "distros")
    val phoneStorage = PhoneStorage(context)

    // Created before any session can start: the canonical file must exist for the guest bind and
    // the bar, and the config watcher owns every edit from here on.
    override val config = ConfigStore(context, scope)
    private val shells = LocalShells(context, { distroRoot(distroDirectory, it) }, phoneStorage)
    private val localDistros = DistroStore(distroDirectory, scope, guestBootstrap(shells), Os::chmod)
    val distros: Distros = localDistros
    val sessions: Sessions = SessionStore(shells, onExplicitClose = { id ->
        Library.vault(context).deletePage(id.value)
    })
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
    override val feedback = Feedback()
    private val dictationAudio = File(context.noBackupFilesDir, "dictation-audio")
    override val dictationStore by lazy { DictationStore(context, dictationAudio) }
    override val dictationEngines by lazy { newDictationEngines(context, scope) }
    override val recorder = DictationRecorder(DictationAudio(dictationAudio))
}

internal class TerminalApp : Application(), TerminalGraphOwner {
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
