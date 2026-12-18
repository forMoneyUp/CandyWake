package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.util.ensureThreadActive
import ltd.aibit.candywake.util.rethrowCancellation
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.util.concurrent.locks.ReentrantLock

/**
 * 所有进程共享文件锁，包括普通连接的检查、信任和清除。
 * 每次从磁盘加载，避免旧客户端使用过期的内存仓库；锁不覆盖网络握手。
 */
internal class FileHostKeyRepository(private val file: File) : HostKeyRepository {
    companion object { private val processLock = ReentrantLock() }

    private fun <T> locked(block: () -> T): T {
        processLock.lock()
        try {
            val lockFile = File(file.path + ".lock")
            lockFile.parentFile?.mkdirs()
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = raf.channel.lock()
                try {
                    return block()
                } finally {
                    lock.release()
                }
            }
        } finally {
            processLock.unlock()
        }
    }

    var lastIssue: SshIssue.HostKeyStorageFailed? = null
        private set

    private fun load(): HostKeyRepository {
        ensureThreadActive()
        try {
            val backup = File(file.path + ".bak")
            if (backup.exists() && !backup.renameTo(file)) throw java.io.IOException("Host key recovery failed")
            val jsch = JSch()
            if (file.exists()) {
                file.inputStream().use { jsch.setKnownHosts(it) }
            } else {
                jsch.setKnownHosts(ByteArrayInputStream(byteArrayOf()))
            }
            return jsch.hostKeyRepository
        } catch (e: Exception) {
            rethrowCancellation(e)
            lastIssue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, SshPhase.HOST_KEY_READ, sshExceptionType(e), sshFailureReason(e))
            throw e
        }
    }

    // JSch can fall back from [host]:port to the unqualified host. This app writes
    // individual endpoint records, so only the exact qualified entry may authorize it.
    private fun HostKeyRepository.entries(host: String?, type: String?): Array<HostKey>? {
        val matches = getHostKey(host, type)
        if (host == null || !host.startsWith('[')) return matches
        return matches?.filter { it.host.equals(host, ignoreCase = true) }?.toTypedArray()
    }

    private fun HostKeyRepository.verifyEndpoint(host: String, key: ByteArray): Int {
        val state = check(host, key)
        if (!host.startsWith('[') && state != HostKeyRepository.NOT_INCLUDED) return state
        val exact = entries(host, null)
        if (exact.isNullOrEmpty()) return HostKeyRepository.NOT_INCLUDED
        // A different key algorithm must not downgrade an existing trust to first use.
        if (state == HostKeyRepository.OK) {
            val value = android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP)
            if (exact.any { it.key == value }) return HostKeyRepository.OK
        }
        return HostKeyRepository.CHANGED
    }

    // One locked disk snapshot for the list only. Each real handshake still calls check().
    fun missing(hosts: List<String>, qualify: (String) -> String): List<String> = locked {
        val repository = load()
        hosts.filter { repository.entries(qualify(it), null).isNullOrEmpty() }
    }

    override fun check(host: String, key: ByteArray): Int = locked { load().verifyEndpoint(host, key) }
    override fun getKnownHostsRepositoryID(): String = file.absolutePath
    override fun getHostKey(): Array<HostKey>? = locked { load().hostKey }
    override fun getHostKey(host: String?, type: String?): Array<HostKey>? =
        locked { load().entries(host, type) }

    // 普通握手不能自行修改信任。只有显式确认的 confirm 才可保存。
    override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
    override fun remove(host: String, type: String?) { clear(host, type) }
    override fun remove(host: String, type: String?, key: ByteArray?) {
        locked {
            update({ it.remove(host, type, key) }) { it.entries(host, type).orEmpty().none { item ->
                key == null || item.key == android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP)
            } }
        }
    }

    fun confirm(candidate: HostKey, key: ByteArray, replaceChanged: Boolean): Boolean = locked {
        lastIssue = null
        val state = load().verifyEndpoint(candidate.host, key)
        if (state == HostKeyRepository.OK) return@locked true
        if (state == HostKeyRepository.CHANGED && !replaceChanged) return@locked false
        update({ repository ->
            if (replaceChanged) repository.remove(candidate.host, null)
            repository.add(candidate, null)
        }) { it.verifyEndpoint(candidate.host, key) == HostKeyRepository.OK }
    }

    fun clear(host: String, type: String? = null): Boolean = locked {
        lastIssue = null
        if (load().entries(host, type).isNullOrEmpty()) return@locked true
        val cleared = update({ it.remove(host, type) }) { it.entries(host, type).isNullOrEmpty() }
        lastIssue = lastIssue?.copy(operation = SshHostKeyOperation.CLEAR)
        cleared
    }

    /** JSch 吞掉写异常：临时文件重载核验，保留回滚副本直到提交后磁盘核验通过。 */
    private fun update(change: (HostKeyRepository) -> Unit, verify: (HostKeyRepository) -> Boolean): Boolean {
        load() // 先恢复中断的事务；同一共享锁内没有其他读写者。
        file.parentFile?.mkdirs()
        val existed = file.exists()
        val original = try { if (existed) file.readBytes() else byteArrayOf() } catch (error: Exception) {
            rethrowCancellation(error)
            lastIssue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, SshPhase.HOST_KEY_READ, sshExceptionType(error), sshFailureReason(error))
            return false
        }
        var staged: File? = null
        var backupStage: File? = null
        val backup = File(file.path + ".bak")
        var phase = SshPhase.HOST_KEY_WRITE
        var backupReady = false
        var committed = false
        try {
            staged = File.createTempFile("known_hosts_", ".tmp", file.parentFile)
            backupStage = File.createTempFile("known_hosts_backup_", ".tmp", file.parentFile)
            staged.writeBytes(original)
            val stagingJsch = JSch().apply { setKnownHosts(staged.absolutePath) }
            change(stagingJsch.hostKeyRepository)
            val stagedJsch = JSch().apply { setKnownHosts(staged.absolutePath) }
            // 清除目标记录本身不足以证明完整写入；同时核对所有可信密钥及标记。
            fun records(repository: HostKeyRepository) = repository.hostKey.orEmpty().map {
                listOf(it.host, it.type, it.key, it.marker, it.comment)
            }
            ensureThreadActive()
            phase = SshPhase.HOST_KEY_VERIFY
            if (records(stagingJsch.hostKeyRepository) != records(stagedJsch.hostKeyRepository) ||
                !verify(stagedJsch.hostKeyRepository)) {
                lastIssue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, phase, reason = SshFailureReason.VERIFICATION_FAILED)
                return false
            }
            val expected = staged.readBytes()
            // 显式 sync，不能依赖 JSch 内部会吞掉异常的 sync。
            ensureThreadActive()
            phase = SshPhase.HOST_KEY_WRITE
            java.io.FileOutputStream(staged, true).use { it.fd.sync() }
            java.io.FileOutputStream(backupStage).use { it.write(original); it.fd.sync() }
            if (!backupStage.renameTo(backup)) throw java.io.IOException("Host key backup commit failed")
            backupReady = true
            ensureThreadActive()
            if (!staged.renameTo(file)) throw java.io.IOException("Host key commit failed")
            committed = true
            phase = SshPhase.HOST_KEY_VERIFY
            ensureThreadActive()
            val reloaded = JSch().apply { file.inputStream().use { setKnownHosts(it) } }
            if (!file.readBytes().contentEquals(expected) || !verify(reloaded.hostKeyRepository)) {
                lastIssue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, phase, reason = SshFailureReason.VERIFICATION_FAILED)
                return false
            }
            ensureThreadActive()
            phase = SshPhase.HOST_KEY_WRITE
            if (!backup.delete()) throw java.io.IOException("Host key backup cleanup failed")
            backupReady = false
            return true
        } catch (error: Exception) {
            rethrowCancellation(error)
            lastIssue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, phase, sshExceptionType(error), sshFailureReason(error))
            return false
        } finally {
            // 验证或保存失败均保留旧信任；恢复失败时留下备份，下次读取先恢复并失败关闭。
            if (backupReady) {
                if (!committed) backup.delete()
                else if (existed) backup.renameTo(file)
                else if (file.delete()) backup.delete()
            }
            staged?.delete()
            backupStage?.delete()
        }
    }
}
