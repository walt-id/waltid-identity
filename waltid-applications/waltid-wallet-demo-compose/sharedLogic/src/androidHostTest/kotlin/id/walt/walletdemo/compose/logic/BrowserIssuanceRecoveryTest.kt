package id.walt.walletdemo.compose.logic

import android.content.Context
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserIssuanceRecoveryTest {
    @Test fun recreatedHostRoutesTheCallbackToItsOriginalWallet() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val recording = RecordingDemoWallet()
        val allowCallbackToComplete = CompletableDeferred<Unit>()
        val sdk = object : MobileDemoWallet, DemoWallet by recording {
            override suspend fun migrationWallet(): Nothing = error("unused")
            override suspend fun completeAuthorization(authorizationId: String, callbackUri: String): WalletDemoIssuanceOutcome {
                allowCallbackToComplete.await()
                return recording.completeAuthorization(authorizationId, callbackUri)
            }
            override suspend fun proximityPresentationCapabilities(configuration: ProximityConfiguration) = error("unused")
            override suspend fun startProximityPresentation(configuration: ProximityConfiguration) = error("unused")
            override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>) =
                WalletDemoIssuanceAuthorization("browser-ref", "https://issuer.example/authorize")
        }
        fun reopen(id: String) = lazyAndroidDemoWallet(context, id) { sdk }
        reopen("member").beginAuthorizationIssuance("offer-ref", "openid://", emptyList())
        assertNull(reopen("other-member").pendingAuthorizationId())
        val reopened = reopen("member")
        assertEquals("browser-ref", reopened.pendingAuthorizationId())
        val controller = WalletDemoController(wallet = reopened, pinStore = InMemoryDemoPinStore(), skipPin = true,
            dispatcher = StandardTestDispatcher(testScheduler), scope = backgroundScope)
        val callback = "openid://callback?code=code&state=expected"
        controller.handleDeepLink(callback)
        runCurrent()
        assertEquals("", controller.state.value.requestDrafts.offerUrl)
        allowCallbackToComplete.complete(Unit)
        runCurrent()
        assertEquals(callback, recording.authorizationCallback)
        assertNull(reopen("member").pendingAuthorizationId())
    }
}
