package ltd.aibit.candywake.model

import ltd.aibit.candywake.util.SecurityUtils
import java.net.InetAddress

internal const val MAX_SSH_HOSTS = 5

internal fun sshHosts(input: List<String>): List<String> =
    input.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { host ->
        // Preserve zone identifiers and the original spelling used by known_hosts.
        val raw = if (':' in host) host.removeSurrounding("[", "]") else host
        val address = raw.substringBefore('%')
        if (':' in address && address.all { it in "0123456789abcdefABCDEF:." }) {
            runCatching { InetAddress.getByName(address).hostAddress }.getOrNull()
                ?.let { it + "%" + raw.substringAfter('%', "") } ?: raw
        } else raw.lowercase()
    }

internal fun validSshHost(host: String): Boolean {
    if (!SecurityUtils.isValidHost(host)) return false
    val raw = host.trim().removeSurrounding("[", "]")
    if (':' !in raw) return raw == host.trim() && raw.none { it in "[]%" } &&
        (raw.any { !it.isDigit() && it != '.' } || SecurityUtils.isValidCompleteIpv4(raw))
    val address = raw.substringBefore('%')
    if (raw.endsWith('%') || raw.count { it == '%' } > 1 || raw.any { it in "[]" }) return false
    return address.all { it in "0123456789abcdefABCDEF:." } &&
        runCatching { InetAddress.getByName(address) }.isSuccess
}

internal fun WakeConfig.hosts() = sshHosts(listOf(routerHost) + alternateHosts)
