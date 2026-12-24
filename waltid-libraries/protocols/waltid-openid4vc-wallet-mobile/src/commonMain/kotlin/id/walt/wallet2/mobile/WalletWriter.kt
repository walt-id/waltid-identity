package id.walt.wallet2.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Serialize identity changes, migration writes and erasure. The operation can suspend in a provider, so no
 * database transaction or thread-bound lock may span it. Never unlink the empty lock file. Another
 * process could still have the old inode open. Closing the descriptor (including process exit)
 * releases ownership. In-memory databases only need the in-process guard.
 */
internal class WalletWriter(private val scope: Any, private val lockFile: String? = null) {
    fun acquire(): AutoCloseable {
        // A second open/close in this process can release the first channel's POSIX lock on Android.
        if (scope in active.getAndUpdate { it + scope }) throw busy()
        val file = try {
            lockFile?.let(::lockWalletFile)
        } catch (failure: Throwable) {
            active.update { it - scope }
            throw failure
        }
        return AutoCloseable {
            try { file?.close() } finally { active.update { it - scope } }
        }
    }

    companion object {
        private val active = MutableStateFlow(emptySet<Any>())
        fun busy() = WalletStorageInUseException("Another wallet is changing the signing identity, migrating data or erasing storage")
    }
}

internal expect fun lockWalletFile(path: String): AutoCloseable
