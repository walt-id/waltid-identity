@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package id.walt.wallet2.mobile

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask
import platform.posix.*

/** BSD locks are bound to the open file descriptions and released by the kernel on process exit. */
internal class IosStorageFence private constructor(private val admission: Int, private val lease: Int) : BuiltInStorageFence {
    private var exclusive = false
    private var closed = false

    override fun reserve() {
        check(!closed)
        if (exclusive) return
        lock(admission, LOCK_EX)
        try {
            if (flock(lease, LOCK_EX or LOCK_NB) != 0) {
                check(flock(lease, LOCK_SH) == 0)
                busy()
            }
            exclusive = true
        } finally { flock(admission, LOCK_UN) }
    }

    override fun share() {
        if (exclusive) {
            check(flock(lease, LOCK_SH) == 0)
            exclusive = false
        }
    }

    override fun stage(): Int {
        val bytes = ByteArray(1)
        val read = bytes.usePinned { pread(lease, it.addressOf(0), 1u, 0) }
        check(read >= 0) { "Cannot read wallet erasure state" }
        return if (read == 0L) 0 else bytes.first().toInt()
    }

    override fun stage(value: Int) {
        check(exclusive && !closed)
        val written = byteArrayOf(value.toByte()).usePinned { pwrite(lease, it.addressOf(0), 1u, 0) }
        check(written == 1L && fsync(lease) == 0) { "Cannot persist wallet erasure state" }
    }

    override fun close() {
        if (!closed) {
            platform.posix.close(lease)
            platform.posix.close(admission)
            closed = true
        }
    }

    companion object {
        private fun busy(): Nothing = throw WalletStorageInUseException("Wallet storage is in use")
        private fun lock(fd: Int, mode: Int) {
            if (flock(fd, mode or LOCK_NB) != 0) busy()
        }

        fun open(group: String?, name: String): IosStorageFence {
            require(name.none { it == '/' || it == '\\' || it == '\u0000' })
            val manager = NSFileManager.defaultManager
            val directory = if (group != null) manager.containerURLForSecurityApplicationGroupIdentifier(group)
                else manager.URLForDirectory(NSApplicationSupportDirectory, NSUserDomainMask, null, true, null)
            val prefix = requireNotNull(directory?.path) { "Wallet container is unavailable" } + "/" + name
            val admission = platform.posix.open("$prefix.admission", O_RDWR or O_CREAT, 384)
            check(admission >= 0) { "Wallet storage is unavailable" }
            try {
                lock(admission, LOCK_EX)
                val lease = platform.posix.open("$prefix.lease", O_RDWR or O_CREAT, 384)
                check(lease >= 0) { "Wallet storage is unavailable" }
                try {
                    lock(lease, LOCK_SH)
                    flock(admission, LOCK_UN)
                    return IosStorageFence(admission, lease)
                } catch (failure: Throwable) { platform.posix.close(lease); throw failure }
            } catch (failure: Throwable) { platform.posix.close(admission); throw failure }
        }
    }
}
