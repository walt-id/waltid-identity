package id.walt.walletdemo.compose.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WalletHistoryListAndroidTest {
    @Test
    fun unreadableHistoryOffersRecoveryOnlyAfterUnlockEvenWithAFilter() = runComposeUiTest {
        var unlocked by mutableStateOf(false)
        var error by mutableStateOf<String?>("Unlock this wallet to read its history.")
        var confirmations = 0
        setContent {
            WalletDemoTheme {
                HistoryList(emptyList(), "Presentation", {}, {},
                    onClear = if (unlocked) ({ confirmations++ }) else null,
                    onOpen = { _, _ -> }, error = error)
            }
        }
        onNodeWithText("Clear history").assertDoesNotExist()
        runOnIdle {
            unlocked = true
            error = "Transaction history is unavailable."
        }
        onNodeWithText("No transactions").assertDoesNotExist()
        onNodeWithText("Reload history").assertIsDisplayed()
        onNodeWithText("Clear history").assertIsDisplayed().performClick()
        runOnIdle {
            assertEquals(1, confirmations)
            error = null
        }
        onNodeWithText("No transactions").assertIsDisplayed()
        onNodeWithText("Clear history").assertDoesNotExist()
    }
}
