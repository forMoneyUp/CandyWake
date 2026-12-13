package ltd.aibit.candywake

import ltd.aibit.candywake.util.ensureOperationActive
import ltd.aibit.candywake.util.ensureThreadActive
import ltd.aibit.candywake.util.rethrowCancellation
import ltd.aibit.candywake.util.readCancellable
import kotlinx.coroutines.runInterruptible
import android.content.Context
import ltd.aibit.candywake.schedule.findLanNetwork
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

data class LanDevice(
    val ipAddress: String,
    val macAddress: String
)

data class LanNetworkInfo(
    val localIp: String,
    val broadcastAddress: String,
    val prefixLength: Int,
    val interfaceName: String = ""
)

data class LanScanResult(
    val networkInfo: LanNetworkInfo,
    val devices: List<LanDevice>,
    val message: String? = null
)

object LanScanner {

    /*
     * 普通家庭局域网一般是 /24。
     *
     * 大于 254 个可用主机地址时不主动扫描，
     * 避免 /16 等大型网段造成大量网络请求。
     */
    private const val MAX_SCAN_HOSTS = 254

    /*
     * 并发探测数量。
     *
     * 不使用 254 个协程同时发送，
     * 避免给手机网络栈造成过大压力。
     */
    private const val SCAN_CONCURRENCY = 32

    /*
     * 单个主机的可达性探测超时。
     *
     * 这里不是依靠 isReachable() 判断设备是否存在，
     * 主要目的是尽可能触发内核邻居发现 / ARP。
     */
    private const val REACHABLE_TIMEOUT_MS = 300

    private val WHITESPACE = Regex("\\s+")
    private val MAC_REGEX =
        Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

