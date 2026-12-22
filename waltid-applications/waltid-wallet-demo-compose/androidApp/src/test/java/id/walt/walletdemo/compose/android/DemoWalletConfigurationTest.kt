package id.walt.walletdemo.compose.android

import id.walt.walletdemo.compose.logic.DemoWalletConfig
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtection
import id.walt.walletdemo.compose.logic.WalletDemoSigningProtectionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DemoWalletConfigurationTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        context.getSharedPreferences("walt_wallet_demo_signing_protection", 0)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun onlyTheDebugPreviewAcceptsTheEmulatorBrokerSigner() {
        val google = "F0:FD:6C:5B:41:0F:25:CB:25:C3:B5:33:46:C8:97:2F:AE:30:F8:EE:74:11:DF:91:04:80:AD:6B:2D:60:DB:83"
        val emulator = "19:75:B2:F1:71:77:BC:89:A5:DF:F3:1F:9E:64:A6:CA:E2:81:A5:3D:C1:D1:D5:9B:1D:14:7F:E1:C8:2A:FA:00"
        val expected = if (BuildConfig.APPLICATION_ID == "id.walt.wallet.compose.test" && BuildConfig.BUILD_TYPE == "debug") {
            setOf(google, emulator)
        } else {
            setOf(google)
        }
        assertEquals(mapOf("com.google.android.gms" to expected), credentialBrokers)
    }

    @Test
    fun optionalModeRequiresASelectionBeforeAnIndependentEntryPointBootstraps() {
        val config = DemoWalletConfig(signingProtectionMode = WalletDemoSigningProtectionMode.Optional)

        assertThrows(IllegalStateException::class.java) {
            config.selectedSigningProtection(context)
        }
    }

    @Test
    fun optionalModeUsesThePersistedSelection() {
        val config = DemoWalletConfig(signingProtectionMode = WalletDemoSigningProtectionMode.Optional)
        config.signingProtectionStore(context).save(WalletDemoSigningProtection.None)

        assertEquals(WalletDemoSigningProtection.None, config.selectedSigningProtection(context))
    }

    @Test
    fun optionalModeRejectsAnInvalidPersistedSelection() {
        context.getSharedPreferences("walt_wallet_demo_signing_protection", 0)
            .edit()
            .putString("selection:default", "unexpected")
            .commit()
        val config = DemoWalletConfig(signingProtectionMode = WalletDemoSigningProtectionMode.Optional)

        assertThrows(IllegalStateException::class.java) {
            config.selectedSigningProtection(context)
        }
    }

    @Test
    fun managedModesIgnoreASelectionTheyDoNotAllow() {
        val required = DemoWalletConfig(signingProtectionMode = WalletDemoSigningProtectionMode.Required)
        required.signingProtectionStore(context).save(WalletDemoSigningProtection.None)

        assertEquals(WalletDemoSigningProtection.Biometric, required.selectedSigningProtection(context))

        val disabled = required.copy(signingProtectionMode = WalletDemoSigningProtectionMode.Disabled)
        assertEquals(WalletDemoSigningProtection.None, disabled.selectedSigningProtection(context))
    }
}
