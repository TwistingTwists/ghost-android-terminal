package dev.local.ghostterm.ui.link

import android.net.wifi.WifiManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.local.ghostterm.link.transport.LinkAccess

/** Android may filter mDNS packets. Only request multicast while the unlocked Link UI is visible. */
@Composable
internal fun ReceiveLocalAnnouncements(access: LinkAccess) {
    val app = LocalContext.current.applicationContext
    LifecycleStartEffect(access) {
        val lease = multicastLease {
            val wifi = app.getSystemService(WifiManager::class.java) ?: return@multicastLease null
            val lock = wifi.createMulticastLock("GhostLink:discovery")
            lock.acquire()
            AutoCloseable { lock.release() }
        }
        onStopOrDispose { lease?.close() }
    }
}

// A device policy or missing Wi-Fi implementation must not block direct tickets or relays.
internal fun multicastLease(acquire: () -> AutoCloseable?): AutoCloseable? = try {
    acquire()
} catch (_: SecurityException) {
    null
} catch (_: UnsupportedOperationException) {
    null
}