    /**
     * 获取当前 Wi-Fi / Ethernet 的 IPv4 网络信息。
     *
     * 不使用移动数据。
     */
    fun getCurrentNetworkInfo(
        context: Context
    ): LanNetworkInfo? {

        val connectivityManager =
            context.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as? ConnectivityManager
                ?: return null

        // 优先使用当前活跃网络，其次检查其他可用网络。
        val network = findLanNetwork(connectivityManager) ?: return null

        val capabilities =
            connectivityManager.getNetworkCapabilities(network)
                ?: return null

        /*
         * 只允许 Wi-Fi / Ethernet。
         */
        val supported =
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_WIFI
            ) ||
                    capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_ETHERNET
                    )

        if (!supported) {
            return null
        }

        val linkProperties =
            connectivityManager.getLinkProperties(network)
                ?: return null
        val interfaceName =
            linkProperties.interfaceName
                ?.takeIf { it.isNotBlank() }
                ?: return null
        val ipv4Link =
            linkProperties.linkAddresses
                .firstOrNull { linkAddress ->
                    linkAddress.address is Inet4Address &&
                            !linkAddress.address.isLoopbackAddress
                }
                ?: return null

        val localAddress =
            ipv4Link.address as? Inet4Address
                ?: return null

        val prefixLength =
            ipv4Link.prefixLength

        if (prefixLength !in 1..30) {
            return null
        }

        val localIp =
            localAddress.hostAddress
                ?: return null

        val localLong =
            ipv4ToLong(localIp)
                ?: return null

        val mask =
            prefixMask(prefixLength)

        val broadcastLong =
            (localLong and mask) or
                    (mask.inv() and 0xffffffffL)

        val broadcastAddress =
            longToIpv4(broadcastLong)

        return LanNetworkInfo(
            localIp = localIp,
            broadcastAddress = broadcastAddress,
            prefixLength = prefixLength,
            interfaceName = interfaceName
        )
    }
    /**
     * 执行一次性局域网扫描。
     *
     * 用户点击“扫描添加”后才会调用。
     *
     * 扫描结束后不会保存扫描器实例，也不会启动后台任务。
     */
    suspend fun scan(
        context: Context
    ): LanScanResult? = withContext(Dispatchers.IO) {
        ensureOperationActive()

        val networkInfo =
            getCurrentNetworkInfo(context)
                ?: return@withContext null

        val localAddress =
            parseIpv4(networkInfo.localIp)
                ?: return@withContext null

        val localLong =
            ipv4ToLong(networkInfo.localIp)
                ?: return@withContext null

        val prefixLength =
            networkInfo.prefixLength

        val mask =
            prefixMask(prefixLength)

        val networkAddress =
            localLong and mask

        val broadcastLong =
            (networkAddress or
                    (mask.inv() and 0xffffffffL))

        val firstHost =
            networkAddress + 1L

        val lastHost =
            broadcastLong - 1L

        val hostCount =
            if (lastHost >= firstHost) {
                lastHost - firstHost + 1L
            } else {
                0L
            }

        /*
         * 当前实现最多主动扫描 254 个地址。
         *
         * 但广播地址仍然使用真实 prefix 计算出来的值。
         */
        if (hostCount > MAX_SCAN_HOSTS) {
            return@withContext LanScanResult(
                networkInfo = networkInfo,
                devices = emptyList(),
                message = context.getString(R.string.lan_scan_subnet_too_large)
            )
        }

        /*
         * 先读取一次现有邻居表。
         *
         * 如果手机之前已经和设备通信过，
         * 这里可能已经有结果。
         */
        val neighbors = LinkedHashMap<String, LanDevice>()
        readNeighborTable(networkInfo.interfaceName, neighbors)

        /*
         * 找到当前 IPv4 对应的 NetworkInterface。
         *
         * isReachable() 如果能拿到对应接口，
         * 优先使用接口版本。
         */
        val localInterface =
            try {
                NetworkInterface.getByInetAddress(localAddress)
            } catch (error: Exception) {
                rethrowCancellation(error)
                null
            } ?: try {
                NetworkInterface.getByName(networkInfo.interfaceName)
            } catch (error: Exception) {
                rethrowCancellation(error)
                null
            }

        /*
         * 生成需要探测的地址。
         *
         * 排除手机自己的 IP。
         */
        val targets = (firstHost..lastHost).asSequence()
            .filter { it != localLong }
            .map(::longToIpv4)

        /*
         * 并发探测。
         *
         * 注意：
         * isReachable() 的返回值本身不作为最终设备判断依据。
         *
         * 这里主要用于尽可能让 Android 内核产生
         * 邻居发现 / ARP 流量。
         */
        coroutineScope {

            targets
                .chunked(SCAN_CONCURRENCY)
                .forEach { batch ->
                    ensureOperationActive()

                    batch
                        .map { ip ->
                            async(Dispatchers.IO) {

                                try {
                                    ensureOperationActive()
                                    runInterruptible {
                                        val target =
                                            InetAddress.getByName(ip)

                                        if (localInterface != null) {
                                            target.isReachable(
                                                localInterface,
                                                1,
                                                REACHABLE_TIMEOUT_MS
                                            )
                                        } else {
                                            target.isReachable(
                                                REACHABLE_TIMEOUT_MS
                                            )
                                        }
                                    }
                                } catch (error: Exception) {
                                    rethrowCancellation(error)
                                    ensureOperationActive()
                                    false
                                }
                            }
                        }
                        .awaitAll()
                }
        }

        /*
         * 给内核一点时间更新 ARP / neighbor table。
         *
         * 使用 delay，不阻塞线程。
         */
        delay(300.milliseconds)
        // 扫描期间网络发生变化，放弃本次扫描结果。
        if (getCurrentNetworkInfo(context) != networkInfo) {
            return@withContext null
        }

        // 第二次读取覆盖同一地址的旧记录，保留首次出现顺序。
        readNeighborTable(networkInfo.interfaceName, neighbors)
        val devices = sortedNeighbors(neighbors.values, localLong, firstHost..lastHost)

        // 防止读取邻居表期间网络发生变化。
        if (getCurrentNetworkInfo(context) != networkInfo) {
            return@withContext null
        }

        LanScanResult(
            networkInfo = networkInfo,
            devices = devices
        )
    }

    /**
     * 读取 Android ARP / neighbor table。
     *
     * 第一优先级：
     * /proc/net/arp
     *
     * 第二优先级：
     * /system/bin/ip neigh
     *
     * ip 命令在普通 Android App 上不保证存在，
     * 所以这里只作为 fallback。
     */
    private suspend fun readNeighborTable(
        interfaceName: String,
        result: MutableMap<String, LanDevice>
    ) {
        /*
         * ---------------------------------------------------------
         * 1. /proc/net/arp
         * ---------------------------------------------------------
         */
        try {

            val arpFile =
                File("/proc/net/arp")

            if (arpFile.exists() && arpFile.canRead()) {

                arpFile.bufferedReader().useLines { lines ->

                    lines
                        .drop(1)
                        .forEach { line ->
                            ensureThreadActive()

                            val parts = line.trim().split(WHITESPACE)

                            /*
                             * 标准格式：
                             *
                             * IP address
                             * HW type
                             * Flags
                             * HW address
                             * Mask
                             * Device
                             *
                             * 例如：
                             * 192.168.10.1 0x1 0x2 aa:bb:cc:dd:ee:ff * wlan0
                             */
                            if (parts.size < 6) {
                                return@forEach
                            }
// 只接受当前网络接口的 ARP 记录。
                            if (parts[5] != interfaceName) {
                                return@forEach
                            }
                            val ip =
                                parts[0].trim()

                            val flags =
                                parts[2].trim()

                            val mac =
                                normalizeMac(parts[3])

                            /*
                             * 只接受已解析的 ARP 条目。
                             *
                             * 0x2 = complete
                             * 0x6 = complete + permanent
                             */
                            if (
                                flags != "0x2" &&
                                flags != "0x6"
                            ) {
                                return@forEach
                            }

                            if (!isValidIpv4(ip)) {
                                return@forEach
                            }

                            if (!isValidMac(mac)) {
                                return@forEach
                            }

                            result[ip] =
                                LanDevice(
                                    ipAddress = ip,
                                    macAddress = mac
                                )
                        }
                }
            }

        } catch (error: Exception) {
            rethrowCancellation(error)
            ensureOperationActive()
            /*
             * 某些 Android 版本可能限制访问 /proc。
             * 不影响后面的 fallback。
             */
        }

        /*
         * ---------------------------------------------------------
         * 2. ip neigh fallback
         * ---------------------------------------------------------
         *
         * 普通 App 上不保证可以执行。
         * 所以这里任何失败都直接忽略。
         */
        readIpNeighborTable(result, interfaceName)
    }

    /**
     * 尝试读取：
     *
     * /system/bin/ip neigh show
     *
     * 如果系统没有该命令，直接返回。
     */
    private suspend fun readIpNeighborTable(
        result: MutableMap<String, LanDevice>,
        interfaceName: String
    ) {

        val commands =
            listOf(
                listOf(
                    "/system/bin/ip",
                    "neigh",
                    "show"
                ),
                listOf(
                    "ip",
                    "neigh",
                    "show"
                )
            )

        for (command in commands) {
            ensureOperationActive()
            var process: Process? = null
            try {
                val activeProcess =
                    ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .start()

                process = activeProcess
                val exitCode = activeProcess.readCancellable {
                    activeProcess.inputStream
                        .bufferedReader()
                        .useLines { lines ->

                            lines.forEach { line ->
                                ensureThreadActive()

                                /*
                                 * 常见格式：
                                 *
                                 * 192.168.10.1 dev wlan0
                                 * lladdr aa:bb:cc:dd:ee:ff REACHABLE
                                 */
                                val parts = line.trim().split(WHITESPACE)

                                if (parts.size < 4) {
                                    return@forEach
                                }
// 只接受当前网络接口的邻居记录。
                                val deviceIndex = parts.indexOf("dev")

                                if (
                                    deviceIndex < 0 ||
                                    parts.getOrNull(deviceIndex + 1) != interfaceName
                                ) {
                                    return@forEach
                                }
                                val ip =
                                    parts[0].trim()

                                if (!isValidIpv4(ip)) {
                                    return@forEach
                                }

                                val mac = parts.firstNotNullOfOrNull {
                                    normalizeMac(it).takeIf(::isValidMac)
                                } ?: return@forEach

                                /*
                                 * 排除明确失败状态。
                                 */
                                val state =
                                    parts.lastOrNull()
                                        ?.uppercase(Locale.US)

                                if (
                                    state == "FAILED" ||
                                    state == "INCOMPLETE" ||
                                    state == "NOARP" ||
                                    state == "NONE"
                                ) {
                                    return@forEach
                                }

                                result[ip] =
                                    LanDevice(
                                        ipAddress = ip,
                                        macAddress = mac
                                    )
                            }
                        }

                    val code = activeProcess.waitFor()
                    ensureThreadActive()
                    code
                }

// 仅在命令成功执行时结束，否则尝试备用命令。
                if (exitCode == 0) {
                    return
                }

            } catch (error: Exception) {
                rethrowCancellation(error)
                ensureOperationActive()
                /*
                 * 当前命令不可用，继续尝试 fallback。
                 */
            } finally {
                process?.destroy()
                try { process?.inputStream?.close() } catch (_: Exception) { }
                try { process?.errorStream?.close() } catch (_: Exception) { }
                try { process?.outputStream?.close() } catch (_: Exception) { }
            }
        }
    }

    // 两个来源均已校验 MAC。每个地址只计算一次排序键，保留相同数值的原始顺序。
    internal fun sortedNeighbors(
        devices: Collection<LanDevice>,
        local: Long,
        hosts: LongRange
    ): List<LanDevice> = devices.mapNotNull { device ->
        val ip = ipv4ToLong(device.ipAddress) ?: return@mapNotNull null
        if (ip == 0L || ip == local || ip !in hosts) null else ip to device
    }.sortedBy { it.first }.map { it.second }

    /**
     * 严格 IPv4 校验。
     *
     * 禁止：
     * 192.168.001.1
     * 192.168.01.1
     *
     * 允许：
     * 192.168.0.1
     */
    private fun isValidIpv4(value: String): Boolean = ipv4ToLong(value) != null

    private fun isValidMac(
        value: String
    ): Boolean {

        if (!MAC_REGEX.matches(value)) {
            return false
        }

        /*
         * 排除全 0 / 全 FF。
         */
        if (
            value.equals(
                "00:00:00:00:00:00",
                ignoreCase = true
            )
        ) {
            return false
        }

        if (
            value.equals(
                "FF:FF:FF:FF:FF:FF",
                ignoreCase = true
            )
        ) {
            return false
        }

        return true
    }

    private fun normalizeMac(
        value: String
    ): String {

        return value
            .trim()
            .replace('-', ':')
            .uppercase(Locale.US)
    }

    private fun parseIpv4(
        value: String
    ): Inet4Address? {

        if (!isValidIpv4(value)) {
            return null
        }

        return try {
            InetAddress
                .getByName(value) as? Inet4Address
        } catch (error: Exception) {
            rethrowCancellation(error)
            null
        }
    }

    /**
     * IPv4 -> unsigned 32-bit Long。
     */
    internal fun ipv4ToLong(value: String): Long? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        var result = 0L
        for (part in parts) {
            if (part.length !in 1..3 || (part.length > 1 && part.startsWith('0'))) return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            result = (result shl 8) or octet.toLong()
        }
        return result
    }

    /**
     * unsigned 32-bit Long -> IPv4。
     */
    private fun longToIpv4(value: Long): String =
        "${(value shr 24) and 0xff}.${(value shr 16) and 0xff}.${(value shr 8) and 0xff}.${value and 0xff}"

    /**
     * 计算 IPv4 子网掩码。
     */
    private fun prefixMask(
        prefixLength: Int
    ): Long {

        if (prefixLength <= 0) {
            return 0L
        }

        if (prefixLength >= 32) {
            return 0xffffffffL
        }

        return (
                0xffffffffL
                        shl (32 - prefixLength)
                ) and 0xffffffffL
    }
}