package ltd.aibit.candywake.wake

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.LinkProperties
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

internal fun sshLink(wifi: Boolean, ethernet: Boolean, cellular: Boolean): Link = when {
    cellular && (wifi || ethernet) -> Link.OTHER // ambiguous during handoff or a multi-transport VPN
    wifi -> Link.WIFI
    ethernet -> Link.ETHERNET
    cellular -> Link.CELLULAR
    else -> Link.OTHER
}

private const val UNROUTABLE = -2

// Rank 3 is also the default for unresolved names. Equal ranks retain input order.
internal fun sshRank(link: Link, vpn: Boolean, v6: Boolean, local: Boolean, routed: Boolean,
                     specific: Boolean, direct: Boolean): Int = when {
    vpn && specific && routed -> 0
    link == Link.OTHER -> 3
    link != Link.CELLULAR && direct && routed -> 0
    local && !specific -> if (link == Link.CELLULAR) 4 else 3
    !routed -> 3
    v6 -> 1
    else -> 2
}

internal data class SshRoute(val link: Link, val vpn: Boolean, val ranks: Map<String, Int>) {
    val key get() = link.name + if (vpn) "-vpn" else ""

    // Older hints knew only the transport, so a successful WAN fallback could
    // mask a newly available LAN. Keep trust and introductions independent.
    fun historyKey(hosts: List<String>): String {
        var direct = 0
        hosts.forEachIndexed { i, host -> if (ranks[host] == 0) direct = direct or (1 shl i) }
        return "v2-$key-$direct"
    }

    fun ordered(hosts: List<String>, last: String?): List<String> =
        hosts.filterNot { ranks[it] == UNROUTABLE }.sortedBy { if (it == last) -1 else ranks[it] ?: 3 }
}

private fun LinkProperties.directlyReaches(ip: InetAddress): Boolean =
    linkAddresses.any { (it.address is Inet6Address) == (ip is Inet6Address) } &&
        routes.any { it.destination.prefixLength > 1 && !it.hasGateway() && it.matches(ip) }

// Only use physical link information for ordering. Keep sockets and DNS on the
// Android default route, including VPN lockdown, exclusions and split tunnels.
internal fun Context.sshRoute(hosts: List<String>): SshRoute {
    val unknown = SshRoute(Link.OTHER, false, emptyMap())
    val cm = getSystemService(ConnectivityManager::class.java) ?: return unknown
    return try {
        val network = cm.activeNetwork ?: return unknown
        val caps = cm.getNetworkCapabilities(network) ?: return unknown
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val link = sshLink(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        val props = cm.getLinkProperties(network) ?: return SshRoute(link, vpn, emptyMap())
        // A VPN's own LinkProperties only describes its tunnel. Transports can
        // be ambiguous during handover, so never infer the active SIM from a URL.
        val physicalLan by lazy {
            @Suppress("DEPRECATION") // A one-shot snapshot, never a background subscription.
            cm.allNetworks.mapNotNull { other ->
                if (other == network) return@mapNotNull null
                val c = cm.getNetworkCapabilities(other) ?: return@mapNotNull null
                if (!c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) cm.getLinkProperties(other)
                else null
            }
        }
        val ranks = mutableMapOf<String, Int>()
        for (host in hosts) {
            val raw = host.removeSurrounding("[", "]").substringBefore('%')
            if (':' !in raw && !raw.all { it.isDigit() || it == '.' }) continue
            val ip = try { InetAddress.getByName(raw) } catch (_: java.net.UnknownHostException) { continue }
            if (ip.isLoopbackAddress || ip.isAnyLocalAddress) continue
            if (vpn && link != Link.CELLULAR && physicalLan.any { it.directlyReaches(ip) }) {
                ranks[host] = 0
                continue
            }
            val route = props.routes.asSequence().filter { it.matches(ip) }.maxByOrNull { it.destination.prefixLength }
            val v6 = ip is Inet6Address
            val source = props.linkAddresses.any { (it.address is Inet6Address) == v6 }
            // Never infer a split VPN's reachability from its tunnel routes alone.
            if (!vpn && link == Link.CELLULAR && v6 && !source && route == null &&
                props.routes.isNotEmpty() && '%' !in host && !ip.isLinkLocalAddress) {
                ranks[host] = UNROUTABLE
                continue
            }
            val specific = route != null && route.destination.prefixLength > 1
            val local = ip.isLinkLocalAddress || ip.isSiteLocalAddress ||
                (v6 && (ip.address[0].toInt() and 0xfe) == 0xfc)
            ranks[host] = sshRank(link, vpn, v6, local, source && route != null,
                specific, specific && !route!!.hasGateway())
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

    // Network preference is per transport. The one-time introduction is per
    // configuration and never authorizes a host. Each session still verifies its key.
    @Volatile private var lastReview: String? = null
    fun reviewed(config: WakeConfig, env: String? = null): Boolean {
        val key = prefix(config) + "checked-"
        if (env == null && lastReview == key) return true
        return try {
            val values = file.read()
            if (env != null) values.containsKey(key + env)
            else values.stringPropertyNames().any { it.startsWith(key) }.also { if (it) lastReview = key }
        } catch (_: IOException) { false }
    }

    fun markReviewed(config: WakeConfig, env: String) {
        try {
            val key = prefix(config) + "checked-"
            file.update { it.setProperty(key + env, "1") }
            lastReview = key
        }
        catch (_: IOException) { /* Optional hint. Host verification is always mandatory. */ }
    }

    // Commit a changed hint off the result path. Account for the small write in
    // the existing process gate, including when the service has already stopped.
    fun remember(config: WakeConfig, env: String, address: String) {
        val key = prefix(config) + env
        enqueue { file.update { it.setProperty(key, address) } }
    }

    suspend fun awaitWrite() = writing?.join()

    fun enqueue(write: () -> Unit) {
        val prior = writing
        ScheduleExitGate.begin()
        writing = CoroutineScope(Dispatchers.IO).launch {
            try {
                prior?.join()
                write()
            } catch (_: IOException) {
                // A cache failure must not turn a sent command into a retry.
            } finally {
                if (isScheduleProcess()) ScheduleExitGate.endChild(app) else ScheduleExitGate.end()
            }
        }
    }

    fun forget(id: String, keep: WakeConfig? = null) {
        lastReview = null
        val valid = keep?.takeIf { it.alternateHosts.isNotEmpty() }?.let(::prefix)
        fun stale(k: String) = k == id || (k.startsWith("$id|") && (valid == null || !k.startsWith(valid)))
        try {
            if (file.read().stringPropertyNames().any(::stale)) file.update { data ->
                data.stringPropertyNames().filter(::stale).forEach { data.remove(it) }
            }
        } catch (_: IOException) { /* Old prefixes cannot select a changed endpoint. */ }
    }
}
