package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.util.SecurityUtils

/** 构造命令文本。预览可传入编辑中的配置，SSH 调用方须先通过执行校验。 */
internal fun buildWakeCommand(config: WakeConfig, preview: Boolean = true): String? {
    val mac = SecurityUtils.cleanMacAddress(config.macAddress.trim())
    return when (config.sshWakeMethod) {
        WakeConfig.WAKE_METHOD_ETHERWAKE ->
            interfaceCommand("etherwake", config.ethInterface, normalizeEtherwakeExtraArgs(config.ethExtraArgs, preview), mac)
        WakeConfig.WAKE_METHOD_MERLIN ->
            interfaceCommand("ether-wake", config.merlinInterface, cleanOptions(config.merlinExtraArgs, forMerlin = true), mac)
        WakeConfig.WAKE_METHOD_VYOS -> {
            val iface = config.vyosInterface.trim().ifBlank { "eth0" }
            val extra = config.vyosExtraArgs.trim()
            if (extra.isBlank()) "execute wake-on-lan interface $iface host $mac"
            else "execute wake-on-lan $extra interface $iface host $mac"
        }
        WakeConfig.WAKE_METHOD_WOL ->
            broadcastCommand("wol", config.wolTargetBroadcast, config.wolUdpPort, config.wolExtraArgs, mac)
        WakeConfig.WAKE_METHOD_UBUNTU ->
            broadcastCommand("wakeonlan", config.ubuntuTargetBroadcast, config.ubuntuUdpPort, config.ubuntuExtraArgs, mac)
        else -> null
    }
}

private fun interfaceCommand(program: String, name: String, extra: String, mac: String) = buildString {
    append(program)
    if (extra.isNotBlank()) append(' ').append(extra)
    val iface = name.trim()
    if (iface.isNotBlank()) append(" -i ").append(iface)
    append(' ').append(mac)
}

private fun broadcastCommand(program: String, target: String, port: Int, args: String, mac: String) = buildString {
    append(program)
    val extra = cleanOptions(args)
    if (extra.isNotBlank()) append(' ').append(extra)
    append(" -i ").append(target.trim().ifBlank { "192.168.1.255" })
    append(" -p ").append(port).append(' ').append(mac)
}

private val whitespace by lazy { Regex("\\s+") }

private fun cleanOptions(args: String, forMerlin: Boolean = false): String {
    if (args.isBlank() || args == "-b") return args
    val parts = args.trim().split(whitespace)
    return buildString {
        var index = 0
        while (index < parts.size) {
            val part = parts[index++]
            val reserved = when (part) {
                "-i" -> true
                "--interface" -> forMerlin
                "--ipaddr", "--ip", "-p", "--port" -> !forMerlin
                else -> false
            }
            if (reserved) {
                if (index < parts.size && !parts[index].startsWith("-")) index++
            } else {
                if (isNotEmpty()) append(' ')
                append(part)
            }
        }
    }
}

private fun normalizeEtherwakeExtraArgs(args: String, preview: Boolean): String {
    if (args.isBlank() || args == "-b") return args
    val parts = args.trim().split(whitespace)
    // 最多两个独立开关和一对 SecureOn 参数。
    val result = ArrayList<String>(4)
    var index = 0
    while (index < parts.size) {
        when (val part = parts[index++]) {
            "-b", "-D" -> if (part !in result) result.add(part)
            "-i", "--interface" -> {
                // 只跳过接口值，不吞掉后续选项。其他未识别的单项（含 -i=）直接忽略。
                if (index < parts.size && !parts[index].startsWith("-")) index++
            }
            "-p" -> {
                val value = parts.getOrNull(index)
                if (value == null) {
                    if (preview && "-p" !in result) result.add("-p")
                    continue
                }
                if (value.startsWith("-")) continue
                index++
                if ("-p" !in result && (secureOnIpv4.matches(value) ||
                        (secureOnHex.matches(value) && (preview || value.length == 17)))) {
                    result.add("-p")
                    result.add(value)
                }
            }
        }
    }
    return result.joinToString(" ")
}

// 六字节十六进制完整值也在这个范围内。预览保留原有的输入中间态。
private val secureOnHex by lazy { Regex("""(?:[0-9A-Fa-f]{2}:){0,5}[0-9A-Fa-f]{0,2}""") }
private val secureOnIpv4 by lazy {
    Regex("""^(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$""")
}
