package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal data class WalletImportSummary(val restored: Int, val pending: Int, val history: Boolean)

internal typealias WalletMigrationDestination = @Composable (onRestored: ((WalletImportSummary) -> Unit)?, close: () -> Unit) -> Unit
internal val LocalWalletMigration = staticCompositionLocalOf<WalletMigrationDestination?> { null }
