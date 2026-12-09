package dev.local.ghostterm

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.IBinder
import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Installation
import dev.local.ghostterm.core.SessionStore
import dev.local.ghostterm.runtime.AlpineSetup
import dev.local.ghostterm.runtime.BackgroundServices
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.DistroStore
import dev.local.ghostterm.runtime.LocalShells
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.runtime.PhononModel
import dev.local.ghostterm.ui.MainActivity
import java.io.File
import java.net.Inet4Address
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal class TerminalApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val localDistros by lazy { DistroStore(File(filesDir, "distros"), scope) }
    val distros: Distros get() = localDistros
    val phoneStorage by lazy { PhoneStorage(this) }
    val dictationStore by lazy { DictationStore(this) }
    val phononModel by lazy { PhononModel(this, scope) }
    private val localShells by lazy { LocalShells(this, localDistros, phoneStorage) }
    val sessions by lazy { SessionStore(localShells) }
    val alpineSetup by lazy { AlpineSetup(localDistros, localShells, scope) }
    val backgroundServices by lazy { localShells.backgroundServices().values }
    val control by lazy { ControlServer(sessions, distros) }

    fun connectAlpineSsh() = sessions.open(Environment.Alpine, "Connect via SSH") {
        val network = getSystemService(ConnectivityManager::class.java)
        val address = network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        localShells.openAlpineCommand(listOf(
            "/bin/sh", "-c", "oxmgr enable && exec ghost-ssh --background", "ghost-ssh",
        ).let { command ->
            if (address == null) command else listOf("/usr/bin/env", "GHOST_SSH_DISPLAY_ADDRESS=$address") + command
        })
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var visibleActivities = 0

            override fun onActivityResumed(activity: Activity) {
                if (backgroundServices.any { it.enabled }) {
                    startForegroundService(Intent(this@TerminalApp, TerminalService::class.java))
                }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (++visibleActivities == 1) phononModel.setVisible(true)
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (--visibleActivities == 0) phononModel.setVisible(false)
            }
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

internal class TerminalService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val terminal get() = application as TerminalApp
    private var idle = false
    private var serviceManager: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Terminal sessions", NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            val background = combine(terminal.backgroundServices.map { it.status }) { it.toSet() }
            combine(terminal.sessions.list, terminal.distros.installations, terminal.control.token,
                terminal.alpineSetup.status, background) { sessions, distros, token, setup, services ->
                when {
                    setup is AlpineSetup.Status.Working -> setup.stage
                    BackgroundServices.Status.Starting in services -> "Starting background services"
                    BackgroundServices.Status.Running in services -> "Background services running"
                    token != null -> "Programmatic control is on"
                    distros.values.any { it is Installation.Installing } -> "Installing Linux"
                    else -> sessions.count { it.exitCode == null }.takeIf { it > 0 }?.let { "$it running sessions" }
                }
            }.collectLatest { text ->
                if (text == null) {
                    delay(2500)
                    idle = true
                    stopSelf()
                } else {
                    getSystemService(NotificationManager::class.java).notify(ID, notification(text))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification("Terminal sessions"))
        if (intent?.action == "stop") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (serviceManager == null) serviceManager = scope.launch {
            terminal.backgroundServices.forEach { launch { it.supervise() } }
        }
        return if (terminal.backgroundServices.any { it.enabled }) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (!idle) {
            terminal.alpineSetup.cancel()
            terminal.control.disable()
            terminal.sessions.list.value.forEach { terminal.sessions.close(it.id) }
            terminal.distros.installations.value.keys.forEach(terminal.distros::cancel)
        }
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, TerminalService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal).setContentTitle("Ghost Terminal").setContentText(text)
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "sessions"
        private const val ID = 1
    }
}
