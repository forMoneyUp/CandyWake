package ltd.aibit.candywake.model

import ltd.aibit.candywake.util.SecurityUtils
import java.net.InetAddress

internal const val MAX_SSH_HOSTS = 5

internal fun sshHosts(input: List<String>): List<String> =
    input.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { host ->
        // Preserve zone identifiers and the original spelling used by known_hosts.
        val raw = if (':' in host) host.removeSurrounding("[", "]") else host
        val address = raw.substringBefore('%')
        if (':' in address && validSshHost(host)) {
            runCatching { InetAddress.getByName(address).hostAddress }.getOrNull()
                ?.let { it + "%" + raw.substringAfter('%', "") } ?: raw
        } else raw.lowercase()
    }

internal const val MAX_SSH_INPUT = 256

// Accept intermediate edits (e.g. an open bracket) but reject whole invalid pastes.
internal fun validSshInput(input: String): Boolean = input.length <= MAX_SSH_INPUT &&
    (input.isBlank() || SecurityUtils.isValidHost(input)) && input.none { it.isISOControl() || (it.isWhitespace() && it != ' ') }

internal fun validSshHost(host: String): Boolean {
    if (!validSshInput(host) || host.isBlank()) return false
    val value = host.trim()
    if (':' !in value) {
        if (value.all { it in '0'..'9' || it == '.' })
            return value.length <= 15 && SecurityUtils.isValidCompleteIpv4(value)
        val name = value.removeSuffix(".")
        return name.length <= 253 && name.split('.').all { label ->
            label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
    }
    val raw = value.removeSurrounding("[", "]")
    if (raw.endsWith('%') || raw.count { it == '%' } > 1 || raw.any { it in "[]" }) return false
    val address = raw.substringBefore('%')
    if (':' !in address || ':' in raw.substringAfter('%', "")) return false
    // IPv4 tails occupy two hextets. Count groups locally, without resolving
    // a hostname or looking up the interface named by a zone identifier.
    val literal = if ('.' in address) {
        val tail = address.substringAfterLast(':')
        if (!SecurityUtils.isValidCompleteIpv4(tail) || tail.split('.').any { it.length > 1 && it.startsWith('0') })
            return false
        address.substringBeforeLast(':') + ":0:0"
    } else address
    val halves = literal.split("::")
    if (halves.size > 2) return false
    var count = 0
    for (half in halves) {
        if (half.isEmpty()) continue
        for (group in half.split(':')) {
            if (group.length !in 1..4 || !group.all { it in "0123456789abcdefABCDEF" }) return false
            count++
        }
    }
    return if (halves.size == 2) count < 8 else count == 8
}

internal fun WakeConfig.hosts() = sshHosts(listOf(routerHost) + alternateHosts)
