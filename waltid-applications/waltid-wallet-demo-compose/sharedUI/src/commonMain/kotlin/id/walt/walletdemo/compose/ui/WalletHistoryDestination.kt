package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.serialization.Serializable

internal typealias WalletHistoryDestination = @Composable (close: () -> Unit) -> Unit
internal val LocalWalletHistory = staticCompositionLocalOf<WalletHistoryDestination?> { null }

internal typealias WalletRequestHistoryDestination = @Composable (entryId: String, close: () -> Unit) -> Unit
internal val LocalWalletRequestHistory = staticCompositionLocalOf<WalletRequestHistoryDestination?> { null }

/** Only passive return destinations belong here. Receipts, wallet data and action intents stay out. */
@Serializable
internal data class WalletHistoryPosition(
    val scope: String,
    val filter: String? = null,
    val pages: Int = 1,
    val routes: List<String> = emptyList(),
    val index: Int = 0,
    val offset: Int = 0,
)

internal interface WalletHistoryReturn {
    val scope: String
    val position: WalletHistoryPosition?
    fun save(position: WalletHistoryPosition?)
}

internal val LocalWalletHistoryReturn = staticCompositionLocalOf<WalletHistoryReturn?> { null }
