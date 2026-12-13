package ltd.aibit.candywake.util

import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 阻塞 API 可能包装取消原因；取消永远不进入普通业务结果。 */
internal fun rethrowCancellation(error: Throwable) {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var cause: Throwable? = error
    while (cause != null && seen.add(cause)) {
        if (cause is CancellationException) throw cause
        if (cause is InterruptedException || cause is ClosedByInterruptException ||
            (cause is InterruptedIOException && cause !is SocketTimeoutException)) {
            Thread.currentThread().interrupt()
            throw CancellationException("Operation interrupted").apply { initCause(error) }
        }
        cause = cause.cause
    }
    ensureThreadActive()
}

internal fun ensureThreadActive() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("Operation interrupted")
}

internal suspend fun ensureOperationActive() {
    currentCoroutineContext().ensureActive()
    ensureThreadActive()
}

/** 取消时先销毁子进程，解除管道 read/waitFor 阻塞，再等待读取协程退出。 */
internal suspend fun <T> Process.readCancellable(block: () -> T): T = coroutineScope {
    suspendCancellableCoroutine { continuation ->
        val reader = launch(Dispatchers.IO) {
            try {
                continuation.resume(runInterruptible { block() })
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
        }
        continuation.invokeOnCancellation {
            destroy()
            reader.cancel()
        }
    }
}
