package id.walt.walletdemo.compose.ui

import android.util.AtomicFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.io.IOException

@Composable
internal actual fun rememberHistoryReturnFile(): HistoryReturnFile {
    val context = LocalContext.current.applicationContext
    return remember(context) { object : HistoryReturnFile {
        val cache = AtomicFile(File(context.noBackupFilesDir, "wallet-history-return-v1"))
        override fun read(): String? = try {
            if (cache.baseFile.length() <= 65536) cache.readFully().decodeToString() else null
        } catch (_: IOException) { null }

        override fun write(value: String?) {
            if (value == null) { cache.delete(); return }
            val output = try { cache.startWrite() } catch (_: IOException) { return }
            try {
                output.write(value.encodeToByteArray())
                cache.finishWrite(output)
            } catch (_: IOException) { cache.failWrite(output) }
        }
    } }
}
