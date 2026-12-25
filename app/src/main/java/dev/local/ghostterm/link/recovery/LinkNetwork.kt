package dev.local.ghostterm.link

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.NetworkKind
import dev.local.ghostterm.link.transport.RouteChanges

/** A handoff often goes straight from one available network to another. */
@Composable
internal fun ObserveLinkNetwork(access: LinkAccess) {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    DisposableEffect(access, manager) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val changes = RouteChanges<List<Any>, List<Boolean>>(
            access::updateRoute, access::addressesChanged,
            schedule = { handler.postDelayed(it, 200L) },
            cancel = { handler.removeCallbacks(it) },
            scheduleRoute = { handler.postDelayed(it, 100L) },
            cancelRoute = { handler.removeCallbacks(it) },
        )
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changes.select(network.networkHandle)
            override fun onLost(network: Network) = changes.lost(network.networkHandle)

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!changes.accepts(network.networkHandle)) return
                changes.capabilities(network.networkHandle, listOf(
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                ))
                access.networkKind(when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkKind.VPN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Wifi
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Cellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.Ethernet
                    else -> NetworkKind.Other
                })
            }

            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (!changes.accepts(network.networkHandle)) return
                changes.links(network.networkHandle, listOf(
                    props.linkAddresses.toSet(), props.routes.toSet(), props.dnsServers.toList(), props.mtu,
                ))
            }
        }
        changes.select(manager.activeNetwork?.networkHandle)
        manager.registerDefaultNetworkCallback(callback, handler)
        onDispose {
            changes.close()
            manager.unregisterNetworkCallback(callback)
        }
    }
}
