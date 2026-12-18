package id.walt.wallet2.mobile

import java.io.FileOutputStream

internal actual fun lockWalletFile(path: String): AutoCloseable {
    val stream = FileOutputStream(path, true)
    try {
        stream.channel.tryLock() ?: throw WalletWriter.busy()
        return AutoCloseable { stream.close() }
    } catch (failure: Throwable) {
        stream.close()
        throw failure
    }
}
