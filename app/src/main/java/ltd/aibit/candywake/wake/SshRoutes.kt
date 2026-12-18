package ltd.aibit.candywake.wake

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.*
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.model.hosts
import ltd.aibit.candywake.schedule.ScheduleExitGate
import ltd.aibit.candywake.schedule.isScheduleProcess
import ltd.aibit.candywake.security.CrossProcessFileStore
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress

internal enum class Link { WIFI, ETHERNET, CELLULAR, OTHER }

internal data class SshRoute(val link: Link, val vpn: Boolean, val ranks: Map<String, Int>) {
    val key get() = link.name + if (vpn) "-vpn" else ""

    fun ordered(hosts: List<String>, last: String?): List<String> =
        hosts.sortedBy { if (it == last) -1 else ranks[it] ?: 3 }
}

// Inspect only the active network and numeric literals. A default route alone
// does not prove that a private address belongs to a directly connected LAN.
internal fun Context.sshRoute(hosts: List<String>): SshRoute {
    val unknown = SshRoute(Link.OTHER, false, emptyMap())
    val cm = getSystemService(ConnectivityManager::class.java) ?: return unknown
    return try {
        val network = cm.activeNetwork ?: return unknown
        val caps = cm.getNetworkCapabilities(network) ?: return unknown
        val link = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Link.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Link.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Link.CELLULAR
            else -> Link.OTHER
        }
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val props = cm.getLinkProperties(network) ?: return SshRoute(link, vpn, emptyMap())
        val ranks = mutableMapOf<String, Int>()
        for (host in hosts) {
            val raw = host.removeSurrounding("[", "]").substringBefore('%')
            if (':' !in raw && !raw.all { it.isDigit() || it == '.' }) continue
            val ip = try { InetAddress.getByName(raw) } catch (_: java.net.UnknownHostException) { continue }
            if (ip.isLoopbackAddress || ip.isAnyLocalAddress) continue
            val route = props.routes.filter { it.matches(ip) }.maxByOrNull { it.destination.prefixLength } ?: continue
            val specific = route.destination.prefixLength > 0
            val v6 = ip is Inet6Address
            if (props.linkAddresses.none { (it.address is Inet6Address) == v6 }) continue
            ranks[host] = when {
                vpn -> if (specific) 0 else 3
                link == Link.OTHER -> 3
                link != Link.CELLULAR && specific && !route.hasGateway() -> 0
                !specific && (ip.isLinkLocalAddress || ip.isSiteLocalAddress) -> 3
                v6 -> 1
                link != Link.CELLULAR -> 2
                else -> 3
            }
        }
        SshRoute(link, vpn, ranks)
    } catch (_: SecurityException) { unknown }
}

internal class SshRoutes(private val app: Context) {
    private val file = CrossProcessFileStore(app, "ssh_endpoint.properties")
    @Volatile private var writing: Job? = null

    // A fixed-size scope also invalidates a hint when the last address is removed.
    private fun prefix(config: WakeConfig): String {
        val input = listOf(config.sshPort.toString(), config.sshUsername.trim()) + config.hosts()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.joinToString("\u0000").encodeToByteArray())
        return config.id + "|" + kotlin.io.encoding.Base64.encode(digest) + "|"
    }

    suspend fun last(config: WakeConfig, env: String): String? {
        writing?.join()
        return try { file.read().getProperty(prefix(config) + env) } catch (_: IOException) { null }
    }

    fun reviewed(config: WakeConfig, env: String): Boolean = try {
        file.read().containsKey(prefix(config) + "checked-" + env)
    } catch (_: IOException) { false }

    fun markReviewed(config: WakeConfig, env: String) {
        try { file.update { it.setProperty(prefix(config) + "checked-" + env, "1") } }
        catch (_: IOException) { /* Optional hint. Host verification is always mandatory. */ }
    }

    // Commit a changed hint off the result path. Account for the small write in
    // the existing process gate, including when the service has already stopped.
    fun remember(config: WakeConfig, env: String, address: String) {
        val key = prefix(config) + env
        ScheduleExitGate.begin()
        writing = CoroutineScope(Dispatchers.IO).launch {
            try {
                file.update { it.setProperty(key, address) }
            } catch (_: IOException) {
                // A cache failure must not turn a sent command into a retry.
            } finally {
                if (isScheduleProcess()) ScheduleExitGate.endChild(app) else ScheduleExitGate.end()
            }
        }
    }

    fun forget(id: String, keep: WakeConfig? = null) {
        val valid = keep?.takeIf { it.alternateHosts.isNotEmpty() }?.let(::prefix)
        fun stale(k: String) = k == id || (k.startsWith("$id|") && (valid == null || !k.startsWith(valid)))
        try {
            if (file.read().stringPropertyNames().any(::stale)) file.update { data ->
                data.stringPropertyNames().filter(::stale).forEach { data.remove(it) }
            }
        } catch (_: IOException) { /* Old prefixes cannot select a changed endpoint. */ }
    }
}
