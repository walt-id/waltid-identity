package id.walt.verifierdemo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
    fun bundledTrustIsAnExplicitSettingAndMalformedCustomRootsStopTheReader() = runComposeUiTest {
        setContent { TestDemo() }
        onNodeWithText("Age 18+").assertIsSelected()
        onNodeWithText("Custom issuer roots (PEM)").assertDoesNotExist()
        onNodeWithContentDescription("Settings").performClick()
        onNodeWithText("Use bundled test issuers").assertIsOn().performClick()
        onNodeWithText("No issuers are trusted.", substring = true).assertExists()
        onNodeWithText("Custom issuer roots (PEM)").performScrollTo().performTextInput("invalid")
        onNodeWithContentDescription("Back").performClick()
        onNodeWithText("Scan wallet QR").performScrollTo().performClick()
        onNodeWithText("Could not start.", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithContentDescription("Settings").performClick()
        onNodeWithText("Use bundled test issuers").assertIsOff()
    }

    @Test
    fun incompleteAdvancedRequestBlocksBothActionsUntilAPresetRestoresIt() = runComposeUiTest {
        setContent { TestDemo() }
        onNodeWithText("EU PID").performClick().assertIsSelected()
        onNodeWithText("Age 18+").assertIsNotSelected()
        onNodeWithContentDescription("Settings").performClick()
        onNodeWithText("Advanced request").performScrollTo().performClick()
        onNodeWithText("given_name").assertExists()
        onNodeWithText("family_name").assertExists()
        onNodeWithText("Add document").performScrollTo().performClick()
        onNodeWithText("Document 2").performScrollTo().assertIsDisplayed()
        onNodeWithContentDescription("Back").performClick()
        onNodeWithContentDescription("Back").performClick()
        onNodeWithText("Custom request", substring = true).assertExists()
        onNodeWithText("Scan wallet QR").assertIsNotEnabled()
        onNodeWithText("Tap wallet with NFC").assertIsNotEnabled()
        onNodeWithText("Driving licence").performClick().assertIsSelected()
        onNodeWithText("Scan wallet QR").assertIsEnabled()
        onNodeWithText("Tap wallet with NFC").assertIsEnabled()
        onNodeWithContentDescription("Settings").performClick()
        onNodeWithText("Advanced request").performScrollTo().performClick()
        onNodeWithText("Document 2").assertDoesNotExist()
        onNodeWithText("portrait").assertExists()
    }

    @Test
    fun policiesRunByDefaultExceptRevocationAndKeepTheOperatorsChoice() = runComposeUiTest {
        setContent { TestDemo() }
        onNodeWithContentDescription("Settings").performClick()
        for (title in listOf("Certificate profile", "Document validity", "Issuer country match")) {
            onNodeWithText(title).performScrollTo().assertIsOn()
        }
        onNodeWithText("Credential status").performScrollTo().assertIsOff().performClick()
        onNodeWithText("Certificate profile").performScrollTo().performClick()
        onNodeWithContentDescription("Back").performClick()
        onNodeWithContentDescription("Settings").performClick()
        onNodeWithText("Certificate profile").performScrollTo().assertIsOff()
        onNodeWithText("Credential status").performScrollTo().assertIsOn()
    }

    @Composable
    private fun TestDemo() {
        val method = remember { mutableStateOf<Engagement?>(null) }
        Demo(
            verifier = { throw AssertionError("Invalid configuration must not start a reader") },
            readerKey = object : ReaderKey {
                override fun publicKeyPem() = error("Unsigned")
                override fun identity(chain: List<ByteArray>) = error("Unsigned")
            },
            demoRoot = "-----BEGIN CERTIFICATE-----\nAQ==\n-----END CERTIFICATE-----",
            requestPermissions = { value, _, _ -> method.value = value },
            permissionResult = method.value,
            consumePermission = { method.value = null },
            permissionError = null,
            onBackground = {},
        )
    }
}
