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
