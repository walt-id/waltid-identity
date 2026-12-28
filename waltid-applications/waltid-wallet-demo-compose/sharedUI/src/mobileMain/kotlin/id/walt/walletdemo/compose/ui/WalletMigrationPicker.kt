package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import id.walt.wallet2.mobile.migration.*

/** Retained in memory across Android configuration changes. No passphrase enters this object. */
internal class MigrationDraft {
    val export = mutableStateOf<MigrationExportReview?>(null)
    val review = mutableStateOf<MigrationImportReview?>(null)
    val file = mutableStateOf<ByteArray?>(null)
    val restore = mutableStateOf<MigrationRestore?>(null)
    val step = mutableStateOf<MigrationReissuanceStep?>(null)
    val pendingExport = mutableStateOf<ByteArray?>(null)

    fun clear() {
        export.value = null
        review.value = null
        file.value = null
        restore.value = null
        step.value = null
        pendingExport.value = null
    }
}

@Composable internal expect fun rememberMigrationDraft(): MigrationDraft
@Composable internal expect fun migrationRecreatingHost(): () -> Boolean

internal interface MigrationPicker {
    fun open()
    fun save(contents: ByteArray)
}

/** Only encrypted bytes cross the picker boundary. Cancellation returns no selection. */
@Composable
internal expect fun rememberMigrationPicker(draft: MigrationDraft, onPicked: (ByteArray) -> Unit, onSaved: () -> Unit,
    onError: () -> Unit, onCancel: () -> Unit): MigrationPicker

internal const val maxMigrationDocument = 5_594_456
