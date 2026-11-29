package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable

internal interface MigrationPicker {
    fun open()
    fun save(contents: ByteArray)
}

/** Only encrypted bytes cross the picker boundary. Cancellation returns no selection. */
@Composable
internal expect fun rememberMigrationPicker(onPicked: (ByteArray) -> Unit, onSaved: () -> Unit,
    onError: () -> Unit, onCancel: () -> Unit): MigrationPicker

internal const val maxMigrationDocument = 5_594_456
