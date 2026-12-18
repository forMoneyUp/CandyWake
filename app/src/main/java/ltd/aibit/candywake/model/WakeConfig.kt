package ltd.aibit.candywake.model

import java.net.InetAddress
import java.util.UUID
import ltd.aibit.candywake.util.SecurityUtils

/**
 * 迭代要求：多配置独立存储数据模型（就地修改扩充）
 * 在保留原有 5 大唤醒方式所有参数隔离字段的基础上，扩展 id、name备注、lastUsedTime 字段，全面支持多设备管理。
 */
data class WakeConfig(
    // 迭代新增核心管理字段
    val id: String = UUID.randomUUID().toString(),
    val name: String = "默认设备",
    val lastUsedTime: Long = 0L,
    val wolMode: Int = WOL_MODE_LOCAL,

    // 传统局域网 WOL 专属配置
    val macAddress: String = "",
    val broadcastAddress: String = "",
    val unicastAddress: String = "",
    val useUnicast: Boolean = false,
    val udpPort: Int = 9,

    // SSH 设备通用连接配置
    val routerHost: String = "",
    val sshPort: Int = 22,
    val sshUsername: String = "root",
    val sshAuthMethod: Int = SSH_AUTH_PASSWORD,

    // 5 大平台唤醒程序选择索引
    val sshWakeMethod: Int = WAKE_METHOD_ETHERWAKE,

    // 平台 1: etherwake (通用/OpenWrt)
    val ethInterface: String = "br-lan",
    val ethExtraArgs: String = "-b",

    // 平台 2: wakeonlan (华硕/梅林固件)
    val merlinInterface: String = "br0",
    val merlinExtraArgs: String = "-b",

    // 平台 3: wake-on-lan (VyOS 软路由)
    val vyosInterface: String = "eth0",
    val vyosExtraArgs: String = "",

    // 平台 4: wol (通用 Linux / Debian / 群晖)
    val wolTargetBroadcast: String = "192.168.1.255",
    val wolUdpPort: Int = 9,
    val wolExtraArgs: String = "",

    // 平台 5: wakeonlan (Debian / Ubuntu 移植版)
    val ubuntuTargetBroadcast: String = "192.168.1.255",
    val ubuntuUdpPort: Int = 9,
    val ubuntuExtraArgs: String = "",
    val alternateHosts: List<String> = emptyList(),
    internal val credentialsPending: Boolean = false
) {
    companion object {
        // 唤醒模式常量
        const val WOL_MODE_LOCAL = 1
        const val WOL_MODE_SSH = 3

        // SSH认证方式常量
        const val SSH_AUTH_PASSWORD = 1
        const val SSH_AUTH_KEY = 2
        // Existing values 1 and 2 still select only the previously active credential.
        const val SSH_AUTH_MANUAL = 4
        private const val SSH_AUTH_ALL = SSH_AUTH_PASSWORD or SSH_AUTH_KEY or SSH_AUTH_MANUAL
        internal fun validAuthMask(mask: Int) = mask != 0 && mask and SSH_AUTH_ALL == mask

        // 唤醒平台驱动常量
        const val WAKE_METHOD_ETHERWAKE = 1
        const val WAKE_METHOD_MERLIN = 2
        const val WAKE_METHOD_VYOS = 3
        const val WAKE_METHOD_WOL = 4
        const val WAKE_METHOD_UBUNTU = 5

        // 默认端口常量
        const val DEFAULT_UDP_PORT = 9
        const val DEFAULT_SSH_PORT = 22
    }
}

internal const val MAX_SSH_HOSTS = 5

internal fun sshHosts(input: List<String>): List<String> {
    val result = ArrayList<String>(input.size)
    val seen = HashSet<String>(input.size)
    for (value in input) {
        val host = value.trim()
        if (host.isEmpty()) continue
        // Preserve zone identifiers and the original spelling used by known_hosts.
        val raw = if (':' in host) host.removeSurrounding("[", "]") else host
        val address = raw.substringBefore('%')
        val identity = if (':' in address && validSshHost(host)) {
            runCatching { InetAddress.getByName(address).hostAddress }.getOrNull()
                ?.let { it + "%" + raw.substringAfter('%', "") } ?: raw
        } else raw.lowercase()
        if (seen.add(identity)) result.add(host)
    }
    return result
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

internal fun WakeConfig.hosts(): List<String> {
    if (alternateHosts.isEmpty()) return listOfNotNull(routerHost.trim().takeIf { it.isNotEmpty() })
    val input = ArrayList<String>(alternateHosts.size + 1)
    input.add(routerHost)
    input.addAll(alternateHosts)
    return sshHosts(input)
}
