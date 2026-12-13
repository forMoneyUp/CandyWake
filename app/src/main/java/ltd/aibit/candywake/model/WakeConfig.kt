package ltd.aibit.candywake.model

import java.util.UUID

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
    val alternateHosts: List<String> = emptyList()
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
