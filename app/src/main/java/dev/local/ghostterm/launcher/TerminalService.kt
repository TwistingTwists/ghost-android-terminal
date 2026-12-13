package dev.local.ghostterm.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.local.ghostterm.R
import dev.local.ghostterm.core.PresenceSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class TerminalService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val graph get() = terminalGraph
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var idle = false
    private var serviceManager: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Terminal sessions", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val presence = graph.presence
        startForeground(ID, notification(presence.summary.value?.notificationText() ?: "Terminal sessions"))
        if (intent?.action == STOP) {
            idle = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (serviceManager == null) serviceManager = scope.launch {
            graph.backgroundServices.forEach { launch { it.supervise() } }
            presence.summary.collect { summary ->
                if (summary == null) {
                    idle = true
                    stopSelf()
                } else {
                    notifications.notify(ID, notification(summary.notificationText()))
                }
            }
        }
        return if (graph.backgroundServices.any { it.enabled }) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (!idle) {
            graph.control.disable()
            graph.sessions.list.value.forEach { graph.sessions.close(it.id) }
            graph.distros.states.value.keys.forEach(graph.distros::cancel)
        }
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, TerminalService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal).setContentTitle("Ghost Terminal").setContentText(text)
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun PresenceSummary.notificationText(): String = when (this) {
        is PresenceSummary.SettingUp -> stage
        is PresenceSummary.Services -> when (status) {
            PresenceSummary.ServiceStatus.Starting -> "Starting background services"
            PresenceSummary.ServiceStatus.Running -> "Background services running"
        }
        PresenceSummary.Control -> "Programmatic control is on"
        is PresenceSummary.Installing -> "Installing Linux"
        is PresenceSummary.Sessions -> if (running == 0) "Terminal sessions" else "$running running sessions"
    }

    companion object {
        private const val CHANNEL = "sessions"
        private const val ID = 1
        private const val STOP = "stop"
    }
}
