package ltd.aibit.candywake.util

import ltd.aibit.candywake.model.*

object SecurityUtils {
    private val DANGEROUS_SHELL_CHARS = charArrayOf(';', '&', '|', '`', '$', '\n', '\r', '>', '<')
    private val MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
    private val HOST_ALLOWED_REGEX = Regex("^[A-Za-z0-9._:%\\[\\]-]+$")
    private val INTERFACE_ALLOWED_REGEX = Regex("^[A-Za-z0-9_.:@-]+$")

    private val REMOTE_ARGUMENTS = Regex("[A-Za-z0-9_.:@%=+, /-]*")
    fun areSafeRemoteArguments(value: String) = REMOTE_ARGUMENTS.matches(value)
    fun isValidPortInput(value: String) = value.isBlank() || value.trim().toIntOrNull()?.let(::isValidPort) == true

    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    fun isValidCompleteIpv4(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false

        val parts = trimmed.split(".")

        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() &&
                    part.length <= 3 &&
                    part.all { it.isDigit() } &&
                    (part.toIntOrNull() ?: 256) <= 255
        }
    }

    fun isStorable(config: WakeConfig): Boolean =
        hasSafeShellFields(config) && isValidMac(config.macAddress) &&
            (config.wolMode != WakeConfig.WOL_MODE_LOCAL ||
                (if (config.useUnicast) config.unicastAddress.isNotBlank() && isValidWakeTarget(config.unicastAddress)
                 else isValidCompleteIpv4(config.broadcastAddress))) &&
            (config.wolMode != WakeConfig.WOL_MODE_SSH || (validSshHost(config.routerHost) && config.sshUsername.isNotBlank())) &&
            hasValidRemoteTargets(config) &&
            isValidPort(config.udpPort) && isValidPort(config.sshPort) &&
            isValidPort(config.wolUdpPort) && isValidPort(config.ubuntuUdpPort) &&
            areSafeRemoteArguments(config.ethExtraArgs) && areSafeRemoteArguments(config.merlinExtraArgs) &&
            areSafeRemoteArguments(config.vyosExtraArgs) && areSafeRemoteArguments(config.wolExtraArgs) &&
            areSafeRemoteArguments(config.ubuntuExtraArgs)

    fun hasValidRemoteTargets(config: WakeConfig): Boolean = with(config) {
        isValidInterfaceName(ethInterface) && isValidInterfaceName(merlinInterface) &&
            isValidInterfaceName(vyosInterface) && isValidWakeTarget(wolTargetBroadcast) &&
            isValidWakeTarget(ubuntuTargetBroadcast)
    }

    fun hasSafeShellFields(config: WakeConfig): Boolean = with(config) {
        (wolMode != WakeConfig.WOL_MODE_SSH || WakeConfig.validAuthMask(sshAuthMethod)) &&
            isShellSafe(macAddress) && isShellSafe(routerHost) &&
            alternateHosts.size < MAX_SSH_HOSTS && alternateHosts.all(::validSshHost) && isShellSafe(sshUsername) &&
            isShellSafe(broadcastAddress) && isShellSafe(unicastAddress) &&
            isShellSafe(ethInterface) && isShellSafe(ethExtraArgs) &&
            isShellSafe(merlinInterface) && isShellSafe(merlinExtraArgs) &&
            isShellSafe(vyosInterface) && isShellSafe(vyosExtraArgs) &&
            isShellSafe(wolTargetBroadcast) && isShellSafe(wolExtraArgs) &&
            isShellSafe(ubuntuTargetBroadcast) && isShellSafe(ubuntuExtraArgs)
    }

    fun isShellSafe(text: String): Boolean {
        return text.none { it in DANGEROUS_SHELL_CHARS }
    }

    fun cleanMacAddress(mac: String): String {
        if (mac.length == 17 && MAC_REGEX.matches(mac)) return mac
        val pureHex = mac
            .replace(":", "")
            .replace("-", "")
            .replace(" ", "")
            .uppercase()

        if (pureHex.length == 12 && pureHex.all { it in "0123456789ABCDEF" }) {
            return pureHex.chunked(2).joinToString(":")
        }
        return mac.trim()
    }

    fun isValidMac(mac: String): Boolean {
        return MAC_REGEX.matches(mac.uppercase())
    }

    /**
     * SSH Host 是 JSch 的连接参数，不是远程 shell 命令参数。
     * 因此这里不能使用 isShellSafe() 代替 Host 校验。
     * 允许 IPv4、IPv6、域名、IPv6 方括号写法以及常见 zone id。
     */
    fun isValidHost(host: String): Boolean {
        val value = host.trim()
        return value.isNotBlank() &&
                value.length <= MAX_SSH_INPUT &&
                HOST_ALLOWED_REGEX.matches(value)
    }

    /**
     * 网络接口名不是完整 shell 命令，只允许常见接口名字符。
     * 空值由调用方决定是否使用默认接口。
     */

    fun isValidInterfaceName(interfaceName: String): Boolean {
        val value = interfaceName.trim()
        if (value.isBlank()) return true
        if (value.length > 15) return false
        return INTERFACE_ALLOWED_REGEX.matches(value)
    }

    /**
     * WOL 目标地址可以是 IP 或主机名；这里负责阻止命令注入，
     * 不把它误当成 SSH Host，也不强制限定为某一种 IP 格式。
     */
    fun isValidWakeTarget(target: String): Boolean {
        val value = target.trim()
        if (value.isBlank()) return true
        if (value.length > 255) return false
        if (value.any { it.isWhitespace() }) return false
        return !value.startsWith("-") && HOST_ALLOWED_REGEX.matches(value)
    }

    fun isValidPort(port: Int): Boolean {
        return port in MIN_PORT..MAX_PORT
    }

    fun safeParsePort(portStr: String, default: Int): Int {
        return portStr.trim().toIntOrNull()?.takeIf { isValidPort(it) } ?: default
    }
}