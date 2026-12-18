package id.walt.walletdemo.compose.android

import id.walt.walletdemo.compose.logic.IssuanceReviewState
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.ViewModelStore
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.fragment.app.FragmentActivity
import id.walt.wallet2.persistence.encryption.WalletPersistenceException
import id.walt.wallet2.mobile.issuance.IssuanceAuthorizationId
import id.walt.wallet2.handlers.WalletIssuanceAuthorization
import id.walt.wallet2.handlers.WalletIssuancePkceState
import id.walt.walletdemo.compose.logic.*
import id.walt.walletdemo.compose.ui.WalletDemoOfferCreateUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class DigitalCredentialCreateModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        store.clear()
        DigitalCredentialCreateAuthHandoff.clear(context, "provider-authorization")
        Dispatchers.resetMain()
    }
    private fun model(client: Client) = ViewModelProvider(owner, viewModelFactory {
        initializer { DigitalCredentialCreateModel(context, client) }
    })[DigitalCredentialCreateModel::class.java]

    @Test fun selectedBatchSubmitsOnceAndItsPartialReceiptSurvivesRecreationUntilDone() = runTest(dispatcher) {
        val client = Client()
        val pending = WalletDemoDeferredCredential("pending", "mdl", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        client.pending = listOf(pending)
        client.outcome = WalletDemoIssuanceOutcome.Failed("Later target failed", listOf("saved"), listOf(pending),
            failedTargetCount = 1, notAttemptedTargetCount = 2)
        client.acceptGate = CompletableDeferred()
        val first = model(client)
        first.start(false); runCurrent()
        assertEquals("https://requester.example", assertIs<WalletDemoOfferCreateUiState.Review>(first.state).requestingOrigin)
        first.draft.transactionCode = "1234"
        first.draft.copies = mapOf("pid" to 3, "mdl" to 0)
        first.accept("1234", first.draft.copies)
        first.accept("1234", first.draft.copies)
        runCurrent()
        assertEquals(1, client.accepts)
        assertEquals("1234", client.code)
        assertEquals(listOf(WalletDemoCredentialSelection("pid", WalletDemoCredentialHolders.NewKeys(3))), client.selections)
        first.cancel(); first.back()
        assertNull(first.takeResult()) // Busy cannot dismiss a consumed request.
        val recreated = model(client)
        recreated.start(true)
        assertSame(first, recreated)
        assertEquals("1234", recreated.draft.transactionCode)
        client.acceptGate!!.complete(Unit); runCurrent()
        val receipt = assertIs<WalletDemoOfferCreateUiState.Receipt>(recreated.state)
        assertEquals(listOf("saved"), receipt.saved.map { it.id })
        assertEquals(listOf("saved"), client.readIds)
        assertEquals(listOf("pending"), receipt.pending.map { it.id })
        assertEquals(2, receipt.receipt.problem?.notAttemptedTargetCount)
        assertNull(recreated.takeResult())
        recreated.done()
        val result = assertNotNull(recreated.takeResult())
        assertEquals(Activity.RESULT_OK, result.code)
        assertIs<CreateCredentialUnknownException>(PendingIntentHandler.retrieveCreateCredentialException(assertNotNull(result.data)))
        assertNull(first.takeResult())
        store.clear(); runCurrent()
        assertEquals(1, client.closes)
        assertEquals(0, client.cancels) // Retained pending work must remain available in the wallet.
    }

    @Test fun browserReturnUsesTheSameBatchAndIgnoresUnrelatedOrDuplicateCallbacks() = runTest(dispatcher) {
        val client = Client(WalletDemoIssuanceGrant.AuthorizationCode)
        val earlier = WalletDemoDeferredCredential("earlier", "pid", 5)
        client.pending = listOf(earlier)
        client.outcome = WalletDemoIssuanceOutcome.Failed(
            "Signing was dismissed", storedCredentialIds = listOf("first"), deferredCredentials = listOf(earlier),
            retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("mdl")),
        )
        val model = model(client)
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        model.attach(host.get())
        model.start(false); runCurrent()
        client.failFirstAuthorization = true
        client.failFirstLookup = true
        model.accept(null, mapOf("pid" to 0, "mdl" to 2)); runCurrent()
        val interrupted = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertTrue(interrupted.preview.selectionLocked)
        assertEquals(listOf(WalletDemoCredentialSelection("mdl", WalletDemoCredentialHolders.NewKeys(2))), client.selections)
        model.accept(null, mapOf("pid" to 0, "mdl" to 2)); runCurrent()
        assertIs<WalletDemoOfferCreateUiState.WaitingForAuthorization>(model.state)
        assertEquals(1, client.lookupAttempts)
        assertEquals(listOf(WalletDemoCredentialSelection("mdl", WalletDemoCredentialHolders.NewKeys(2))), client.selections)
        val authorization = assertNotNull(shadowOf(host.get()).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, authorization.action)
        assertTrue(authorization.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Unmatched,
            DigitalCredentialCreateAuthHandoff.deliver(context, Uri.parse("openid://?code=abc&state=wrong")))
        assertNull(shadowOf(host.get()).nextStartedActivity)
        listOf(DigitalCredentialCreateAuthHandoff.Delivery.Live, DigitalCredentialCreateAuthHandoff.Delivery.Duplicate).forEach { expected ->
            assertEquals(expected, DigitalCredentialCreateAuthHandoff.deliver(context, Uri.parse("openid://?code=abc&state=expected")))
        }
        runCurrent()
        assertEquals(listOf("provider-authorization"), client.completedAuthorizationIds)
        assertEquals(0, client.accepts)
        val review = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertEquals("https://requester.example", review.requestingOrigin)
        assertEquals(listOf("mdl"), review.preview.signingReview?.remainingSigningTargets)
        assertEquals(listOf("first"), review.preview.signingReview?.storedCredentialIds)
        assertTrue(review.errorMessage.orEmpty().contains("Saved credentials: 1"))
        assertEquals(0, client.signingApprovals)
        assertEquals(listOf(earlier), review.preview.signingReview?.deferredCredentials)
        client.pending = emptyList()
        client.results = listOf(WalletDemoDeliveryResult(earlier.id, listOf("collected"), true))
        client.outcome = WalletDemoIssuanceOutcome.Failed("Could not read session", retry = WalletDemoIssuanceRetry.Signing("issuance-session"))
        model.accept(null, emptyMap()); runCurrent()
        val stillReviewing = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertEquals(listOf("mdl"), stillReviewing.preview.signingReview?.remainingSigningTargets)
        assertEquals(listOf("first", "collected"), stillReviewing.preview.signingReview?.storedCredentialIds)
        assertEquals(emptyList(), stillReviewing.preview.signingReview?.deferredCredentials)
        client.outcome = WalletDemoIssuanceOutcome.Stored(listOf("first", "second"))
        model.accept(null, emptyMap()); runCurrent()
        assertEquals(1, client.completedAuthorizationIds.size)
        assertEquals(2, client.signingApprovals)
        assertEquals(listOf("first", "collected", "second"), assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state).receivedIds.toList())
        val resume = assertNotNull(shadowOf(host.get()).nextStartedActivity)
        assertEquals(DigitalCredentialCreateActivity::class.java.name, resume.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP, resume.flags)
        assertNull(shadowOf(host.get()).nextStartedActivity)
        model.done(); assertNotNull(model.takeResult())
        store.clear(); runCurrent()
        assertEquals(1, client.closes)
        host.pause().stop().destroy()
    }

    @Test fun unrelatedBrowserReplyKeepsTheProviderReadyForTheCorrectReturn() = runTest(dispatcher) {
        val client = Client(WalletDemoIssuanceGrant.AuthorizationCode)
        val model = model(client)
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        model.attach(host.get())
        model.start(false); runCurrent()
        model.accept(null, mapOf("pid" to 1, "mdl" to 0)); runCurrent()
        fun deliver(issuer: String) = DigitalCredentialCreateAuthHandoff.deliver(
            context, Uri.parse("openid://?code=abc&state=expected&iss=$issuer")
        )
        client.outcome = WalletDemoIssuanceOutcome.Failed("Unrelated return", kind = WalletDemoIssuanceFailureKind.InvalidCallback)
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Live, deliver("wrong"))
        runCurrent()
        assertFalse(assertIs<WalletDemoOfferCreateUiState.WaitingForAuthorization>(model.state).completing)
        client.outcome = WalletDemoIssuanceOutcome.Stored(listOf("saved"))
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Live, deliver("correct"))
        runCurrent()
        assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Unmatched, deliver("correct"))
        store.clear(); runCurrent()
        host.pause().stop().destroy()
    }

    @Test fun browserOfferRetryRequiresAnotherExplicitDecision() = runTest(dispatcher) {
        val client = Client(WalletDemoIssuanceGrant.AuthorizationCode)
        val model = model(client)
        val host = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        model.attach(host.get())
        model.start(false); runCurrent()
        model.accept(null, mapOf("pid" to 2, "mdl" to 0)); runCurrent()
        val previous = client.selections
        client.outcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed",
            retry = WalletDemoIssuanceRetry.Offer(client.session.id))
        val callback = Uri.parse("openid://?code=once&state=expected")
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Live, DigitalCredentialCreateAuthHandoff.deliver(context, callback))
        runCurrent()
        val review = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertTrue(review.preview.selectionLocked)
        assertEquals(previous, client.selections)
        assertEquals(DigitalCredentialCreateAuthHandoff.Delivery.Unmatched, DigitalCredentialCreateAuthHandoff.deliver(context, callback))
        assertEquals(1, client.completedAuthorizationIds.size)
        model.accept(null, mapOf("pid" to 2, "mdl" to 0)); runCurrent()
        assertIs<WalletDemoOfferCreateUiState.WaitingForAuthorization>(model.state)
        assertEquals(1, client.completedAuthorizationIds.size)
        model.cancel(); store.clear(); runCurrent()
        host.pause().stop().destroy()
    }

    @Test fun expiredSigningKeepsEarlierProgressInTheProviderReceipt() = runTest(dispatcher) {
        val client = Client()
        val pending = WalletDemoDeferredCredential("earlier", "pid", 5)
        client.pending = listOf(pending, pending.copy(id = "another-session"))
        client.outcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed", storedCredentialIds = listOf("saved"),
            deferredCredentials = listOf(pending), retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("mdl")))
        val model = model(client)
        model.start(false); runCurrent()
        model.accept("1234", mapOf("pid" to 1, "mdl" to 1)); runCurrent()
        client.outcome = WalletDemoIssuanceOutcome.Failed("Session expired")
        model.accept(null, emptyMap()); runCurrent()
        val receipt = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(listOf("saved"), receipt.receivedIds.toList())
        assertEquals(listOf(pending.id), receipt.pending.map { it.id })
        assertEquals("Session expired", receipt.receipt.problem?.message)
        model.done(); store.clear(); runCurrent()
    }

    @Test fun decliningSigningWaitsForConfirmationAndKeepsEarlierDeliveries() = runTest(dispatcher) {
        val client = Client()
        val pending = WalletDemoDeferredCredential("earlier", "pid", 5)
        client.outcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed", deferredCredentials = listOf(pending),
            retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("mdl")))
        val model = model(client)
        model.start(false); runCurrent()
        model.accept("1234", mapOf("pid" to 1, "mdl" to 1)); runCurrent()
        val review = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertEquals(listOf(pending.id), review.preview.signingReview?.deferredCredentials?.map { it.id })
        client.declineOutcome = WalletDemoIssuanceOutcome.Failed("Could not decline signing")
        model.cancel(); runCurrent()
        val failedDecline = assertIs<WalletDemoOfferCreateUiState.Review>(model.state)
        assertEquals("Could not decline signing", failedDecline.errorMessage)
        assertEquals(listOf(pending.id), failedDecline.preview.signingReview?.deferredCredentials?.map { it.id })
        assertNull(model.takeResult())

        client.declineOutcome = WalletDemoIssuanceOutcome.Cancelled
        model.cancel()
        assertNull(model.takeResult())
        runCurrent()
        assertNotNull(model.takeResult())
        store.clear(); runCurrent()
        assertEquals(2, client.signingDeclines)
        assertEquals(0, client.cancels)
    }

    @Test fun aReportedDeliveryNeedsLiveConfirmationFromItsOwnSession() = runTest(dispatcher) {
        val client = Client()
        val reported = WalletDemoDeferredCredential("pending", "mdl", 5, status = WalletDemoContinuationStatus.AwaitingIssuer,
            sessionId = "issuance-session")
        client.outcome = WalletDemoIssuanceOutcome.Deferred(emptyList(), listOf(reported))
        client.pending = listOf(reported.copy(sessionId = "another"))
        val model = model(client)
        model.start(false); runCurrent()
        model.accept(null, emptyMap()); runCurrent()
        model.resume(reported.id); runCurrent()
        val receipt = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(setOf(reported.id), receipt.receipt.pendingIds)
        assertFalse(receipt.pending.single().status.canResume)
        assertEquals(0, client.resumes)
        model.done(); store.clear(); runCurrent()
    }

    @Test fun refreshDoesNotRepeatIssuanceAndUncertainWorkCannotBeResumed() = runTest(dispatcher) {
        val client = Client()
        val pending = WalletDemoDeferredCredential("pending", "mdl", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        client.pending = listOf(pending)
        client.outcome = WalletDemoIssuanceOutcome.Deferred(listOf("saved"), listOf(pending))
        val model = model(client)
        model.start(false); runCurrent()
        model.accept(null, emptyMap()); runCurrent()
        model.refresh(); runCurrent()
        assertEquals(1, client.accepts); assertEquals(0, client.resumes)
        client.pending = emptyList()
        model.refresh(); runCurrent()
        val unresolved = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertTrue(unresolved.pending.isEmpty())
        assertEquals(setOf(pending.id), unresolved.receipt.pendingIds)
        client.pending = listOf(pending.copy(status = WalletDemoContinuationStatus.RemoteOutcomeUncertain))
        model.refresh(); runCurrent()
        model.resume("pending"); runCurrent()
        assertEquals(0, client.resumes)
        client.pending = listOf(pending.copy(status = WalletDemoContinuationStatus.AwaitingLocalSave))
        model.refresh(); runCurrent()
        client.outcome = WalletDemoIssuanceOutcome.Stored(listOf("second"))
        client.saved += savedCredential("second")
        client.pending = emptyList()
        model.resume("pending"); runCurrent()
        val receipt = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(setOf("saved", "second"), receipt.saved.map { it.id }.toSet())
        assertTrue(receipt.pending.isEmpty())
        assertEquals(1, client.resumes)
        model.done(); store.clear(); runCurrent()
    }

    @Test fun recoverableCodeFailureRetainsTheDraftAndFailedDetailsRefreshDoesNotLoseTheSavedIds() = runTest(dispatcher) {
        val client = Client()
        client.outcome = WalletDemoIssuanceOutcome.Failed("Incorrect code", retry = WalletDemoIssuanceRetry.Offer("issuance-session"))
        val model = model(client)
        model.start(false); runCurrent()
        model.draft.transactionCode = "1234"
        model.accept("1234", emptyMap()); runCurrent()
        assertEquals("Incorrect code", assertIs<WalletDemoOfferCreateUiState.Review>(model.state).errorMessage)
        assertEquals("1234", model.draft.transactionCode)
        val reviewed = assertNotNull(client.selections)
        assertTrue(assertIs<WalletDemoOfferCreateUiState.Review>(model.state).preview.selectionLocked)
        client.outcome = WalletDemoIssuanceOutcome.Stored(listOf("saved"))
        client.credentialsFail = true
        model.accept("5678", emptyMap()); runCurrent()
        assertEquals(reviewed, client.selections)
        assertEquals(1, assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state).missingSavedCount)
        client.credentialsFail = false
        model.refresh(); runCurrent()
        assertEquals(listOf("saved"), assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state).saved.map { it.id })
        assertEquals(2, client.accepts)
        model.done(); store.clear(); runCurrent()
    }

    @Test fun partialDetailsRefreshRetainsEveryConfirmedIdWithoutRepeatingIssuance() = runTest(dispatcher) {
        val client = Client().also {
            it.outcome = WalletDemoIssuanceOutcome.Stored(listOf("first", "second"))
            it.credentialsFail = true
        }
        val model = model(client)
        model.start(false); runCurrent()
        model.accept(null, emptyMap()); runCurrent()
        val initial = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(setOf("first", "second"), initial.receivedIds)
        assertEquals(2, initial.missingSavedCount)
        assertTrue(initial.pending.isEmpty())

        client.readIds.clear()
        client.credentialsFail = false
        client.saved = listOf(savedCredential("first"), savedCredential("second"), savedCredential("unrelated"))
        client.unreadableID = "second"
        model.refresh(); runCurrent()
        assertEquals(listOf("first", "second"), client.readIds)
        val partial = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(initial.receivedIds, partial.receivedIds)
        assertEquals(listOf("first"), partial.saved.map { it.id })
        assertEquals(1, partial.missingSavedCount)

        client.credentialsFail = true
        model.refresh(); runCurrent()
        val failedRefresh = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(initial.receivedIds, failedRefresh.receivedIds)
        assertEquals(partial.saved, failedRefresh.saved)
        assertEquals(1, failedRefresh.missingSavedCount)
        assertNotNull(failedRefresh.refreshError)

        client.credentialsFail = false
        client.unreadableID = null
        model.refresh(); runCurrent()
        val complete = assertIs<WalletDemoOfferCreateUiState.Receipt>(model.state)
        assertEquals(initial.receivedIds, complete.receivedIds)
        assertEquals(setOf("first", "second"), complete.saved.map { it.id }.toSet())
        assertEquals(0, complete.missingSavedCount)
        assertNull(complete.refreshError)
        assertEquals(1, client.accepts)
        assertEquals(0, client.resumes)
        model.done(); store.clear(); runCurrent()
    }

    @Test fun losingTheHostDuringRemoteWorkPreservesSdkRecoveryInsteadOfCancellingTheSession() = runTest(dispatcher) {
        val client = Client().also { it.acceptGate = CompletableDeferred() }
        val model = model(client)
        model.start(false); runCurrent()
        model.accept(null, emptyMap()); runCurrent()
        store.clear(); runCurrent()
        assertEquals(1, client.accepts)
        assertEquals(0, client.cancels)
        assertEquals(1, client.closes)
        assertNull(model.takeResult())
    }

    @Test fun failedPreparationStillReleasesTheClientWithoutCancellingAnUnknownSession() = runTest(dispatcher) {
        for ((failure, instruction) in listOf(
            IllegalArgumentException("private offer") to "Could not read this credential offer. Check the link with the issuer.",
            WalletPersistenceException.DatabaseUnlockFailed("private wallet") to "Wallet storage is unavailable. Try opening the offer again later.",
            IllegalStateException("private details") to "Could not open this credential offer. Try again or contact the issuer.",
        )) {
            val client = Client().apply { preparationFailure = failure }
            val model = model(client)
            model.start(false)
            runCurrent()
            assertEquals(instruction, assertIs<WalletDemoOfferCreateUiState.Failure>(model.state).message)
            store.clear()
            runCurrent()
            assertEquals(1, client.closes)
            assertEquals(0, client.cancels)
        }
    }

    private class Client(grant: WalletDemoIssuanceGrant = WalletDemoIssuanceGrant.PreAuthorizedCode) : DigitalCredentialCreateClient {
        val session = WalletDemoIssuanceSession("provider-session", grant, WalletDemoOfferPreview(
            WalletDemoIssuerMetadata("https://issuer.example", null), listOf("pid", "mdl").map {
                WalletDemoOfferedCredentialMetadata(it, "mso_mdoc", null, null, null, emptyList())
            }, transactionCode = null, batchSize = 3))
        var outcome: WalletDemoIssuanceOutcome = WalletDemoIssuanceOutcome.Stored(listOf("saved"))
        var saved = listOf(savedCredential("saved"))
        var pending = emptyList<WalletDemoDeferredCredential>()
        var results = emptyList<WalletDemoDeliveryResult>()
        override suspend fun deliveryResults(sessionId: String) = if (sessionId == session.id) results else emptyList()
        var unreadableID: String? = null
        var credentialsFail = false
        var preparationFailure: Exception? = null
        var closes = 0
        val readIds = mutableListOf<String>()
        var selections: List<WalletDemoCredentialSelection>? = null
        var code: String? = null
        val completedAuthorizationIds = mutableListOf<String>()
        var accepts = 0; var resumes = 0; var cancels = 0
        var acceptGate: CompletableDeferred<Unit>? = null
        override suspend fun prepare(): DigitalCredentialCreateClient.Offer {
            preparationFailure?.let { throw it }
            return DigitalCredentialCreateClient.Offer("https://requester.example", session, WalletDemoHolderBinding("key")) { Intent() }
        }
        override suspend fun accept(id: String, code: String?, selections: List<WalletDemoCredentialSelection>): WalletDemoIssuanceOutcome {
            accepts++; this.code = code; this.selections = selections
            acceptGate?.await()
            return outcome
        }
        override suspend fun authorize(id: String, selections: List<WalletDemoCredentialSelection>): DigitalCredentialCreateClient.Authorization {
            this.selections = selections
            if (failFirstAuthorization) {
                failFirstAuthorization = false
                error("Browser setup interrupted")
            }
            return DigitalCredentialCreateClient.Authorization(
                IssuanceAuthorizationId("provider-authorization"),
                WalletIssuanceAuthorization("https://issuer.example/authorize", "expected", "openid://", WalletIssuancePkceState("challenge", "S256"), false),
            )
        }
        override suspend fun completeAuthorization(id: IssuanceAuthorizationId, callback: String): WalletDemoIssuanceOutcome {
            completedAuthorizationIds += id.value
            return outcome
        }
        var signingApprovals = 0
        var failFirstAuthorization = false
        var lookupAttempts = 0
        var failFirstLookup = false
        override suspend fun issuanceReviewState(id: String): IssuanceReviewState {
            if (++lookupAttempts == 1 && failFirstLookup) error("Store unavailable")
            return IssuanceReviewState.Accepted
        }
        override suspend fun approveSigning(id: String): WalletDemoIssuanceOutcome {
            signingApprovals++
            return outcome
        }
        var declineOutcome: WalletDemoIssuanceOutcome = WalletDemoIssuanceOutcome.Cancelled
        override suspend fun declineSigning(id: String): WalletDemoIssuanceOutcome {
            signingDeclines++
            return declineOutcome
        }
        var signingDeclines = 0
        override suspend fun cancel(id: String) { cancels++ }
        override suspend fun resume(id: String): WalletDemoIssuanceOutcome { resumes++; return outcome }
        override suspend fun credential(id: String): WalletDemoCredential? {
            readIds += id
            check(!credentialsFail && id != unreadableID)
            return saved.firstOrNull { it.id == id }
        }
        override suspend fun close() { closes++ }
        override suspend fun continuations() = pending
    }

    private companion object {
        fun savedCredential(id: String) = WalletDemoCredential(id, "mso_mdoc", "Issuer", label = "Driving licence", addedAt = "2026-01-01", credentialDataJson = "{}")
    }
}
