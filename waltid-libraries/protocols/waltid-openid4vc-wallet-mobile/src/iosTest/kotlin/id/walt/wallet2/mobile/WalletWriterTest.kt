package id.walt.wallet2.mobile

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory

@OptIn(ExperimentalForeignApi::class)
class WalletWriterTest {
    @Test
    fun separateOpensContendOnTheFileAndCanRetryAfterRelease() {
        val path = "${NSTemporaryDirectory()}/${Uuid.random()}.writer"
        try {
            // Open independently, bypassing the in-process guard like a provider extension.
            lockWalletFile(path).use {
                assertFailsWith<WalletStorageInUseException> { lockWalletFile(path).close() }
            }
            lockWalletFile(path).close()
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }
}
