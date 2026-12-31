package id.walt.walletdemo.compose.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runAndroidComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class WalletProviderRequestErrorScreenAndroidTest {
    @Test
    fun onlyNotifyVerifierAuthorizesAReply() = runAndroidComposeUiTest<ComponentActivity> {
        val actions = mutableListOf<String>()
        setContent {
            WalletProviderRequestErrorScreen(
                origin = "https://caller.example",
                enabled = true,
                onNotifyVerifier = { actions += "reply" },
                onDismiss = { actions += "cancel" },
                onBackAtRoot = { actions += "back" },
            )
        }

        onNodeWithText("Request not authenticated").assertIsDisplayed()
        onNodeWithText("https://caller.example").assertIsDisplayed()
        assertEquals(emptyList(), actions)
        runOnUiThread { requireNotNull(activity).onBackPressedDispatcher.onBackPressed() }
        waitForIdle()
        assertEquals(listOf("back"), actions)
        onNodeWithText("Dismiss").performClick()
        assertEquals(listOf("back", "cancel"), actions)
        onNodeWithText("Notify verifier").performClick()
        assertEquals(listOf("back", "cancel", "reply"), actions)
    }
}
