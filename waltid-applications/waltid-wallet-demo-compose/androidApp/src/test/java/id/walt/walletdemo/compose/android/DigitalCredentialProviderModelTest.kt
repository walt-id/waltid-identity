package id.walt.walletdemo.compose.android

import android.app.Activity
import android.content.Intent
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.provider.PendingIntentHandler
import androidx.fragment.app.FragmentActivity
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialProtocols
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import id.waltid.openid4vp.wallet.DcApiWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*
import kotlin.time.Duration.Companion.minutes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class DigitalCredentialProviderModelTest {
    private val hostController = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val host = hostController.get()
    private val model = DigitalCredentialProviderModel(RuntimeEnvironment.getApplication()).apply { attach(host) }
    private val replies = mutableListOf<String>()
    private val platformResult = Intent()
    private val protocol = DigitalCredentialProtocols.OPENID4VP_SIGNED

    @After fun tearDown() {
        hostController.pause().stop().destroy()
    }

    private suspend fun typeError(): DcApiRequestObjectTypeException {
        val key = JWKKey.generate(KeyType.Ed25519)
        val payload = """{"expected_origins":["https://unverified.example"]}"""
        val compact = key.signJws(payload.encodeToByteArray(), emptyMap())
        return assertFailsWith {
            DcApiWallet.resolveRequest(protocol, buildJsonObject { put("request", compact) }, "https://CALLER.example:443")
        }
    }

    private suspend fun TestScope.prompt(): DigitalCredentialProviderModel.RequestError {
        val error = typeError()
        launch {
            assertNull(model.previewOpenId4Vp(protocol, { throw error }) { replies += it; platformResult })
        }
        runCurrent()
        assertTrue(replies.isEmpty())
        assertNull(model.result)
        return assertNotNull(model.requestError)
    }

    @Test fun onlyExplicitApprovalReturnsOneErrorToThePlatformCaller() = runTest {
        val request = prompt()
        assertEquals("https://caller.example", request.origin)
        repeat(2) { request.notifyVerifier(host) }
        runCurrent()
        assertEquals(listOf("invalid_request"), replies)
        assertSame(platformResult, model.takeResult()?.data)
        assertNull(model.requestError)
        assertNull(model.takeResult())
    }

    @Test fun anEncodingFailureDoesNotExposeDetailsOrRetryTheReply() = runTest {
        val error = typeError()
        launch {
            model.previewOpenId4Vp(protocol, { throw error }) {
                replies += it
                throw IllegalStateException("Internal provider detail")
            }
        }
        runCurrent()
        val request = assertNotNull(model.requestError)
        request.notifyVerifier(host)
        runCurrent()
        request.notifyVerifier(host)
        runCurrent()
        assertEquals(listOf("invalid_request"), replies)
        assertEquals("Delivery is uncertain. Check with the requester before starting another request.", model.failure)
        assertNull(model.requestError)
        assertNull(model.takeResult())
        assertFalse(model.submitting)
    }

    @Test fun explicitDismissalCancelsTheCallersRequestWithoutAProtocolReply() = runTest {
        val request = prompt()
        model.cancel()
        request.notifyVerifier(host)
        runCurrent()
        assertTrue(replies.isEmpty())
        val result = assertNotNull(model.takeResult())
        assertEquals(Activity.RESULT_OK, result.code)
        assertIs<GetCredentialCancellationException>(
            PendingIntentHandler.retrieveGetCredentialException(assertNotNull(result.data)),
        )
        assertNull(model.takeResult())
    }

    @Test fun backReturnsToThePickerEvenWithAQueuedApproval() = runTest {
        val request = prompt()
        request.notifyVerifier(host)
        model.back()
        runCurrent()
        assertTrue(replies.isEmpty())
        assertEquals(Activity.RESULT_CANCELED, model.takeResult()?.code)
    }

    @Test fun replacementDuringPreviewPreventsALatePrompt() = runTest {
        val error = typeError()
        val pending = CompletableDeferred<Unit>()
        launch {
            assertNull(model.previewOpenId4Vp(protocol, { pending.await(); throw error }) { fail() })
        }
        runCurrent()
        model.onRequestReplaced()
        pending.complete(Unit)
        runCurrent()
        assertNull(model.requestError)
        assertEquals(Activity.RESULT_CANCELED, model.takeResult()?.code)
    }

    @Test fun replacementInvalidatesTheVisiblePrompt() = runTest {
        val request = prompt()
        model.onRequestReplaced()
        request.notifyVerifier(host)
        runCurrent()
        assertTrue(replies.isEmpty())
        assertEquals(Activity.RESULT_CANCELED, model.takeResult()?.code)
    }

    @Test fun aDetachedHostCannotApproveAfterRotation() = runTest {
        val request = prompt()
        model.detach(host)
        val replacement = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            model.attach(replacement.get())
            request.notifyVerifier(host)
            runCurrent()
            assertTrue(replies.isEmpty())
            assertEquals(Activity.RESULT_CANCELED, model.takeResult()?.code)
        } finally {
            replacement.pause().stop().destroy()
        }
    }

    @Test fun aLateTapCannotReviveAnExpiredRequest() = runTest {
        val request = prompt()
        advanceTimeBy(10.minutes)
        runCurrent()
        request.notifyVerifier(host)
        runCurrent()
        assertTrue(replies.isEmpty())
        assertNull(model.requestError)
        assertEquals(Activity.RESULT_CANCELED, model.takeResult()?.code)
    }

    @Test fun mismatchedProtocolsAndOtherFailuresNeverOfferAReply() = runTest {
        val error = typeError()
        assertFailsWith<DcApiRequestObjectTypeException> {
            model.previewOpenId4Vp(DigitalCredentialProtocols.OPENID4VP_MULTISIGNED, { throw error }) { fail() }
        }
        val other = IllegalArgumentException(error.message)
        assertSame(other, assertFailsWith<IllegalArgumentException> {
            model.previewOpenId4Vp(protocol, { throw other }) { fail() }
        })
        assertNull(model.requestError)
        assertNull(model.result)
    }
}
