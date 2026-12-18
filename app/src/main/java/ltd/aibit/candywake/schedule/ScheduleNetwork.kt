package ltd.aibit.candywake.schedule

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import ltd.aibit.candywake.model.WakeConfig
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

// UNBOUND lets Android apply default, VPN and split routing. SSH can still
// choose a LAN per resolved destination when the default is cellular.
internal enum class WakeNetworkRequirement { LAN, INTERNET, UNBOUND }

internal data class WakeRoute(
    val network: Network?,
    val requirement: WakeNetworkRequirement
)

private val ipv4Literal = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

internal fun InetAddress.isLocalSshAddress(): Boolean =
    isSiteLocalAddress || isLinkLocalAddress || (this is Inet6Address && address[0].toInt() and 0xfe == 0xfc)

internal fun localHostname(host: String): Boolean {
    val name = host.trimEnd('.')
    return ':' !in name && ('.' !in name || name.endsWith(".local", true) || name.endsWith(".lan", true))
}

private fun NetworkCapabilities.isLan() =
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

internal fun resolveWakeRoute(context: Context, target: WakeConfig): WakeRoute {
    val unbound = WakeRoute(null, WakeNetworkRequirement.UNBOUND)
    val udp = target.wolMode == WakeConfig.WOL_MODE_LOCAL
    if (!udp && target.alternateHosts.isNotEmpty()) return unbound
    val host = if (!udp) target.routerHost.trim()
        else if (target.useUnicast) target.unicastAddress else target.broadcastAddress
    val ip = parseLiteral(host)
    if (ip?.isLoopbackAddress == true) return unbound

    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: return WakeRoute(null, WakeNetworkRequirement.LAN)
    val active = manager.activeNetwork
    val caps = active?.let(manager::getNetworkCapabilities)
    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return unbound
    if (udp || ip?.isLocalSshAddress() == true) {
        return WakeRoute(findLanNetwork(manager, ip), WakeNetworkRequirement.LAN)
    }
    if (ip == null && localHostname(host)) {
        findLanNetwork(manager, anyFamily = true)?.let { return WakeRoute(it, WakeNetworkRequirement.LAN) }
    }
    val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    // Use Android DNS for normal names. Their individual answers may include
    // both a direct LAN address and an Internet address.
    if (ip == null && (online || caps?.isLan() == true)) return unbound
    return WakeRoute(active.takeIf { online }, WakeNetworkRequirement.INTERNET)
}

internal fun findLanNetwork(
    manager: ConnectivityManager, target: InetAddress? = null, anyFamily: Boolean = false
): Network? {
    fun usable(network: Network): Boolean {
        val caps = manager.getNetworkCapabilities(network) ?: return false
        if (!caps.isLan() || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        val link = manager.getLinkProperties(network) ?: return false
        return link.linkAddresses.any {
            val address = it.address
            !address.isLoopbackAddress && (anyFamily || if (target is Inet6Address)
                address is Inet6Address else address is Inet4Address)
        }
    }
    val active = manager.activeNetwork
    if (active != null && usable(active)) return active
    @Suppress("DEPRECATION") // One snapshot, no ongoing callback.
    return manager.allNetworks.firstOrNull { it != active && usable(it) }
}

// Resolve a named local endpoint on the LAN only when it is not the default.
// Never bind an SSH socket away from a VPN. Public hosts need no extra IPC.
internal fun Context.lanOverride(target: InetAddress? = null): Network? {
    val manager = getSystemService(ConnectivityManager::class.java) ?: return null
    val caps = manager.activeNetwork?.let(manager::getNetworkCapabilities)
    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true || caps?.isLan() == true) return null
    return findLanNetwork(manager, target, anyFamily = target == null)
}

private fun parseLiteral(value: String): InetAddress? {
    val host = value.trim().removePrefix("[").removeSuffix("]")
    if (host.isEmpty()) return null
    val looksLiteral = ipv4Literal.matches(host) || host.contains(':')
    if (!looksLiteral) return null
    return try {
        InetAddress.getByName(host)
    } catch (_: UnknownHostException) {
        null
    }
}
