package ltd.aibit.candywake.security

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri


/**
 * 私钥URI独立存储
 *
 * 除设备 -> URI 的持久化映射外，这里还统一负责旧 URI 授权释放：
 * 只有当没有任何设备记录或临时编辑仍引用该 URI 时，才释放持久读授权。
 */
class SshPrivateKeyStore(
    context: Context
) {
    companion object {
        private const val PREF_NAME = "wol4_ssh_private_key"
        private const val DEVICE_PRIVATE_KEY_URI_PREFIX =
            "private_key_uri_device_"

        /**
         * 多个 SshPrivateKeyStore 实例共享同一进程内的偏好设置，
         * 临时引用也必须进程内共享，检查与释放才能保持原子。
         */
        private val lock = Any()
        private val temporaryUses = mutableMapOf<String, Int>()
    }

    private val contentResolver = context.contentResolver
    private val files = CrossProcessFileStore(context, "wol4_ssh_private_key.properties")

    init {
        files.migrateOnce(context, PREF_NAME) { it.startsWith(DEVICE_PRIVATE_KEY_URI_PREFIX) }
    }

    /**
     * 保存指定设备的 SSH 私钥 URI。
     */
    fun savePrivateKeyUri(deviceId: String, uri: String) = synchronized(lock) {
        if (deviceId.isNotBlank()) {
            val key = DEVICE_PRIVATE_KEY_URI_PREFIX + deviceId
            var previous: String? = null
            files.updateIfChanged { values ->
                previous = values.getProperty(key)
                if (previous == uri.takeUnless { it.isBlank() }) return@updateIfChanged false
                if (uri.isBlank()) values.remove(key) else values.setProperty(key, uri)
                true
            }
            if (previous != uri) releaseIfUnused(previous)
            previous.orEmpty() != uri
        } else false
    }

    /**
     * 获取指定设备的 SSH 私钥 URI。
     */
    fun getPrivateKeyUri(deviceId: String): String? = synchronized(lock) {
        if (deviceId.isBlank()) {
            null
        } else {
            files.read().getProperty(DEVICE_PRIVATE_KEY_URI_PREFIX + deviceId)?.takeIf {
                when (it.toUri().scheme) {
                    "content", "file", "android.resource" -> true
                    else -> false
                }
            }
        }
    }

    /**
     * 清除指定设备的 SSH 私钥 URI。
     */
    fun clearPrivateKey(deviceId: String) = savePrivateKeyUri(deviceId, "")

    /**
     * 临时编辑（例如尚未保存的新设备）引用某个 URI 时登记一次。
     *
     * 临时引用只存在于内存中：未落库的编辑在进程结束后本来也会消失，
     * 因此不需要改变现有偏好存储格式。
     */
    internal fun retainTemporaryUri(uri: String) = synchronized(lock) {
        if (uri.isNotBlank()) {
            temporaryUses[uri] = (temporaryUses[uri] ?: 0) + 1
        }
    }

    /**
     * 临时编辑结束引用时释放一次；只有最后一个引用消失后才考虑释放系统授权。
     */
    internal fun releaseTemporaryUri(uri: String, pendingCommit: Boolean = false) = synchronized(lock) {
        if (uri.isNotBlank()) {
            val count = temporaryUses[uri]
            if (count != null) {
                if (count <= 1) {
                    temporaryUses.remove(uri)
                } else {
                    temporaryUses[uri] = count - 1
                }

                if (!pendingCommit) releaseIfUnused(uri)
            }
        }
    }

    /**
     * 旧 URI 仍被任何设备或临时编辑引用时不得释放。
     * 调用方必须持有 [lock]。
     */
    private fun releaseIfUnused(uri: String?) {
        if (uri.isNullOrBlank()) return

        if ((temporaryUses[uri] ?: 0) > 0) return

        files.withLock {
            val stillStored = files.readLocked().any { (key, value) ->
                key is String && key.startsWith(DEVICE_PRIVATE_KEY_URI_PREFIX) && value == uri
            }
            if (stillStored) return@withLock

            // 只释放当前操作明确替换/删除掉的 URI，绝不批量清理历史授权。
            val parsed = uri.toUri()
            if (parsed.scheme != ContentResolver.SCHEME_CONTENT) return@withLock

            try {
                contentResolver.releasePersistableUriPermission(
                    parsed,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // 授权已经不存在（例如被系统回收）时忽略。
            }
        }
    }
}
