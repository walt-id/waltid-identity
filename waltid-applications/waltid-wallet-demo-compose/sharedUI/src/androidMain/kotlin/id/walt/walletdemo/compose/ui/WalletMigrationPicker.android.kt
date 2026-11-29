package id.walt.walletdemo.compose.ui

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import kotlinx.io.*
import java.io.IOException

@Composable
internal actual fun rememberMigrationPicker(onPicked: (ByteArray) -> Unit, onSaved: () -> Unit,
    onError: () -> Unit, onCancel: () -> Unit): MigrationPicker {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var staged by remember { mutableStateOf<ByteArray?>(null) }
    val opened = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) onCancel() else scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { requireNotNull(resolver.openInputStream(uri)).asSource().buffered().use {
                    require(!it.request(maxMigrationDocument + 1L))
                    it.readByteArray()
                } }
                onPicked(bytes)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { onError() }
        }
    }
    val created = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = staged
        staged = null
        if (uri == null) onCancel() else scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val contents = requireNotNull(bytes)
                    val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                    output.use { it.write(contents); it.flush() }
                }
                onSaved()
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
                onError()
            }
        }
    }
    return object : MigrationPicker {
        override fun open() = opened.launch(arrayOf("*/*"))
        override fun save(contents: ByteArray) { staged = contents; created.launch("wallet-migration.jwe") }
    }
}
