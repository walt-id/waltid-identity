package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal typealias WalletHistoryDestination = @Composable (close: () -> Unit) -> Unit
internal val LocalWalletHistory = staticCompositionLocalOf<WalletHistoryDestination?> { null }

internal typealias WalletRequestHistoryDestination = @Composable (entryId: String, close: () -> Unit) -> Unit
internal val LocalWalletRequestHistory = staticCompositionLocalOf<WalletRequestHistoryDestination?> { null }
