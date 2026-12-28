@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.Foundation.*

@Composable
internal actual fun rememberHistoryReturnFile(): HistoryReturnFile = remember { object : HistoryReturnFile {
    val path = (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String) +
        "/wallet-history-return-v1"

    override fun read(): String? {
        val data = NSData.dataWithContentsOfFile(path)?.takeIf { it.length <= 65536uL } ?: return null
        return NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
    }

    override fun write(value: String?) {
        if (value == null) NSFileManager.defaultManager.removeItemAtPath(path, error = null)
        else (value as NSString).dataUsingEncoding(NSUTF8StringEncoding)?.writeToFile(path,
            options = NSDataWritingAtomic or NSDataWritingFileProtectionComplete, error = null)
    }
} }
