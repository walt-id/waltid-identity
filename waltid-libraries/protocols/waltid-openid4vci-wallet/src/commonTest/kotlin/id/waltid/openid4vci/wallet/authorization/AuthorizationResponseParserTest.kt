package id.waltid.openid4vci.wallet.authorization

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AuthorizationResponseParserTest {
    private val redirect = "com.example.wallet:/oauth/callback?tenant=one"

    @Test
    fun validatesStateAndExactRedirectBinding() {
        val result = AuthorizationResponseParser.parseAuthorizationResponse(
            redirectUri = "$redirect&code=code-1&state=state-1",
            expectedState = "state-1",
            expectedRedirectUri = redirect,
        )

        assertEquals("code-1", result.code)
    }

    @Test
    fun rejectsWrongStateRedirectAndDuplicateParameters() {
        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "$redirect&code=code-1&state=wrong",
                expectedState = "state-1",
                expectedRedirectUri = redirect,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "com.example.other:/oauth/callback?tenant=one&code=code-1&state=state-1",
                expectedState = "state-1",
                expectedRedirectUri = redirect,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "$redirect&code=one&code=two&state=state-1",
                expectedState = "state-1",
                expectedRedirectUri = redirect,
            )
        }
    }

    @Test
    fun ignoresExtensionsButProtectsRegisteredParametersAndRejectsAmbiguousControls() {
        fun parse(uri: String) = AuthorizationResponseParser.parseAuthorizationResponse(uri, "expected", redirect)
        val valid = "$redirect&state=expected&code=ok"
        assertEquals("ok", parse("$valid&session_state=opaque&provider_hint=5").code)
        for (invalid in listOf(
            "$valid&tenant=changed", valid.replace("tenant=one", "other=one"),
            "$valid&error=access_denied", "$valid&%73tate", "$valid&code", "$valid#",
            valid.replace("code=ok", "code="), valid.replace("code=ok", "error="),
            valid.replace(":/oauth", "://localhost/oauth"),
        )) assertFailsWith<IllegalArgumentException> { parse(invalid) }
    }

    @Test
    fun rejectsFragmentCallbacks() {
        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "com.example.wallet:/oauth/callback#code=code-1&state=state-1",
                expectedState = "state-1",
                expectedRedirectUri = "com.example.wallet:/oauth/callback",
            )
        }
    }

    @Test
    fun validatesAuthorizationResponseIssuerWhenPresentOrRequired() {
        val accepted = AuthorizationResponseParser.parseAuthorizationResponse(
            redirectUri = "$redirect&code=code-1&state=state-1&iss=https%3A%2F%2Fas.example",
            expectedState = "state-1",
            expectedRedirectUri = redirect,
            expectedIssuer = "https://as.example",
            requireIssuer = true,
        )
        assertEquals("code-1", accepted.code)

        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "$redirect&code=code-1&state=state-1",
                expectedState = "state-1",
                expectedRedirectUri = redirect,
                expectedIssuer = "https://as.example",
                requireIssuer = true,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AuthorizationResponseParser.parseAuthorizationResponse(
                redirectUri = "$redirect&code=code-1&state=state-1&iss=https%3A%2F%2Fother.example",
                expectedState = "state-1",
                expectedRedirectUri = redirect,
                expectedIssuer = "https://as.example",
                requireIssuer = false,
            )
        }
    }
}
