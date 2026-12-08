package id.walt.walletdemo.compose.ui

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import kotlinx.io.*
import java.io.IOException

internal class MigrationDraftOwner : androidx.lifecycle.ViewModel() { val draft = MigrationDraft() }

@Composable internal actual fun rememberMigrationDraft(): MigrationDraft {
    val activity = androidx.activity.compose.LocalActivity.current as? androidx.activity.ComponentActivity
    return remember(activity) { activity?.let { androidx.lifecycle.ViewModelProvider(it)[MigrationDraftOwner::class.java].draft } ?: MigrationDraft() }
}

@Composable internal actual fun migrationRecreatingHost(): () -> Boolean {
    val activity = androidx.activity.compose.LocalActivity.current
    return { activity?.isChangingConfigurations == true }
}

@Composable
internal actual fun rememberMigrationPicker(draft: MigrationDraft, onPicked: (ByteArray) -> Unit, onSaved: () -> Unit,
    onError: () -> Unit, onCancel: () -> Unit): MigrationPicker {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var staged by draft.pendingExport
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
            var wasEmpty = false
            try {
                withContext(Dispatchers.IO) {
                    wasEmpty = resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use {
                        it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L
                    } == true
                    val contents = requireNotNull(bytes)
                    val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                    output.use { it.write(contents); it.flush() }
                }
                onSaved()
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                if (wasEmpty) withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
                onError()
            }
        }
    }
    return object : MigrationPicker {
        override fun open() = opened.launch(arrayOf("*/*"))
        override fun save(contents: ByteArray) { staged = contents; created.launch("wallet-migration.jwe") }
    }
}
