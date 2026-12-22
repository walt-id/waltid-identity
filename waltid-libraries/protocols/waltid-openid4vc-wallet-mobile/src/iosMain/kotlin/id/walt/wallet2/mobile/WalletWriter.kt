package id.walt.wallet2.mobile

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.EWOULDBLOCK
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_EXLOCK
import platform.posix.O_NONBLOCK
import platform.posix.O_RDWR
import platform.posix.close
import platform.posix.errno
import platform.posix.open

@OptIn(ExperimentalForeignApi::class)
internal actual fun lockWalletFile(path: String): AutoCloseable {
    val descriptor = open(path, O_RDWR or O_CREAT or O_EXLOCK or O_NONBLOCK or O_CLOEXEC, 384) // 0600
    if (descriptor < 0) {
        if (errno == EWOULDBLOCK) throw WalletWriter.busy()
        error("Cannot open the wallet writer lock")
    }
    return AutoCloseable { close(descriptor) }
}
