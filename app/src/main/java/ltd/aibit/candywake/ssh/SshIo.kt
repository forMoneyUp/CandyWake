package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.util.ensureOperationActive
import ltd.aibit.candywake.util.ensureThreadActive
import android.content.Context
import android.content.ContentResolver
import androidx.core.net.toUri
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException

internal const val PRIVATE_KEY_LIMIT = 256 * 1024
internal const val WAKE_OUTPUT_LIMIT = 64 * 1024
internal const val SCAN_OUTPUT_LIMIT = 256 * 1024

/** JSch 在接收线程写入；超限后丢弃后续字节，避免接收线程异常掩盖超限原因。 */
internal class BoundedSshOutput(
    private val limit: Int,
    private val onClose: (() -> Unit)? = null
) : OutputStream() {
    private val buffer = ByteArrayOutputStream(minOf(limit, 512))
    override fun close() { onClose?.invoke() }
    @Volatile var exceeded = false
        private set

    init { require(limit > 0) }
    @Synchronized override fun write(value: Int) {
        if (buffer.size() < limit) buffer.write(value) else exceeded = true
    }
    @Synchronized override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        val count = minOf(length, limit - buffer.size())
        buffer.write(bytes, offset, count)
        if (count < length) exceeded = true
    }
    @Synchronized fun bytes(): ByteArray = buffer.toByteArray()
    @Synchronized fun text(): String = buffer.toString("UTF-8")
}

internal class SshReadLimitException(val source: SshReadSource, val limit: Int) :
    IOException("SSH input exceeds configured byte limit")

/** 每次只读剩余容量，满额后最多额外读取一个字节以判断是否超限。 */
internal fun InputStream.readBoundedSshKey(): ByteArray {
    // 直接填入有界缓冲，避免为通常只有几 KiB 的文件再建一个输出流。
    var buffer = ByteArray(8192)
    var used = 0
    try {
        while (used < PRIVATE_KEY_LIMIT) {
            ensureThreadActive()
            if (used == buffer.size) {
                val previous = buffer
                buffer = previous.copyOf(minOf(previous.size * 2, PRIVATE_KEY_LIMIT))
                previous.fill(0)
            }
            val count = read(buffer, used, minOf(8192, buffer.size - used))
            if (count < 0) return buffer.copyOf(used)
            used += count
        }
        if (read() != -1) throw SshReadLimitException(SshReadSource.PRIVATE_KEY, PRIVATE_KEY_LIMIT)
        return buffer.copyOf(used)
    } finally {
        buffer.fill(0)
    }
}

internal suspend fun Context.readSshPrivateKey(uri: String?): ByteArray? = withContext(Dispatchers.IO) {
    ensureOperationActive()
    if (uri.isNullOrBlank()) return@withContext null
    val source = uri.toUri()
    // SAF providers may return a pipe. Cancelling the coroutine must also unblock open/read.
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        val reading = AtomicReference<InputStream?>()
        continuation.invokeOnCancellation {
            try { signal.cancel() } finally {
                try { reading.getAndSet(null)?.close() } catch (_: IOException) { }
            }
        }
        try {
            val stream = if (source.scheme == ContentResolver.SCHEME_CONTENT) {
                contentResolver.openAssetFileDescriptor(source, "r", signal)?.let { descriptor ->
                    try { descriptor.createInputStream() } catch (e: Exception) { descriptor.close(); throw e }
                }
            } else contentResolver.openInputStream(source)
            val bytes = stream?.use {
                reading.set(it)
                if (continuation.isActive) it.readBoundedSshKey() else null
            }
            continuation.resume(bytes)
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        } finally {
            reading.set(null)
        }
    }
}
