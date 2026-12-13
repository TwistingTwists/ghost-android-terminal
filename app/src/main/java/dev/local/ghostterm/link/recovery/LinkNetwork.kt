package dev.local.ghostterm.link

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/** A handoff often goes straight from one available network to another. */
@Composable
internal fun ObserveLinkNetwork(access: LinkAccess) {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    DisposableEffect(access, manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null
            private var addresses: Set<String>? = null

            override fun onAvailable(network: Network) {
                current = network
                addresses = null
                access.updateRoute(network.networkHandle)
            }

            override fun onLost(network: Network) {
                if (current != network) return
                current = null
                access.updateRoute(null)
            }

            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (network != current) return
                val next = props.linkAddresses.map { it.toString() }.toSet()
                if (addresses != null && next != addresses) access.networkChanged()
                addresses = next
            }
        }
        access.updateRoute(manager.activeNetwork?.networkHandle)
        manager.registerDefaultNetworkCallback(callback)
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
}
