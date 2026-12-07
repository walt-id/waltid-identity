package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class WalletDemoSharingReviewControllerTest {
    private val option = WalletDemoPresentationCredentialOption("pid", "one", label = "Identity", issuer = "Issuer",
        format = "dc+sd-jwt", credentialDataJson = "{}", disclosures = listOf(
            WalletDemoPresentationDisclosure("Name", "name", "\"Ada\"", "Ada", selectivelyDisclosable = true, required = false),
            WalletDemoPresentationDisclosure("Age", "age", "42", "42", selectivelyDisclosable = true, required = true),
        ))
    private val review = WalletDemoSharingReview(WalletDemoSharingRequest(WalletDemoSharingRequester(fallbackName = "Verifier")), listOf(option))
    private val name = WalletDemoPresentationDisclosureSelection("pid", "one", "name")
    private fun consent(revision: String) = WalletDemoPaymentConsent(revision, "en", null, null, "Pay", null, false, emptyList())

    @Test fun soleRequiredMatchesHaveNoSelectionControlButAlternativesRemainSelectable() {
        assertFalse(review.allowsCredentialSelection(option))
        val other = option.copy(queryId = "address", credentialId = "two")
        val both = review.copy(credentialOptions = listOf(option, other), credentialRequirements = listOf(
            WalletDemoPresentationCredentialRequirement(listOf(listOf("pid", "address"))),
        ))
        assertFalse(both.allowsCredentialSelection(option))
        assertFalse(both.allowsCredentialSelection(other))
        val either = both.copy(credentialRequirements = listOf(
            WalletDemoPresentationCredentialRequirement(listOf(listOf("pid"), listOf("address"))),
        ))
        assertTrue(either.allowsCredentialSelection(option))
        assertTrue(either.allowsCredentialSelection(other))
        val alternatives = review.copy(credentialOptions = listOf(option, option.copy(credentialId = "second-copy")))
        assertTrue(alternatives.allowsCredentialSelection(option))
    }

    @Test fun aStaleRenderedActionCannotAuthorizeANewerResolvedSelection() = runTest {
        var revision = 0
        val owner = WalletDemoSharingReviewController(review, backgroundScope) { consent("revision-${++revision}") }
        runCurrent()
        val rendered = owner.state.value
        owner.toggleDisclosure(name)
        runCurrent()
        assertNull(owner.submissionFor(rendered))
        assertEquals("revision-2", assertIs<WalletDemoSharingSelection>(owner.submissionFor(owner.state.value)).paymentConsentRevision)
        owner.close()
    }

    @Test fun currentSelectionInvalidatesConsentAndLatePreparationCannotReplaceTheNewRevision() = runTest {
        val responses = mutableListOf<CompletableDeferred<WalletDemoPaymentConsent?>>()
        val owner = WalletDemoSharingReviewController(review, backgroundScope) {
            val response = CompletableDeferred<WalletDemoPaymentConsent?>().also(responses::add)
            withContext(NonCancellable) { response.await() }
        }
        runCurrent()
        assertNull(owner.submissionFor(owner.state.value))
        owner.toggleDisclosure(name)
        runCurrent()
        assertEquals(2, responses.size)
        responses[1].complete(consent("current")); runCurrent()
        assertEquals(setOf(name), assertIs<WalletDemoSharingSelection>(owner.submissionFor(owner.state.value)).disclosures)
        assertEquals("current", assertIs<WalletDemoSharingSelection>(owner.submissionFor(owner.state.value)).paymentConsentRevision)
        responses[0].complete(consent("stale")); runCurrent()
        assertEquals("current", assertIs<WalletDemoSharingSelection>(owner.submissionFor(owner.state.value)).paymentConsentRevision)
        owner.close()
        assertNull(owner.submissionFor(owner.state.value))
    }

    @Test fun closingDuringPreparationCannotReviveConsentAndRequiredOrUnknownDisclosuresAreIgnored() = runTest {
        val response = CompletableDeferred<WalletDemoPaymentConsent?>()
        val owner = WalletDemoSharingReviewController(review, backgroundScope) { withContext(NonCancellable) { response.await() } }
        runCurrent()
        owner.toggleDisclosure(name.copy(path = "age"))
        owner.toggleDisclosure(name.copy(credentialId = "unknown"))
        assertTrue(owner.state.value.selection.disclosures.isEmpty())
        owner.close()
        response.complete(consent("late")); runCurrent()
        assertNull(owner.submissionFor(owner.state.value))
    }

    @Test fun resolverFailureBlocksConfirmationWithoutLosingChoices() = runTest {
        val owner = WalletDemoSharingReviewController(review, backgroundScope) { error("Metadata integrity failed") }
        runCurrent()
        assertIs<WalletDemoPaymentReview.Blocked>(owner.state.value.payment)
        assertNull(owner.submissionFor(owner.state.value))
        owner.toggleDisclosure(name); runCurrent()
        assertEquals(setOf(name), owner.state.value.selection.disclosures)
        assertNull(owner.submissionFor(owner.state.value))
        owner.close()
    }
    private fun claimReview() = WalletDemoPreparedClaimReview(listOf(
        WalletDemoCredentialClaims("pid", "one", "dc+sd-jwt", "{}", false,
            listOf(WalletDemoClaimLocation("[]", "[]", emptyList(), true)))))

    @Test fun appConfirmationUsesTheSameReviewForClaimsPaymentAndSubmission() = runTest {
        val submitted = mutableListOf<WalletDemoSharingSelection>()
        val owner = WalletDemoSharingReviewController(review, backgroundScope, project = { selection ->
            WalletDemoProviderReview(claimReview(), WalletDemoCredentialStatuses(), consent("payment"), true) {
                submitted += selection
            }
        })
        assertNull(owner.pickerSubmission())
        val rendered = owner.state.value
        assertEquals("payment", rendered.payment.consent?.revision)
        owner.toggleCredential(option.selection)
        assertNull(owner.pickerSubmission())
        assertNull(owner.submissionFor(rendered))
        owner.toggleCredential(option.selection)
        owner.toggleDisclosure(name)
        val current = owner.state.first { it.information is WalletDemoClaimReview.Ready }
        assertNull(owner.submissionFor(rendered))
        assertIs<WalletDemoProviderReview>(owner.submissionFor(current)).submit()
        assertEquals(setOf(name), submitted.single().disclosures)
        owner.close()
    }

    @Test fun pickerCanUseTheInitialReviewButAChangedAdvisoryNeedsANewDecisionForTheSameSelection() = runTest {
        fun snapshot(revision: String) = WalletDemoCredentialStatuses(mapOf("one" to
            WalletDemoCredentialStatus("NOT_PROVIDED", "NONE", "UNKNOWN", "NONE", revision, storeIndex = 0)))
        var statuses = snapshot("initial")
        val submitted = mutableListOf<String>()
        val owner = WalletDemoSharingReviewController(review, backgroundScope, project = {
            val revision = statuses.credentials.getValue("one").advisoryRevision
            WalletDemoProviderReview(claimReview(), statuses, null, requiresAppReview = revision != "initial") {
                submitted += revision
            }
        })
        val picker = assertNotNull(owner.pickerSubmission())
        val rendered = owner.state.value
        assertSame(picker, owner.submissionFor(rendered))
        assertFalse(owner.refreshChangedStatuses(statuses))
        statuses = snapshot("changed")
        assertTrue(owner.refreshChangedStatuses(statuses))
        assertNull(owner.submissionFor(rendered))
        val updated = owner.state.first { it.information is WalletDemoClaimReview.Ready }
        assertNull(owner.submissionFor(rendered))
        assertIs<WalletDemoProviderReview>(owner.submissionFor(updated)).submit()
        assertEquals(listOf("changed"), submitted)
        owner.close()
    }

    @Test fun failedClaimReviewKeepsChoicesAndRetryCannotReuseThePreviousState() = runTest {
        var attempts = 0
        val owner = WalletDemoSharingReviewController(review, backgroundScope,
            project = {
                if (++attempts == 1) error("Request expired")
                WalletDemoProviderReview(claimReview(), WalletDemoCredentialStatuses(), null, false) {}
            })
        assertNull(owner.pickerSubmission())
        val failed = owner.state.first { it.information is WalletDemoClaimReview.Failed }
        assertNull(owner.submissionFor(owner.state.value))
        owner.retry()
        assertNull(owner.submissionFor(failed))
        val ready = owner.state.first { it.information is WalletDemoClaimReview.Ready }
        assertEquals(failed.selection.credentials, ready.selection.credentials)
        assertNotNull(owner.submissionFor(ready))
        owner.close()
    }

}
