package id.waltid.openid4vp.wallet

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class WalletRejectHandlingTest {

    // --- FRAGMENT -----------------------------------------------------------

    @Test
    fun fragmentErrorResponse_includesErrorDescriptionAndState() = runTest {
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = AuthorizationRequest(
                redirectUri = "https://wallet.example/callback",
                responseMode = OpenID4VPResponseMode.FRAGMENT,
                state = "state-123",
            ),
            error = "access_denied",
            errorDescription = "User denied",
        ).getOrThrow()

        assertEquals(
            "https://wallet.example/callback#error=access_denied&error_description=User+denied&state=state-123",
            result.getUrl,
        )
    }

    @Test
    fun fragmentErrorResponse_typedEnum_producesSameUrl() = runTest {
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = AuthorizationRequest(
                redirectUri = "https://wallet.example/callback",
                responseMode = OpenID4VPResponseMode.FRAGMENT,
                state = "state-123",
            ),
            error = WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED,
            errorDescription = "User denied",
        ).getOrThrow()

        assertEquals(
            "https://wallet.example/callback#error=access_denied&error_description=User+denied&state=state-123",
            result.getUrl,
        )
    }

    @Test
    fun fragmentErrorResponse_omitsStateWhenRequestHasNone() = runTest {
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = AuthorizationRequest(
                redirectUri = "https://wallet.example/callback",
                responseMode = OpenID4VPResponseMode.FRAGMENT,
            ),
            error = "access_denied",
        ).getOrThrow()

        assertEquals("https://wallet.example/callback#error=access_denied", result.getUrl)
    }

    @Test
    fun queryResponsesPreserveTheCallbackAndEncodeOnlyNewFields() = runTest {
        for ((target, separator) in listOf(
            "org.example.wallet:/return" to "?",
            "https://%45XAMPLE.org:443/return?next=%2fhome+now&x=1&x=2" to "&",
            "http://[::1]:8080/return?" to "",
            "https://[::ffff:192.0.2.1]/return?x=%23&&" to "",
            "org.example.wallet:/return?x=1&" to "",
            "org.example.wallet:/return?next=where?" to "&",
        )) {
            val request = AuthorizationRequest(
                redirectUri = target, responseMode = OpenID4VPResponseMode.QUERY, state = "a&b",
            )
            val approval = WalletPresentFunctionality2.sendAuthorizationResponse(request, vpToken = "a+b", idToken = "%2f")
            val refusal = WalletPresentFunctionality2.walletRejectHandling(request, errorDescription = "A&B")
            assertEquals("${target}${separator}vp_token=a%2Bb&id_token=%252f&state=a%26b", approval.getOrThrow().getUrl)
            assertEquals("${target}${separator}error=access_denied&error_description=A%26B&state=a%26b", refusal.getOrThrow().getUrl)
        }
    }

    @Test
    fun directResponseConstructionRejectsUnsafeCallbacksInEveryRedirectMode() = runTest {
        for (mode in listOf(OpenID4VPResponseMode.QUERY, OpenID4VPResponseMode.FRAGMENT, OpenID4VPResponseMode.FORM_POST)) {
            for (target in listOf("demo:/return?state=old", "https://%2F/return", "https://%00/return")) {
                val request = AuthorizationRequest(redirectUri = target, responseMode = mode)
                assertFailsWith<IllegalArgumentException>("$mode $target") {
                    WalletPresentFunctionality2.sendAuthorizationResponse(request, vpToken = "token").getOrThrow()
                }
                assertFailsWith<IllegalArgumentException>("$mode $target") {
                    WalletPresentFunctionality2.walletRejectHandling(request).getOrThrow()
                }
            }
        }
    }

    // --- FORM_POST ----------------------------------------------------------

    @Test
    fun formPostErrorResponse_generatesSelfSubmittingHtmlWithEscapedFields() = runTest {
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = AuthorizationRequest(
                redirectUri = "https://wallet.example/callback?x=%2f&x=2",
                responseMode = OpenID4VPResponseMode.FORM_POST,
                state = "state-<123>",
            ),
            error = "access_denied",
            errorDescription = "User <denied> & stopped",
        ).getOrThrow()

        val html = assertNotNull(result.formPostHtml)
        assertTrue("<form method=\"POST\"" in html)
        assertTrue("action=\"https://wallet.example/callback?x=%2f&amp;x=2\"" in html)
        assertTrue("name=\"error\" value=\"access_denied\"" in html)
        // error_description should be HTML-escaped
        assertTrue("name=\"error_description\" value=\"User &lt;denied&gt; &amp; stopped\"" in html)
        // state should be HTML-escaped
        assertTrue("name=\"state\" value=\"state-&lt;123&gt;\"" in html)
        // auto-submit behavior present
        assertTrue("document.forms[0].submit()" in html)
    }

    @Test
    fun dcApi_isUnsupported() = runTest {
        val result = WalletPresentFunctionality2.walletRejectHandling(
            authorizationRequest = AuthorizationRequest(
                redirectUri = "https://wallet.example/callback",
                responseMode = OpenID4VPResponseMode.DC_API,
                state = "s",
            ),
            error = "access_denied",
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test
    fun errorResponse_rejectsValuesOutsideRfc6749CharacterSet() = runTest {
        listOf(
            "" to null,
            "access_denied" to "User \"denied\"",
            "access_denied" to "User \\ denied",
            "access_denied" to "Benutzer lehnte ab: ü",
        ).forEach { (error, description) ->
            val result = WalletPresentFunctionality2.walletRejectHandling(
                authorizationRequest = AuthorizationRequest(
                    redirectUri = "https://wallet.example/callback",
                    responseMode = OpenID4VPResponseMode.QUERY,
                ),
                error = error,
                errorDescription = description,
            )

            assertTrue(result.isFailure, "Expected invalid error response value to fail: $error / $description")
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        }
    }
}
