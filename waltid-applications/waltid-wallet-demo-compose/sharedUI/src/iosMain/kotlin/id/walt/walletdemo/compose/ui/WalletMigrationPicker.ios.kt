@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.io.*
import kotlinx.io.files.*
import platform.Foundation.*
import platform.UIKit.*
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject

@Composable internal actual fun rememberMigrationDraft(): MigrationDraft = remember { MigrationDraft() }
@Composable internal actual fun migrationRecreatingHost(): () -> Boolean = { false }

@Composable
internal actual fun rememberMigrationPicker(draft: MigrationDraft, onPicked: (ByteArray) -> Unit, onSaved: () -> Unit,
    onError: () -> Unit, onCancel: () -> Unit): MigrationPicker {
    val scope = rememberCoroutineScope()
    val picker = remember(scope) { MigrationDocumentPicker(scope) }
    SideEffect {
        picker.picked = onPicked
        picker.saved = onSaved
        picker.failed = onError
        picker.cancelled = onCancel
    }
    DisposableEffect(picker) { onDispose { picker.clear() } }
    return remember(picker) { object : MigrationPicker {
        override fun open() {
            val testDocument = NSProcessInfo.processInfo.environment["E2E_MIGRATION_DOCUMENT"] as? String
            if (kotlin.native.Platform.isDebugBinary && testDocument != null && testDocument.length <= 8_000_000) {
                val bytes = runCatching { kotlin.io.encoding.Base64.decode(testDocument) }.getOrNull()
                if (bytes == null || bytes.size > maxMigrationDocument) picker.failed() else picker.picked(bytes)
            } else picker.open()
        }
        override fun save(contents: ByteArray) = picker.save(contents)
    } }
}

private class MigrationDocumentPicker(val scope: CoroutineScope) : NSObject(), UIDocumentPickerDelegateProtocol {
    var picked: (ByteArray) -> Unit = {}
    var saved: () -> Unit = {}
    var failed: () -> Unit = {}
    var cancelled: () -> Unit = {}
    private var temporary: Path? = null

    fun open() { present(UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeItem))) }

    fun save(contents: ByteArray) {
        scope.launch {
            try {
                val file = Path(NSTemporaryDirectory(), NSUUID().UUIDString + ".jwe")
                temporary = file
                withContext(Dispatchers.Default) { SystemFileSystem.sink(file).buffered().use { it.write(contents) } }
                present(UIDocumentPickerViewController(forExportingURLs = listOf(NSURL.fileURLWithPath(file.toString())), asCopy = true))
            } catch (e: CancellationException) { clear(); throw e } catch (_: Exception) { clear(); failed() }
        }
    }

    private fun present(picker: UIDocumentPickerViewController) {
        picker.delegate = this
        var host = UIApplication.sharedApplication.keyWindow?.rootViewController
        while (host?.presentedViewController != null) host = host.presentedViewController
        if (host == null) { clear(); failed() } else host.presentViewController(picker, animated = true, completion = null)
    }

    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        val url = didPickDocumentsAtURLs.singleOrNull() as? NSURL ?: return failed()
        if (temporary != null) { clear(); saved(); return }
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.Default) {
                    val access = url.startAccessingSecurityScopedResource()
                    try { SystemFileSystem.source(Path(requireNotNull(url.path))).buffered().use {
                        require(!it.request(maxMigrationDocument + 1L))
                        it.readByteArray()
                    } } finally { if (access) url.stopAccessingSecurityScopedResource() }
                }
                picked(bytes)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { failed() }
        }
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) { clear(); cancelled() }
    fun clear() { temporary?.let { SystemFileSystem.delete(it, mustExist = false) }; temporary = null }
}
