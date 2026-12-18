package ltd.aibit.candywake.security

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Properties
import java.util.concurrent.locks.ReentrantLock

/**
 * 跨进程文件键值存储。
 *
 * 每个操作同时持有进程内 ReentrantLock 和操作系统 FileLock，
 * 避免进程内重入与多进程检查/写入竞争。写入使用临时文件 + fsync + rename。
 */
internal class CrossProcessFileStore(
    context: Context,
    fileName: String
) {
    private val file = File(context.applicationContext.filesDir, fileName)
    private val lockFile = File(file.path + ".lock")

    private companion object {
        /** Same-process instances must not race for the same OS file lock. */
        val processLock = ReentrantLock()
    }

    fun <T> withLock(block: () -> T): T {
        processLock.lock()
        try {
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

    fun readLocked(): Properties = Properties().apply {
        if (file.exists()) file.inputStream().use { load(it) }
    }

    private fun writeLocked(properties: Properties) {
        file.parentFile?.mkdirs()
        val temp = File.createTempFile("store_", ".tmp", file.parentFile)
        try {
            FileOutputStream(temp).use { output ->
                properties.store(output, null)
                output.fd.sync()
            }
            if (!temp.renameTo(file)) throw java.io.IOException("Cross-process store commit failed")
        } finally {
            temp.delete()
        }
    }

    fun read(): Properties = withLock { readLocked() }

    fun update(block: (Properties) -> Unit) = updateIfChanged {
        block(it)
        true
    }

    // Check and commit within the same OS lock. Unchanged values need no fsync or rename.
    fun updateIfChanged(block: (Properties) -> Boolean) = withLock {
        val values = readLocked()
        if (block(values)) writeLocked(values)
    }

    /**
     * 首次启动时从旧 SharedPreferences 复制指定前缀的键。
     * 文件存在即视为已迁移，避免子进程反复写入。
     */
    fun migrateOnce(context: Context, name: String, keyFilter: (String) -> Boolean) {
        // A complete file is published by rename. Only first use needs legacy storage.
        if (file.exists()) return
        withLock {
            if (file.exists()) return@withLock
            val values = Properties()
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (key, value) ->
                if (keyFilter(key) && value is String) values[key] = value
            }
            writeLocked(values)
        }
    }
}
