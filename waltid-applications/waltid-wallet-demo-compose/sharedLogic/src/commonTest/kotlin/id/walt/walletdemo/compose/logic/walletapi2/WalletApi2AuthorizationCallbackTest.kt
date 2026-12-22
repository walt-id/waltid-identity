package id.walt.walletdemo.compose.logic.walletapi2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class WalletApi2AuthorizationCallbackTest {

    @Test
    fun issuerParameterNamesAreCaseSensitiveAfterDecoding() {
        fun parse(query: String, required: Boolean) = parseWalletApi2AuthorizationCallback(
            "https://wallet.example/cb?code=one&state=two&$query", "two", "https://wallet.example/cb",
            "https://as.example", required,
        )
        assertIs<WalletApi2AuthorizationCallback.Code>(parse("ISS=extension", false))
        assertIs<WalletApi2AuthorizationCallback.Invalid>(parse("ISS=extension", true))
        assertIs<WalletApi2AuthorizationCallback.Code>(parse("ISS=extension&%69ss=https://as.example", true))
        assertIs<WalletApi2AuthorizationCallback.Invalid>(parse("iss=https://as.example&%69ss=https://as.example", true))
    }

    @Test
    fun checksIssuerOnSuccessAndDenial() {
        for (response in listOf("code=auth-code", "error=access_denied")) {
            val callback = "https://wallet.example/callback?state=state-1&$response&iss=https://as.example"
            fun parse(expectedIssuer: String?) =
                parseWalletApi2AuthorizationCallback(callback, "state-1", "https://wallet.example/callback", expectedIssuer)
            assertIs<WalletApi2AuthorizationCallback.Invalid>(parse("https://other.example"))
            assertIs<WalletApi2AuthorizationCallback.Invalid>(parse(null))
            val expected = if (response.startsWith("code")) WalletApi2AuthorizationCallback.Code("auth-code")
                else WalletApi2AuthorizationCallback.Denied
            assertEquals(expected, parse("https://as.example"))
            val withoutIssuer = callback.substringBefore("&iss=")
            for (requireIssuer in listOf(false, true)) {
                val result = parseWalletApi2AuthorizationCallback(
                    withoutIssuer, "state-1", "https://wallet.example/callback", "https://as.example", requireIssuer,
                )
                if (requireIssuer) assertIs<WalletApi2AuthorizationCallback.Invalid>(result) else assertEquals(expected, result)
            }
        }
    }

    @Test
    fun matchingCallbackReturnsCode() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        assertEquals(WalletApi2AuthorizationCallback.Code("auth-code"), parsed)
    }

    @Test
    fun blankAndSlashPathsAreEquivalent() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106",
        )
        assertEquals(WalletApi2AuthorizationCallback.Code("auth-code"), parsed)
    }

    @Test
    fun wrongStateDoesNotReturnCode() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=WRONG",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        val invalid = assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
        assertEquals("Authorization callback state does not match the issuance session", invalid.message)
    }

    @Test
    fun missingStateDoesNotReturnCode() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
    }

    @Test
    fun missingStoredStateDoesNotReturnCode() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=state-1",
            expectedState = null,
            expectedRedirectUri = "http://localhost:7106/",
        )
        val invalid = assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
        assertEquals("Authorization session is missing state", invalid.message)
    }

    @Test
    fun redirectMismatchDoesNotReturnCode() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://evil.example/?code=auth-code&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        val invalid = assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
        assertEquals(
            "Authorization callback redirect URI does not match the issuance session",
            invalid.message,
        )
    }

    @Test
    fun accessDeniedCancels() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?error=access_denied&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        assertEquals(WalletApi2AuthorizationCallback.Denied, parsed)
    }

    @Test
    fun accessDeniedWithWrongStateIsInvalid() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?error=access_denied&state=WRONG",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
    }

    @Test
    fun unrecognizedResponseParametersAreIgnored() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=state-1&session_state=oidc-session",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/",
        )
        assertEquals(WalletApi2AuthorizationCallback.Code("auth-code"), parsed)
    }

    @Test
    fun configuredRedirectQueryParametersAreStillRequired() {
        val parsed = parseWalletApi2AuthorizationCallback(
            callbackUri = "http://localhost:7106/?code=auth-code&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = "http://localhost:7106/?tenant=demo",
        )
        val invalid = assertIs<WalletApi2AuthorizationCallback.Invalid>(parsed)
        assertEquals(
            "Authorization callback redirect URI does not match the issuance session",
            invalid.message,
        )
    }
}
