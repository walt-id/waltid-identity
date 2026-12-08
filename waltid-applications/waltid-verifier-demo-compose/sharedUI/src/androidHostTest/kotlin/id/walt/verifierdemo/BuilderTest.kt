package id.walt.verifierdemo

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import id.walt.verifier.mobile.Engagement
import kotlin.test.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalTestApi::class)
class BuilderTest {
    @Test
    fun malformedTrustInputStopsBeforeStartingTheReaderAndAllowsEditing() = runComposeUiTest {
        val method = mutableStateOf<Engagement?>(null)
        setContent {
            Demo(
                verifier = { throw AssertionError("Invalid configuration must not start a reader") },
                readerKey = object : ReaderKey {
                    override fun publicKeyPem() = error("Unsigned")
                    override fun identity(chain: List<ByteArray>) = error("Unsigned")
                },
                demoRoot = null,
                requestPermissions = { value, _, _ -> method.value = value },
                permissionResult = method.value,
                consumePermission = { method.value = null },
                permissionError = null,
                onBackground = {},
            )
        }
        onNodeWithText("Issuer roots (PEM)").performScrollTo().performTextInput("invalid")
        onNodeWithText("Scan wallet QR").performScrollTo().performClick()
        onNodeWithText("Could not start.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText("Driving licence").performScrollTo().performClick()
        onNodeWithText("portrait").performScrollTo().assertIsDisplayed()
        onNodeWithText("age_over_18").assertDoesNotExist()
        onNodeWithText("EU PID").performScrollTo().performClick()
        onNodeWithText("given_name, family_name").performScrollTo().assertIsDisplayed()
        onNodeWithText("Add document").performScrollTo().performClick()
        onNodeWithText("Document 2").performScrollTo().assertIsDisplayed()
        onAllNodesWithText("Remove document")[1].performScrollTo().performClick()
        onNodeWithText("Document 2").assertDoesNotExist()
    }
}
