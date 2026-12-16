package id.walt.wallet2.mobile

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * This handle no longer accepts ordinary operations. Retry unfinished [Wallet.close] or
 * [Wallet.deleteLocalData] on the same handle before opening a new wallet.
 */
public class WalletClosedException internal constructor() : IllegalStateException(WalletFailure.walletClosed.userMessage)

/** Admission shared by the wallet facade and retained signing-identity manager. */
internal class WalletLifecycle {
    suspend inline fun <T> use(block: () -> T): T {
        mutex.withLock {
            if (closed.value) throw WalletClosedException()
            activeOperations++
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) { mutex.withLock { activeOperations-- } }
        }
    }
    fun <T> observe(source: Flow<T>): Flow<T> = channelFlow {
        if (closed.value) return@channelFlow
        val collector = launch { source.collect { send(it) } }
        val closing = launch {
            closed.first { it }
            collector.cancel()
        }
        try {
            collector.join()
        } finally {
            closing.cancel()
        }
    }

    suspend fun close(cleanup: suspend () -> Unit) = deletionMutex.withLock {
        if (disposed || deleted) return@withLock
        mutex.withLock {
            if (activeOperations != 0) throw WalletStorageInUseException("Cannot close the wallet while an operation is in progress")
            closed.value = true
        }
        withContext(NonCancellable) {
            cleanup()
            disposed = true
        }
    }

    /**
     * Busy rejection is nondestructive. Once admitted, deletion permanently closes operations,
     * survives caller cancellation, and can be retried after a cleanup failure.
     */
    suspend fun delete(admit: suspend () -> AutoCloseable? = { null }, cleanup: suspend () -> Unit) = deletionMutex.withLock {
        if (deleted) return@withLock
        val permit = mutex.withLock {
            if (activeOperations != 0) throw WalletStorageInUseException("Cannot delete wallet data while an operation is in progress")
            currentCoroutineContext().ensureActive()
            admit().also { closed.value = true }
        }
        permit.use {
            withContext(NonCancellable) {
                cleanup()
                deleted = true
            }
        }
    }
    private val mutex = Mutex()
    private val deletionMutex = Mutex()

    private val closed = MutableStateFlow(false)
    private var disposed = false

    private var activeOperations = 0

    private var deleted = false
}
