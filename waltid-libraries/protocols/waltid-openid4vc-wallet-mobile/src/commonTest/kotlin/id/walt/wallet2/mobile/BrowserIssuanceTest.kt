package id.walt.wallet2.mobile

import id.walt.wallet2.handlers.IssuanceBindingException
import id.walt.wallet2.handlers.IssuanceBindingFailureReason
import id.walt.wallet2.handlers.IssuanceBindingRequirement
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.issuance.*
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class BrowserIssuanceTest {
    private val redirect = "wallet.example:/callback?tenant=one"
    private val registration = IssuanceClientRegistration("client", redirect)
    private fun request(url: String = "https://offers.example/offer") = IssuanceRequest(
        CredentialOfferInput.Uri("openid-credential-offer://?credential_offer_uri=${url.encodeURLParameter()}"), keyId = "holder"
    )

    private suspend fun Wallet.authorize(registration: IssuanceClientRegistration = this@BrowserIssuanceTest.registration) =
        assertIs<IssuanceSession.AuthorizationCode>(startIssuance(request())).beginAuthorization(registration)

    private fun PendingIssuanceAuthorization.callback(server: String? = null) =
        "${request.redirectUri}&state=${request.state}&code=ok" + (server?.let { "&iss=${it.encodeURLParameter()}" } ?: "")

    private fun failure(code: WalletIssuanceErrorCode, outcome: WalletIssuanceOutcome) =
        assertEquals(code, assertIs<WalletIssuanceOutcome.Failed>(outcome).error.code)

    @Test fun missingDidStopsTheBrowserHandoffAndLeavesTheOfferEditable() = runTest {
        val peer = BrowserIssuer().apply { requiresDid = true }
        val wallet = peer.openWallet()
        try {
            val offer = assertIs<IssuanceSession.AuthorizationCode>(wallet.startIssuance(request()))
            val credential = offer.offer.credentials.single()
            val binding = assertIs<IssuanceBindingRequirement.Did>(offer.bindingRequirement(credential))
            assertNull(offer.bindingRequirement(credential.copy(configurationId = "unknown")))
            assertEquals(setOf("key"), binding.methods)
            val failure = assertFailsWith<IssuanceBindingException> { offer.beginAuthorization(registration) }
            assertEquals(IssuanceBindingFailureReason.MISSING_DID, failure.bindingFailure.reason)
            assertEquals(0, failure.bindingFailure.selectionIndex)
            assertEquals(0, failure.bindingFailure.holderIndex)
            assertEquals(binding, assertNotNull(wallet.resumeIssuance(offer.id)).bindingRequirement(credential))
            assertEquals(0, peer.exchanges)
        } finally {
            wallet.close()
        }
    }

    @Test fun unsupportedIssuedCredentialEndsTheExchangeWithoutStoringIt() = runTest {
        val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        val header = base64.encode("""{"alg":"ES256","typ":"dc+sd-jwt"}""".encodeToByteArray())
        val payload = base64.encode("""{"sub":"private-example"}""".encodeToByteArray()) // Missing vct.
        val token = "$header.$payload.AA~"
        val peer = BrowserIssuer().apply { credential = token }
        val wallet = peer.openWallet()
        try {
            val auth = wallet.authorize()
            val callback = auth.callback(peer.server)
            val result = assertIs<WalletIssuanceOutcome.Failed>(wallet.completeAuthorization(auth.id, callback))
            assertEquals(WalletIssuanceErrorCode.PROTOCOL, result.error.code)
            assertFalse(result.error.message.contains(token))
            assertTrue(wallet.credentials().isEmpty())
            failure(WalletIssuanceErrorCode.INVALID_SESSION, wallet.completeAuthorization(auth.id, callback))
            assertEquals(1, peer.deliveries)
        } finally {
            wallet.close()
        }
    }

    @Test fun refusesCleartextOfferBeforeFetchingIt() = runTest {
        val peer = BrowserIssuer()
        val wallet = peer.openWallet()
        assertFails { wallet.startIssuance(request("http://offers.example/offer")) }
        assertFails { wallet.startIssuance(request("https://offers.example/redirect")) }
        assertEquals(0, peer.insecureCalls)
    }

    @Test fun rejectsCleartextCredentialEndpointBeforeSendingTheAccessToken() = runTest {
        val peer = BrowserIssuer().apply { unsafeField = "credential" }
        val wallet = peer.openWallet()
        val attempt = runCatching { wallet.authorize() }
        attempt.getOrNull()?.let { wallet.completeAuthorization(it.id, it.callback(peer.server)) }
        assertEquals(0, peer.insecureCalls)
        assertEquals(0, peer.exchanges)
        assertTrue(attempt.isFailure)
    }

    @Test fun rejectsInsecureDiscoveryIdentifiersAndEveryOperationalEndpoint() = runTest {
        for (field in listOf("issuer", "server", "deferred", "nonce", "notification", "authorization", "token", "challenge", "par")) {
            val peer = BrowserIssuer().apply {
                when (field) {
                    "issuer" -> issuer = "http://issuer.example"
                    "server" -> server = "http://server.example"
                    else -> unsafeField = field
                }
            }
            val wallet = peer.openWallet()
            assertFails(field) { wallet.startIssuance(request()) }
            assertEquals(0, peer.insecureCalls, field)
            wallet.close()
        }
    }

    @Test fun developmentExceptionIsOneOriginAndMustStillApplyAfterReopen() = runTest {
        val local = "http://127.0.0.1:33334"
        val peer = BrowserIssuer().apply { issuer = local; server = local }
        val wallet = peer.openWallet(setOf(local))
        for (url in listOf("http://127.0.0.1:33335/offer", "http://127.0.0.1.example:33334/offer",
            "https:///offer", "https://:443/offer", "http://127.0.0.1:0/offer", "https://user@offers.example/offer", "https://offers.example/offer#fragment", "/offer")) {
            assertFails(url) { wallet.startIssuance(request(url)) }
        }
        assertEquals(0, peer.insecureCalls)
        val session = assertIs<IssuanceSession.AuthorizationCode>(wallet.startIssuance(request("$local/offer")))
        val auth = session.beginAuthorization(registration)
        wallet.close()
        val strict = peer.openWallet()
        failure(WalletIssuanceErrorCode.INVALID_INPUT, strict.completeAuthorization(auth.id, auth.callback(local)))
        assertEquals(0, peer.exchanges)
        strict.close()
        val resumed = peer.openWallet(setOf(local))
        val result = assertIs<WalletIssuanceOutcome.Deferred>(resumed.completeAuthorization(auth.id, auth.callback(local)))
        assertEquals(1, peer.exchanges)
        resumed.close()
        val delivery = DeferredIssuanceId(result.credentials.single().id)
        failure(WalletIssuanceErrorCode.INVALID_INPUT, peer.openWallet().resumeDeferredIssuance(delivery))
    }

    @Test fun endpointHintsCannotSupplyWalletAuthorizationControls() = runTest {
        val peer = BrowserIssuer()
        val wallet = peer.openWallet()
        val request = Url(wallet.authorize().request.url).parameters
        assertEquals("en", request["lang"])
        assertEquals(listOf(redirect), request.getAll("redirect_uri"))
        for (name in listOf("%73tate", "client_id", "redirect_uri", "code_challenge", "request_uri")) {
            peer.authorizationQuery = "lang=en&$name=other"
            val attempt = runCatching { wallet.authorize() }
            assertTrue(attempt.isFailure, "An endpoint supplied $name alongside wallet authorization parameters")
        }
        assertEquals(0, peer.exchanges)
    }

    @Test fun dedicatedRedirectChecksTheConfiguredServerAndStillHonorsAdvertisedIssuer() = runTest {
        val peer = BrowserIssuer()
        val wallet = peer.openWallet()
        peer.advertisesIssuer = false
        assertFails { wallet.authorize(registration) }
        val dedicated = registration.copy(dedicatedAuthorizationServer = peer.server)
        assertFails { wallet.authorize(dedicated.copy(dedicatedAuthorizationServer = "https://wrong.example")) }
        val accepted = wallet.authorize(dedicated)
        assertEquals(redirect, accepted.request.redirectUri)
        failure(WalletIssuanceErrorCode.INVALID_CALLBACK, wallet.completeAuthorization(accepted.id, accepted.callback("https://wrong.example")))
        assertIs<WalletIssuanceOutcome.Deferred>(wallet.completeAuthorization(accepted.id, accepted.callback()))
        peer.advertisesIssuer = true
        val denied = wallet.authorize(dedicated)
        fun denial(server: String?) = denied.callback(server).replace("code=ok", "error=access_denied")
        failure(WalletIssuanceErrorCode.INVALID_CALLBACK, wallet.completeAuthorization(denied.id, denial(null)))
        assertIs<WalletIssuanceOutcome.Cancelled>(wallet.completeAuthorization(denied.id, denial(peer.server)))
        failure(WalletIssuanceErrorCode.INVALID_SESSION, wallet.completeAuthorization(denied.id, denial(peer.server)))
        assertEquals(1, peer.exchanges)
    }

    @Test fun sharedCallbackRequiresTheExactServerEvenAfterRestart() = runTest {
        val peer = BrowserIssuer()
        val firstServer = peer.server
        val wallet = peer.openWallet()
        val a = wallet.authorize()
        peer.server = "https://another.example"
        val b = wallet.authorize()
        wallet.close()
        val resumed = peer.openWallet()
        for ((session, wrong) in listOf(a to peer.server, b to firstServer)) {
            failure(WalletIssuanceErrorCode.INVALID_CALLBACK, resumed.completeAuthorization(session.id, session.callback()))
            failure(WalletIssuanceErrorCode.INVALID_CALLBACK, resumed.completeAuthorization(session.id, session.callback(wrong)))
        }
        assertEquals(0, peer.exchanges)
        assertIs<WalletIssuanceOutcome.Deferred>(resumed.completeAuthorization(a.id, a.callback(firstServer)))
        assertIs<WalletIssuanceOutcome.Deferred>(resumed.completeAuthorization(b.id, b.callback(peer.server)))
        assertEquals(2, peer.exchanges)
    }

    @Test fun misroutedAndMalformedCallbacksLeaveBothOriginalSessionsUsable() = runTest {
        val peer = BrowserIssuer()
        val wallet = peer.openWallet()
        val a = wallet.authorize()
        val b = wallet.authorize()
        wallet.close()
        val resumed = peer.openWallet()
        val first = a.callback(peer.server)
        val second = b.callback(peer.server)
        failure(WalletIssuanceErrorCode.INVALID_SESSION, BrowserIssuer().openWallet().completeAuthorization(a.id, first))
        failure(WalletIssuanceErrorCode.INVALID_CALLBACK, resumed.completeAuthorization(a.id, second))
        for (invalid in listOf(first, "$second&state=duplicate", "$second&error=access_denied",
            second.replace("tenant=one", "tenant=other"), second.replace("code=ok", "code="))) {
            failure(WalletIssuanceErrorCode.INVALID_CALLBACK, resumed.completeAuthorization(b.id, invalid))
        }
        assertEquals(0, peer.exchanges)
        assertIs<WalletIssuanceOutcome.Deferred>(resumed.completeAuthorization(b.id, "$second&session_state=opaque"))
        assertIs<WalletIssuanceOutcome.Deferred>(resumed.completeAuthorization(a.id, first))
        failure(WalletIssuanceErrorCode.INVALID_SESSION, resumed.completeAuthorization(a.id, first))
        assertEquals(2, peer.exchanges)
        assertEquals(2, peer.deliveries)
    }
}
