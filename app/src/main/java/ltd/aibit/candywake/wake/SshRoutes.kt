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

    fun ordered(hosts: List<String>, last: String?): List<String> {
        fun priority(host: String): Int = when {
            ranks[host] == UNROUTABLE -> UNROUTABLE
            host == last -> -1
            else -> ranks[host] ?: 3
        }

        // The common case already has the last usable endpoint first.
        var previous = -1
        for (host in hosts) {
            val rank = priority(host)
            if (rank < previous) {
                val sorted = hosts.filterNotTo(ArrayList(hosts.size)) { ranks[it] == UNROUTABLE }
                sorted.sortBy(::priority)
                return sorted
            }
            previous = rank
        }
        return hosts
    }
}

private fun LinkProperties.directlyReaches(ip: InetAddress): Boolean =
    linkAddresses.any { (it.address is Inet6Address) == (ip is Inet6Address) } &&
            routes.any {
                it.destination.prefixLength > 1 &&
                        (it.gateway?.isAnyLocalAddress != false) &&
                        it.matches(ip)
            }
// Rank physical links independently of per-destination socket binding.
// VPN lockdown, exclusions and split tunnels always use Android routing.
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
        // Named endpoints stay unresolved until actually selected.
        if (hosts.none { ':' in it || it.all { c -> c.isDigit() || c == '.' } })
            return SshRoute(link, vpn, emptyMap())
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
        val routes = props.routes
        val addresses = props.linkAddresses
        val ranks = mutableMapOf<String, Int>()
        for (host in hosts) {
            val raw = host.removeSurrounding("[", "]").substringBefore('%')
            if (':' !in raw && !raw.all { it.isDigit() || it == '.' }) continue
            val ip = try { InetAddress.getByName(raw) } catch (_: java.net.UnknownHostException) { continue }
            if (ip.isLoopbackAddress || ip.isAnyLocalAddress) continue
            if ((if (vpn) link != Link.CELLULAR else link == Link.CELLULAR) &&
                physicalLan.any { it.directlyReaches(ip) }) {
                ranks[host] = 0
                continue
            }
            val route = routes.asSequence().filter { it.matches(ip) }.maxByOrNull { it.destination.prefixLength }
            val v6 = ip is Inet6Address
            val source = addresses.any { (it.address is Inet6Address) == v6 }
            // Never infer a split VPN's reachability from its tunnel routes alone.
            if (!vpn && link == Link.CELLULAR && v6 && !source && route == null &&
                routes.isNotEmpty() && '%' !in host && !ip.isLinkLocalAddress) {
                ranks[host] = UNROUTABLE
                continue
            }
            val specific = route != null && route.destination.prefixLength > 1
            val local = ip.isLinkLocalAddress || ip.isSiteLocalAddress ||
                (v6 && (ip.address[0].toInt() and 0xfe) == 0xfc)
            ranks[host] = sshRank(link, vpn, v6, local, source && route != null,
                specific, specific && (route?.gateway?.isAnyLocalAddress != false))
        }
        SshRoute(link, vpn, ranks)
    } catch (_: SecurityException) { unknown }
}

internal class SshRoutes(private val app: Context) {
    private val file by lazy { CrossProcessFileStore(app, "ssh_endpoint.properties") }
    @Volatile private var writing: Job? = null

    // Keep only the last reviewed connection identity. Neither network preference
    // nor trust is cached here. Copy the list so a mutable editor cannot change it.
    private class Review(config: WakeConfig, val prefix: String) {
        private val id = config.id
        private val user = config.sshUsername
        private val port = config.sshPort
        private val first = config.routerHost
        private val others = config.alternateHosts.toList()
        fun matches(c: WakeConfig) = id == c.id && user == c.sshUsername && port == c.sshPort &&
            first == c.routerHost && others == c.alternateHosts
    }

    @Volatile private var lastReview: Review? = null
    fun alreadyReviewed(config: WakeConfig) = lastReview?.matches(config) == true

    private fun prefix(config: WakeConfig, hosts: List<String>? = null): String {
        lastReview?.let { if (it.matches(config)) return it.prefix }
        val identity = buildString {
            append(config.sshPort).append('\u0000').append(config.sshUsername.trim())
            for (host in hosts ?: config.hosts()) append('\u0000').append(host)
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
        return config.id + "|" + kotlin.io.encoding.Base64.encode(digest) + "|"
    }

    suspend fun last(config: WakeConfig, env: String, hosts: List<String>? = null): String? {
        writing?.join()
        return try { file.read().getProperty(prefix(config, hosts) + env) } catch (_: IOException) { null }
    }

    // Network preference is per transport. The one-time introduction is per
    // configuration and never authorizes a host. Each session still verifies its key.
    fun reviewed(config: WakeConfig, env: String? = null): Boolean {
        if (env == null && alreadyReviewed(config)) return true
        val scope = prefix(config)
        val key = scope + "checked-"
        return try {
            val values = file.read()
            if (env != null) values.containsKey(key + env)
            else values.stringPropertyNames().any { it.startsWith(key) }.also { if (it) lastReview = Review(config, scope) }
        } catch (_: IOException) { false }
    }

    fun markReviewed(config: WakeConfig, env: String) {
        try {
            val scope = prefix(config)
            file.updateIfChanged { it.setProperty(scope + "checked-" + env, "1") != "1" }
            lastReview = Review(config, scope)
        }
        catch (_: IOException) { /* Optional hint. Host verification is always mandatory. */ }
    }

    // Commit a changed hint off the result path. Account for the small write in
    // the existing process gate, including when the service has already stopped.
    fun remember(config: WakeConfig, env: String, address: String) {
        val key = prefix(config) + env
        enqueue { file.updateIfChanged { it.setProperty(key, address) != address } }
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
        val valid = keep?.takeIf { it.alternateHosts.isNotEmpty() }?.let { prefix(it) }
        fun stale(k: String) = k == id || (k.startsWith("$id|") && (valid == null || !k.startsWith(valid)))
        try {
            file.updateIfChanged { data -> data.keys.removeAll { it is String && stale(it) } }
        } catch (_: IOException) { /* Old prefixes cannot select a changed endpoint. */ }
    }
}
