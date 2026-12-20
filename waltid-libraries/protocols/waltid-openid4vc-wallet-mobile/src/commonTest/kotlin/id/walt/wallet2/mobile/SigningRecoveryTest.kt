package id.walt.wallet2.mobile

import id.walt.wallet2.handlers.IssuanceRetry
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.mobile.issuance.CredentialOfferInput
import id.walt.wallet2.mobile.issuance.IssuanceRequest
import id.walt.wallet2.mobile.issuance.IssuanceSession
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class SigningRecoveryTest {
    @Test
    fun malformedInputAndMetadataStayPrivateWhenStartingASession() = runTest {
        val issuer = SigningRecoveryIssuer()
        val wallet = issuer.openWallet()
        try {
            val offers = listOf(
                CredentialOfferInput.Uri("openid-credential-offer://issuer.example:invalid/private-url") to "offer URL",
                CredentialOfferInput.Uri("openid-credential-offer://?credential_offer=private-inline") to "offer URL",
                CredentialOfferInput.InlineJson("""{"private-json":""") to "Invalid credential offer",
                CredentialOfferInput.InlineJson("""{"private-field":123}""") to "inline credential offer",
                CredentialOfferInput.InlineJson(
                    """{"credential_issuer":"https://issuer.example/private-metadata","credential_configuration_ids":["identity"]}"""
                ) to "issuer metadata",
                CredentialOfferInput.InlineJson(
                    """{"credential_issuer":"https://issuer.example","credential_configuration_ids":["private-configuration"],
                       "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"private-code"}}}"""
                ) to "credential configuration",
            )
            for ((offer, stage) in offers) {
                val failure = assertFailsWith<IllegalArgumentException> {
                    wallet.startIssuance(IssuanceRequest(offer, keyId = "holder"))
                }
                assertContains(failure.message.orEmpty(), stage)
                assertFalse("private-" in failure.stackTraceToString())
            }
            assertFalse(issuer.hasRetainedSessions())
            assertEquals(0, issuer.exchanges)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun approveAfterReopeningUsesTheOriginalGrantAndKey() = runTest {
        val issuer = SigningRecoveryIssuer()
        val wallet = issuer.openWallet()
        val offer = assertIs<IssuanceSession.PreAuthorized>(
            wallet.startIssuance(IssuanceRequest(CredentialOfferInput.Uri(issuer.offer), keyId = "holder")),
        )
        val failure = assertIs<WalletIssuanceOutcome.Failed>(offer.accept())
        assertEquals(IssuanceRetry.SIGNING, failure.retry)
        assertEquals(listOf(1, 1, 0, 0), listOf(issuer.exchanges, issuer.prompts, issuer.signatures, issuer.deliveries))
        wallet.close()

        val reopened = issuer.openWallet()
        assertNull(reopened.resumeIssuance(offer.id))
        val review = assertNotNull(reopened.pendingIssuanceSigning(offer.id))
        assertEquals(offer.offer, review.session.offer)
        assertEquals(1, review.remaining.single().copies)
        val stored = assertIs<WalletIssuanceOutcome.Stored>(reopened.retryIssuanceSigning(offer.id))
        assertNull(reopened.pendingIssuanceSigning(offer.id))
        assertEquals(1, stored.credentialIds.size)
        assertEquals(stored.credentialIds, reopened.credentials().map { it.id })
        assertIs<WalletIssuanceOutcome.Failed>(reopened.retryIssuanceSigning(offer.id))
        assertEquals(listOf(1, 2, 1, 1), listOf(issuer.exchanges, issuer.prompts, issuer.signatures, issuer.deliveries))
        reopened.close()
    }
}
