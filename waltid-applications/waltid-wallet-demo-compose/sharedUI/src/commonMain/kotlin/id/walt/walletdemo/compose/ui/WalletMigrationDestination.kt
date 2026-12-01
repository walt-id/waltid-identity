package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal typealias WalletMigrationDestination = @Composable (onboarding: Boolean, close: () -> Unit) -> Unit
internal val LocalWalletMigration = staticCompositionLocalOf<WalletMigrationDestination?> { null }
