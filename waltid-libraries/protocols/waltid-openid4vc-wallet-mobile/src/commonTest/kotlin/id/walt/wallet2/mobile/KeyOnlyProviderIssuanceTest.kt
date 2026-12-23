package id.walt.wallet2.mobile

import id.walt.crypto2.jose.CompactJws
import id.walt.wallet2.mobile.issuance.KeyAttestationDecision
import id.walt.wallet2.handlers.WalletIssuanceErrorCode
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceCredentialSelection
import id.walt.wallet2.mobile.issuance.IssuanceHolderBinding
import id.walt.wallet2.mobile.issuance.IssuanceHolders
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import id.walt.wallet2.mobile.issuance.deferredId
import id.walt.wallet2.mobile.issuance.WalletProviderConfig.Composition
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class KeyOnlyProviderIssuanceTest {
    private val request = IssuanceRequest(CredentialOfferInput.InlineJson(KeyAttestationIssuer.OFFER), keyId = "holder")

    @Test
    fun `a key-only provider completes anonymous issuance without requesting a wallet instance attestation`() = runTest {
        val trace = KeyAttestationIssuer()
        val wallet = trace.open()
        val session = wallet.startIssuance(request)
        val grant = assertIs<IssuanceSession.PreAuthorized>(session)
        val clientId = "wallet-client".takeIf { grant.requiresClientId() }
        val outcome = grant.accept(clientId = clientId)
        assertIs<WalletIssuanceOutcome.Stored>(outcome, outcome.toString())
        assertEquals(1, wallet.credentials().size)
        assertTrue(trace.providerBodies.none { "\"wia\"" in it || "\"need\":\"wia\"" in it || "\"mint\":\"wia\"" in it }, trace.providerBodies.toString())
        assertTrue(trace.providerBodies.any { "\"composition\":\"ka\"" in it })
        assertEquals(1, trace.tokenCalls)
        assertNull(trace.tokenAttestation)
        assertNull(trace.tokenClientId)
        assertEquals(listOf("wallet-client"), trace.unitClientIds)
        val proof = CompactJws.decodeUnverified(trace.proofs.single())
        assertTrue("key_attestation" in proof.protectedHeader)
        assertNull(trace.proofIssuer)
    }

    @Test
    fun revokedOrUnauthorizedProviderStopsIssuanceWithoutLosingEarlierCredentials() = runTest {
        val trace = KeyAttestationIssuer()
        val wallet = trace.open()
        suspend fun accept() = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
            .accept(clientId = "wallet-client")
        val saved = assertIs<WalletIssuanceOutcome.Stored>(accept()).credentialIds
        for ((status, code) in listOf(
            HttpStatusCode.Conflict to WalletIssuanceErrorCode.WALLET_UNIT_REVOKED,
            HttpStatusCode.Forbidden to WalletIssuanceErrorCode.AUTHORIZATION_FAILED,
        )) {
            trace.mintRejection = status
            val failed = assertIs<WalletIssuanceOutcome.Failed>(accept())
            assertEquals(code, failed.error.code)
            assertFalse("private" in failed.error.message)
            assertNull(failed.retry)
            assertEquals(1, trace.proofs.size)
            assertEquals(saved, wallet.credentials().map { it.id })
        }
        wallet.close()
    }

    @Test
    fun emptyCodeHintsStillRequireTheExactTextAndAllowRefusalBeforeExchange() = runTest {
        val peer = KeyAttestationIssuer()
        val wallet = peer.open()
        val offer = request.copy(offer = CredentialOfferInput.Uri(
            "openid-credential-offer://?credential_offer_uri=https%3A%2F%2Fissuer.example%2Fretry",
        ))
        val declined = wallet.startIssuance(offer)
        assertIs<WalletIssuanceOutcome.Cancelled>(wallet.cancelIssuance(declined.id))
        val grant = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(offer))
        assertNotNull(grant.transactionCode)
        assertIs<WalletIssuanceOutcome.Failed>(grant.accept(clientId = "wallet-client"))
        assertEquals(0, peer.tokenCalls)
        assertIs<WalletIssuanceOutcome.Stored>(grant.accept("0007", clientId = "wallet-client"))
        assertEquals(1, peer.tokenCalls)
    }

    @Test
    fun anAllowedIssuerUsesTheResolvedAttesterForTheWholeExchange() = runTest {
        val trace = KeyAttestationIssuer()
        val attester = trace.trustedProvider()
        var resolutions = 0
        val wallet = trace.open(resolver = { issuer ->
            check(++resolutions == 1 && issuer == KeyAttestationIssuer.ISSUER)
            KeyAttestationDecision.Custom(attester)
        })
        val grant = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
        assertTrue(grant.requiresClientId(), "The wallet cannot rule out delegation until acceptance")
        assertIs<WalletIssuanceOutcome.Stored>(grant.accept())
        assertEquals(1, resolutions)
        assertTrue(trace.providerBodies.isEmpty())
    }

    @Test
    fun aReceivedResponseCanBeSavedAfterReopenWhileProviderSetupIsUnavailable() = runTest {
        val cards = id.walt.wallet2.stores.inmemory.InMemoryCredentialStore()
        var writable = false
        val trace = KeyAttestationIssuer(credentials = object : id.walt.wallet2.data.WalletCredentialStore by cards {
            override suspend fun addCredential(entry: id.walt.wallet2.data.StoredCredential) {
                check(writable)
                cards.addCredential(entry)
            }
        })
        val issuing = trace.open()
        val offer = assertIs<IssuanceSession.PreAuthorized>(issuing.startIssuance(request))
        val failed = assertIs<WalletIssuanceOutcome.Failed>(offer.accept(clientId = "wallet-client"))
        val delivery = failed.deferredCredentials.single().deferredId
        issuing.close()
        writable = true
        var choices = 0
        val reopened = trace.open(config = { choices++; error("Provider unavailable") })
        assertEquals(delivery.value, reopened.listDeferredIssuance().single().id)
        assertTrue(reopened.recentIssuanceResults(offer.id).isNotEmpty())
        val result = assertIs<WalletIssuanceOutcome.Stored>(reopened.resumeDeferredIssuance(delivery))
        assertEquals(result.credentialIds.single(), reopened.credentials().single().id)
        assertTrue(reopened.listDeferredIssuance().isEmpty())
        assertEquals(1, trace.tokenCalls)
        assertEquals(1, trace.proofs.size)
        assertEquals(0, choices)
        reopened.close()
    }

    @Test
    fun localReadsAndShutdownNeverResolveAnUnavailableProvider() = runTest {
        var choices = 0
        val wallet = KeyAttestationIssuer().open(config = {
            choices++
            error("Provider unavailable")
        })
        assertTrue(wallet.credentials().isEmpty())
        assertTrue(wallet.listDeferredIssuance().isEmpty())
        wallet.close()
        wallet.deleteLocalData()
        assertEquals(0, choices)
    }

    @Test
    fun setupCanRetryAndExplicitDelegationUsesOneDecisionForTheHandle() = runTest {
        val trace = KeyAttestationIssuer()
        var choices = 0
        val wallet = trace.open(
            resolver = { KeyAttestationDecision.WalletProvider },
            config = {
                check(++choices > 1) { "Finish setup" }
                trace.providerConfiguration()
            },
        )
        assertFailsWith<IllegalStateException> { wallet.startIssuance(request) }
        val offer = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
        assertTrue(offer.requiresClientId())
        assertIs<WalletIssuanceOutcome.Stored>(offer.accept(clientId = "delegated"))
        assertEquals(listOf("delegated"), trace.unitClientIds)
        assertNull(trace.tokenClientId)
        assertNull(trace.proofIssuer)
        wallet.cancelIssuance(wallet.startIssuance(request).id)
        assertEquals(2, choices)
        wallet.close()
    }

    @Test
    fun explicitOptOutIsStableAndCannotSupplyRequiredKeys() = runTest {
        val trace = KeyAttestationIssuer()
        var choices = 0
        val wallet = trace.open(config = { if (++choices == 1) null else trace.providerConfiguration() })
        repeat(2) {
            val offer = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
            assertFalse(offer.requiresClientId())
            val failed = assertIs<WalletIssuanceOutcome.Failed>(offer.accept())
            assertTrue("requires Wallet Provider attestation" in failed.error.message)
        }
        assertEquals(0, trace.tokenCalls)
        val plain = KeyAttestationIssuer.OFFER.replace("test-credential", "plain")
        val ordinary = assertIs<IssuanceSession.PreAuthorized>(
            wallet.startIssuance(request.copy(offer = CredentialOfferInput.InlineJson(plain))),
        )
        assertIs<WalletIssuanceOutcome.Stored>(ordinary.accept())
        assertEquals(1, wallet.credentials().size)
        assertFalse("key_attestation" in CompactJws.decodeUnverified(trace.proofs.single()).protectedHeader)
        assertEquals(1, choices)
        assertTrue(trace.providerBodies.isEmpty())
        wallet.close()
    }

    @Test
    fun cancellingSelectionNeverDelegatesOrRedeemsAndTheReviewCanResume() = runTest {
        val trace = KeyAttestationIssuer()
        var cancelled = false
        val wallet = trace.open(resolver = {
            if (!cancelled) {
                cancelled = true
                throw CancellationException("cancelled")
            }
            KeyAttestationDecision.WalletProvider
        })
        val offer = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
        assertFailsWith<CancellationException> { offer.accept(clientId = "wallet") }
        assertTrue(trace.providerBodies.isEmpty())
        assertEquals(0, trace.tokenCalls)
        val resumed = assertIs<IssuanceSession.PreAuthorized>(wallet.resumeIssuance(offer.id))
        assertIs<WalletIssuanceOutcome.Stored>(resumed.accept(clientId = "wallet"))
        wallet.close()
    }

    @Test
    fun rejectedProviderSessionStopsAtTheFirstRequiredAttestation() = runTest {
        for ((composition, exchanges) in listOf(Composition.WalletInstanceAndKey to 0, Composition.Key to 1)) {
            val trace = KeyAttestationIssuer(keyAttestation = composition == Composition.Key).apply {
                rejectProviderSession = true
            }
            val wallet = trace.open(config = { trace.providerConfiguration().copy(composition = composition) })
            val offer = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
            val failed = assertIs<WalletIssuanceOutcome.Failed>(offer.accept(clientId = "wallet"))
            assertTrue("Refresh the provider session" in failed.error.message, failed.error.message)
            assertFalse("private provider detail" in failed.error.message)
            assertEquals(exchanges, trace.tokenCalls, composition.name)
            if (exchanges > 0) assertFalse(failed.error.canRetryOffer)
            assertEquals(1, trace.providerBodies.size)
            assertTrue(trace.proofs.isEmpty())
            assertTrue(wallet.credentials().isEmpty())
            wallet.close()
        }
    }

    @Test
    fun providerReusesOnlyTheCurrentUnitWithinOneOpenWallet() = runTest {
        val trace = KeyAttestationIssuer()
        suspend fun issue(wallet: Wallet, clientId: String) {
            val grant = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
            assertIs<WalletIssuanceOutcome.Stored>(grant.accept(clientId = clientId))
        }
        val first = trace.open()
        issue(first, "one")
        issue(first, "one")
        issue(first, "two")
        first.close()
        issue(trace.open(), "two")
        assertEquals(listOf("one", "two", "two"), trace.unitClientIds)
    }

    @Test
    fun omittingTheAttestedTargetNeedsNeitherUnitIdentityNorProviderRequests() = runTest {
        val trace = KeyAttestationIssuer()
        val wallet = trace.open()
        val mixed = KeyAttestationIssuer.OFFER.replace("[\"test-credential\"]", "[\"test-credential\",\"plain\"]")
        val grant = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(
            request.copy(offer = CredentialOfferInput.InlineJson(mixed))))
        assertTrue(grant.requiresClientId())
        val plain = IssuanceCredentialSelection("plain", IssuanceHolders.Existing(listOf(IssuanceHolderBinding("holder"))))
        assertFalse(grant.requiresClientId(listOf(plain)))
        assertIs<WalletIssuanceOutcome.Stored>(grant.accept(credentials = listOf(plain)))
        assertNull(trace.tokenClientId)
        assertTrue(trace.providerBodies.isEmpty())
    }

    @Test
    fun missingProviderUnitIdStopsBeforeRedeemingTheGrant() = runTest {
        val trace = KeyAttestationIssuer()
        val wallet = trace.open()
        val grant = assertIs<IssuanceSession.PreAuthorized>(wallet.startIssuance(request))
        assertIs<WalletIssuanceOutcome.Failed>(grant.accept())
        assertEquals(0, trace.tokenCalls)
        assertTrue(trace.providerBodies.isEmpty())
        assertIs<WalletIssuanceOutcome.Stored>(grant.accept(clientId = "wallet-client"))
    }

    @Test
    fun unsupportedIssuerNeverFallsThroughToEnterpriseIncludingAfterReopening() = runTest {
        val trace = KeyAttestationIssuer()
        val issuers = mutableListOf<String>()
        val deny: suspend (String) -> KeyAttestationDecision = { issuers += it; KeyAttestationDecision.Reject }
        val wallet = trace.open(deny)
        val id = wallet.startIssuance(request).id
        wallet.close()
        for (resolver in listOf(deny, null)) {
            val reopened = trace.open(resolver)
            val grant = assertIs<IssuanceSession.PreAuthorized>(assertNotNull(reopened.resumeIssuance(id)))
            assertIs<WalletIssuanceOutcome.Failed>(grant.accept(clientId = "wallet-client"))
            assertTrue(trace.providerBodies.isEmpty())
            assertEquals(0, trace.tokenCalls)
            assertTrue(trace.proofs.isEmpty())
            reopened.close()
        }
        assertEquals(listOf(KeyAttestationIssuer.ISSUER), issuers)
    }

    @Test
    fun `an issuer can reject a token request without wallet instance attestation`() = runTest {
        val trace = KeyAttestationIssuer(anonymous = false, keyAttestation = false)
        val wallet = trace.open()
        val session = wallet.startIssuance(request)
        val outcome = (session as IssuanceSession.PreAuthorized).accept(clientId = "wallet-client")
        assertIs<WalletIssuanceOutcome.Failed>(outcome, outcome.toString())
        assertTrue(outcome.storedCredentialIds.isEmpty())
        assertTrue(wallet.credentials().isEmpty())
        assertEquals(1, trace.tokenCalls)
        assertTrue(outcome.error.message.contains("requires Wallet Provider attestation"))
        assertNull(trace.tokenAttestation)
        assertTrue(trace.providerBodies.isEmpty(), trace.providerBodies.toString())
    }

}
