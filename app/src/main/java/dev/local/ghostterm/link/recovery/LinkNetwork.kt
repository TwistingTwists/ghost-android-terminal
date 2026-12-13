package dev.local.ghostterm.link

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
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

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network != current) return
                access.networkKind(when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkKind.VPN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Wifi
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.Ethernet
                    else -> NetworkKind.Other
                })
            }

            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (network != current) return
                val next = props.linkAddresses.map { it.toString() }.toSet()
                if (addresses != null && next != addresses) {
                    access.addressesChanged()
                }
                addresses = next
            }
        }
        access.updateRoute(manager.activeNetwork?.networkHandle)
        manager.registerDefaultNetworkCallback(callback)
        onDispose { manager.unregisterNetworkCallback(callback) }
    }
}
