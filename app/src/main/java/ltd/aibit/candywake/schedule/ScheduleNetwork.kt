package ltd.aibit.candywake.schedule

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import ltd.aibit.candywake.model.WakeConfig
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * 定时执行时实际应该使用的网络。
 *
 * activeNetwork 只是系统默认网络：Wi-Fi 没有外网、默认切到蜂窝，或 VPN 成为默认网络时，
 * 它并不等于能到达路由器的局域网。定时 WOL/SSH 必须显式找到并绑定 Wi-Fi/以太网。
 */
internal enum class WakeNetworkRequirement { LAN, INTERNET, UNBOUND }

internal data class WakeRoute(
    val network: Network?,
    val requirement: WakeNetworkRequirement
)

private val ipv4Literal = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

/**
 * 解析目标需要的网络类型，并选择对应 Network。
 *
 * - 传统 WOL：必须走局域网（广播/单播到局域网地址）。
 * - SSH 到局域网/链路本地地址：必须走局域网，避免落到蜂窝网络后连接超时。
 * - SSH 到公网地址：使用已验证可上网的默认网络。
 * - 回环地址：不需要绑定网络（测试、adb reverse 场景）。
 */
internal fun resolveWakeRoute(context: Context, target: WakeConfig): WakeRoute {
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: return WakeRoute(null, WakeNetworkRequirement.LAN)

    if (target.wolMode == WakeConfig.WOL_MODE_LOCAL) {
        val address = if (target.useUnicast) target.unicastAddress else target.broadcastAddress
        if (isLoopbackLiteral(address)) return WakeRoute(null, WakeNetworkRequirement.UNBOUND)
        return WakeRoute(findLanNetwork(manager), WakeNetworkRequirement.LAN)
    }

    // Let Android apply per-destination VPN/split routes. Never pin the backup
    // endpoints to the network chosen for the first address.
    if (target.alternateHosts.isNotEmpty() ||
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        return WakeRoute(null, WakeNetworkRequirement.UNBOUND)
    val host = parseLiteral(target.routerHost)
    if (host?.isLoopbackAddress == true) return WakeRoute(null, WakeNetworkRequirement.UNBOUND)
    if (host != null && (host.isSiteLocalAddress || host.isLinkLocalAddress)) {
        return WakeRoute(findLanNetwork(manager), WakeNetworkRequirement.LAN)
    }
    if (host == null) {
        // 域名在后台无法可靠地用默认网络解析；有局域网时优先走局域网 DNS/路由。
        findLanNetwork(manager)?.let { return WakeRoute(it, WakeNetworkRequirement.LAN) }
    }

    // 没有可用的局域网时，公网目标才使用已验证可上网的默认网络。
    val active = manager.activeNetwork?.takeIf { network ->
        val capabilities = manager.getNetworkCapabilities(network) ?: return@takeIf false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
    return WakeRoute(active, WakeNetworkRequirement.INTERNET)
}

/**
 * 从所有网络中挑选真正承载 IPv4 局域网地址的 Wi-Fi/以太网。
 *
 * 不能只看 activeNetwork；这正是“activeNetwork 非空但实际不可用”的根因。
 */
internal fun findLanNetwork(manager: ConnectivityManager): Network? {
    @Suppress("DEPRECATION")
    val candidates = linkedSetOf<Network>().apply {
        manager.activeNetwork?.let(::add)
        addAll(manager.allNetworks)
    }

    return candidates.firstOrNull { network ->
        val capabilities = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
        val lanTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!lanTransport) return@firstOrNull false

        val link = manager.getLinkProperties(network) ?: return@firstOrNull false
        link.linkAddresses.any { linkAddress ->
            linkAddress.address is Inet4Address && !linkAddress.address.isLoopbackAddress
        }
    }
}

private fun isLoopbackLiteral(value: String): Boolean =
    parseLiteral(value)?.isLoopbackAddress == true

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
