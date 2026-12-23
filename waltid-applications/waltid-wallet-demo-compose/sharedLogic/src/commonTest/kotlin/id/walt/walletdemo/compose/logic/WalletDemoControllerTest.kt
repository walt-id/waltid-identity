package id.walt.walletdemo.compose.logic

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val presentationPreviewHandle = WalletDemoPresentationPreviewHandle("presentation-preview")

@OptIn(ExperimentalCoroutinesApi::class)
class WalletDemoControllerTest {
    @Test
    fun existingWalletKeyRepairRetainsProvider() = runTest {
        val preset = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.provider")
        var stored: String? = null
        var secure: String? = null
        val prefs = WalletDemoProviderPreferences(preset, { stored }, { stored = it }, { secure }, { secure = it })
        val confirmed = WalletDemoProviderChoice.Preset(preset.id)
        prefs.stage(confirmed, "dummy")
        prefs.finishSetup()
        val pin = InMemoryDemoPinStore().apply { setPin("1234") }
        fun option(s: String) = WalletDemoKeyChoice(s, s, "")
        val restore = WalletDemoKeySetupOption("restore", option("backup"), option("native"), option("none"), restoring = true)
        val base = FakeDemoWallet().apply {
            identitySetupValue = WalletDemoIdentitySetup.Choose(listOf(restore), existingKeyUnavailable = true)
        }
        val wallet = object : DemoWallet by base {
            var firstAttempt = true
            override suspend fun chooseIdentity(choiceId: String) {
                if (firstAttempt) {
                    firstAttempt = false
                    throw WalletDemoKeyOperationException("Restore cancelled")
                }
                base.identitySetupValue = null
            }
        }
        val controller = WalletDemoController(wallet, pin, walletProviderPreferences = prefs,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), initialForeground = false)
        controller.updatePin("1234")
        runCurrent()
        assertIs<WalletSessionState.IdentitySetup>(controller.state.value.session)
        assertNull(controller.state.value.walletProviderSetup)
        kotlin.test.assertFalse(controller.editWalletProvider(WalletDemoProviderChoice.None))
        controller.chooseIdentity("restore")
        runCurrent()
        assertIs<WalletSessionState.IdentitySetup>(controller.state.value.session)
        assertEquals(confirmed, prefs.load())
        assertEquals("dummy", prefs.session(preset))
        controller.chooseIdentity("restore")
        runCurrent()
        assertIs<WalletSessionState.Ready>(controller.state.value.session)
        assertEquals(confirmed, prefs.load())
        assertEquals("dummy", prefs.session(preset))
    }

    @Test
    fun cancellingPendingSetupDiscardsOnlyTheStagedSession() = runTest {
        val preset = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.provider")
        var stored: String? = null
        var secure: String? = null
        val preferences = WalletDemoProviderPreferences(preset, { stored }, { stored = it }, { secure }, { secure = it })
        val choice = WalletDemoProviderChoice.Preset(preset.id)
        preferences.stage(choice, "temporary")
        val pin = InMemoryDemoPinStore().apply { setPin("1234") }
        val base = FakeDemoWallet().apply { identitySetupValue = WalletDemoIdentitySetup.Pending("key", "Retry", true) }
        val wallet = object : DemoWallet by base {
            override suspend fun cancelIdentity(identityId: String) {
                base.identitySetupValue = WalletDemoIdentitySetup.Choose(emptyList())
            }
        }
        val controller = WalletDemoController(wallet, pin, walletProviderPreferences = preferences,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), initialForeground = false)
        controller.updatePin("1234")
        runCurrent()
        assertNotNull(secure)
        assertFailsWith<IllegalStateException> { preferences.session(preset) }
        controller.cancelIdentity("key")
        runCurrent()
        assertNull(secure)
        assertEquals(choice, preferences.setup(preferences.load()).draft)
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
    }

    @Test
    fun failedKeyCreationAllowsChangingTheProviderOnRetry() = runTest {
        val preset = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.wallet-provider")
        var stored: String? = null
        val preferences = WalletDemoProviderPreferences(preset, { stored }, { stored = it })
        val option = WalletDemoKeySetupOption("create", WalletDemoKeyChoice("new", "No backup", ""),
            WalletDemoKeyChoice("native", "Native", ""), WalletDemoKeyChoice("approval", "Approval", ""))
        val base = FakeDemoWallet().apply { identitySetupValue = WalletDemoIdentitySetup.Choose(listOf(option)) }
        var tries = 0
        val wallet = object : DemoWallet by base {
            override suspend fun chooseIdentity(choiceId: String) {
                tries++
                if (tries == 1) throw WalletDemoKeyOperationException("User cancelled key creation")
                base.identitySetupValue = null
            }
        }
        val controller = WalletDemoController(wallet, InMemoryDemoPinStore(), walletProviderPreferences = preferences,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), initialForeground = false)
        controller.updatePin("1234")
        controller.updatePinConfirmation("1234")
        runCurrent()
        val original = WalletDemoProviderChoice.Preset(preset.id)
        controller.chooseIdentity("create", WalletDemoProviderDraft(original))
        runCurrent()
        assertIs<WalletSessionState.IdentitySetup>(controller.state.value.session)
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
        controller.chooseIdentity("create", WalletDemoProviderDraft(WalletDemoProviderChoice.None))
        runCurrent()
        assertIs<WalletSessionState.Ready>(controller.state.value.session)
        assertEquals(2, tries)
        assertEquals(WalletDemoProviderChoice.None, preferences.load())
    }

    @Test
    fun walletProviderChoiceSurvivesInterruptedSetupAndIsReadyForColdOffers() = runTest {
        val preset = WalletDemoProviderDescriptor("Demo Wallet Provider", "https://provider.example", "org.demo.wallet-provider")
        val pin = InMemoryDemoPinStore()
        var stored: String? = null
        var secure: String? = null
        fun storeFor(route: WalletDemoProviderDescriptor?) = WalletDemoProviderPreferences(
            route, { stored }, { stored = it }, { secure }, { secure = it },
        )
        val preferences = storeFor(preset)
        val option = WalletDemoKeySetupOption("restore", WalletDemoKeyChoice("backup", "Restore", ""),
            WalletDemoKeyChoice("native", "Native", ""), WalletDemoKeyChoice("approval", "Approval", ""), restoring = true)
        val base = FakeDemoWallet().apply { identitySetupValue = WalletDemoIdentitySetup.Choose(listOf(option)) }
        val chosen = WalletDemoProviderChoice.Preset(preset.id)
        val wallet = object : DemoWallet by base {
            override suspend fun chooseIdentity(choiceId: String) {
                assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
                assertEquals("restore", choiceId)
                base.identitySetupValue = WalletDemoIdentitySetup.Pending("identity", "Retry setup", true)
            }

            override suspend fun resumeSigningIdentity(identityId: String) {
                assertEquals("identity", identityId)
                base.identitySetupValue = null
            }
        }
        fun controller(store: WalletDemoProviderPreferences = preferences) = WalletDemoController(wallet, pin, walletProviderPreferences = store,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), initialForeground = false)
        val first = controller()
        first.updatePin("1234")
        first.updatePinConfirmation("1234")
        runCurrent()
        assertIs<WalletSessionState.IdentitySetup>(first.state.value.session)
        assertEquals(WalletDemoProviderRecord.Pending, preferences.load())
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
        assertTrue(first.editWalletProvider(chosen))
        first.handleApplicationBackgrounded()

        val resumed = controller()
        val offer = "openid-credential-offer://example"
        resumed.handleDeepLink(offer)
        resumed.updatePin("1234")
        runCurrent()
        assertIs<WalletSessionState.IdentitySetup>(resumed.state.value.session)
        resumed.prepareExternalFlow()
        runCurrent()
        assertEquals(0, base.startIssuanceCalls)
        assertEquals(chosen, resumed.state.value.walletProviderSetup?.draft)
        resumed.chooseIdentity("restore", WalletDemoProviderDraft(chosen, "test-session"))
        runCurrent()
        assertIs<WalletDemoIdentitySetup.Pending>(assertIs<WalletSessionState.IdentitySetup>(resumed.state.value.session).setup)
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
        resumed.handleApplicationBackgrounded()

        val pending = controller()
        pending.updatePin("1234")
        runCurrent()
        pending.resumeSigningIdentity("identity")
        runCurrent()
        assertIs<WalletSessionState.Ready>(pending.state.value.session)
        assertEquals("test-session", preferences.session(preset))
        pending.handleApplicationBackgrounded()

        val reopened = controller()
        reopened.handleDeepLink(offer)
        reopened.updatePin("1234")
        runCurrent()
        reopened.prepareExternalFlow()
        runCurrent()
        assertEquals(offer, base.resolvedOfferUrl)
        assertEquals(preset, reopened.state.value.walletProvider)
        assertNull(reopened.state.value.walletProviderSetup)
        reopened.handleApplicationBackgrounded()

        val missing = controller(storeFor(null))
        missing.updatePin("1234")
        runCurrent()
        assertIs<WalletSessionState.Ready>(missing.state.value.session)
        assertNotNull(missing.state.value.walletProviderSetup)
        assertTrue(missing.repairWalletProvider(WalletDemoProviderDraft()))
        assertNull(missing.state.value.walletProviderSetup)
        assertNull(secure)
        missing.handleApplicationBackgrounded()

        stored = null
        assertTrue(pin.hasPin())
        assertFailsWith<IllegalStateException> { preferences.providerForIssuance() }
        val absent = controller()
        absent.updatePin("1234")
        runCurrent()
        assertIs<WalletSessionState.Ready>(absent.state.value.session)
        assertNotNull(absent.state.value.walletProviderSetup)
        assertTrue(absent.repairWalletProvider(WalletDemoProviderDraft()))
        assertEquals(WalletDemoProviderChoice.None, preferences.load())
        absent.resetWallet()
        runCurrent()
        assertNull(stored)
    }

    @Test
    fun anInterruptedPauseIsRestoredBeforeAnyAutomaticRefresh() = runTest {
        val finishRecovery = CompletableDeferred<Unit>()
        val finishManual = CompletableDeferred<Unit>()
        val base = FakeDemoWallet(credentials = listOf(sampleCredential))
        val refreshes = mutableListOf<Boolean>()
        var recovering = false
        val wallet = object : DemoWallet by base {
            override suspend fun reconcileBackgroundStatus(automaticChecks: Boolean, resumePaused: Boolean): DemoBackgroundStatusEnrollment {
                if (resumePaused) return DemoBackgroundStatusEnrollment(DemoBackgroundStatusPreference.ENABLED, "new-grant")
                recovering = true
                finishRecovery.await()
                return DemoBackgroundStatusEnrollment(DemoBackgroundStatusPreference.PAUSED, null)
            }

            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                refreshes += force
                if (force) finishManual.await()
                return WalletDemoStatusRefreshSummary(1, 0, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this, reconcileBackgroundStatusSchedule = {})
        assertTrue(recovering)
        assertTrue(controller.state.value.credentialStatuses.available)
        val details = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(sampleCredential.id) }
        runCurrent()
        assertTrue(refreshes.isEmpty(), "A due check must wait for the saved pause")

        controller.checkCredentialStatuses()
        runCurrent()
        assertEquals(listOf(true), refreshes)
        finishRecovery.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.automaticCredentialStatusChecks)
        assertEquals(listOf(true), refreshes)
        finishManual.complete(Unit)
        runCurrent()
        assertEquals(1, controller.state.value.credentialStatusSummary?.completed)

        details.cancel()
        controller.setAutomaticCredentialStatusChecks(true)
        runCurrent()
        assertEquals(listOf(true, false), refreshes)
    }

    @Test
    fun onlyTheVisibleDetailsCredentialChecksAfterEnabledRecovery() = runTest {
        val recovery = CompletableDeferred<Unit>()
        val selected = sampleCredential.copy(id = "selected-credential")
        val base = FakeDemoWallet(credentials = listOf(sampleCredential, selected))
        val requests = mutableListOf<Set<String>?>()
        val wallet = object : DemoWallet by base {
            override suspend fun reconcileBackgroundStatus(automaticChecks: Boolean, resumePaused: Boolean): DemoBackgroundStatusEnrollment {
                recovery.await()
                return DemoBackgroundStatusEnrollment(DemoBackgroundStatusPreference.ENABLED, "new-grant")
            }

            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                assertFalse(force)
                requests += ids
                return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this, reconcileBackgroundStatusSchedule = {})
        val previous = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(sampleCredential.id) }
        runCurrent()
        previous.cancel()
        val details = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(selected.id) }
        runCurrent()
        assertTrue(requests.isEmpty())

        recovery.complete(Unit)
        runCurrent()
        assertEquals(listOf(setOf(selected.id)), requests.filterNotNull())
        details.cancel()
    }

    @Test
    fun aPresentationEntryDefersAutomaticChecksUntilWalletUseAndDetailsRespectTheSetting() = runTest {
        val calls = mutableListOf<Set<String>?>()
        val base = FakeDemoWallet(credentials = listOf(sampleCredential), presentationPreview = statusReviewPreview())
        val wallet = object : DemoWallet by base {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                assertFalse(force)
                calls += ids
                return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this, initialForeground = false)
        controller.handleDeepLink("openid4vp://example")
        controller.handleApplicationForegrounded()
        runCurrent()
        assertIs<WalletExternalFlow.Pending>(controller.state.value.externalFlow)
        controller.prepareExternalFlow()
        runCurrent()
        assertNotNull(controller.state.value.presentationReview)
        assertTrue(calls.isEmpty())

        assertTrue(controller.closeExternalFlow())
        runCurrent()
        assertEquals(listOf<Set<String>?>(null), calls)
        val details = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(sampleCredential.id) }
        runCurrent()
        assertEquals(listOf(null, setOf(sampleCredential.id)), calls)
        controller.setAutomaticCredentialStatusChecks(false)
        details.cancel()
        val disabledDetails = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(sampleCredential.id) }
        runCurrent()
        disabledDetails.cancel()
        assertEquals(2, calls.size)
    }

    @Test
    fun explicitReviewCheckWaitsForItsRenderedResultAndPreservesTheSelection() = runTest {
        val finish = CompletableDeferred<Unit>()
        var forcedChecks = 0
        val base = FakeDemoWallet(presentationPreview = statusReviewPreview())
        val wallet = object : DemoWallet by base {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                if (force) {
                    forcedChecks++
                    assertEquals(setOf("cred-1"), ids)
                    finish.await()
                }
                return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.setAutomaticCredentialStatusChecks(false)
        controller.updatePresentationRequestUrl("openid4vp://example"); controller.previewPresentation(); runCurrent()
        assertEquals(0, forcedChecks, "Opening the review does not force a check")
        val before = controller.state.value
        val submission = assertNotNull(before.presentationSubmission(mapOf("cred-1" to "no-reference")))
        controller.checkPresentationCredentialStatus("cred-1", presentationPreviewHandle, before.presentationNavigationResetKey)
        assertEquals(WalletDemoReviewStatusRefresh.Phase.Checking, controller.state.value.presentationStatusRefresh?.phase)
        controller.submitPresentation(submission); runCurrent()
        assertEquals(0, base.submitPresentationCalls)
        assertEquals(1, forcedChecks, "Manual checks remain available with automatic checks off")
        finish.complete(Unit); runCurrent()
        val completed = controller.state.value
        val refresh = assertNotNull(completed.presentationStatusRefresh)
        assertEquals(WalletDemoReviewStatusRefresh.Phase.AwaitingRender, refresh.phase)
        assertFalse(completed.checkingCredentialStatuses)
        assertEquals(before.selectedPresentationCredentialOptions, completed.selectedPresentationCredentialOptions)
        assertEquals(before.selectedPresentationDisclosureOptions, completed.selectedPresentationDisclosureOptions)
        controller.submitPresentation(submission); runCurrent()
        assertEquals(0, base.submitPresentationCalls, "Completion alone cannot bypass the display acknowledgement")
        controller.presentationStatusRefreshRendered(refresh.id - 1)
        assertNotNull(controller.state.value.presentationStatusRefresh)
        controller.presentationStatusRefreshRendered(refresh.id); runCurrent()
        assertNull(controller.state.value.presentationStatusRefresh)
        assertEquals(0, base.submitPresentationCalls, "Refresh never automatically submits")
        controller.submitPresentation(assertNotNull(controller.state.value.presentationSubmission(mapOf("cred-1" to "no-reference")))); runCurrent()
        assertEquals(1, base.submitPresentationCalls)
    }

    @Test
    fun anUnownedStatusCheckDoesNotBecomeANewSubmissionPrecondition() = runTest {
        val finish = CompletableDeferred<Unit>()
        val base = FakeDemoWallet(presentationPreview = statusReviewPreview())
        val wallet = object : DemoWallet by base {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                if (force) finish.await()
                return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.setAutomaticCredentialStatusChecks(false)
        controller.updatePresentationRequestUrl("openid4vp://example"); controller.previewPresentation(); runCurrent()
        controller.checkCredentialStatuses(setOf("cred-1")); runCurrent()
        assertTrue(controller.state.value.checkingCredentialStatuses)
        assertNull(controller.state.value.presentationStatusRefresh)
        controller.submitPresentation(assertNotNull(controller.state.value.presentationSubmission(mapOf("cred-1" to "no-reference")))); runCurrent()
        assertEquals(1, base.submitPresentationCalls, "Only the explicit check owned by this review suspends its submit action")
        finish.complete(Unit); runCurrent()
    }

    @Test
    fun aFailedReviewCheckRetainsEvidenceAndWaitsForTheErrorToRender() = runTest {
        val base = FakeDemoWallet(presentationPreview = statusReviewPreview())
        val wallet = object : DemoWallet by base {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                if (force) error("Unavailable transport")
                return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.setAutomaticCredentialStatusChecks(false)
        controller.updatePresentationRequestUrl("openid4vp://example"); controller.previewPresentation(); runCurrent()
        val before = controller.state.value
        controller.checkPresentationCredentialStatus("cred-1", presentationPreviewHandle, before.presentationNavigationResetKey); runCurrent()
        val failed = controller.state.value
        assertEquals(before.credentialStatuses.credentials, failed.credentialStatuses.credentials)
        assertNotNull(failed.credentialStatusError)
        assertNull(failed.credentialStatusBatchError)
        assertEquals(WalletDemoReviewStatusRefresh.Phase.AwaitingRender, failed.presentationStatusRefresh?.phase)
        controller.presentationStatusRefreshRendered(assertNotNull(failed.presentationStatusRefresh).id)
        assertNull(controller.state.value.presentationStatusRefresh)
    }

    @Test
    fun reviewDisposalReplacementAndLockReleaseOnlyTheirOwnWaitAndIgnoreLateCompletion() = runTest {
        for (exit in listOf("dispose", "replace", "background", "lock")) {
            val finish = CompletableDeferred<Unit>()
            var snapshotReads = 0
            val base = FakeDemoWallet(presentationPreview = statusReviewPreview())
            val wallet = object : DemoWallet by base {
                override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses {
                    snapshotReads++
                    return base.credentialStatusSnapshot()
                }
                override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                    if (force) withContext(NonCancellable) { finish.await() }
                    return WalletDemoStatusRefreshSummary(0, 1, 0, 0)
                }
            }
            val controller = unlockedControllerWith(wallet, this)
            controller.setAutomaticCredentialStatusChecks(false)
            controller.updatePresentationRequestUrl("openid4vp://example"); controller.previewPresentation(); runCurrent()
            val before = controller.state.value
            controller.checkPresentationCredentialStatus("cred-1", presentationPreviewHandle, before.presentationNavigationResetKey); runCurrent()
            controller.releasePresentationStatusRefresh(WalletDemoPresentationPreviewHandle("foreign"), before.presentationNavigationResetKey)
            assertNotNull(controller.state.value.presentationStatusRefresh, "Another owner cannot release this refresh")
            when (exit) {
                "dispose" -> controller.releasePresentationStatusRefresh(presentationPreviewHandle, before.presentationNavigationResetKey)
                "replace" -> controller.updatePresentationRequestUrl("openid4vp://replacement")
                "background" -> controller.handleApplicationBackgrounded()
                "lock" -> controller.lock()
            }
            runCurrent()
            assertNull(controller.state.value.presentationStatusRefresh, exit)
            assertFalse(controller.state.value.checkingCredentialStatuses, exit)
            val readsAtClose = snapshotReads
            finish.complete(Unit); runCurrent()
            assertEquals(readsAtClose, snapshotReads, "A late $exit completion must not fetch/install its result")
            assertNull(controller.state.value.presentationStatusRefresh)
            assertEquals(0, base.submitPresentationCalls)
            controller.handleApplicationBackgrounded(); runCurrent()
        }
    }

    private fun statusReviewPreview() = WalletDemoPresentationPreview(presentationPreviewHandle, verifierMetadata = null, clientId = null,
        responseEncryption = WalletDemoResponseEncryption.NotRequired, credentialOptions = listOf(
            WalletDemoPresentationCredentialOption("pid", "cred-1", label = "Licence", issuer = "Issuer", format = "dc+sd-jwt",
                credentialDataJson = "{}", disclosures = emptyList())))

    @Test
    fun pendingInitialLocalStatusReadStaysNeutralUntilItCompletesOrFails() = runTest {
        val complete = CompletableDeferred<Unit>()
        val wallet = object : DemoWallet by FakeDemoWallet(credentials = listOf(sampleCredential)) {
            override fun credentialStatusSnapshots() = flow<WalletDemoCredentialStatuses> {
                complete.await()
                error("Unreadable initial snapshot")
            }
        }
        val controller = controllerWith(wallet, this,
            sharingSettings = InMemoryDemoSharingSettingsStore().apply { setAutomaticCredentialStatusChecks(false) })
        controller.updatePin("1234"); controller.submitPin(); controller.updatePinConfirmation("1234")
        runCurrent()
        try {
            val pending = controller.state.value.credentialStatuses.displayStatus(sampleCredential.id)
            assertFalse(pending.hasIssue, "A pending local read must not invent a Home warning")
            assertFalse(pending.positive)
            assertTrue(pending.advisoryRevision.isBlank())
            complete.complete(Unit)
            runCurrent()
            val failed = controller.state.value.credentialStatuses.displayStatus(sampleCredential.id)
            assertTrue(failed.hasIssue, "A completed failed read must show unavailable feedback")
            assertFalse(failed.positive)
            assertTrue(failed.advisoryRevision.isBlank())
        } finally {
            controller.handleApplicationBackgrounded()
            runCurrent()
        }
    }

    @Test
    fun unreadableStatusAfterChangedReviewReturnsToReviewWithUnavailableFeedback() = runTest {
        val option = WalletDemoPresentationCredentialOption("pid", "cred-1", label = "Licence", issuer = "Issuer",
            format = "dc+sd-jwt", credentialDataJson = "{}", disclosures = emptyList())
        val preview = WalletDemoPresentationPreview(presentationPreviewHandle, verifierMetadata = null, clientId = null,
            responseEncryption = WalletDemoResponseEncryption.NotRequired, credentialOptions = listOf(option))
        val base = FakeDemoWallet(presentationPreview = preview)
        var unreadable = false
        val wallet = object : DemoWallet by base {
            override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses {
                check(!unreadable) { "Unreadable cached status" }
                return base.credentialStatusSnapshot()
            }
            override suspend fun submitStatusReviewedPresentation(
                previewHandle: WalletDemoPresentationPreviewHandle,
                selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
                selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
                reviewedStatus: Map<String, String>, did: String?, paymentConsentRevision: String?,
                statusReviewEpoch: Long?,
            ): WalletDemoOperationResult {
                unreadable = true
                throw WalletDemoStatusReviewChanged()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        val before = controller.state.value
        controller.submitPresentation(assertNotNull(before.presentationSubmission(mapOf("cred-1" to "no-reference"))))
        runCurrent()
        val after = controller.state.value
        assertEquals(WalletOperationState.Idle, after.operation)
        assertEquals(before.presentationPreview, after.presentationPreview)
        assertEquals(before.selectedPresentationCredentialOptions, after.selectedPresentationCredentialOptions)
        assertEquals(before.selectedPresentationDisclosureOptions, after.selectedPresentationDisclosureOptions)
        assertFalse(after.presentationCompleted)
        assertFalse(after.credentialStatuses.available)
        assertEquals("Status changed, but its latest details are unavailable. Try again.", after.credentialStatusError)
        assertEquals(0, base.submitPresentationCalls)
    }

    @Test
    fun renderedSubmissionCannotApproveChangedDisclosuresOrWalletContextOrStatusReview() = runTest {
        val option = WalletDemoPresentationCredentialOption("pid", "cred-1", label = "Licence", issuer = "Issuer",
            format = "dc+sd-jwt", credentialDataJson = "{}", disclosures = listOf(
                WalletDemoPresentationDisclosure("Given name", path = "given_name", valueJson = "\"Ada\"",
                    displayValue = "Ada", selectivelyDisclosable = true, required = false)))
        val preview = WalletDemoPresentationPreview(presentationPreviewHandle, verifierMetadata = null, clientId = null,
            responseEncryption = WalletDemoResponseEncryption.NotRequired, credentialOptions = listOf(option))
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)
        controller.updatePresentationRequestUrl("openid4vp://example"); controller.previewPresentation(); runCurrent()
        val rendered = assertNotNull(controller.state.value.presentationSubmission(mapOf("cred-1" to "no-reference")))
        controller.togglePresentationDisclosures(setOf(WalletDemoPresentationDisclosureSelection("pid", "cred-1", "given_name")))
        controller.submitPresentation(rendered); runCurrent()
        assertEquals(0, wallet.submitPresentationCalls)
        val current = assertNotNull(controller.state.value.presentationSubmission(mapOf("cred-1" to "no-reference")))
        controller.submitPresentation(current.copy(walletContext = current.walletContext + 1)); runCurrent()
        assertEquals(0, wallet.submitPresentationCalls)
        controller.submitPresentation(current.copy(statusReviewEpoch = current.statusReviewEpoch + 1)); runCurrent()
        assertEquals(0, wallet.submitPresentationCalls)
        controller.submitPresentation(current); runCurrent()
        assertEquals(1, wallet.submitPresentationCalls)
        assertEquals(listOf(WalletDemoPresentationDisclosureSelection("pid", "cred-1", "given_name")), wallet.submittedDisclosureOptions)
    }

    @Test
    fun settingsBatchReportSurvivesIndividualAndAutomaticWorkAndResetsOnNewBatch() = runTest {
        var result = WalletDemoStatusRefreshSummary(2, 1, 1, 1)
        var fail = false
        val wallet = object : DemoWallet by FakeDemoWallet(credentials = listOf(sampleCredential)) {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                if (fail) error("Unavailable transport")
                return result
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.setAutomaticCredentialStatusChecks(false)
        controller.checkCredentialStatuses()
        runCurrent()
        val report = result
        assertEquals(report, controller.state.value.credentialStatusSummary)
        result = WalletDemoStatusRefreshSummary(0, 1, 0, 0)
        controller.checkCredentialStatuses(setOf(sampleCredential.id))
        runCurrent()
        assertEquals(report, controller.state.value.credentialStatusSummary)
        controller.setAutomaticCredentialStatusChecks(true)
        runCurrent()
        assertEquals(report, controller.state.value.credentialStatusSummary)
        fail = true
        controller.checkCredentialStatuses()
        runCurrent()
        assertNull(controller.state.value.credentialStatusSummary)
        val error = assertNotNull(controller.state.value.credentialStatusBatchError)
        fail = false
        controller.checkCredentialStatuses(setOf(sampleCredential.id))
        runCurrent()
        assertEquals(error, controller.state.value.credentialStatusBatchError)
        controller.checkCredentialStatuses()
        runCurrent()
        assertEquals(result, controller.state.value.credentialStatusSummary)
        assertNull(controller.state.value.credentialStatusBatchError)
        controller.resetWallet()
        runCurrent()
        assertNull(controller.state.value.credentialStatusSummary)
    }

    @Test
    fun observerFailureRetainsEvidenceSuppressesClearAndReattachesWithoutIssuerRefresh() = runTest {
        val fail = CompletableDeferred<Unit>()
        var subscriptions = 0
        var refreshes = 0
        val clear = WalletDemoCredentialStatus("NOT_REVOKED", "NONE", "FRESH", "CHECK", "clear", "COMPLETE", storeIndex = 0)
        val adverse = clear.copy(kind = "REVOKED", issue = "REVOKED", advisoryRevision = "revoked")
        val snapshot = WalletDemoCredentialStatuses(mapOf("clear" to clear, "revoked" to adverse))
        val wallet = object : DemoWallet by FakeDemoWallet() {
            override fun credentialStatusSnapshots() = flow {
                emit(snapshot)
                if (++subscriptions == 1) { fail.await(); error("Unreadable snapshot") }
                awaitCancellation()
            }
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                refreshes++
                return WalletDemoStatusRefreshSummary(0, 0, 0, 0)
            }
        }
        val controller = controllerWith(wallet, this,
            sharingSettings = InMemoryDemoSharingSettingsStore().apply { setAutomaticCredentialStatusChecks(false) })
        controller.updatePin("1234"); controller.submitPin(); controller.updatePinConfirmation("1234")
        runCurrent()
        assertTrue(controller.state.value.credentialStatuses.displayStatus("clear").positive)
        fail.complete(Unit)
        runCurrent()
        val unavailable = controller.state.value.credentialStatuses
        assertFalse(unavailable.available)
        assertFalse(unavailable.displayStatus("clear").positive)
        assertTrue(unavailable.displayStatus("revoked").lastKnown)
        assertEquals(snapshot.credentials, unavailable.credentials)
        advanceTimeBy(5_001); runCurrent()
        assertTrue(controller.state.value.credentialStatuses.available)
        assertEquals(2, subscriptions)
        assertEquals(0, refreshes)
        controller.handleApplicationBackgrounded(); runCurrent()
    }

    @Test
    fun localCardsAreReadyWhileRegistrationWaitsAndForegroundRefreshesCoalesce() = runTest {
        var calls = 0
        var completed = false
        val wallet = object : DemoWallet by FakeDemoWallet(credentials = listOf(sampleCredential)) {
            override suspend fun refreshDigitalCredentialRegistration() {
                calls++
                kotlinx.coroutines.delay(10_000)
                completed = true
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertEquals(listOf(sampleCredential), assertIs<WalletSessionState.Ready>(controller.state.value.session).credentials)
        assertFalse(completed)
        repeat(3) { controller.handleApplicationForegrounded() }
        runCurrent()
        assertEquals(1, calls)
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(completed)
    }

    @Test
    fun registrationFailureKeepsLocalCardsAndRetriesOnWarmUnlock() = runTest {
        var calls = 0
        val delegate = FakeDemoWallet(credentials = listOf(sampleCredential))
        val wallet = object : DemoWallet by delegate {
            override suspend fun refreshDigitalCredentialRegistration() {
                calls++
                if (calls == 1) error("Platform unavailable")
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertEquals(listOf(sampleCredential), assertIs<WalletSessionState.Ready>(controller.state.value.session).credentials)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        controller.lock()
        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()
        assertEquals(2, calls)
        assertEquals(1, delegate.bootstrapCalls)
    }

    @Test
    fun lockingCancelsRegistrationAndResetWaitsForItsCleanupBeforeDeletion() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        var started = false
        var stopped = false
        var deleted = false
        var calls = 0
        val wallet = object : DemoWallet by FakeDemoWallet(credentials = listOf(sampleCredential)) {
            override suspend fun refreshDigitalCredentialRegistration() {
                calls++
                started = true
                try { awaitCancellation() }
                finally {
                    withContext(NonCancellable) { cleanup.await() }
                    stopped = true
                }
            }
            override suspend fun deleteWallet() {
                assertTrue(stopped)
                deleted = true
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertTrue(started)
        controller.lock()
        controller.resetWallet()
        runCurrent()
        assertFalse(deleted)
        // A foreground/unlock while reset drains the old work must not start another refresh.
        controller.updatePin("1234")
        controller.submitPin()
        controller.handleApplicationForegrounded()
        runCurrent()
        assertEquals(1, calls)
        cleanup.complete(Unit)
        runCurrent()
        assertTrue(deleted)
        assertIs<WalletAuthState.Setup>(controller.state.value.auth)
        assertIs<WalletSessionState.NotBootstrapped>(controller.state.value.session)
    }

    @Test
    fun resetWaitsForCancelledStatusRefreshBeforeDeletingWallet() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        var started = false
        var stopped = false
        var deleted = false
        val wallet = object : DemoWallet by FakeDemoWallet(credentials = listOf(sampleCredential)) {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                started = true
                try { awaitCancellation() }
                finally {
                    withContext(NonCancellable) { cleanup.await() }
                    stopped = true
                }
            }
            override suspend fun deleteWallet() {
                check(stopped) { "Cannot delete the mobile wallet while an operation is in progress" }
                deleted = true
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertTrue(started)
        controller.resetWallet()
        runCurrent()
        assertFalse(deleted)
        cleanup.complete(Unit)
        runCurrent()
        assertTrue(deleted)
        assertIs<WalletAuthState.Setup>(controller.state.value.auth)
        assertIs<WalletSessionState.NotBootstrapped>(controller.state.value.session)
    }

    @Test
    fun lockingDuringBootstrapDiscardsLateCardsAndUnlockStartsFresh() = runTest {
        val gate = CompletableDeferred<Unit>()
        val delegate = FakeDemoWallet(credentials = listOf(sampleCredential))
        var reads = 0
        val wallet = object : DemoWallet by delegate {
            override suspend fun listCredentialSummaries(): List<WalletDemoCredential> {
                reads++
                if (reads == 1) withContext(NonCancellable) { gate.await() }
                return delegate.listCredentialSummaries()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertIs<WalletSessionState.Bootstrapping>(controller.state.value.session)
        controller.lock()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertIs<WalletAuthState.Login>(controller.state.value.auth)
        assertIs<WalletSessionState.NotBootstrapped>(controller.state.value.session)
        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()
        assertEquals(2, delegate.bootstrapCalls)
        assertEquals(listOf(sampleCredential), assertIs<WalletSessionState.Ready>(controller.state.value.session).credentials)
    }

    @Test
    fun hostScopeCancellationStopsRegistration() = runTest {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var cancelled = false
        val wallet = object : DemoWallet by FakeDemoWallet() {
            override suspend fun refreshDigitalCredentialRegistration() {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        val controller = WalletDemoController(wallet, InMemoryDemoPinStore(), skipPin = true,
            scope = owner, dispatcher = StandardTestDispatcher(testScheduler))
        runCurrent()
        assertIs<WalletSessionState.Ready>(controller.state.value.session)
        owner.cancel()
        runCurrent()
        assertTrue(cancelled)
    }

    @Test
    fun failedWalletOpeningCanBeRetriedOnceWithoutDuplicateBootstrap() = runTest {
        var unavailable = true
        val delegate = FakeDemoWallet()
        val wallet = object : DemoWallet by delegate {
            override suspend fun listCredentialSummaries(): List<WalletDemoCredential> {
                check(!unavailable) { "Credential storage unavailable" }
                return emptyList()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        assertIs<WalletSessionState.Failed>(controller.state.value.session)
        assertEquals(1, delegate.bootstrapCalls)
        unavailable = false
        controller.retryOpeningWallet()
        controller.retryOpeningWallet()
        assertIs<WalletSessionState.Bootstrapping>(controller.state.value.session)
        runCurrent()
        assertIs<WalletSessionState.Ready>(controller.state.value.session)
        assertEquals(2, delegate.bootstrapCalls)
        controller.retryOpeningWallet()
        runCurrent()
        assertEquals(2, delegate.bootstrapCalls)
    }

    @Test
    fun cancelledKeyApprovalRetainsSetupAndReleasesBusyStateForRetry() = runTest {
        val option = WalletDemoKeySetupOption("create", WalletDemoKeyChoice("new", "No backup", ""),
            WalletDemoKeyChoice("native", "Native", ""), WalletDemoKeyChoice("approval", "Approval", ""))
        val setup = WalletDemoIdentitySetup.Choose(listOf(option))
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val wallet = object : DemoWallet by FakeDemoWallet() {
            override suspend fun identitySetup() = setup
            override suspend fun chooseIdentity(choiceId: String) {
                calls++
                gate.await()
                throw WalletDemoKeyOperationException("Signing approval was not completed. Try again.")
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.chooseIdentity("create")
        controller.chooseIdentity("create")
        runCurrent()
        assertEquals(1, calls)
        assertEquals("Creating key…", controller.state.value.identityProgress)
        assertEquals(setup, (controller.state.value.session as WalletSessionState.IdentitySetup).setup)
        gate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.identityBusy)
        assertEquals(setup, (controller.state.value.session as WalletSessionState.IdentitySetup).setup)
        assertEquals("Signing approval was not completed. Try again.", controller.state.value.warning)
        controller.chooseIdentity("create")
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun signingDetailsFailureStaysDistinctFromUnsupportedAndCanBeRetried() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)
        val details = WalletDemoIdentityDetails("Hardware", "Generated", "None", "No backup", emptyList())
        wallet.identityDetailsGate = CompletableDeferred()
        wallet.identityDetailsValue = details
        controller.refreshIdentityDetails()
        controller.refreshIdentityDetails()
        runCurrent()
        assertEquals(WalletDemoIdentityDetailsState.Loading, controller.state.value.identityDetails)
        assertTrue(controller.state.value.identityBusy)
        assertEquals(1, wallet.identityDetailsCalls)

        wallet.identityDetailsGate!!.complete(Unit)
        runCurrent()
        assertEquals(WalletDemoIdentityDetailsState.Available(details), controller.state.value.identityDetails)
        assertFalse(controller.state.value.identityBusy)

        wallet.identityDetailsError = IllegalStateException("Provider offline")
        controller.refreshIdentityDetails()
        runCurrent()
        assertTrue(controller.state.value.identityDetails is WalletDemoIdentityDetailsState.Failed)
        assertFalse(controller.state.value.identityBusy)

        wallet.identityDetailsError = null
        controller.refreshIdentityDetails()
        runCurrent()
        assertEquals(WalletDemoIdentityDetailsState.Available(details), controller.state.value.identityDetails)

        wallet.identityDetailsValue = null
        controller.refreshIdentityDetails()
        runCurrent()
        assertEquals(WalletDemoIdentityDetailsState.Unsupported, controller.state.value.identityDetails)
    }

    @Test
    fun sharingPreferenceFailureKeepsTheCommittedValueAndAllowsRetry() = runTest {
        val saved = InMemoryDemoSharingSettingsStore()
        var fail = true
        val store = object : DemoSharingSettingsStore by saved {
            override fun setProximityApprovalMode(mode: WalletDemoProximityApprovalMode) {
                check(!fail) { "Disk unavailable" }
                saved.setProximityApprovalMode(mode)
            }
        }
        val controller = WalletDemoController(FakeDemoWallet(), InMemoryDemoPinStore(), sharingSettings = store)
        controller.setProximityApprovalMode(WalletDemoProximityApprovalMode.PrepareSharing)
        assertEquals(WalletDemoProximityApprovalMode.AskEachTime, controller.state.value.proximityApprovalMode)
        assertEquals(WalletDemoProximityApprovalMode.AskEachTime, saved.proximityApprovalMode())
        assertEquals("Could not save sharing approval. Try again.", controller.state.value.sharingSettingsError)
        fail = false
        controller.setProximityApprovalMode(WalletDemoProximityApprovalMode.PrepareSharing)
        assertEquals(WalletDemoProximityApprovalMode.PrepareSharing, controller.state.value.proximityApprovalMode)
        assertEquals(WalletDemoProximityApprovalMode.PrepareSharing, saved.proximityApprovalMode())
        assertNull(controller.state.value.sharingSettingsError)
    }

    @Test
    fun backupFailureIsScopedToSigningKeyAndRetryClearsIt() = runTest {
        val delegate = FakeDemoWallet()
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        val details = WalletDemoIdentityDetails("Native", "Generated", "None", "No backup",
            listOf(WalletDemoIdentityChoice("backup", "Back up signing key", "Provider", true)))
        val wallet = object : DemoWallet by delegate {
            override suspend fun identityDetails() = details
            override suspend fun chooseIdentity(choiceId: String) {
                attempts++
                if (attempts == 1) throw WalletDemoKeyOperationException("The backup provider is unavailable. Try again later.")
                gate.await()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.refreshIdentityDetails()
        runCurrent()
        val warning = controller.state.value.warning
        controller.performIdentityAction("backup")
        runCurrent()
        assertEquals("The backup provider is unavailable. Try again later.", controller.state.value.identityError)
        assertEquals(warning, controller.state.value.warning)
        assertFalse(controller.state.value.identityBusy)
        controller.performIdentityAction("backup")
        runCurrent()
        assertNull(controller.state.value.identityError)
        assertTrue(controller.state.value.identityBusy)
        controller.performIdentityAction("backup")
        assertEquals(2, attempts)
        gate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.identityBusy)
        assertEquals(WalletDemoIdentityDetailsState.Available(details), controller.state.value.identityDetails)
    }

    @Test
    fun foregroundRefreshKeepsSetupVisibleAndDoesNotBootstrapOrDuplicateRequests() = runTest {
        val original = WalletDemoIdentitySetup.Choose(emptyList())
        val wallet = FakeDemoWallet().apply { identitySetupValue = original }
        val controller = unlockedControllerWith(wallet, this)
        val calls = wallet.identitySetupCalls
        wallet.identitySetupGate = CompletableDeferred()
        val refreshed = WalletDemoIdentitySetup.Choose(emptyList(), message = "Provider now available")
        wallet.identitySetupValue = refreshed

        controller.handleApplicationForegrounded()
        controller.handleApplicationForegrounded()
        runCurrent()
        assertEquals(original, (controller.state.value.session as WalletSessionState.IdentitySetup).setup)
        assertTrue(controller.state.value.identityBusy)
        assertEquals(calls + 1, wallet.identitySetupCalls)
        assertEquals(0, wallet.bootstrapCalls)

        wallet.identitySetupGate!!.complete(Unit)
        runCurrent()
        assertEquals(refreshed, (controller.state.value.session as WalletSessionState.IdentitySetup).setup)
        assertFalse(controller.state.value.identityBusy)
    }

    @Test
    fun failedOptionsRefreshRetainsSetupAndCanBeRetried() = runTest {
        val original = WalletDemoIdentitySetup.Choose(emptyList())
        val wallet = FakeDemoWallet().apply { identitySetupValue = original }
        val controller = unlockedControllerWith(wallet, this)
        wallet.identitySetupError = IllegalStateException("Provider offline")
        controller.refreshIdentityChoices()
        runCurrent()
        assertEquals(original, (controller.state.value.session as WalletSessionState.IdentitySetup).setup)
        assertEquals("Signing key options could not be loaded. Try again.", controller.state.value.warning)
        assertFalse(controller.state.value.identityBusy)

        wallet.identitySetupError = null
        controller.refreshIdentityChoices()
        runCurrent()
        assertNull(controller.state.value.warning)
        assertEquals(0, wallet.bootstrapCalls)
    }

    @Test
    fun pinStorageReadFailureStaysLockedUntilRetrySucceeds() = runTest {
        val pinStore = RecoverableDemoPinStore()
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this, pinStore)

        assertTrue(controller.state.value.auth is WalletAuthState.StorageUnavailable)

        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.StorageUnavailable)
        assertEquals(0, pinStore.setPinCalls)
        assertEquals(0, wallet.bootstrapCalls)

        pinStore.isAvailable = true
        controller.retryPinStorage()

        assertTrue(controller.state.value.auth is WalletAuthState.Login)
    }

    @Test
    fun invalidPresentationPreviewCanBeDismissedOrReturnedToVerifier() = runTest {
        val error = WalletDemoPresentationError(
            previewHandle = presentationPreviewHandle,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            errorCode = "invalid_transaction_data",
            message = "Unsupported transaction_data type",
        )
        val wallet = FakeDemoWallet(presentationError = error)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://invalid")
        controller.previewPresentation()
        runCurrent()

        assertEquals(error, controller.state.value.presentationError)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(WalletDisplayText.ReviewPresentationError, controller.state.value.statusText)
        assertFalse(controller.state.value.presentationUrlEntryEnabled)
        assertTrue(controller.state.value.presentationReviewEnabled)

        controller.rejectPresentation()
        runCurrent()

        assertEquals(listOf(presentationPreviewHandle), wallet.rejectedPresentationPreviewHandles)
        assertEquals(null, controller.state.value.presentationError)
        assertEquals(WalletDisplayText.VerifierNotified, controller.state.value.statusText)

        controller.updatePresentationRequestUrl("openid4vp://invalid-again")
        controller.previewPresentation()
        runCurrent()
        controller.startNewPresentationFlow()
        runCurrent()

        assertEquals(null, controller.state.value.presentationError)
        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertEquals(listOf(presentationPreviewHandle), wallet.discardedPresentationPreviewHandles)
    }

    @Test
    fun setupPinRejectsInvalidLengthAndNonDigits() = runTest {
        for (pin in listOf("123", "12345", "123456", "12a4", "１２３４", "1️⃣2️⃣3️⃣4️⃣", "1234\n")) {
            val store = InMemoryDemoPinStore()
            val biometrics = FakeDemoBiometricAuthenticator()
            val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
            controller.updatePin(pin)
            controller.submitPin()
            val auth = controller.state.value.auth as WalletAuthState.Setup
            assertEquals(PinSetupStep.Choose, auth.step)
            assertEquals("PIN must contain four digits", auth.error)
            assertFalse(store.hasPin())
            assertEquals(0, biometrics.authenticateCalls)
        }
    }

    @Test
    fun chooseThenConfirmKeepsPinUncommittedUntilThePinsMatch() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val store = InMemoryDemoPinStore()
        val controller = controllerWith(wallet, this, store)
        controller.updatePin("1234")
        assertEquals(PinSetupStep.Confirm, (controller.state.value.auth as WalletAuthState.Setup).step)
        assertFalse(store.hasPin())
        assertEquals(0, wallet.bootstrapCalls)
        controller.updatePinConfirmation("4321")
        val mismatch = controller.state.value.auth as WalletAuthState.Setup
        assertEquals("PIN confirmation does not match", mismatch.error)
        assertEquals("", mismatch.confirmation)
        assertFalse(store.hasPin())
        controller.updatePinConfirmation("1234") // A complete match submits without another button.
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertEquals(listOf(sampleCredential), (controller.state.value.session as WalletSessionState.Ready).credentials)
        assertEquals(1, wallet.bootstrapCalls)
        assertTrue(store.verifyPin("1234"))
        assertFalse(store.isBiometricUnlockEnabled())
    }

    @Test
    fun editingChosenPinInvalidatesThePreviousConfirmation() = runTest {
        val controller = controllerWith(FakeDemoWallet(), this)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("123")
        controller.editSetupPin()
        assertEquals(PinSetupStep.Choose, (controller.state.value.auth as WalletAuthState.Setup).step)
        assertEquals("", (controller.state.value.auth as WalletAuthState.Setup).pin)
        assertEquals("", (controller.state.value.auth as WalletAuthState.Setup).confirmation)
        controller.updatePin("4321")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        assertEquals("PIN confirmation does not match", (controller.state.value.auth as WalletAuthState.Setup).error)
        assertFalse(controller.state.value.isAuthenticating)
    }

    @Test
    fun matchingConfirmationPromptsOnceAndOnlyOsSuccessEnablesBiometrics() = runTest {
        for (result in DemoBiometricResult.entries) {
            val store = InMemoryDemoPinStore()
            val gate = CompletableDeferred<DemoBiometricResult>()
            var calls = 0
            val biometrics = object : DemoBiometricAuthenticator {
                override fun availability() = DemoBiometricAvailability.Available
                override suspend fun authenticate(reason: String): DemoBiometricResult {
                    assertTrue(store.hasPin())
                    assertFalse(store.isBiometricUnlockEnabled())
                    calls++
                    return gate.await()
                }
            }
            val wallet = FakeDemoWallet()
            val controller = controllerWith(wallet, this, store, biometrics)
            controller.updatePin("1234")
            controller.submitPin()
            assertEquals(0, calls)
            controller.updatePinConfirmation("1234")
            repeat(2) { controller.submitPin() }
            runCurrent()
            assertEquals(1, calls)
            assertTrue(controller.state.value.isAuthenticating)
            assertEquals(0, wallet.bootstrapCalls)
            controller.updatePin("999999")
            controller.editSetupPin()
            assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth)
            gate.complete(result)
            runCurrent()
            if (result != DemoBiometricResult.Succeeded) {
                assertEquals(result, assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth).outcome)
                assertTrue(store.isBiometricSetupPending())
                assertEquals(0, wallet.bootstrapCalls)
                controller.continueWithoutBiometrics()
                runCurrent()
            }
            assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
            assertFalse(controller.state.value.isAuthenticating)
            assertEquals(result == DemoBiometricResult.Succeeded, store.isBiometricUnlockEnabled())
            assertEquals(1, wallet.bootstrapCalls)
        }
    }

    @Test
    fun promptFailureRequiresAnExplicitChoiceButUnavailableDevicesDoNotPrompt() = runTest {
        for (available in listOf(false, true)) {
            val store = InMemoryDemoPinStore()
            var calls = 0
            val biometrics = object : DemoBiometricAuthenticator {
                override fun availability() = if (available) DemoBiometricAvailability.Available else DemoBiometricAvailability.Unavailable
                override suspend fun authenticate(reason: String): DemoBiometricResult {
                    calls++
                    throw IllegalStateException("OS prompt unavailable")
                }
            }
            val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
            controller.updatePin("1234")
            controller.submitPin()
            controller.updatePinConfirmation("1234")
            runCurrent()
            if (available) {
                assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth)
                controller.continueWithoutBiometrics()
                runCurrent()
            }
            assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
            assertFalse(store.isBiometricUnlockEnabled())
            assertFalse(store.isBiometricSetupPending())
            assertEquals(if (available) 1 else 0, calls)
        }
    }

    @Test
    fun permissionRecoveryKeepsUnlockOptOutAndSigningPreferenceSeparate() = runTest {
        val store = InMemoryDemoPinStore()
        val biometrics = FakeDemoBiometricAuthenticator(result = DemoBiometricResult.Unavailable)
        val wallet = FakeDemoWallet()
        val signing = InMemoryWalletDemoSigningProtectionStore()
        val controller = controllerWith(wallet, this, store, biometrics, signingProtectionStore = signing)
        controller.updatePin("1234")
        controller.updatePinConfirmation("1234")
        runCurrent()
        assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth)
        biometrics.available = false
        controller.refreshBiometricUnlockAvailability()
        assertEquals(DemoBiometricAvailability.Unavailable, controller.state.value.access.biometricAvailability)
        controller.continueWithoutBiometrics()
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertFalse(store.isBiometricUnlockEnabled())
        assertEquals(WalletDemoSigningProtection.Biometric, signing.load())
        assertEquals(listOf(WalletDemoSigningProtection.Biometric), wallet.bootstrappedSigningProtections)
        biometrics.available = true
        controller.handleApplicationForegrounded()
        runCurrent()
        assertTrue(controller.state.value.access.biometricAvailable)
        assertFalse(controller.state.value.access.biometricEnabled)
        assertEquals(1, biometrics.authenticateCalls)
        assertEquals(WalletDemoSigningProtection.Biometric, controller.state.value.selectedSigningProtection)
    }

    @Test
    fun refreshedKeySetupUsesThePersistedApprovalInsteadOfThePlatformDefault() = runTest {
        val store = InMemoryDemoPinStore()
        store.setPin("1234")
        val wallet = FakeDemoWallet().apply {
            identitySetupValue = WalletDemoIdentitySetup.Choose(emptyList(),
                preferredApproval = WalletDemoSigningProtection.Biometric.approvalChoice())
        }
        val controller = controllerWith(wallet, this, store,
            signingProtectionStore = InMemoryWalletDemoSigningProtectionStore(WalletDemoSigningProtection.None))
        controller.updatePin("1234")
        runCurrent()
        fun preferred() = ((controller.state.value.session as WalletSessionState.IdentitySetup).setup as WalletDemoIdentitySetup.Choose).preferredApproval
        assertEquals(WalletDemoSigningProtection.None.approvalChoice(), preferred())
        controller.refreshIdentityChoices()
        runCurrent()
        assertEquals(WalletDemoSigningProtection.None.approvalChoice(), preferred())
        assertEquals(0, wallet.bootstrapCalls)
    }

    @Test
    fun biometricRetrySavesPinOnceAndSuppressesRepeatedActions() = runTest {
        val memory = InMemoryDemoPinStore()
        var saves = 0
        val store = object : DemoPinStore by memory {
            override suspend fun setPin(pin: String) { saves++; memory.setPin(pin) }
        }
        val biometrics = FakeDemoBiometricAuthenticator(result = DemoBiometricResult.Cancelled)
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this, store, biometrics)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        assertEquals(DemoBiometricResult.Cancelled, assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth).outcome)
        assertEquals(0, wallet.bootstrapCalls)
        biometrics.result = DemoBiometricResult.Succeeded
        controller.retryBiometricSetup()
        controller.retryBiometricSetup()
        controller.continueWithoutBiometrics()
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertEquals(1, saves)
        assertEquals(2, biometrics.authenticateCalls)
        assertTrue(store.isBiometricUnlockEnabled())
        assertFalse(store.isBiometricSetupPending())
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun interruptedBiometricChoiceResumesAfterPinWithoutAutomaticPrompt() = runTest {
        val store = InMemoryDemoPinStore()
        store.setPin("1234")
        store.setBiometricSetupPending(true)
        store.setBiometricUnlockEnabled(true) // Interrupted between saving the choice and clearing pending.
        val biometrics = FakeDemoBiometricAuthenticator()
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this, store, biometrics)
        controller.handleApplicationForegrounded()
        runCurrent()
        assertIs<WalletAuthState.Login>(controller.state.value.auth)
        assertEquals(0, biometrics.authenticateCalls)
        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()
        assertIs<WalletAuthState.BiometricSetup>(controller.state.value.auth)
        assertEquals(0, wallet.bootstrapCalls)
        controller.continueWithoutBiometrics()
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertFalse(store.isBiometricUnlockEnabled())
        assertFalse(store.isBiometricSetupPending())
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun failedPinPersistenceDoesNotPromptAndCanBeRetried() = runTest {
        val stored = InMemoryDemoPinStore()
        var fail = true
        val store = object : DemoPinStore by stored {
            override suspend fun setPin(pin: String) {
                check(!fail) { "Disk unavailable" }
                stored.setPin(pin)
            }
        }
        val biometrics = FakeDemoBiometricAuthenticator()
        val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        assertEquals(WalletAccessOperation.RetryPin("PIN could not be saved. Try again."), controller.state.value.access.operation)
        assertFalse(controller.state.value.isAuthenticating)
        assertEquals(0, biometrics.authenticateCalls)
        fail = false
        controller.submitPin()
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertEquals(1, biometrics.authenticateCalls)
    }

    @Test
    fun resetDuringBiometricOptInIgnoresLateOsSuccess() = runTest {
        val gate = CompletableDeferred<DemoBiometricResult>()
        val store = InMemoryDemoPinStore()
        val biometrics = object : DemoBiometricAuthenticator {
            override fun availability() = DemoBiometricAvailability.Available
            override suspend fun authenticate(reason: String) = withContext(NonCancellable) { gate.await() }
        }
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this, store, biometrics)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        controller.resetWallet()
        runCurrent()
        gate.complete(DemoBiometricResult.Succeeded)
        runCurrent()
        assertIs<WalletAuthState.Setup>(controller.state.value.auth)
        assertFalse(store.hasPin())
        assertFalse(store.isBiometricUnlockEnabled())
        assertFalse(controller.state.value.isAuthenticating)
        assertEquals(0, wallet.bootstrapCalls)
    }

    @Test
    fun biometricUnlockOpensWalletWithoutPin() = runTest {
        val pinStore = InMemoryDemoPinStore()
        pinStore.setPin("1234")
        pinStore.setBiometricUnlockEnabled(true)
        val wallet = FakeDemoWallet()
        val biometrics = FakeDemoBiometricAuthenticator()
        val controller = controllerWith(wallet, this, pinStore, biometrics)

        assertTrue(controller.state.value.auth is WalletAuthState.Login)
        controller.unlockWithBiometrics()
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertEquals(1, biometrics.authenticateCalls)
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun cancelledBiometricsLeavesPinFallback() = runTest {
        val pinStore = InMemoryDemoPinStore()
        pinStore.setPin("1234")
        pinStore.setBiometricUnlockEnabled(true)
        val wallet = FakeDemoWallet()
        val biometrics = FakeDemoBiometricAuthenticator(result = DemoBiometricResult.Failed)
        val controller = controllerWith(wallet, this, pinStore, biometrics)

        controller.unlockWithBiometrics()
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.Login)
        assertEquals(0, wallet.bootstrapCalls)
        controller.handleApplicationForegrounded()
        controller.unlockWithBiometrics()
        runCurrent()
        assertEquals(1, biometrics.authenticateCalls)
        assertTrue((controller.state.value.auth as WalletAuthState.Login).biometricPromptConsumed)

        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun newUnlockAttemptPromptsBiometricsOnceAfterLock() = runTest {
        val pinStore = InMemoryDemoPinStore()
        pinStore.setPin("1234")
        pinStore.setBiometricUnlockEnabled(true)
        val wallet = FakeDemoWallet()
        val biometrics = FakeDemoBiometricAuthenticator()
        val controller = controllerWith(wallet, this, pinStore, biometrics)

        controller.unlockWithBiometrics()
        runCurrent()
        assertEquals(1, biometrics.authenticateCalls)
        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)

        controller.lock()
        val login = controller.state.value.auth as WalletAuthState.Login
        assertFalse(login.biometricPromptConsumed)

        controller.unlockWithBiometrics()
        // Disposal of the outgoing access settings must not cancel this new prompt.
        controller.cancelPinChange()
        controller.handleApplicationForegrounded()
        runCurrent()
        assertEquals(2, biometrics.authenticateCalls)
        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun refreshBiometricUnlockAvailabilityPicksUpEnrollmentChange() = runTest {
        val biometrics = FakeDemoBiometricAuthenticator(available = false)
        val controller = controllerWith(FakeDemoWallet(), this, biometricAuthenticator = biometrics)

        assertFalse(controller.state.value.biometricUnlockAvailable)
        assertFalse(controller.isBiometricUnlockAvailable())

        biometrics.available = true
        controller.refreshBiometricUnlockAvailability()

        assertTrue(controller.state.value.biometricUnlockAvailable)
        assertTrue(controller.isBiometricUnlockAvailable())
    }

    @Test
    fun optionalSetupPersistsAndAppliesTheSelectedSigningProtection() = runTest {
        val wallet = FakeDemoWallet()
        val store = InMemoryWalletDemoSigningProtectionStore()
        val controller = controllerWith(wallet, this, signingProtectionStore = store)

        controller.selectSigningProtection(WalletDemoSigningProtection.None)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()

        assertEquals(WalletDemoSigningProtection.None, store.load())
        assertEquals(listOf(WalletDemoSigningProtection.None), wallet.bootstrappedSigningProtections)
        val ready = controller.state.value.session as WalletSessionState.Ready
        assertEquals(WalletDemoSigningProtection.None, ready.signingProtection)
    }

    @Test
    fun pinSetupDoesNotDependOnSigningBiometricEnrollment() = runTest {
        val wallet = FakeDemoWallet().apply {
            signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
        }
        val pinStore = InMemoryDemoPinStore()
        val controller = controllerWith(
            wallet,
            this,
            pinStore,
            signingProtectionMode = WalletDemoSigningProtectionMode.Required,
        )

        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()

        assertEquals(WalletAuthState.Unlocked, controller.state.value.auth)
        assertTrue(pinStore.hasPin())
        assertEquals(0, wallet.deleteWalletCalls)
    }

    @Test
    fun unavailableBiometricSigningCannotBeSelectedButNoneRemainsSelectable() = runTest {
        val wallet = FakeDemoWallet().apply {
            signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
        }
        val controller = controllerWith(wallet, this)
        controller.handleApplicationForegrounded()
        runCurrent()

        assertEquals(
            WalletDemoSigningProtectionAvailability.BiometricNotEnrolled,
            controller.state.value.biometricSigningAvailability,
        )
        controller.selectSigningProtection(WalletDemoSigningProtection.None)
        controller.selectSigningProtection(WalletDemoSigningProtection.Biometric)

        assertEquals(
            WalletDemoSigningProtection.None,
            controller.state.value.selectedSigningProtection,
        )
    }

    @Test
    fun cancelledBiometricSigningRefreshDoesNotPublishUnsupportedAvailability() = runTest {
        val wallet = FakeDemoWallet().apply {
            signingProtectionAvailabilityError = CancellationException("foreground refresh superseded")
        }
        val controller = controllerWith(wallet, this)

        controller.handleApplicationForegrounded()
        runCurrent()

        assertNull(controller.state.value.biometricSigningAvailability)
    }

    @Test
    fun cancelledBiometricSigningRefreshDoesNotPublishALateResult() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val wallet = object : DemoWallet by FakeDemoWallet() {
            override suspend fun signingProtectionAvailability(
                signingProtection: WalletDemoSigningProtection,
            ): WalletDemoSigningProtectionAvailability {
                calls += 1
                if (calls == 1) {
                    withContext(NonCancellable) { gate.await() }
                    return WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
                }
                return WalletDemoSigningProtectionAvailability.Available
            }
        }
        val controller = controllerWith(wallet, this)
        val seen = mutableListOf<WalletDemoSigningProtectionAvailability?>()
        val collector = launch {
            controller.state.map { it.biometricSigningAvailability }.distinctUntilChanged().collect { seen += it }
        }
        runCurrent()

        controller.handleApplicationForegrounded()
        runCurrent()
        controller.handleApplicationForegrounded()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        collector.cancel()

        assertEquals(listOf(null, WalletDemoSigningProtectionAvailability.Available), seen)
    }

    @Test
    fun biometricRefreshCancelsThePreviousCallOnItsDispatcher() {
        val dispatcher = ManualDispatcher()
        var calls = 0
        var cancelledOnDispatcher = false
        val wallet = object : DemoWallet by FakeDemoWallet() {
            override suspend fun signingProtectionAvailability(
                signingProtection: WalletDemoSigningProtection,
            ): WalletDemoSigningProtectionAvailability {
                calls += 1
                if (calls == 1) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        continuation.invokeOnCancellation { cancelledOnDispatcher = dispatcher.executing }
                    }
                }
                return WalletDemoSigningProtectionAvailability.Available
            }
        }
        runManualRefresh(wallet, dispatcher) { controller, running ->
            controller.handleApplicationForegrounded()
            running.drain()
            controller.handleApplicationForegrounded()
            running.drain()
            assertTrue(cancelledOnDispatcher)
            assertEquals(
                WalletDemoSigningProtectionAvailability.Available,
                controller.state.value.biometricSigningAvailability,
            )
        }
    }

    @Test
    fun supersededQueuedBiometricRefreshCancelsTheRunningCheck() {
        val first = CompletableDeferred<Unit>()
        var calls = 0
        val cancelled = mutableListOf<Int>()
        runManualRefresh(object : DemoWallet by FakeDemoWallet() {
            override suspend fun signingProtectionAvailability(
                signingProtection: WalletDemoSigningProtection,
            ): WalletDemoSigningProtectionAvailability {
                val call = ++calls
                if (call == 1) {
                    try {
                        first.await()
                    } catch (cancellation: CancellationException) {
                        cancelled += call
                        throw cancellation
                    }
                }
                return if (call == 1) {
                    WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
                } else {
                    WalletDemoSigningProtectionAvailability.Available
                }
            }
        }) { controller, dispatcher ->
            controller.handleApplicationForegrounded()
            dispatcher.drain()
            assertEquals(1, calls)

            controller.handleApplicationForegrounded()
            controller.handleApplicationForegrounded()
            dispatcher.runLatest()
            dispatcher.drain()

            assertEquals(listOf(1), cancelled)
            assertEquals(2, calls)
            assertEquals(
                WalletDemoSigningProtectionAvailability.Available,
                controller.state.value.biometricSigningAvailability,
            )
            first.complete(Unit)
            dispatcher.drain()
            assertEquals(
                WalletDemoSigningProtectionAvailability.Available,
                controller.state.value.biometricSigningAvailability,
            )
        }
    }

    @Test
    fun supersededQueuedRefreshCancelsObsoleteLazyWalletInitializer() {
        val inner = FakeDemoWallet().apply {
            signingProtectionAvailability = WalletDemoSigningProtectionAvailability.Available
        }
        var creates = 0
        var obsoleteInitializerCancelled = false
        val wallet = object : LazyDemoWallet<DemoWallet>({
            val attempt = ++creates
            if (attempt == 1) {
                try {
                    awaitCancellation()
                } catch (cancellation: CancellationException) {
                    obsoleteInitializerCancelled = true
                    throw cancellation
                }
            }
            inner
        }) {}
        runManualRefresh(wallet) { controller, dispatcher ->
            controller.handleApplicationForegrounded()
            dispatcher.drain()
            assertEquals(1, creates)

            controller.handleApplicationForegrounded()
            controller.handleApplicationForegrounded()
            dispatcher.runLatest()
            dispatcher.drain()

            assertTrue(obsoleteInitializerCancelled)
            assertEquals(2, creates)
            assertEquals(
                WalletDemoSigningProtectionAvailability.Available,
                controller.state.value.biometricSigningAvailability,
            )
        }
    }

    @Test
    fun foregroundWarnsWhenAppliedBiometricSigningBecomesUnavailable() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)
        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled

        controller.handleApplicationForegrounded()
        runCurrent()

        assertEquals(
            WalletDemoSigningProtectionAvailability.BiometricNotEnrolled,
            controller.state.value.biometricSigningAvailability,
        )
        assertTrue(controller.state.value.signingProtectionWarning.orEmpty().contains("cannot be used again"))

        controller.dismissSigningProtectionWarning()
        assertNull(controller.state.value.signingProtectionWarning)

        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.Available
        controller.handleApplicationForegrounded()
        runCurrent()

        assertEquals(
            WalletDemoSigningProtectionAvailability.Available,
            controller.state.value.biometricSigningAvailability,
        )
        assertNull(controller.state.value.signingProtectionWarning)
    }

    @Test
    fun disabledModeStillWarnsUntilExistingBiometricWalletIsReprovisioned() = runTest {
        val wallet = FakeDemoWallet().apply {
            reportedSigningProtection = WalletDemoSigningProtection.Biometric
        }
        val controller = controllerWith(
            wallet = wallet,
            scope = this,
            signingProtectionMode = WalletDemoSigningProtectionMode.Disabled,
        )
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled

        controller.handleApplicationForegrounded()
        runCurrent()

        assertEquals(
            WalletDemoSigningProtection.Biometric,
            (controller.state.value.session as WalletSessionState.Ready).signingProtection,
        )
        assertTrue(controller.state.value.signingProtectionWarning.orEmpty().contains("reset the wallet"))
    }

    @Test
    fun requiredModeWarningDoesNotOfferAProhibitedSigningChoice() = runTest {
        val wallet = FakeDemoWallet()
        val controller = controllerWith(
            wallet = wallet,
            scope = this,
            signingProtectionMode = WalletDemoSigningProtectionMode.Required,
        )
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled

        controller.handleApplicationForegrounded()
        runCurrent()

        assertTrue(controller.state.value.signingProtectionWarning.orEmpty().contains("required by app configuration"))
        assertFalse(controller.state.value.signingProtectionWarning.orEmpty().contains("reset the wallet"))
    }

    @Test
    fun unavailableBiometricSigningWarningWaitsForPinUnlock() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)
        controller.lock()
        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled

        controller.handleApplicationForegrounded()
        runCurrent()
        assertNull(controller.state.value.signingProtectionWarning)

        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertTrue(controller.state.value.signingProtectionWarning.orEmpty().contains("cannot be used again"))
    }

    @Test
    fun biometricUnlockAndStrongBiometricSigningAvailabilityStayIndependent() = runTest {
        val wallet = FakeDemoWallet().apply {
            signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled
        }
        val biometrics = FakeDemoBiometricAuthenticator(available = true)
        val controller = controllerWith(wallet, this, biometricAuthenticator = biometrics)
        controller.handleApplicationForegrounded()
        runCurrent()

        assertTrue(controller.state.value.biometricUnlockAvailable)
        assertEquals(
            WalletDemoSigningProtectionAvailability.BiometricNotEnrolled,
            controller.state.value.biometricSigningAvailability,
        )
    }

    @Test
    fun unavailableSigningProtectionDoesNotReplaceTheWallet() = runTest {
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this)
        controller.selectSigningProtection(WalletDemoSigningProtection.None)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        wallet.signingProtectionAvailability = WalletDemoSigningProtectionAvailability.BiometricNotEnrolled

        controller.requestSigningProtectionChange(WalletDemoSigningProtection.Biometric)
        runCurrent()

        assertEquals(0, wallet.deleteWalletCalls)
        assertEquals(null, controller.state.value.pendingSigningProtectionChange)
        assertEquals(WalletDemoSigningProtection.None, controller.state.value.selectedSigningProtection)
        assertEquals(WalletDisplayText.BiometricNotEnrolled, controller.state.value.signingProtectionError)
    }

    @Test
    fun confirmedSigningProtectionChangeReprovisionsWalletAndPreservesPin() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val pinStore = InMemoryDemoPinStore()
        val store = InMemoryWalletDemoSigningProtectionStore()
        val controller = controllerWith(wallet, this, pinStore, signingProtectionStore = store)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()

        controller.requestSigningProtectionChange(WalletDemoSigningProtection.None)
        runCurrent()
        assertEquals(WalletDemoSigningProtection.None, controller.state.value.pendingSigningProtectionChange)

        controller.confirmSigningProtectionChange()
        runCurrent()

        assertEquals(1, wallet.deleteWalletCalls)
        assertEquals(
            listOf(WalletDemoSigningProtection.Biometric, WalletDemoSigningProtection.None),
            wallet.bootstrappedSigningProtections,
        )
        assertEquals(WalletDemoSigningProtection.None, store.load())
        assertTrue(pinStore.hasPin())
        val ready = controller.state.value.session as WalletSessionState.Ready
        assertEquals(WalletDemoSigningProtection.None, ready.signingProtection)
        assertEquals(emptyList(), ready.credentials)
    }

    @Test
    fun failedReprovisionKeepsTheTargetAndCanBeRetriedWithoutClearingPin() = runTest {
        val wallet = FakeDemoWallet()
        val pinStore = InMemoryDemoPinStore()
        val store = InMemoryWalletDemoSigningProtectionStore()
        val controller = controllerWith(wallet, this, pinStore, signingProtectionStore = store)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        wallet.bootstrapError = IllegalStateException("provisioning failed")

        controller.requestSigningProtectionChange(WalletDemoSigningProtection.None)
        runCurrent()
        controller.confirmSigningProtectionChange()
        runCurrent()

        assertTrue(controller.state.value.session is WalletSessionState.Failed)
        assertEquals(WalletDemoSigningProtection.None, store.load())
        assertTrue(pinStore.hasPin())

        wallet.bootstrapError = null
        controller.requestSigningProtectionChange(WalletDemoSigningProtection.None)
        runCurrent()

        val ready = controller.state.value.session as WalletSessionState.Ready
        assertEquals(WalletDemoSigningProtection.None, ready.signingProtection)
        assertEquals(2, wallet.deleteWalletCalls)
        assertNull(controller.state.value.signingProtectionError)
        assertTrue(pinStore.hasPin())
    }

    @Test
    fun reprovisionFailsClosedWhenTheWalletReportsADifferentAppliedPolicy() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)
        wallet.reportedSigningProtection = WalletDemoSigningProtection.Biometric

        controller.requestSigningProtectionChange(WalletDemoSigningProtection.None)
        runCurrent()
        controller.confirmSigningProtectionChange()
        runCurrent()

        assertEquals(1, wallet.deleteWalletCalls)
        assertTrue(controller.state.value.session is WalletSessionState.Failed)
        assertTrue(
            controller.state.value.signingProtectionError.orEmpty()
                .contains("did not apply the selected signing protection"),
        )
    }

    @Test
    fun successStatusCanBeDismissedAndAutoHides() = runTest {
        fun showSuccess(controller: WalletDemoController) {
            controller.updateOfferUrl("openid-credential-offer://example")
            controller.previewOffer()
            runCurrent()
            controller.declineOffer()
            runCurrent()
        }
        val controller = unlockedControllerWith(FakeDemoWallet(), this)
        assertFalse(controller.state.value.isStatusVisible)
        assertEquals("Wallet ready", controller.state.value.statusText)
        showSuccess(controller)
        assertTrue(controller.state.value.isStatusVisible)
        controller.dismissStatus()
        assertFalse(controller.state.value.isStatusVisible)

        val autoHideController = unlockedControllerWith(FakeDemoWallet(), this)
        showSuccess(autoHideController)
        assertTrue(autoHideController.state.value.isStatusVisible)
        advanceTimeBy(4_000)
        runCurrent()
        assertFalse(autoHideController.state.value.isStatusVisible)
        assertEquals("Credential offer declined", autoHideController.state.value.statusText)
    }

    @Test
    fun dismissedSuccessReappearsOnLaterIdenticalOutcome() = runTest {
        val wallet = FakeDemoWallet(receivedCredentialIds = listOf("cred-1"))
        val controller = unlockedControllerWith(wallet, this)
        wallet.credentials = listOf(sampleCredential)

        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://first")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals("Received 1 credential(s)", controller.state.value.statusText)
        assertTrue(controller.state.value.isStatusVisible)
        controller.dismissStatus()
        assertFalse(controller.state.value.isStatusVisible)

        controller.startNewReceiveFlow()
        controller.updateOfferUrl("openid-credential-offer://second")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals("Received 1 credential(s)", controller.state.value.statusText)
        assertTrue(controller.state.value.isStatusVisible)
    }

    @Test
    fun dismissedErrorReappearsOnLaterIdenticalFailure() = runTest {
        val wallet = FakeDemoWallet(startIssuanceError = IllegalStateException("issuer unavailable"))
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://same")
        controller.previewOffer()
        runCurrent()

        val firstBanner = checkNotNull(controller.state.value.statusBanner())
        assertEquals(WalletStatusKind.Error, firstBanner.kind)
        assertFalse(firstBanner.message.contains("issuer unavailable"))
        assertTrue(controller.state.value.isStatusVisible)
        controller.dismissStatus()
        assertFalse(controller.state.value.isStatusVisible)

        controller.previewOffer()
        runCurrent()

        val secondBanner = checkNotNull(controller.state.value.statusBanner())
        assertEquals(firstBanner.message, secondBanner.message)
        assertTrue(secondBanner.occurrenceId > firstBanner.occurrenceId)
        assertTrue(controller.state.value.isStatusVisible)
    }

    @Test
    fun deleteCredentialRemovesItFromTheReadySession() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)

        controller.deleteCredential("cred-1")
        runCurrent()

        assertEquals(listOf("cred-1"), wallet.deletedCredentialIds)
        val session = controller.state.value.session as WalletSessionState.Ready
        assertEquals(emptyList(), session.credentials)
    }

    @Test
    fun deleteCredentialDiscardsAnActivePresentationReview() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertTrue(controller.state.value.presentationReviewEnabled)
        assertTrue(controller.state.value.presentationReview != null)

        controller.deleteCredential("cred-1")
        runCurrent()

        assertEquals(null, controller.state.value.presentationReview)
        assertFalse(controller.state.value.presentationReviewEnabled)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertEquals(listOf(presentationPreviewHandle), wallet.discardedPresentationPreviewHandles)
        val session = controller.state.value.session as WalletSessionState.Ready
        assertEquals(emptyList(), session.credentials)
    }

    @Test
    fun resetWalletDeletesDataClearsPinAndReturnsToSetup() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val pinStore = InMemoryDemoPinStore()
        val sharingSettings = InMemoryDemoSharingSettingsStore()
        val controller = controllerWith(wallet, this, pinStore, sharingSettings = sharingSettings)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        assertTrue(pinStore.hasPin())
        controller.setShowDcApiPresentationPreview(false)
        controller.setProximityTransportProfile(WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct)

        controller.resetWallet()
        runCurrent()

        assertEquals(1, wallet.deleteWalletCalls)
        assertFalse(pinStore.hasPin())
        assertTrue(controller.state.value.auth is WalletAuthState.Setup)
        assertTrue(controller.state.value.session is WalletSessionState.NotBootstrapped)
        assertFalse(controller.state.value.showDcApiPresentationPreview)
        assertFalse(sharingSettings.showDcApiPresentationPreview())
        assertEquals(
            WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct,
            controller.state.value.proximityTransportProfile,
        )
        assertEquals(
            WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct,
            sharingSettings.proximityTransportProfile(),
        )
    }

    @Test
    fun dcApiPresentationPreviewPreferencePersistsAcrossControllerRecreation() = runTest {
        val sharingSettings = InMemoryDemoSharingSettingsStore()
        val firstController = controllerWith(FakeDemoWallet(), this, sharingSettings = sharingSettings)
        assertTrue(firstController.state.value.showDcApiPresentationPreview)

        firstController.setShowDcApiPresentationPreview(false)
        assertFalse(firstController.state.value.showDcApiPresentationPreview)
        assertFalse(sharingSettings.showDcApiPresentationPreview())

        val recreatedController = controllerWith(FakeDemoWallet(), this, sharingSettings = sharingSettings)
        assertFalse(recreatedController.state.value.showDcApiPresentationPreview)
    }

    @Test
    fun proximityTransportProfilePersistsAcrossControllerRecreation() = runTest {
        val sharingSettings = InMemoryDemoSharingSettingsStore()
        val firstController = controllerWith(FakeDemoWallet(), this, sharingSettings = sharingSettings)
        assertEquals(
            WalletDemoProximityTransportProfile.Default,
            firstController.state.value.proximityTransportProfile,
        )

        firstController.setProximityTransportProfile(
            WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid,
        )

        val recreatedController = controllerWith(FakeDemoWallet(), this, sharingSettings = sharingSettings)
        assertEquals(
            WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid,
            recreatedController.state.value.proximityTransportProfile,
        )
    }

    @Test
    fun endingTheSessionDrainsVisibleReadsBeforeReleasingItsWallet() = runTest {
        val owner = SupervisorJob()
        val finishRead = CompletableDeferred<Unit>()
        var closes = 0
        val wallet = LazyDemoWallet {
            object : DemoWallet by FakeDemoWallet() {
                override suspend fun credential(id: String): WalletDemoCredential? {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { finishRead.await() }
                    }
                }

                override suspend fun close() { closes++ }
            }
        }
        val controller = WalletDemoController(wallet, InMemoryDemoPinStore(),
            scope = wallet.sessionScope(CoroutineScope(coroutineContext + owner)),
            dispatcher = StandardTestDispatcher(testScheduler))
        val screen = launch { controller.credentialDetails("visible") }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertEquals(0, closes)
        finishRead.complete(Unit)
        owner.join()
        screen.join()
        assertTrue(screen.isCancelled)
        assertEquals(1, closes)
        assertFailsWith<IllegalStateException> { wallet.identityDetails() }
    }

    @Test
    fun interruptedResetBlocksColdIssuanceUntilSessionAndPinAreCleared() = runTest {
        val provider = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.wallet")
        var record: String? = null
        var token: String? = null
        var failSession = false
        var failPin = true
        val storedPin = InMemoryDemoPinStore()
        val pin = object : DemoPinStore by storedPin {
            override fun clear() {
                if (!failPin) storedPin.clear()
            }
        }
        val wallet = FakeDemoWallet()
        fun preferences() = WalletDemoProviderPreferences(null, { record }, { record = it }, { token }, {
            check(!failSession)
            token = it
        })
        fun reopen() = WalletDemoController(LazyDemoWallet {
            // Even the first open for deletion must see the reset marker.
            assertEquals(WalletDemoProviderRecord.Resetting, preferences().load())
            wallet
        }, pin, walletProviderPreferences = preferences(),
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), initialForeground = false)
        pin.setPin("1234")
        preferences().stage(WalletDemoProviderChoice.Custom(provider), "temporary")
        preferences().finishSetup()
        failSession = true
        val first = reopen()
        first.resetWallet()
        runCurrent()
        assertEquals(1, wallet.deleteWalletCalls)
        assertNotNull(assertIs<WalletSessionState.Resetting>(first.state.value.session).failure)
        assertTrue(pin.hasPin())
        assertNotNull(token)
        assertFailsWith<IllegalStateException> { preferences().session(provider) }
        assertFailsWith<IllegalStateException> { preferences().providerForIssuance() }

        wallet.deleteWalletError = DemoWalletStorageInUse(IllegalStateException("Wallet is in use"))
        val busy = reopen()
        runCurrent()
        assertNotNull(assertIs<WalletSessionState.Resetting>(busy.state.value.session).failure)
        assertEquals(WalletDemoProviderRecord.Resetting, preferences().load())
        assertFailsWith<IllegalStateException> { preferences().providerForIssuance() }

        wallet.deleteWalletError = null
        failSession = false
        val second = reopen()
        runCurrent()
        assertEquals(3, wallet.deleteWalletCalls)
        assertNotNull(assertIs<WalletSessionState.Resetting>(second.state.value.session).failure)
        assertNull(token)
        assertTrue(pin.hasPin())
        assertFailsWith<IllegalStateException> { preferences().providerForIssuance() }

        failPin = false
        val recovered = reopen()
        runCurrent()
        assertEquals(4, wallet.deleteWalletCalls)
        assertIs<WalletSessionState.NotBootstrapped>(recovered.state.value.session)
        assertFalse(pin.hasPin())
        assertNull(record)
        assertIs<WalletAuthState.Setup>(recovered.state.value.auth)
        assertNull(assertNotNull(recovered.state.value.walletProviderSetup).draft)
        assertFailsWith<IllegalStateException> { preferences().providerForIssuance() }
    }

    @Test
    fun walletDeletionWaitsForDisposedReviewEvenAfterAnotherRefresh() = runTest {
        for (replaceRefresh in listOf(false, true)) for (reprovision in listOf(false, true)) {
            val base = FakeDemoWallet(presentationPreview = statusReviewPreview())
            val cleaningUp = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var suspendSnapshot = false
            var replacementRead = false
            val wallet = object : DemoWallet by base {
                override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean) =
                    WalletDemoStatusRefreshSummary(0, 1, 0, 0)

                override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses {
                    if (!suspendSnapshot) {
                        replacementRead = cleaningUp.isCompleted
                        return base.credentialStatusSnapshot()
                    }
                    try {
                        awaitCancellation()
                    } finally {
                        cleaningUp.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                    }
                }
            }
            val controller = unlockedControllerWith(wallet, this)
            controller.setAutomaticCredentialStatusChecks(false)
            controller.updatePresentationRequestUrl("openid4vp://example")
            controller.previewPresentation()
            runCurrent()
            val key = controller.state.value.presentationNavigationResetKey
            suspendSnapshot = true
            controller.checkPresentationCredentialStatus("cred-1", presentationPreviewHandle, key)
            runCurrent()
            controller.releasePresentationStatusRefresh(presentationPreviewHandle, key)
            runCurrent()
            assertTrue(cleaningUp.isCompleted)
            suspendSnapshot = false
            if (replaceRefresh) {
                controller.updatePresentationRequestUrl("openid4vp://replacement")
                runCurrent()
                controller.checkCredentialStatuses()
                runCurrent()
            }
            val replaced = replacementRead
            if (reprovision) {
                controller.requestSigningProtectionChange(WalletDemoSigningProtection.None)
                runCurrent()
                controller.confirmSigningProtectionChange()
            } else {
                controller.resetWallet()
            }
            runCurrent()
            val earlyDeletes = base.deleteWalletCalls
            release.complete(Unit)
            runCurrent()
            val scenario = "replaceRefresh=$replaceRefresh, reprovision=$reprovision"
            assertEquals(replaceRefresh, replaced, scenario)
            assertEquals(0, earlyDeletes, scenario)
            assertEquals(1, base.deleteWalletCalls, scenario)
        }
    }

    @Test
    fun resetWaitsForDetailsRefreshCleanup() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = unlockedControllerWith(object : DemoWallet by wallet {
            override suspend fun refreshCredentialStatuses(ids: Set<String>?, force: Boolean): WalletDemoStatusRefreshSummary {
                if (ids != setOf(sampleCredential.id)) return WalletDemoStatusRefreshSummary(0, 0, 0, 0)
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
        }, this)
        val details = backgroundScope.launch { controller.checkCredentialStatusWhileViewingDetails(sampleCredential.id) }
        runCurrent()
        assertTrue(started.isCompleted)
        details.cancel()
        controller.resetWallet()
        runCurrent()
        val earlyDeletes = wallet.deleteWalletCalls
        release.complete(Unit)
        runCurrent()
        assertEquals(0, earlyDeletes)
        assertEquals(1, wallet.deleteWalletCalls)
    }

    @Test
    fun resetWaitsForForegroundStatusReaderToReleaseWallet() = runTest {
        val wallet = FakeDemoWallet()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controller = unlockedControllerWith(object : DemoWallet by wallet {
            override fun credentialStatusSnapshots() = flow<WalletDemoCredentialStatuses> {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
        }, this)
        controller.handleApplicationForegrounded()
        runCurrent()
        assertTrue(started.isCompleted)
        controller.resetWallet()
        runCurrent()
        val deletesBeforeRelease = wallet.deleteWalletCalls
        release.complete(Unit)
        runCurrent()
        assertEquals(0, deletesBeforeRelease)
        assertEquals(1, wallet.deleteWalletCalls)
    }

    @Test
    fun resetWhileStorageIsInUseKeepsTheWalletUsable() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val provider = WalletDemoProviderDescriptor("Demo", "https://provider.example", "org.demo.wallet")
        var record: String? = null
        var token: String? = null
        val preferences = WalletDemoProviderPreferences(null, { record }, { record = it }, { token }, { token = it })
        preferences.stage(WalletDemoProviderChoice.Custom(provider), "current-session")
        preferences.finishSetup()
        val pin = InMemoryDemoPinStore().apply { setPin("1234") }
        val controller = WalletDemoController(wallet, pin, walletProviderPreferences = preferences,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        controller.updatePin("1234")
        runCurrent()
        val initialSession = assertIs<WalletSessionState.Ready>(controller.state.value.session)
        wallet.deleteWalletError = DemoWalletStorageInUse(IllegalStateException("Wallet is in use"))

        controller.resetWallet()
        runCurrent()

        assertEquals(initialSession, controller.state.value.session)
        assertEquals("current-session", preferences.session(provider))
        assertIs<WalletOperationState.Failed>(controller.state.value.operation)
        assertEquals(1, wallet.deleteWalletCalls)
    }

    @Test
    fun resetWalletDisablesTheSessionOnDeletionFailureAndAllowsRetry() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        wallet.deleteWalletError = IllegalStateException("HTTP 500")
        val schedules = mutableListOf<String?>()
        val controller = unlockedControllerWith(object : DemoWallet by wallet {
            override suspend fun setBackgroundStatusPreference(preference: DemoBackgroundStatusPreference): DemoBackgroundStatusEnrollment? {
                error("Wallet deletion owns retiring the grant")
            }
        }, this, reconcileBackgroundStatusSchedule = { schedules += it })
        assertTrue(controller.state.value.session is WalletSessionState.Ready)
        schedules.clear()

        controller.resetWallet()
        runCurrent()

        assertEquals(1, wallet.deleteWalletCalls)
        assertTrue(schedules.isEmpty())
        assertEquals(listOf(sampleCredential), wallet.credentials)
        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertEquals(
            WalletDisplayText.failure(WalletDisplayText.ResetWalletFailed, WalletDisplayText.UnexpectedError),
            assertIs<WalletSessionState.Resetting>(controller.state.value.session).failure,
        )
        wallet.deleteWalletError = null
        controller.resetWallet()
        runCurrent()
        assertEquals(2, wallet.deleteWalletCalls)
        assertEquals(listOf<String?>(null), schedules)
        assertTrue(controller.state.value.session is WalletSessionState.NotBootstrapped)
    }

    @Test
    fun configuredPinStartsRecreatedControllerInLoginAndUnlocksWithOriginalPin() = runTest {
        val pinStore = InMemoryDemoPinStore()
        val firstController = controllerWith(FakeDemoWallet(), this, pinStore)
        firstController.updatePin("1234")
        firstController.submitPin()
        firstController.updatePinConfirmation("1234")
        runCurrent()

        val recreatedWallet = FakeDemoWallet()
        val recreatedController = controllerWith(recreatedWallet, this, pinStore)

        assertTrue(recreatedController.state.value.auth is WalletAuthState.Login)
        recreatedController.updatePin("1234")
        recreatedController.submitPin()
        runCurrent()

        assertTrue(recreatedController.state.value.auth is WalletAuthState.Unlocked)
        assertTrue(recreatedController.state.value.session is WalletSessionState.Ready)
        assertEquals(1, recreatedWallet.bootstrapCalls)
    }

    @Test
    fun recreatedControllerRejectsWrongPin() = runTest {
        val pinStore = InMemoryDemoPinStore().also { it.setPin("1234") }
        val controller = controllerWith(FakeDemoWallet(), this, pinStore)

        controller.updatePin("9999")
        controller.submitPin()
        runCurrent()

        val auth = controller.state.value.auth as WalletAuthState.Login
        assertEquals("Wrong PIN", auth.error)
        assertFalse(controller.state.value.isAuthenticating)
        assertTrue(controller.state.value.session is WalletSessionState.NotBootstrapped)
    }

    @Test
    fun unlockRequiresFourDigitsBeforeCheckingTheStoredPin() = runTest {
        val controller = unlockedControllerWith(FakeDemoWallet(), this)
        controller.lock()
        for (pin in listOf("123", "12345", "123456", "１２３４", "12a4")) {
            controller.updatePin(pin)
            controller.submitPin()
            runCurrent()
            val auth = controller.state.value.auth as WalletAuthState.Login
            assertEquals("PIN must contain four digits", auth.error)
            assertFalse(controller.state.value.isAuthenticating)
        }
        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
    }

    @Test
    fun wrongLoginPinKeepsWalletLocked() = runTest {
        val controller = unlockedControllerWith(FakeDemoWallet(), this)

        controller.lock()
        controller.updatePin("9999")
        runCurrent()

        val auth = controller.state.value.auth as WalletAuthState.Login
        assertEquals("Wrong PIN", auth.error)
        assertEquals("", auth.pin)
        assertTrue(controller.state.value.session is WalletSessionState.Ready)
        controller.updatePin("1234")
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
    }

    @Test
    fun clearPinKeepsTheCreationStageAndOriginalDraft() = runTest {
        val controller = controllerWith(FakeDemoWallet(), this)
        controller.updatePin("12")
        controller.clearPin()
        assertEquals("", (controller.state.value.auth as WalletAuthState.Setup).pin)
        controller.updatePin("1234")
        controller.updatePinConfirmation("12")
        controller.clearPin()
        val confirm = controller.state.value.auth as WalletAuthState.Setup
        assertEquals(PinSetupStep.Confirm, confirm.step)
        assertEquals("1234", confirm.pin)
        assertEquals("", confirm.confirmation)
        controller.updatePinConfirmation("1234")
        runCurrent()
        controller.lock()
        controller.updatePin("12")
        controller.clearPin()
        assertEquals("", (controller.state.value.auth as WalletAuthState.Login).pin)
    }

    @Test
    fun correctLoginPinUnlocksWithoutRepeatingBootstrapWhenReady() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)
        assertEquals(1, wallet.bootstrapCalls)

        controller.lock()
        controller.updatePin("1234")
        runCurrent()

        assertTrue(controller.state.value.auth is WalletAuthState.Unlocked)
        assertTrue(controller.state.value.session is WalletSessionState.Ready)
        assertEquals(1, wallet.bootstrapCalls)
    }

    @Test
    fun receiveRefreshesCredentialsAndStatus() = runTest {
        val wallet = FakeDemoWallet(receivedCredentialIds = listOf("cred-1", "cred-2"))
        val controller = unlockedControllerWith(wallet, this)

        wallet.credentials = listOf(sampleCredential, sampleCredential.copy(id = "cred-2"))
        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals("openid-credential-offer://example", wallet.resolvedOfferUrl)
        assertEquals(1, wallet.receiveCalls)
        assertEquals(
            WalletOperationState.Succeeded("Received 2 credential(s)", WalletDemoTab.Receive),
            controller.state.value.operation,
        )
        assertEquals("Received 2 credential(s)", controller.state.value.statusText)
        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.lastReceivedCredentialIds)
        val session = controller.state.value.session as WalletSessionState.Ready
        assertEquals(wallet.credentials, session.credentials)
    }

    @Test
    fun receiveIgnoresBlankOfferUrl() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("   ")
        controller.previewOffer()
        runCurrent()

        assertEquals("Wallet ready", controller.state.value.statusText)
    }

    @Test
    fun receiveRequiresNonBlankTransactionCodeAndIssuesOnce() = runTest {
        val wallet = FakeDemoWallet(
            offerResolution = offerPreview(transactionCode = textTransactionCode()),
            receivedCredentialIds = listOf("cred-1"),
        )
        val controller = unlockedControllerWith(wallet, this)
        val offerUrl = "openid-credential-offer://example"

        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl(offerUrl)
        controller.previewOffer()
        runCurrent()

        assertEquals(offerUrl, wallet.resolvedOfferUrl)
        assertEquals(0, wallet.receiveCalls)
        assertEquals(textTransactionCode(), controller.state.value.offerPreview?.transactionCode)
        assertFalse(controller.state.value.acceptOfferEnabled)
        assertEquals(WalletOperationState.OfferPreview, controller.state.value.operation)

        controller.acceptOffer()
        runCurrent()
        assertEquals(0, wallet.receiveCalls)

        controller.updateTxCode(" abc-123 ")
        assertTrue(controller.state.value.acceptOfferEnabled)
        wallet.credentials = listOf(sampleCredential)
        controller.acceptOffer()
        runCurrent()

        assertEquals(1, wallet.receiveCalls)
        assertEquals("abc-123", wallet.receivedTxCode)
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals("", controller.state.value.requestDrafts.txCode)
        assertEquals(null, controller.state.value.offerPreview)
    }

    @Test
    fun signingReviewSurvivesAReadFailureAndRequiresAnotherExplicitApproval() = runTest {
        val wallet = FakeDemoWallet(preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed(
            "Signing was dismissed", storedCredentialIds = listOf("saved"),
            retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("remaining"))))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        assertEquals(listOf("remaining"), controller.state.value.offerPreview?.signingReview?.remainingSigningTargets)
        assertEquals(listOf("saved"), controller.state.value.lastReceivedCredentialIds)
        assertTrue(controller.state.value.acceptOfferEnabled)
        assertEquals(0, wallet.signingApprovals)
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Failed("Could not read session", retry = WalletDemoIssuanceRetry.Signing("issuance-session"))
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.receiveCalls)
        assertEquals(1, wallet.signingApprovals)
        assertEquals(listOf("remaining"), controller.state.value.offerPreview?.signingReview?.remainingSigningTargets)
        assertEquals(listOf("saved"), controller.state.value.lastReceivedCredentialIds)
        assertTrue(controller.state.value.acceptOfferEnabled)
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Stored(listOf("saved", sampleCredential.id))
        wallet.credentials = listOf(sampleCredential)
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.receiveCalls)
        assertEquals(2, wallet.signingApprovals)
        assertNull(controller.state.value.offerPreview)
    }

    @Test
    fun closingExternalSigningReviewPreservesTheEarlierDeliveryForPolling() = runTest {
        val pending = WalletDemoDeferredCredential("earlier", "first", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val wallet = FakeDemoWallet(pendingCredentials = listOf(pending),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed", deferredCredentials = listOf(pending),
                retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("second"))),
            deferredOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id)))
        val controller = unlockedControllerWith(wallet, this)
        controller.openResolvedLink("openid-credential-offer://example", WalletLinkKind.Offer)
        controller.prepareExternalFlow()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)
        wallet.signingDeclineOutcome = WalletDemoIssuanceOutcome.Failed("Could not save decline")
        val original = controller.state.value.externalFlow
        for (link in listOf("openid-credential-offer://different", "openid4vp://verifier")) {
            controller.handleDeepLink(link)
            runCurrent()
            assertEquals(original, controller.state.value.externalFlow)
            assertNotNull(controller.state.value.incomingLinkNotice)
            assertTrue(controller.state.value.acceptOfferEnabled)
            assertTrue(wallet.signingDeclineSessionIds.isEmpty())
            controller.dismissIncomingLinkNotice()
        }
        controller.closeExternalFlow()
        runCurrent()
        assertNotNull(controller.state.value.externalFlow)
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)
        assertTrue(assertIs<WalletOperationState.Failed>(controller.state.value.operation).message.contains("Could not save decline"))

        wallet.signingDeclineOutcome = WalletDemoIssuanceOutcome.Cancelled
        controller.closeExternalFlow()
        runCurrent()
        assertNull(controller.state.value.externalFlow)
        assertEquals(listOf("issuance-session", "issuance-session"), wallet.signingDeclineSessionIds)
        assertTrue(wallet.cancelledIssuanceSessionIds.isEmpty())
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
        assertEquals(listOf(sampleCredential.id), controller.state.value.lastReceivedCredentialIds)

        controller.handleDeepLink("openid4vp://verifier")
        assertEquals(WalletExternalFlow.Kind.Presentation, controller.state.value.externalFlow?.kind)
    }

    @Test
    fun lockingDuringTheSigningStatusReadPreservesTheEarlierDelivery() = runTest {
        val pending = WalletDemoDeferredCredential("earlier", "first", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val wallet = FakeDemoWallet(preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed",
            deferredCredentials = listOf(pending), retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("second"))),
            deferredOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id)))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        wallet.pendingCredentials = listOf(pending)
        val read = CompletableDeferred<Unit>()
        wallet.listDeferredGate = read
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.receiveCalls)
        assertEquals(WalletOperationState.Receiving, controller.state.value.operation)
        controller.lock()
        read.complete(Unit)
        runCurrent()
        assertEquals(listOf("issuance-session"), wallet.signingDeclineSessionIds)
        assertTrue(wallet.cancelledIssuanceSessionIds.isEmpty())
        controller.updatePin("1234")
        controller.submitPin()
        runCurrent()
        controller.refreshIssuanceStatus()
        runCurrent()
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
        assertEquals(listOf(sampleCredential.id), controller.state.value.lastReceivedCredentialIds)
    }

    @Test
    fun successfulSigningReconcilesOnlyKnownDeliveriesAfterAConfirmedRead() = runTest {
        val earlier = WalletDemoDeferredCredential("earlier", "first", 5)
        val unrelated = earlier.copy(id = "other-session")
        val next = earlier.copy(id = "new-delivery")
        val stored = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        val deferred = WalletDemoIssuanceOutcome.Deferred(emptyList(), listOf(earlier, next))
        val collectedBeforeRead = WalletDemoIssuanceOutcome.Deferred(stored.credentialIds, listOf(earlier))
        for ((approval, readFails) in listOf(stored to false, deferred to false, collectedBeforeRead to false, stored to true)) {
            val wallet = FakeDemoWallet(credentials = listOf(sampleCredential), pendingCredentials = listOf(unrelated),
                preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed",
                    deferredCredentials = listOf(earlier), retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("second"))))
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://example")
            controller.previewOffer()
            runCurrent()
            wallet.pendingCredentials = listOf(unrelated, earlier)
            controller.acceptOffer()
            runCurrent()
            assertEquals(setOf(unrelated.id, earlier.id), controller.state.value.deferredCredentials.map { it.id }.toSet())
            wallet.pendingCredentials = if (approval == deferred) listOf(unrelated, next) else listOf(unrelated)
            if (!readFails) wallet.deliveryResults = listOf(WalletDemoDeliveryResult(earlier.id, listOf(sampleCredential.id), true))
            if (readFails) wallet.listDeferredError = IllegalStateException("Status unavailable")
            wallet.signingApprovalOutcome = approval
            controller.acceptOffer()
            runCurrent()
            val expected = when {
                readFails -> setOf(unrelated.id, earlier.id)
                approval == deferred -> setOf(unrelated.id, next.id)
                else -> setOf(unrelated.id)
            }
            assertEquals(expected, controller.state.value.deferredCredentials.map { it.id }.toSet())
            assertEquals(if (readFails) setOf(earlier.id) else if (approval == deferred) setOf(next.id) else emptySet(), controller.state.value.issuanceReceipt?.pendingIds)
            if (approval == collectedBeforeRead) assertTrue(controller.state.value.receiveCompleted)
        }
    }

    @Test
    fun collectedDeliveryStaysRemovedWhenSigningExpiresDuringAStatusReadFailure() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "first", 5)
        val collected = pending.copy(id = "collected")
        val initial = WalletDemoIssuanceOutcome.Failed("Signing dismissed", storedCredentialIds = listOf("saved"),
            deferredCredentials = listOf(pending, collected), retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("last")))
        for (refreshOnly in listOf(false, true)) {
            val wallet = FakeDemoWallet(pendingCredentials = initial.deferredCredentials, preAuthorizedOutcome = initial)
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://example")
            controller.previewOffer()
            runCurrent()
            controller.acceptOffer()
            runCurrent()
            val copies = controller.state.value.issuanceCopyCounts

            wallet.deliveryResults = listOf(WalletDemoDeliveryResult(collected.id, listOf("collected-card"), true))
            wallet.pendingCredentials = listOf(pending)
            wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Failed("Could not read session", retry = WalletDemoIssuanceRetry.Signing("issuance-session"))
            if (refreshOnly) controller.refreshIssuanceStatus() else controller.acceptOffer()
            runCurrent()
            assertEquals(listOf(pending.id), controller.state.value.deferredCredentials.map { it.id })
            assertEquals(initial.remainingSigningTargets, controller.state.value.offerPreview?.signingReview?.remainingSigningTargets)
            assertEquals(copies, controller.state.value.issuanceCopyCounts)
            wallet.listDeferredError = IllegalStateException("Status unavailable")
            wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Failed("Session expired")
            controller.acceptOffer()
            runCurrent()
            val state = controller.state.value
            assertEquals("Session expired", state.issuanceReceipt?.problem?.message)
            assertEquals(listOf("saved", "collected-card"), state.lastReceivedCredentialIds)
            assertEquals(setOf(pending.id), state.issuanceReceipt?.pendingIds)
            assertEquals(listOf(pending.id), state.deferredCredentials.map { it.id })
        }
    }

    @Test
    fun expiredSigningShowsConfirmedIdsAndOnlyItsOutstandingDeliveries() = runTest {
        val pending = WalletDemoDeferredCredential("earlier", "first", 5)
        val collected = pending.copy(id = "collected")
        val unrelated = pending.copy(id = "other-session")
        val wallet = FakeDemoWallet(pendingCredentials = listOf(pending, collected, unrelated),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed", storedCredentialIds = listOf("saved"),
                deferredCredentials = listOf(pending, collected), retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("last"))))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        wallet.deliveryResults = listOf(WalletDemoDeliveryResult(collected.id, listOf("collected-card"), true))
        wallet.pendingCredentials = listOf(pending, unrelated)
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Failed("Session expired")
        controller.acceptOffer()
        runCurrent()
        val state = controller.state.value
        assertNull(state.offerPreview)
        assertEquals(listOf("saved", "collected-card"), state.lastReceivedCredentialIds)
        assertEquals(setOf(pending.id), state.issuanceReceipt?.pendingIds)
        assertEquals("Session expired", state.issuanceReceipt?.problem?.message)
        assertFalse(state.deferredCredentials.any { it.id == collected.id })
    }

    @Test
    fun decliningSigningKeepsTheReviewWhenTheWalletCannotCommitTheDecision() = runTest {
        val wallet = FakeDemoWallet(preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed(
            "Signing was dismissed", retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("remaining"))))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        wallet.signingDeclineOutcome = WalletDemoIssuanceOutcome.Failed("Storage temporarily unavailable")
        controller.declineOffer()
        runCurrent()
        assertTrue(assertIs<WalletOperationState.Failed>(controller.state.value.operation).message.contains("Storage temporarily unavailable"))
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)

        wallet.signingDeclineOutcome = WalletDemoIssuanceOutcome.Cancelled
        controller.declineOffer()
        runCurrent()
        assertIs<WalletOperationState.Succeeded>(controller.state.value.operation)
        assertNull(controller.state.value.offerPreview)
        assertEquals(listOf("issuance-session", "issuance-session"), wallet.signingDeclineSessionIds)
        assertTrue(wallet.cancelledIssuanceSessionIds.isEmpty())
    }

    @Test
    fun rejectedTransactionCodeRetainsReviewAndCorrectedCodeIsSubmittedOnce() = runTest {
        val wallet = FakeDemoWallet(
            offerResolution = offerPreview(transactionCode = textTransactionCode()),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Incorrect transaction code", retry = WalletDemoIssuanceRetry.Offer("issuance-session")),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://transaction-code")
        controller.previewOffer()
        runCurrent()
        controller.updateTxCode("incorrect-code")
        controller.acceptOffer()
        runCurrent()

        assertEquals("Receive failed: Incorrect transaction code", (controller.state.value.operation as WalletOperationState.Failed).message)
        assertNotNull(controller.state.value.offerPreview)
        assertTrue(controller.state.value.acceptOfferEnabled)
        assertFalse(controller.state.value.receiveCompleted)

        controller.updateTxCode("corrected-code")
        wallet.credentials = listOf(sampleCredential)
        wallet.preAuthorizedOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        controller.acceptOffer()
        runCurrent()

        assertEquals(listOf<String?>("incorrect-code", "corrected-code"), wallet.receivedTxCodes)
        assertEquals(1, wallet.startIssuanceCalls)
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
        assertNull(controller.state.value.offerPreview)
        assertFalse(controller.state.value.acceptOfferEnabled)
    }

    @Test
    fun decliningAfterAFailedLookupCancelsTheUnsubmittedOffer() = runTest {
        val wallet = FakeDemoWallet(issuanceGrant = WalletDemoIssuanceGrant.PreAuthorizedCode)
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://issuer.example")
        controller.previewOffer()
        runCurrent()
        wallet.offerLookupError = ReviewedOfferReadFailure("Wallet storage is unavailable.")
        controller.acceptOffer()
        runCurrent()
        controller.declineOffer()
        runCurrent()
        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
    }

    @Test
    fun unreadableOfferCanBeCheckedAgainButUnavailableOfferClosesTheReview() = runTest {
        for (grant in WalletDemoIssuanceGrant.entries) {
            val wallet = FakeDemoWallet(issuanceGrant = grant)
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://issuer.example")
            controller.previewOffer()
            runCurrent()

            wallet.offerLookupError = IllegalStateException("private store diagnostic")
            controller.acceptOffer()
            runCurrent()
            assertTrue(controller.state.value.acceptOfferEnabled)
            assertFalse(controller.state.value.statusText.contains("private store diagnostic"))

            wallet.offerLookupError = ReviewedOfferUnavailable()
            controller.acceptOffer()
            runCurrent()
            assertFalse(controller.state.value.acceptOfferEnabled)
            assertNull(controller.state.value.offerPreview)
            assertNull(controller.state.value.authorizationRequestUrl)
            controller.acceptOffer()
            runCurrent()
            assertEquals(2, wallet.receivedIssuanceSelections.size)
        }
    }

    @Test
    fun lostTokenResponseClearsAcceptAndTransactionCodeBeforeASecondSubmission() = runTest {
        val wallet = FakeDemoWallet(
            offerResolution = offerPreview(transactionCode = textTransactionCode()),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed(
                "The issuer could not be reached.",
            ),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://transport-error")
        controller.previewOffer()
        runCurrent()
        controller.updateTxCode("valid-code")
        controller.acceptOffer()
        runCurrent()

        assertEquals(1, wallet.receiveCalls)
        assertNull(controller.state.value.offerPreview)
        assertEquals("", controller.state.value.requestDrafts.txCode)
        assertFalse(controller.state.value.acceptOfferEnabled)
        assertFalse(controller.state.value.receiveCompleted)
        assertEquals("The issuer could not be reached.", controller.state.value.issuanceReceipt?.problem?.message)

        controller.acceptOffer()
        runCurrent()

        assertEquals(1, wallet.receiveCalls)
        assertEquals(listOf<String?>("valid-code"), wallet.receivedTxCodes)
    }

    @Test
    fun changingOfferResetsTransactionCodeState() = runTest {
        val wallet = FakeDemoWallet(offerResolution = offerPreview(transactionCode = textTransactionCode()))
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://first")
        controller.previewOffer()
        runCurrent()
        controller.updateTxCode("1234")

        controller.updateOfferUrl("openid-credential-offer://second")

        assertEquals("", controller.state.value.requestDrafts.txCode)
        assertEquals(null, controller.state.value.offerPreview)
    }

    @Test
    fun numericTransactionCodeIsFilteredCappedAndValidated() = runTest {
        val requirement = WalletDemoTransactionCodeRequirement(
            inputMode = WalletDemoTransactionCodeInputMode.Numeric,
            length = 6,
            description = null,
        )
        val controller = unlockedControllerWith(
            FakeDemoWallet(offerResolution = offerPreview(transactionCode = requirement)),
            this,
        )

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.updateTxCode("12a34")

        assertEquals("1234", controller.state.value.requestDrafts.txCode)
        assertFalse(controller.state.value.acceptOfferEnabled)

        controller.updateTxCode("12a345678")

        assertEquals("123456", controller.state.value.requestDrafts.txCode)
        assertTrue(controller.state.value.acceptOfferEnabled)
    }

    @Test
    fun decliningOfferCancelsIssuanceSession() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.declineOffer()
        runCurrent()

        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
        assertEquals(null, controller.state.value.offerPreview)
        assertEquals(WalletDemoTab.Credentials, controller.state.value.selectedTab)
        assertEquals("", controller.state.value.requestDrafts.offerUrl)
    }

    @Test
    fun browserReturnCanBeDeliveredAgainAfterAnUnclaimedStorageFailure() = runTest {
        val wallet = FakeDemoWallet(authorizationOutcome = WalletDemoIssuanceOutcome.Failed(
            "Could not read session", kind = WalletDemoIssuanceFailureKind.Storage,
        ))
        wallet.savedAuthorizationId = "browser-authorization"
        val controller = unlockedControllerWith(wallet, this)
        val callback = "openid://callback?code=code-1&state=state-1"
        controller.handleDeepLink(callback)
        runCurrent()
        assertIs<WalletOperationState.Failed>(controller.state.value.operation)
        wallet.authorizationOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        wallet.credentials = listOf(sampleCredential)
        controller.handleDeepLink(callback)
        runCurrent()
        assertTrue(controller.state.value.receiveCompleted)
    }

    @Test
    fun recreatedHostRequestsFreshBrowserApprovalAfterTokenDismissal() = runTest {
        val wallet = FakeDemoWallet(
            issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            authorizationOutcome = WalletDemoIssuanceOutcome.Failed(
                "Token signing dismissed", retry = WalletDemoIssuanceRetry.Offer("issuance-session"),
            ),
        )
        wallet.savedAuthorizationId = "previous-authorization"
        val controller = unlockedControllerWith(wallet, this)
        controller.handleDeepLink("openid://callback?code=old&state=state-1")
        runCurrent()
        assertTrue(controller.state.value.acceptOfferEnabled)
        assertEquals(mapOf("ExampleCredential" to 1), controller.state.value.issuanceCopyCounts)
        assertNull(controller.state.value.authorizationRequestUrl)
        controller.acceptOffer()
        runCurrent()
        assertEquals("openid://authorization", controller.state.value.authorizationRequestUrl)
        assertEquals(listOf("previous-authorization"), wallet.completedAuthorizationIds)
        assertEquals(0, wallet.signingApprovals)
    }

    @Test
    fun recoveredProviderOfferKeepsRegistrationThroughRefreshAndWaitsForReapproval() = runTest {
        val wallet = FakeDemoWallet(issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            authorizationOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id)),
            credentials = listOf(sampleCredential), reviewState = IssuanceReviewState.Accepted)
        val controller = unlockedControllerWith(wallet, this)
        val redirect = "walt-wallet-create://authorize"
        wallet.signingReadFails = true
        launch {
            controller.showRecoveredIssuance(WalletDemoIssuanceOutcome.Failed("Token signing dismissed",
                retry = WalletDemoIssuanceRetry.Offer("issuance-session")), redirect)
        }
        runCurrent()
        wallet.signingReadFails = false
        controller.refreshIssuanceStatus()
        runCurrent()
        assertTrue(controller.state.value.acceptOfferEnabled)
        assertTrue(wallet.browserRedirects.isEmpty())
        controller.acceptOffer()
        runCurrent()
        assertEquals(listOf(redirect), wallet.browserRedirects)
        assertTrue(wallet.completedAuthorizationIds.isEmpty())
        controller.openResolvedLink("$redirect?code=fresh&state=fresh", WalletLinkKind.AuthorizationCallback)
        runCurrent()
        assertEquals(listOf("browser-authorization"), wallet.completedAuthorizationIds)
        assertTrue(controller.state.value.receiveCompleted)
    }

    @Test
    fun recoveredProviderResultRestoresExactlyOneExplicitDecisionWithoutReplayingTheCallback() = runTest {
        val wallet = FakeDemoWallet(issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            credentials = listOf(sampleCredential), reviewState = IssuanceReviewState.Accepted)
        val controller = unlockedControllerWith(wallet, this)
        launch {
            controller.showRecoveredIssuance(WalletDemoIssuanceOutcome.Failed("Signing dismissed",
                storedCredentialIds = listOf(sampleCredential.id),
                retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("remaining"))))
        }
        runCurrent()
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)
        assertEquals(2, controller.state.value.issuanceCopyCounts["remaining"])
        assertEquals(listOf(sampleCredential.id), controller.state.value.lastReceivedCredentialIds)
        assertEquals(0, wallet.signingApprovals)
        assertTrue(wallet.completedAuthorizationIds.isEmpty())
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.signingApprovals)
        assertTrue(controller.state.value.receiveCompleted)
    }

    @Test
    fun recreatedHostRestoresSigningFromTheSessionReturnedByTheCallback() = runTest {
        val wallet = FakeDemoWallet(
            issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            authorizationOutcome = WalletDemoIssuanceOutcome.Failed(
                "Signing dismissed", retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("remaining")),
            ),
            credentials = listOf(sampleCredential),
        )
        wallet.savedAuthorizationId = "browser-authorization"
        wallet.signingReadFails = true
        val controller = unlockedControllerWith(wallet, this)
        controller.handleDeepLink("openid://callback?code=code-1&state=state-1")
        runCurrent()
        assertNotNull(controller.state.value.issuanceReceipt?.pendingReview)
        assertFalse(controller.state.value.acceptOfferEnabled)
        wallet.signingReadFails = false
        controller.refreshIssuanceStatus()
        runCurrent()
        assertNull(controller.state.value.issuanceReceipt)
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)
        assertEquals(2, controller.state.value.issuanceCopyCounts["remaining"])
        assertEquals(0, wallet.signingApprovals)
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.signingApprovals)
        assertEquals(listOf("browser-authorization"), wallet.completedAuthorizationIds)
        assertTrue(controller.state.value.receiveCompleted)
    }

    @Test
    fun repeatedBrowserReturnLeavesSigningForExplicitApproval() = runTest {
        val callback = "openid://callback?code=code-1&state=state-1"
        val wallet = FakeDemoWallet(issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            authorizationOutcome = WalletDemoIssuanceOutcome.Failed("Signing dismissed",
                retry = WalletDemoIssuanceRetry.Signing("issuance-session", listOf("remaining"))),
            credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://authorization-code")
        controller.previewOffer()
        runCurrent()
        controller.handleDeepLink(callback)
        runCurrent()
        assertTrue(wallet.authorizationCallbackUris.isEmpty())
        controller.acceptOffer()
        runCurrent()
        controller.authorizationRequestOpened()
        controller.handleDeepLink(callback)
        runCurrent()
        assertTrue(controller.state.value.offerPreview?.awaitingSigning == true)
        controller.handleDeepLink(callback)
        runCurrent()
        assertEquals(listOf(callback), wallet.authorizationCallbackUris)
        assertTrue(controller.state.value.acceptOfferEnabled)
        assertEquals(0, wallet.signingApprovals)
        wallet.signingApprovalOutcome = WalletDemoIssuanceOutcome.Stored(listOf(sampleCredential.id))
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.signingApprovals)
        assertTrue(controller.state.value.receiveCompleted)
    }

    @Test
    fun authorizationCodeIssuanceCompletesThroughTheCallbackSession() = runTest {
        val wallet = FakeDemoWallet(
            issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            credentials = listOf(sampleCredential.copy(id = "cred-auth")),
            authorizationOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-auth")),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://authorization-code")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals("openid://authorization", controller.state.value.authorizationRequestUrl)
        controller.authorizationRequestOpened()
        controller.handleDeepLink("openid://callback?code=code-1&state=state-1")
        runCurrent()

        assertEquals(listOf("browser-authorization"), wallet.completedAuthorizationIds)
        assertEquals(listOf("openid://callback?code=code-1&state=state-1"), wallet.authorizationCallbackUris)
        assertEquals(listOf("cred-auth"), controller.state.value.lastReceivedCredentialIds)
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals(null, controller.state.value.offerPreview)
    }

    @Test
    fun copySelectionIsBoundedAndForwardedForBothGrantsWithoutGeneratingKeysBeforeAcceptance() = runTest {
        for (grant in WalletDemoIssuanceGrant.entries) {
            val offered = offerPreview().let { it.copy(batchSize = 3, offeredCredentials = it.offeredCredentials +
                it.offeredCredentials.single().copy(configurationId = "OtherCredential")) }
            val wallet = FakeDemoWallet(offerResolution = offered, issuanceGrant = grant)
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://batch")
            controller.previewOffer()
            runCurrent()
            assertEquals(mapOf("ExampleCredential" to 1, "OtherCredential" to 1), controller.state.value.issuanceCopyCounts)
            controller.updateIssuanceCopies("ExampleCredential", 0)
            controller.updateIssuanceCopies("OtherCredential", 0)
            assertFalse(controller.state.value.acceptOfferEnabled)
            controller.updateIssuanceCopies("ExampleCredential", 99)
            assertEquals(3, controller.state.value.issuanceCopyCounts["ExampleCredential"])
            controller.acceptOffer()
            runCurrent()
            val selection = wallet.receivedIssuanceSelections.single().single()
            assertEquals("ExampleCredential", selection.credentialConfigurationId)
            assertEquals(WalletDemoCredentialHolders.NewKeys(3), selection.holders)
            if (grant == WalletDemoIssuanceGrant.AuthorizationCode) {
                controller.authorizationRequestOpened()
                controller.handleDeepLink("openid://callback?code=code-1&state=state-1")
                runCurrent()
            }
        }
    }

    @Test
    fun webBatchSuggestionPreselectsOnlyItsOfferWithinTheWalletBudget() = runTest {
        val offer = "openid-credential-offer://batch"
        val suggestion = incomingWalletBatchSuggestion("https://wallet.example/?link=openid-credential-offer%3A%2F%2Fbatch&copies=3")
        assertEquals(WalletBatchSuggestion(offer, 3), suggestion)
        val preview = offerPreview().copy(batchSize = 4, holderKeyBudget = 2)
        val wallet = FakeDemoWallet(offerResolution = preview)
        val controller = WalletDemoController(
            wallet = wallet, pinStore = InMemoryDemoPinStore(), skipPin = true,
            scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), batchSuggestion = suggestion,
        )
        runCurrent()
        for ((url, expectedCount) in listOf(offer to 2, "openid-credential-offer://other" to 1)) {
            controller.updateOfferUrl(url)
            controller.previewOffer()
            runCurrent()
            assertEquals(expectedCount, controller.state.value.issuanceCopyCounts["ExampleCredential"])
            assertTrue(wallet.receivedIssuanceSelections.isEmpty())
            controller.startNewReceiveFlow()
            runCurrent()
        }
    }

    @Test
    fun sharedHolderBudgetLimitsTheWholeOfferReview() = runTest {
        val example = offerPreview().offeredCredentials.single()
        val offered = offerPreview().copy(
            batchSize = 2,
            holderKeyBudget = 2,
            offeredCredentials = listOf(
                example,
                example.copy(configurationId = "OtherCredential"),
                example.copy(configurationId = "ThirdCredential"),
            ),
        )
        val wallet = FakeDemoWallet(offerResolution = offered)
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://budget")
        controller.previewOffer()
        runCurrent()
        assertEquals(
            mapOf("ExampleCredential" to 1, "OtherCredential" to 1, "ThirdCredential" to 1),
            controller.state.value.issuanceCopyCounts,
        )
        assertTrue(controller.state.value.acceptOfferEnabled)
        controller.updateIssuanceCopies("ExampleCredential", 2)
        assertEquals(
            mapOf("ExampleCredential" to 2, "OtherCredential" to 1, "ThirdCredential" to 1),
            controller.state.value.issuanceCopyCounts,
        )
        controller.updateIssuanceCopies("OtherCredential", 2)
        assertEquals(1, controller.state.value.issuanceCopyCounts["OtherCredential"])
        assertTrue(controller.state.value.acceptOfferEnabled)
        controller.updateIssuanceCopies("OtherCredential", 0)
        controller.updateIssuanceCopies("ThirdCredential", 0)
        assertEquals(mapOf("ExampleCredential" to 2, "OtherCredential" to 0, "ThirdCredential" to 0), controller.state.value.issuanceCopyCounts)
        controller.acceptOffer()
        runCurrent()
        val selection = wallet.receivedIssuanceSelections.single().single()
        assertEquals("ExampleCredential", selection.credentialConfigurationId)
        assertEquals(WalletDemoCredentialHolders.NewKeys(2), selection.holders)
    }

    @Test
    fun singleCopiesOfSeveralTypesShareTheCurrentHolder() = runTest {
        val example = offerPreview().offeredCredentials.single()
        val offered = offerPreview().copy(
            batchSize = 2,
            holderKeyBudget = 1,
            offeredCredentials = listOf(example, example.copy(configurationId = "OtherCredential")),
        )
        val wallet = FakeDemoWallet(offerResolution = offered)
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://shared-holder")
        controller.previewOffer()
        runCurrent()
        assertEquals(mapOf("ExampleCredential" to 1, "OtherCredential" to 1), controller.state.value.issuanceCopyCounts)
        assertTrue(controller.state.value.acceptOfferEnabled)
        controller.updateIssuanceCopies("ExampleCredential", 2)
        assertEquals(1, controller.state.value.issuanceCopyCounts["ExampleCredential"])
        val currentKey = (controller.state.value.session as WalletSessionState.Ready).keyId
        controller.acceptOffer()
        runCurrent()
        val selections = wallet.receivedIssuanceSelections.single()
        assertEquals(listOf("ExampleCredential", "OtherCredential"), selections.map { it.credentialConfigurationId })
        selections.forEach { selection ->
            val holders = selection.holders as WalletDemoCredentialHolders.Existing
            assertEquals(listOf(currentKey), holders.bindings.map { it.keyId })
        }
    }

    @Test
    fun retryableBrowserSetupKeepsTheAcceptedBatch() = runTest {
        for (failures in listOf(0, 1)) {
            val wallet = FakeDemoWallet(
                issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
                offerResolution = offerPreview().copy(batchSize = 2),
                authorizationFailure = IllegalStateException("Unavailable"),
                reviewState = IssuanceReviewState.Accepted,
                lookupFailures = failures,
            )
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://retry")
            controller.previewOffer()
            runCurrent()
            controller.updateIssuanceCopies("ExampleCredential", 2)
            controller.acceptOffer()
            runCurrent()
            assertTrue(controller.state.value.acceptOfferEnabled)
            controller.updateIssuanceCopies("ExampleCredential", 1)
            assertEquals(2, controller.state.value.issuanceCopyCounts["ExampleCredential"])
            controller.acceptOffer()
            runCurrent()

            assertEquals("openid://authorization", controller.state.value.authorizationRequestUrl)
            assertEquals(1, wallet.startIssuanceCalls)
            assertTrue(wallet.cancelledIssuanceSessionIds.isEmpty())
            assertEquals(List(2) { listOf(WalletDemoCredentialSelection("ExampleCredential",
                WalletDemoCredentialHolders.NewKeys(2))) }, wallet.receivedIssuanceSelections)
        }
    }

    @Test
    fun failedBrowserSetupKeepsAnEditableReviewOrAllowsAFreshReview() = runTest {
        for (reviewState in listOf(IssuanceReviewState.Editable, IssuanceReviewState.Unavailable)) {
            val wallet = FakeDemoWallet(
                issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
                authorizationFailure = IllegalStateException("Unavailable"),
                reviewState = reviewState,
            )
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://retry")
            controller.previewOffer()
            runCurrent()
            controller.acceptOffer()
            runCurrent()
            if (reviewState == IssuanceReviewState.Unavailable) {
                assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
                assertNull(controller.state.value.offerPreview)
                controller.previewOffer()
                runCurrent()
                assertEquals(2, wallet.startIssuanceCalls)
            } else {
                assertFalse(assertNotNull(controller.state.value.offerPreview).selectionLocked)
                assertTrue(wallet.cancelledIssuanceSessionIds.isEmpty())
            }
            assertTrue(controller.state.value.acceptOfferEnabled)
        }
    }

    @Test
    fun singleCopyUsesCurrentKeyAndRetriesForwardTheSameBatchPlan() = runTest {
        for (limit in listOf(null, 3)) {
            val wallet = FakeDemoWallet(offerResolution = offerPreview().copy(batchSize = limit),
                preAuthorizedOutcome = WalletDemoIssuanceOutcome.Failed("Try the transaction code again", retry = WalletDemoIssuanceRetry.Offer("issuance-session")))
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://retry")
            controller.previewOffer()
            runCurrent()
            val currentKey = (controller.state.value.session as WalletSessionState.Ready).keyId
            controller.acceptOffer()
            runCurrent()
            assertEquals(listOf(currentKey), (wallet.receivedIssuanceSelections.single().single().holders as WalletDemoCredentialHolders.Existing).bindings.map { it.keyId })
            controller.updateIssuanceCopies("ExampleCredential", 99)
            assertEquals(limit ?: 1, controller.state.value.issuanceCopyCounts["ExampleCredential"])
            controller.acceptOffer()
            runCurrent()
            controller.acceptOffer()
            runCurrent()
            assertEquals(wallet.receivedIssuanceSelections[1], wallet.receivedIssuanceSelections[2])
        }
    }

    @Test
    fun httpErrorAuthorizationCallbackIsDispatched() = runTest {
        val wallet = FakeDemoWallet(
            issuanceGrant = WalletDemoIssuanceGrant.AuthorizationCode,
            authorizationOutcome = WalletDemoIssuanceOutcome.Cancelled,
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://authorization-code")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        controller.authorizationRequestOpened()
        controller.handleDeepLink("http://localhost:7106/?error=access_denied&state=state-1")
        runCurrent()

        assertEquals(
            listOf("http://localhost:7106/?error=access_denied&state=state-1"),
            wallet.authorizationCallbackUris,
        )
        assertEquals(null, controller.state.value.offerPreview)
        assertEquals("", controller.state.value.requestDrafts.offerUrl)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertEquals(
            WalletOperationState.Succeeded(
                WalletDisplayText.CredentialOfferDeclined,
                WalletDemoTab.Receive,
            ),
            controller.state.value.operation,
        )
        assertEquals(WalletDisplayText.CredentialOfferDeclined, controller.state.value.statusText)
    }

    @Test
    fun preAuthorizedCancellationDeclinesOfferInsteadOfReceiveFailed() = runTest {
        val wallet = FakeDemoWallet(preAuthorizedOutcome = WalletDemoIssuanceOutcome.Cancelled)
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals(
            WalletOperationState.Succeeded(
                WalletDisplayText.CredentialOfferDeclined,
                WalletDemoTab.Receive,
            ),
            controller.state.value.operation,
        )
        assertEquals(WalletDisplayText.CredentialOfferDeclined, controller.state.value.statusText)
    }

    @Test
    fun deferredIssuanceCanBeResumedFromTheReceiveState() = runTest {
        val deferredCredential = WalletDemoDeferredCredential(
            id = "deferred-1",
            credentialConfigurationId = "ExampleCredential",
            intervalSeconds = 5,
            status = WalletDemoContinuationStatus.AwaitingIssuer,
        )
        val wallet = FakeDemoWallet(
            pendingCredentials = listOf(deferredCredential),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Deferred(
                storedCredentialIds = emptyList(),
                credentials = listOf(deferredCredential),
            ),
            deferredOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-deferred")),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://deferred")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals(listOf(deferredCredential), controller.state.value.deferredCredentials)
        assertFalse(controller.state.value.receiveCompleted)

        wallet.credentials = listOf(sampleCredential.copy(id = "cred-deferred"))
        controller.resumeDeferredCredential(deferredCredential.id)
        runCurrent()

        assertEquals(listOf(deferredCredential.id), wallet.resumedDeferredCredentialIds)
        assertEquals(emptyList(), controller.state.value.deferredCredentials)
        assertEquals(listOf("cred-deferred"), controller.state.value.lastReceivedCredentialIds)
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
    }

    @Test
    fun partialIssuanceRefreshesSavedCredentialsAndKeepsPendingHandlesForBothOutcomes() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", 5, "dataset-2")
        for (outcome in listOf(
            WalletDemoIssuanceOutcome.Deferred(listOf("cred-1"), listOf(pending)),
            WalletDemoIssuanceOutcome.Failed("Later target failed", listOf("cred-1"), listOf(pending), failedTargetCount = 1, notAttemptedTargetCount = 2),
        )) {
            val wallet = FakeDemoWallet(preAuthorizedOutcome = outcome)
            val controller = unlockedControllerWith(wallet, this)
            controller.updateOfferUrl("openid-credential-offer://partial")
            controller.previewOffer()
            runCurrent()
            wallet.credentials = listOf(sampleCredential)
            wallet.pendingCredentials = listOf(pending)
            controller.acceptOffer()
            runCurrent()
            assertEquals(listOf(sampleCredential), (controller.state.value.session as WalletSessionState.Ready).credentials)
            assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
            assertEquals(listOf(pending), controller.state.value.deferredCredentials)
            val operation = controller.state.value.operation
            val message = when (operation) {
                is WalletOperationState.Failed -> operation.message
                is WalletOperationState.Succeeded -> operation.message
                else -> error("Expected a completed receive operation")
            }
            assertTrue(message.contains("Saved credentials: 1. Pending targets: 1."))
            if (outcome is WalletDemoIssuanceOutcome.Failed) {
                assertTrue(message.contains("Failed targets: 1. Not attempted: 2."))
            }
            assertNull(controller.state.value.offerPreview)
            assertFalse(controller.state.value.acceptOfferEnabled)
            val reopened = unlockedControllerWith(wallet, this)
            assertEquals(listOf(pending), reopened.state.value.deferredCredentials)
        }
    }

    @Test
    fun continuationRefreshUsesRetainedStateAndResumeKeepsEarlierSavedIds() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", 5)
        val metadata = """{"credentialDisplay":[{"name":"Resident card"}]}"""
        val retained = pending.copy(status = WalletDemoContinuationStatus.AwaitingLocalSave, displayMetadataJson = metadata)
        val wallet = FakeDemoWallet(preAuthorizedOutcome = WalletDemoIssuanceOutcome.Deferred(listOf("cred-1"), listOf(pending)),
            deferredOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-1", "cred-2")))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://partial")
        controller.previewOffer()
        runCurrent()
        wallet.pendingCredentials = listOf(retained)
        wallet.credentials = listOf(sampleCredential)
        controller.acceptOffer()
        runCurrent()
        assertEquals(listOf(retained), controller.state.value.deferredCredentials)
        assertEquals(setOf("pending"), controller.state.value.issuanceReceipt?.pendingIds)
        wallet.credentials += sampleCredential.copy(id = "cred-2")
        controller.resumeDeferredCredential("pending")
        runCurrent()
        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(emptySet(), controller.state.value.issuanceReceipt?.pendingIds)
    }

    @Test
    fun aMissingDeliveryNeedsItsOwnStoredReceiptEvenWithAnotherSavedCard() = runTest {
        val pending = WalletDemoDeferredCredential("delivery", "pid", 5, sessionId = "issuance-session")
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential), pendingCredentials = listOf(pending),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Deferred(listOf(sampleCredential.id), listOf(pending)))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://partial")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        wallet.pendingCredentials = emptyList()
        wallet.deliveryResults = listOf(WalletDemoDeliveryResult("other", listOf("unrelated"), true),
            WalletDemoDeliveryResult(pending.id, emptyList(), false))
        controller.refreshIssuanceStatus()
        runCurrent()
        assertFalse(controller.state.value.receiveCompleted)
        assertEquals(setOf(pending.id), controller.state.value.issuanceReceipt?.pendingIds)
        assertTrue(controller.state.value.deferredCredentials.isEmpty())
        wallet.deliveryResults = listOf(WalletDemoDeliveryResult(pending.id, listOf("second"), true))
        controller.refreshCredentialsFromStore()
        runCurrent()
        assertEquals(listOf(sampleCredential.id, "second"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(setOf("second"), controller.state.value.missingReceivedCredentialIds())
        assertFalse(controller.state.value.receiveCompleted)
        wallet.credentials += sampleCredential.copy(id = "second")
        controller.refreshIssuanceStatus()
        runCurrent()
        assertTrue(controller.state.value.receiveCompleted)
        assertTrue(wallet.resumedDeferredCredentialIds.isEmpty())
    }

    @Test
    fun receiptRequiresALiveMatchingDeliveryBeforeResume() {
        val raw = WalletDemoDeferredCredential("delivery", "pid", 5, status = WalletDemoContinuationStatus.AwaitingIssuer,
            sessionId = "owner", persisted = false)
        val outcome = WalletDemoIssuanceOutcome.Deferred(emptyList(), listOf(raw))
        fun checked(latest: List<WalletDemoDeferredCredential>?) =
            assertIs<WalletDemoIssuanceOutcome.Deferred>(outcome.withContinuations(latest)).credentials.single()
        for (latest in listOf(null, emptyList(), listOf(raw.copy(sessionId = "other")),
            listOf(raw.copy(status = WalletDemoContinuationStatus.Unresolved)))) {
            val item = checked(latest)
            assertFalse(item.status.canResume)
            assertEquals(raw.copy(status = WalletDemoContinuationStatus.Unresolved), item)
        }
        for (status in listOf(WalletDemoContinuationStatus.AwaitingLocalSave, WalletDemoContinuationStatus.AwaitingIssuer)) {
            assertTrue(checked(listOf(raw.copy(status = status))).status.canResume)
        }
    }

    @Test
    fun storeRefreshCoalescesNotificationsUntilOfferPreviewIsReady() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(startIssuanceGate = gate)
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        assertEquals(WalletOperationState.ResolvingOffer, controller.state.value.operation)

        val reads = wallet.listDeferredCalls
        repeat(2) {
            controller.refreshCredentialsFromStore()
            runCurrent()
        }
        assertEquals(reads, wallet.listDeferredCalls)
        wallet.credentials = listOf(sampleCredential)
        wallet.pendingCredentials = listOf(WalletDemoDeferredCredential("pending", "pid", 0,
            status = WalletDemoContinuationStatus.AwaitingIssuer))
        gate.complete(Unit)
        runCurrent()

        val state = controller.state.value
        assertEquals(reads + 1, wallet.listDeferredCalls)
        assertEquals(wallet.credentials, (state.session as WalletSessionState.Ready).credentials)
        assertEquals(wallet.pendingCredentials, state.deferredCredentials)
        assertNotNull(state.offerPreview)
        assertEquals(WalletOperationState.OfferPreview, state.operation)
        assertEquals(1, wallet.startIssuanceCalls)
        assertEquals(0, wallet.receiveCalls)
        assertTrue(wallet.resumedDeferredCredentialIds.isEmpty())
    }

    @Test
    fun storeRefreshReadsAgainIfWalletBecameBusyDuringTheRead() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(startIssuanceGate = gate)
        val controller = unlockedControllerWith(wallet, this)
        val read = CompletableDeferred<Unit>()
        wallet.listDeferredGate = read
        controller.refreshCredentialsFromStore()
        runCurrent()
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        val reads = wallet.listDeferredCalls
        wallet.credentials = listOf(sampleCredential)
        read.complete(Unit)
        runCurrent()
        assertTrue((controller.state.value.session as WalletSessionState.Ready).credentials.isEmpty())

        wallet.credentials = listOf(sampleCredential.copy(id = "newer"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(reads + 1, wallet.listDeferredCalls)
        assertEquals(wallet.credentials, (controller.state.value.session as WalletSessionState.Ready).credentials)
        assertNotNull(controller.state.value.offerPreview)
    }

    @Test
    fun storeRefreshDoesNotFollowTheWalletAcrossLockAndUnlock() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(startIssuanceGate = gate)
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        val reads = wallet.listDeferredCalls
        controller.refreshCredentialsFromStore()
        runCurrent()
        controller.lock()
        controller.updatePin("1234")
        gate.complete(Unit)
        runCurrent()
        assertEquals(WalletAuthState.Unlocked, controller.state.value.auth)
        assertEquals(reads, wallet.listDeferredCalls)
        controller.refreshCredentialsFromStore()
        runCurrent()
        assertEquals(reads + 1, wallet.listDeferredCalls)
    }

    @Test
    fun failedDeliveryLookupSurvivesFailedListingAndLocalRefresh() = runTest {
        val pending = WalletDemoDeferredCredential("live", "pid", 0, status = WalletDemoContinuationStatus.AwaitingIssuer, sessionId = "issuance-session", persisted = false)
        val wallet = FakeDemoWallet(pendingCredentials = listOf(pending), deferredOutcome =
            WalletDemoIssuanceOutcome.Failed("Storage unavailable", kind = WalletDemoIssuanceFailureKind.Storage))
        val controller = unlockedControllerWith(wallet, this)
        wallet.listDeferredError = IllegalStateException("Status unavailable")
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(setOf(pending.id), controller.state.value.issuanceReceipt?.pendingIds)
        assertFalse(controller.state.value.deferredCredentials.single().status.canResume)
        controller.refreshCredentialsFromStore()
        runCurrent()
        assertEquals(setOf(pending.id), controller.state.value.issuanceReceipt?.pendingIds)
        wallet.listDeferredError = null
        wallet.pendingCredentials = listOf(pending.copy(sessionId = "other"))
        controller.refreshIssuanceStatus()
        runCurrent()
        val other = controller.state.value.deferredCredentials.single()
        assertFalse(assertNotNull(controller.state.value.issuanceReceipt).contains(other))
        controller.resumeDeferredCredential(other.id)
        runCurrent()
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
        wallet.pendingCredentials = listOf(pending)
        controller.refreshIssuanceStatus()
        runCurrent()
        assertEquals(listOf(pending), controller.state.value.deferredCredentials)
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
    }

    @Test
    fun uncertainContinuationCannotResumeAndRefreshOnlyReadsLocalState() = runTest {
        for (status in listOf(WalletDemoContinuationStatus.RemoteOutcomeUncertain, WalletDemoContinuationStatus.StorageOutcomeUncertain)) {
            val pending = WalletDemoDeferredCredential("pending", "pid", null, status = status)
            val wallet = FakeDemoWallet(pendingCredentials = listOf(pending))
            val controller = unlockedControllerWith(wallet, this)
            controller.resumeDeferredCredential(pending.id)
            runCurrent()
            assertTrue(wallet.resumedDeferredCredentialIds.isEmpty())
            wallet.pendingCredentials = listOf(pending.copy(status = WalletDemoContinuationStatus.AwaitingLocalSave))
            controller.refreshIssuanceStatus()
            runCurrent()
            assertEquals(WalletDemoContinuationStatus.AwaitingLocalSave, controller.state.value.deferredCredentials.single().status)
            assertTrue(wallet.resumedDeferredCredentialIds.isEmpty())
        }
    }

    @Test
    fun failedStatusReadPreservesUncertainOutcomeAndDoesNotEnableASecondResume() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", null, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val wallet = FakeDemoWallet(pendingCredentials = listOf(pending),
            deferredOutcome = WalletDemoIssuanceOutcome.Failed("Response lost", deferredCredentials = listOf(pending),
                kind = WalletDemoIssuanceFailureKind.RemoteOutcomeUncertain))
        val controller = unlockedControllerWith(wallet, this)
        wallet.listDeferredError = IllegalStateException("Status unavailable")
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(WalletDemoContinuationStatus.RemoteOutcomeUncertain, controller.state.value.deferredCredentials.single().status)
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
        assertTrue(controller.state.value.issuanceReceipt?.problem?.message == "Response lost")
    }

    @Test
    fun deferredFailureReplacesHandleWithLatestIntervalAndPreservesStoredProgress() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val updated = pending.copy(intervalSeconds = 15)
        val wallet = FakeDemoWallet(
            pendingCredentials = listOf(pending),
            deferredOutcome = WalletDemoIssuanceOutcome.Failed("Storage unavailable", listOf("cred-1"), listOf(updated)),
        )
        val controller = unlockedControllerWith(wallet, this)
        wallet.credentials = listOf(sampleCredential)
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(updated), controller.state.value.deferredCredentials)
        assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(listOf(sampleCredential), (controller.state.value.session as WalletSessionState.Ready).credentials)
        assertIs<WalletOperationState.Failed>(controller.state.value.operation)
        controller.selectTab(WalletDemoTab.Receive)
        assertFalse(controller.state.value.isStatusVisible)
        assertEquals("Storage unavailable", controller.state.value.issuanceReceipt?.problem?.message)
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertTrue(controller.state.value.isStatusVisible)
        assertEquals(listOf(pending.id, pending.id), wallet.resumedDeferredCredentialIds)
    }

    @Test
    fun mixedDeferredResumeRefreshesSavedCredentialsAndReportsPendingTargets() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val updated = pending.copy(intervalSeconds = 15)
        val wallet = FakeDemoWallet(pendingCredentials = listOf(pending),
            deferredOutcome = WalletDemoIssuanceOutcome.Deferred(listOf("cred-1"), listOf(updated)))
        val controller = unlockedControllerWith(wallet, this)
        wallet.credentials = listOf(sampleCredential)
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(updated), controller.state.value.deferredCredentials)
        assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(listOf(sampleCredential), (controller.state.value.session as WalletSessionState.Ready).credentials)
        assertEquals("Saved credentials: 1. Pending targets: 1.",
            assertIs<WalletOperationState.Succeeded>(controller.state.value.operation).message)
    }

    @Test
    fun deferredPollingIsSingleFlightAndItsLateResultCannotReplaceANewReceiveFlow() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "pid", 5, status = WalletDemoContinuationStatus.AwaitingIssuer)
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            pendingCredentials = listOf(pending),
            deferredOutcome = WalletDemoIssuanceOutcome.Failed("Old polling failed"),
            deferredGate = gate,
        )
        val controller = unlockedControllerWith(wallet, this)
        controller.resumeDeferredCredential(pending.id)
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf(pending.id), wallet.resumedDeferredCredentialIds)
        controller.startNewReceiveFlow()
        controller.updateOfferUrl("openid-credential-offer://new")
        controller.previewOffer()
        runCurrent()
        val current = controller.state.value
        gate.complete(Unit)
        runCurrent()
        assertEquals(current, controller.state.value)
    }

    @Test
    fun receiveIsSingleFlight() = runTest {
        val resolutionGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(startIssuanceGate = resolutionGate)
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        controller.previewOffer()
        runCurrent()

        assertEquals(1, wallet.startIssuanceCalls)
        assertEquals(WalletOperationState.ResolvingOffer, controller.state.value.operation)

        wallet.credentials = listOf(sampleCredential)
        resolutionGate.complete(Unit)
        runCurrent()
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals(1, wallet.startIssuanceCalls)
        assertEquals(1, wallet.receiveCalls)
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
    }

    @Test
    fun staleOfferResolutionCannotOverwriteIncomingDeepLink() = runTest {
        val resolutionGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            offerResolution = offerPreview(transactionCode = textTransactionCode()),
            startIssuanceGate = resolutionGate,
            ignoreStartIssuanceCancellation = true,
        )
        val controller = unlockedControllerWith(wallet, this)
        val replacementOffer = "openid-credential-offer://replacement"

        controller.updateOfferUrl("openid-credential-offer://original")
        controller.previewOffer()
        runCurrent()
        controller.handleDeepLink(replacementOffer)
        resolutionGate.complete(Unit)
        runCurrent()

        val state = controller.state.value
        assertEquals(replacementOffer, state.requestDrafts.offerUrl)
        assertEquals(null, state.offerPreview)
        assertEquals(WalletOperationState.Idle, state.operation)
        assertEquals(0, wallet.receiveCalls)
    }

    @Test
    fun staleOfferResolutionFailureCannotOverwriteIncomingDeepLink() = runTest {
        val resolutionGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            startIssuanceGate = resolutionGate,
            ignoreStartIssuanceCancellation = true,
            startIssuanceError = IllegalStateException("stale failure"),
        )
        val controller = unlockedControllerWith(wallet, this)
        val replacementOffer = "openid-credential-offer://replacement"

        controller.updateOfferUrl("openid-credential-offer://original")
        controller.previewOffer()
        runCurrent()
        controller.handleDeepLink(replacementOffer)
        resolutionGate.complete(Unit)
        runCurrent()

        val state = controller.state.value
        assertEquals(replacementOffer, state.requestDrafts.offerUrl)
        assertEquals(WalletOperationState.Idle, state.operation)
        assertFalse(state.isError)
    }

    @Test
    fun lockCancelsOfferResolutionAndInvalidatesReceiveFlow() = runTest {
        val resolutionGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            startIssuanceGate = resolutionGate,
            ignoreStartIssuanceCancellation = true,
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        val resetKeyBeforeLock = controller.state.value.receiveNavigationResetKey

        controller.lock()
        resolutionGate.complete(Unit)
        runCurrent()

        val state = controller.state.value
        assertTrue(state.auth is WalletAuthState.Login)
        assertEquals(WalletOperationState.Idle, state.operation)
        assertEquals(resetKeyBeforeLock + 1, state.receiveNavigationResetKey)
        assertEquals(0, wallet.receiveCalls)
        assertFalse(state.receiveCompleted)
        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
    }

    @Test
    fun lockCancelsIssuanceAndClearsTransactionCode() = runTest {
        val receiveGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            offerResolution = offerPreview(transactionCode = textTransactionCode()),
            receiveGate = receiveGate,
            ignoreReceiveCancellation = true,
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.updateTxCode("123456")
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.receiveCalls)

        controller.lock()
        wallet.credentials = listOf(sampleCredential)
        receiveGate.complete(Unit)
        runCurrent()

        val state = controller.state.value
        assertTrue(state.auth is WalletAuthState.Login)
        assertEquals("", state.requestDrafts.txCode)
        assertEquals(WalletOperationState.Idle, state.operation)
        assertEquals(emptyList(), state.lastReceivedCredentialIds)
        assertFalse(state.receiveCompleted)
    }

    @Test
    fun lockCancelsIssuanceAndDiscardsPresentationPreview() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        controller.lock()
        runCurrent()

        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
        assertEquals(listOf(presentationPreviewHandle), wallet.discardedPresentationPreviewHandles)
        assertEquals(null, controller.state.value.offerPreview)
        assertEquals(null, controller.state.value.presentationPreview)
    }

    @Test
    fun presentationDeepLinkCancelsActiveIssuance() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl("openid-credential-offer://issuer.example")
        controller.previewOffer()
        runCurrent()
        val receiveResetKey = controller.state.value.receiveNavigationResetKey

        controller.handleDeepLink("openid4vp://verifier.example")
        runCurrent()

        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
        assertEquals(null, controller.state.value.offerPreview)
        assertEquals(receiveResetKey + 1, controller.state.value.receiveNavigationResetKey)
        assertEquals("", controller.state.value.requestDrafts.txCode)
        assertEquals(WalletDemoTab.Present, controller.state.value.selectedTab)
    }

    @Test
    fun presentationPreviewSubmitRejectAndDismissUseSelectedHandle() = runTest {
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(
                WalletDemoPresentationCredentialOption(
                    queryId = "pid",
                    credentialId = "cred-1",
                    label = "Example Credential",
                    issuer = "Example Issuer",
                    format = "jwt_vc_json",
                    credentialDataJson = "{}",
                    disclosures = listOf(
                        WalletDemoPresentationDisclosure(
                            label = "given_name",
                            valueJson = "\"Ada\"",
                            displayValue = "Ada",
                            selectivelyDisclosable = true,
                        )
                    ),
                )
            ),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        val reviewedState = controller.state.value
        controller.togglePresentationCredential(WalletDemoPresentationCredentialSelection("pid", "unknown"))
        controller.togglePresentationDisclosures(setOf(WalletDemoPresentationDisclosureSelection("pid", "cred-1", "unknown")))
        assertEquals(reviewedState, controller.state.value)
        assertEquals(preview, controller.state.value.presentationPreview)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        assertEquals("Review presentation request", controller.state.value.statusText)
        assertEquals(setOf(WalletDemoPresentationCredentialSelection("pid", "cred-1")), controller.state.value.selectedPresentationCredentialOptions)

        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(listOf(WalletDemoPresentationCredentialSelection("pid", "cred-1")), wallet.submittedCredentialOptions)
        assertEquals(
            WalletOperationState.Succeeded("Presentation sent", WalletDemoTab.Present),
            controller.state.value.operation,
        )

        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        controller.cancelPresentationReview()
        runCurrent()

        assertEquals(
            WalletOperationState.Succeeded("Presentation review cancelled", WalletDemoTab.Present),
            controller.state.value.operation,
        )
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertEquals(emptySet(), controller.state.value.selectedPresentationDisclosureOptions)
        assertEquals(listOf(presentationPreviewHandle), wallet.discardedPresentationPreviewHandles)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        controller.rejectPresentation()
        runCurrent()

        assertEquals(listOf(presentationPreviewHandle), wallet.rejectedPresentationPreviewHandles)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(
            WalletOperationState.Succeeded("Presentation rejected", WalletDemoTab.Present),
            controller.state.value.operation,
        )
    }

    @Test
    fun presentationPreviewIsSingleFlight() = runTest {
        val previewGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            credentials = listOf(sampleCredential),
            presentationPreviewGate = previewGate,
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        controller.previewPresentation()
        runCurrent()

        assertEquals(1, wallet.previewPresentationCalls)
        assertEquals(WalletOperationState.ResolvingPresentation, controller.state.value.operation)

        previewGate.complete(Unit)
        runCurrent()
        controller.previewPresentation()
        runCurrent()

        assertEquals(1, wallet.previewPresentationCalls)
        assertEquals(presentationPreviewHandle, controller.state.value.presentationPreview?.previewHandle)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
    }

    @Test
    fun presentationActionsAreSingleFlightAndCannotOverwriteLock() = runTest {
        val submitGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            credentials = listOf(sampleCredential),
            presentationSubmitGate = submitGate,
            ignorePresentationSubmitCancellation = true,
            presentationPreview = WalletDemoPresentationPreview(
                previewHandle = presentationPreviewHandle,
                verifierMetadata = null,
                clientId = null,
                responseEncryption = WalletDemoResponseEncryption.NotRequired,
                credentialOptions = listOf(
                    WalletDemoPresentationCredentialOption(
                        queryId = "pid",
                        credentialId = sampleCredential.id,
                        label = sampleCredential.label,
                        issuer = sampleCredential.issuer.orEmpty(),
                        format = sampleCredential.format,
                        credentialDataJson = sampleCredential.credentialDataJson.orEmpty(),
                        disclosures = emptyList(),
                    )
                ),
            ),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        controller.submitReviewedPresentation()
        controller.submitReviewedPresentation()
        controller.rejectPresentation()
        runCurrent()

        assertEquals(1, wallet.submitPresentationCalls)
        assertEquals(emptyList(), wallet.rejectedPresentationPreviewHandles)
        assertEquals(WalletOperationState.Presenting, controller.state.value.operation)

        controller.lock()
        submitGate.complete(Unit)
        runCurrent()

        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(1, wallet.submitPresentationCalls)
    }

    @Test
    fun regularPresentationWaitsForEffectiveClaimsAndSubmitsTheDisplayedSelection() = runTest {
        var preparations = 0
        val submittedReviews = mutableListOf<Int>()
        val gate = CompletableDeferred<Unit>()
        var submittedSelection: List<WalletDemoPresentationCredentialSelection>? = null
        val option = WalletDemoPresentationCredentialOption("pid", "card", label = "Identity", issuer = "Issuer",
            format = "dc+sd-jwt", credentialDataJson = "{}", disclosures = emptyList())
        val base = FakeDemoWallet(presentationPreview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle, responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = null, clientId = null, credentialOptions = listOf(option)))
        val wallet = object : DemoWallet by base {
            override val supportsClaimReview = true
            override suspend fun reviewPresentation(
                previewHandle: WalletDemoPresentationPreviewHandle,
                selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
                selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>, did: String?,
            ): WalletDemoPreparedClaimReview {
                gate.await()
                val revision = ++preparations
                val retained = WalletDemoRetainedPresentation(WalletDemoCredentialStatuses()) {
                    submittedReviews += revision
                    if (revision == 1) throw WalletDemoStatusReviewChanged()
                    submittedSelection = selectedCredentialOptions
                    WalletDemoOperationResult.Success("Shared")
                }
                return WalletDemoPreparedClaimReview(listOf(WalletDemoCredentialClaims("pid", "card",
                    "dc+sd-jwt", "{}", false, listOf(WalletDemoClaimLocation("[]", "[]", emptyList(), true)))), retained)
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation(); runCurrent()
        assertIs<WalletDemoClaimReview.Loading>(controller.state.value.claimReview)
        controller.submitReviewedPresentation(); runCurrent()
        assertNull(submittedSelection)
        assertEquals(0, base.submitPresentationCalls)
        gate.complete(Unit)
        controller.state.first { it.claimReview is WalletDemoClaimReview.Ready }
        controller.submitReviewedPresentation(); runCurrent()
        controller.state.first { preparations == 2 && it.claimReview is WalletDemoClaimReview.Ready }
        assertEquals(listOf(1), submittedReviews)
        assertNull(submittedSelection)
        controller.submitReviewedPresentation(); runCurrent()
        assertEquals(listOf(1, 2), submittedReviews)
        assertEquals(listOf(option.selection), submittedSelection)
        assertEquals(0, base.submitPresentationCalls)
        assertNull(controller.state.value.presentationPreview)
        assertIs<WalletDemoClaimReview.Legacy>(controller.state.value.claimReview)
    }

    @Test
    fun lockSuppressesLatePaymentInstructionsAndLoadingCannotSubmit() = runTest {
        val gate = CompletableDeferred<Unit>()
        var preparations = 0
        val base = FakeDemoWallet(presentationPreview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle, responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = null, clientId = null, requiresPaymentConsent = true,
            credentialOptions = listOf(WalletDemoPresentationCredentialOption(
                queryId = "payment", credentialId = "card", label = "Card", issuer = "Issuer",
                format = "dc+sd-jwt", credentialDataJson = "{}", disclosures = emptyList()))))
        val wallet = object : DemoWallet by base {
            override suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult {
                val result = base.previewPresentation(requestUrl) as WalletDemoPresentationPreviewResult.Ready
                return WalletDemoPresentationPreviewResult.Ready(result.preview.copy(requiresPaymentConsent = true))
            }
            override suspend fun preparePaymentConsent(
                previewHandle: WalletDemoPresentationPreviewHandle,
                selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
                selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
                did: String?,
            ): WalletDemoPaymentConsent = withContext(NonCancellable) {
                preparations++
                gate.await()
                WalletDemoPaymentConsent("late", "en", null, null, "Pay", null, true, emptyList())
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        assertEquals(1, preparations)
        assertEquals(WalletDemoPaymentReview.Loading, controller.state.value.paymentReview)
        controller.submitReviewedPresentation()
        runCurrent()
        assertEquals(0, base.submitPresentationCalls)
        controller.lock()
        gate.complete(Unit)
        runCurrent()
        assertEquals(WalletDemoPaymentReview.NotRequired, controller.state.value.paymentReview)
        assertNull(controller.state.value.presentationPreview)
    }

    @Test
    fun unreadableStatusDiscardsTheNewlyAcquiredPreview() = runTest {
        val base = FakeDemoWallet(credentials = listOf(sampleCredential))
        val wallet = object : DemoWallet by base {
            override suspend fun credentialStatusSnapshot(): WalletDemoCredentialStatuses {
                check(base.previewPresentationCalls == 0) { "Status is unavailable" }
                return base.credentialStatusSnapshot()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertIs<WalletOperationState.Failed>(controller.state.value.operation)
        assertNull(controller.state.value.presentationPreview)
        assertEquals(listOf(presentationPreviewHandle), base.discardedPresentationPreviewHandles)
    }

    @Test
    fun lockDiscardsPresentationPreviewResolvedAfterCancellation() = runTest {
        val previewGate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(
            credentials = listOf(sampleCredential),
            presentationPreviewGate = previewGate,
            ignorePresentationPreviewCancellation = true,
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        val resetKeyBeforeLock = controller.state.value.presentationNavigationResetKey

        controller.lock()
        previewGate.complete(Unit)
        runCurrent()

        assertEquals(resetKeyBeforeLock + 1, controller.state.value.presentationNavigationResetKey)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        assertEquals(listOf(presentationPreviewHandle), wallet.discardedPresentationPreviewHandles)
    }

    @Test
    fun presentationDisclosureSelectionDefaultsOffAndSubmitsSelectedPaths() = runTest {
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(
                WalletDemoPresentationCredentialOption(
                    queryId = "pid",
                    credentialId = "cred-1",
                    label = "PID",
                    issuer = "Example Issuer",
                    format = "vc+sd-jwt",
                    credentialDataJson = "{}",
                    disclosures = listOf(
                        WalletDemoPresentationDisclosure(
                            label = "Given name",
                            path = "$.given_name",
                            valueJson = "\"Ada\"",
                            displayValue = "Ada",
                            selectivelyDisclosable = true,
                        ),
                        WalletDemoPresentationDisclosure(
                            label = "Family name",
                            path = "$.family_name",
                            valueJson = "\"Lovelace\"",
                            displayValue = "Lovelace",
                            selectivelyDisclosable = true,
                        ),
                        WalletDemoPresentationDisclosure(
                            label = "Age over 18",
                            path = "$.age_over_18",
                            valueJson = "true",
                            displayValue = "true",
                            selectivelyDisclosable = true,
                            required = true,
                            selectable = false,
                        ),
                        WalletDemoPresentationDisclosure(
                            label = "Credential type",
                            path = "$.vct",
                            valueJson = "\"PID\"",
                            displayValue = "PID",
                            selectivelyDisclosable = false,
                        ),
                    ),
                )
            ),
            credentialRequirements = listOf(WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        val givenName = WalletDemoPresentationDisclosureSelection("pid", "cred-1", "$.given_name")
        val familyName = WalletDemoPresentationDisclosureSelection("pid", "cred-1", "$.family_name")
        val ageOver18 = WalletDemoPresentationDisclosureSelection("pid", "cred-1", "$.age_over_18")
        assertEquals(emptySet(), controller.state.value.selectedPresentationDisclosureOptions)
        assertFalse(givenName in controller.state.value.selectedPresentationDisclosureOptions)
        assertFalse(familyName in controller.state.value.selectedPresentationDisclosureOptions)
        assertFalse(ageOver18 in controller.state.value.selectedPresentationDisclosureOptions)

        controller.updatePresentationRequestUrl("openid4vp://other")

        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertEquals(emptySet(), controller.state.value.selectedPresentationDisclosureOptions)

        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        controller.togglePresentationDisclosures(setOf(familyName))
        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(listOf(WalletDemoPresentationCredentialSelection("pid", "cred-1")), wallet.submittedCredentialOptions)
        assertEquals(listOf(familyName), wallet.submittedDisclosureOptions)
    }

    @Test
    fun presentationCredentialOptionsWithSameCredentialIdToggleIndependently() = runTest {
        val first = WalletDemoPresentationCredentialOption(
            queryId = "identity",
            credentialId = "cred-1",
            label = "PID identity",
            issuer = "Example Issuer",
            format = "jwt_vc_json",
            credentialDataJson = "{}",
            disclosures = emptyList(),
        )
        val second = first.copy(queryId = "age", label = "PID age")
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(first, second),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("identity", "age")))
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(first.selection, second.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())

        controller.togglePresentationCredential(first.selection)
        assertFalse(controller.state.value.presentationCredentialSelectionComplete())
        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(null, wallet.submittedCredentialOptions)
        assertEquals(
            WalletOperationState.Failed(
                "Present failed: select a credential for every requested credential",
                WalletDemoTab.Present,
            ),
            controller.state.value.operation,
        )

        controller.togglePresentationCredential(first.selection)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())
        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(setOf(first.selection, second.selection), wallet.submittedCredentialOptions?.toSet())
    }

    @Test
    fun presentationPreviewSelectsOneCredentialOptionPerQuery() = runTest {
        val first = WalletDemoPresentationCredentialOption(
            queryId = "pid",
            credentialId = "cred-1",
            label = "PID one",
            issuer = "Example Issuer",
            format = "jwt_vc_json",
            credentialDataJson = "{}",
            disclosures = emptyList(),
        )
        val second = first.copy(credentialId = "cred-2", label = "PID two")
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(first, second),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(first.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())

        controller.togglePresentationCredential(second.selection)

        assertEquals(setOf(second.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())

        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(listOf(second.selection), wallet.submittedCredentialOptions)
    }

    @Test
    fun presentationPreviewCanSelectMultipleCredentialsForOneQueryWhenAllowed() = runTest {
        val firstDisclosure = WalletDemoPresentationDisclosureSelection("pid", "cred-1", "$.given_name")
        val secondDisclosure = WalletDemoPresentationDisclosureSelection("pid", "cred-2", "$.given_name")
        val first = WalletDemoPresentationCredentialOption(
            queryId = "pid",
            credentialId = "cred-1",
            multiple = true,
            label = "PID one",
            issuer = "Example Issuer",
            format = "vc+sd-jwt",
            credentialDataJson = "{}",
            disclosures = listOf(
                WalletDemoPresentationDisclosure(
                    label = "Given name",
                    path = firstDisclosure.path,
                    valueJson = "\"Ada\"",
                    displayValue = "Ada",
                    selectivelyDisclosable = true,
                )
            ),
        )
        val second = first.copy(
            credentialId = "cred-2",
            label = "PID two",
            disclosures = listOf(
                WalletDemoPresentationDisclosure(
                    label = "Given name",
                    path = secondDisclosure.path,
                    valueJson = "\"Grace\"",
                    displayValue = "Grace",
                    selectivelyDisclosable = true,
                )
            ),
        )
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(first, second),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(first.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertEquals(emptySet(), controller.state.value.selectedPresentationDisclosureOptions)

        controller.togglePresentationDisclosures(setOf(firstDisclosure))

        assertEquals(setOf(firstDisclosure), controller.state.value.selectedPresentationDisclosureOptions)

        controller.togglePresentationCredential(second.selection)

        assertEquals(
            setOf(first.selection, second.selection),
            controller.state.value.selectedPresentationCredentialOptions,
        )
        assertEquals(setOf(firstDisclosure), controller.state.value.selectedPresentationDisclosureOptions)
        assertFalse(secondDisclosure in controller.state.value.selectedPresentationDisclosureOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())

        controller.togglePresentationDisclosures(setOf(secondDisclosure))
        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(setOf(first.selection, second.selection), wallet.submittedCredentialOptions?.toSet())
        assertEquals(setOf(firstDisclosure, secondDisclosure), wallet.submittedDisclosureOptions?.toSet())
    }

    @Test
    fun presentationPreviewSelectsFirstSatisfiableRequirementAlternativeOnly() = runTest {
        val mdl = WalletDemoPresentationCredentialOption(
            queryId = "mdl-id",
            credentialId = "cred-1",
            label = "mDL",
            issuer = "Example Issuer",
            format = "mso_mdoc",
            credentialDataJson = "{}",
            disclosures = emptyList(),
        )
        val photoId = mdl.copy(queryId = "photo-id", credentialId = "cred-2", label = "Photo ID")
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(mdl, photoId),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("mdl-id"), listOf("photo-id")))
            ),
        )
        val controller = unlockedControllerWith(FakeDemoWallet(presentationPreview = preview), this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(mdl.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())
    }

    @Test
    fun presentationSelectionRequiresNonEmptySelectionWhenRequirementsAreEmpty() = runTest {
        val option = WalletDemoPresentationCredentialOption(
            queryId = "optional-address",
            credentialId = "cred-1",
            label = "Address",
            issuer = "Example Issuer",
            format = "jwt_vc_json",
            credentialDataJson = "{}",
            disclosures = emptyList(),
        )
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(option),
            credentialRequirements = emptyList(),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(option.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertTrue(controller.state.value.presentationCredentialSelectionComplete())

        controller.togglePresentationCredential(option.selection)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertFalse(controller.state.value.presentationCredentialSelectionComplete())

        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(null, wallet.submittedCredentialOptions)
        assertEquals(
            WalletOperationState.Failed(
                "Present failed: select a credential for every requested credential",
                WalletDemoTab.Present,
            ),
            controller.state.value.operation,
        )
    }

    @Test
    fun presentationCredentialSelectionRequiresQueriesWithoutVisibleOptions() = runTest {
        val option = WalletDemoPresentationCredentialOption(
            queryId = "identity",
            credentialId = "cred-1",
            label = "PID identity",
            issuer = "Example Issuer",
            format = "jwt_vc_json",
            credentialDataJson = "{}",
            disclosures = emptyList(),
        )
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(option),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(
                    options = listOf(listOf("identity", "age"))
                )
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()

        assertEquals(setOf(option.selection), controller.state.value.selectedPresentationCredentialOptions)
        assertFalse(controller.state.value.presentationCredentialSelectionComplete())

        controller.submitReviewedPresentation()
        runCurrent()

        assertEquals(null, wallet.submittedCredentialOptions)
        assertEquals(
            WalletOperationState.Failed(
                "Present failed: select a credential for every requested credential",
                WalletDemoTab.Present,
            ),
            controller.state.value.operation,
        )
    }

    @Test
    fun presentationReviewIgnoresBlankRequestUrl() = runTest {
        val wallet = FakeDemoWallet()
        val controller = unlockedControllerWith(wallet, this)

        controller.updatePresentationRequestUrl("   ")
        controller.previewPresentation()
        runCurrent()

        assertEquals(null, wallet.previewedRequestUrl)
        assertEquals(null, wallet.submittedPreviewHandle)
        assertEquals("Wallet ready", controller.state.value.statusText)
    }

    @Test
    fun resolvedHttpsOfferUsesTheSamePendingRequestAndPreservesItsDraft() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = unlockedControllerWith(wallet, this)
        val url = "https://issuer.example/offer?credential_offer_uri=https%3A%2F%2Fissuer.example%2Foffer%2F1"
        controller.openResolvedLink(url, WalletLinkKind.Offer)
        repeat(2) { controller.prepareExternalFlow(); runCurrent() }
        assertEquals(1, wallet.startIssuanceCalls)
        val preview = controller.state.value.offerPreview!!
        val configuration = preview.offeredCredentials.first().configurationId
        controller.updateIssuanceCopies(configuration, 0)
        controller.updateTxCode("1234")
        controller.openResolvedLink(url, WalletLinkKind.Offer)
        controller.prepareExternalFlow()
        runCurrent()
        assertEquals(preview, controller.state.value.offerPreview)
        assertEquals(0, controller.state.value.issuanceCopyCounts[configuration])
        assertEquals("1234", controller.state.value.requestDrafts.txCode)
        assertEquals(1, wallet.startIssuanceCalls)
        assertTrue(controller.closeExternalFlow())
        assertEquals(WalletDemoTab.Credentials, controller.state.value.selectedTab)
        assertEquals(null, controller.state.value.externalFlow)
    }

    @Test
    fun externalEntryCannotReplaceAnotherMobileFlow() = runTest {
        var available = false
        val controller = WalletDemoController(FakeDemoWallet(), InMemoryDemoPinStore(),
            canOpenExternalRequest = { available }, scope = backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        controller.handleDeepLink("openid4vp://external")
        assertEquals(null, controller.state.value.externalFlow)
        assertTrue(controller.state.value.incomingLinkNotice != null)
        available = true
        controller.dismissIncomingLinkNotice()
        controller.handleDeepLink("openid4vp://external")
        assertTrue(controller.state.value.externalFlow is WalletExternalFlow.Pending)
    }

    @Test
    fun callbackWithoutOriginalSessionExplainsRecoveryWithoutReplayingAnOffer() = runTest {
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this)
        controller.handleDeepLink("openid://callback?code=orphan&state=lost")
        assertTrue(controller.state.value.externalFlow is WalletExternalFlow.UnavailableCallback)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        controller.prepareExternalFlow()
        runCurrent()
        assertEquals(0, wallet.startIssuanceCalls)
        assertEquals(0, wallet.receiveCalls)
        assertTrue(controller.closeExternalFlow())
    }

    @Test
    fun externalOfferWaitsForUnlockPreparesOnceAndKeepsReceiptUntilClosed() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential))
        val controller = controllerWith(wallet, this)
        val url = "openid-credential-offer://external"
        controller.handleDeepLink(url)
        controller.prepareExternalFlow()
        runCurrent()
        assertEquals(0, wallet.startIssuanceCalls)
        assertTrue(controller.state.value.externalFlow is WalletExternalFlow.Pending)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        runCurrent()
        repeat(2) { controller.prepareExternalFlow(); runCurrent() }
        controller.handleDeepLink(url)
        controller.prepareExternalFlow()
        runCurrent()
        assertEquals(1, wallet.startIssuanceCalls)
        assertEquals(0, wallet.receiveCalls)
        controller.acceptOffer()
        runCurrent()
        assertEquals(1, wallet.receiveCalls)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
        assertTrue(controller.state.value.issuanceReceipt != null)
        assertTrue(controller.closeExternalFlow())
        assertFalse(controller.closeExternalFlow())
        assertEquals(WalletDemoTab.Credentials, controller.state.value.selectedTab)
    }

    @Test
    fun incomingLinkAndDismissCannotInterruptReceiving() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential), receiveGate = gate)
        val controller = unlockedControllerWith(wallet, this)
        val url = "openid-credential-offer://external"
        controller.handleDeepLink(url)
        controller.prepareExternalFlow()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        assertEquals(WalletOperationState.Receiving, controller.state.value.operation)
        assertFalse(controller.closeExternalFlow())
        controller.openResolvedLink("https://verifier.example/request", WalletLinkKind.Presentation)
        assertEquals(url, controller.state.value.externalFlow?.url)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertTrue(controller.state.value.incomingLinkNotice != null)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, wallet.receiveCalls)
        assertTrue(controller.state.value.issuanceReceipt != null)
        assertTrue(controller.closeExternalFlow())
    }

    @Test
    fun closingExternalPreviewDiscardsLateResolutionWithoutReceiving() = runTest {
        val gate = CompletableDeferred<Unit>()
        val wallet = FakeDemoWallet(startIssuanceGate = gate, ignoreStartIssuanceCancellation = true)
        val controller = unlockedControllerWith(wallet, this)
        controller.handleDeepLink("openid-credential-offer://external")
        controller.prepareExternalFlow()
        runCurrent()
        assertTrue(controller.closeExternalFlow())
        gate.complete(Unit)
        runCurrent()
        assertEquals(null, controller.state.value.offerPreview)
        assertEquals(null, controller.state.value.externalFlow)
        assertEquals(0, wallet.receiveCalls)
        assertEquals(listOf("issuance-session"), wallet.cancelledIssuanceSessionIds)
    }

    @Test
    fun handleDeepLinkRoutesCredentialOffersAndPresentationRequests() = runTest {
        for (scheme in listOf("openid4vp", "eu-eaap", "haip-vp")) {
            val controller = controllerWith(FakeDemoWallet(), this)
            val offerUrl = "openid-credential-offer://example"
            val presentationUrl = "$scheme://example"

            controller.handleDeepLink(offerUrl)
            assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
            controller.handleDeepLink(presentationUrl)
            assertEquals(WalletDemoTab.Present, controller.state.value.selectedTab)
            controller.handleDeepLink("https://example.com/ignored")

            assertEquals("", controller.state.value.requestDrafts.offerUrl)
            assertEquals(presentationUrl, controller.state.value.requestDrafts.presentationRequestUrl)
        }
    }

    @Test
    fun handleDeepLinkResetsCompletedReceiveAndPresentationState() = runTest {
        val offerUrl = "openid-credential-offer://example"
        val presentationUrl = "openid4vp://example"
        val wallet = FakeDemoWallet(
            credentials = listOf(sampleCredential),
            presentationPreview = WalletDemoPresentationPreview(
                previewHandle = presentationPreviewHandle,
                responseEncryption = WalletDemoResponseEncryption.NotRequired,
                verifierMetadata = verifierMetadata("Example Verifier"),
                clientId = "https://verifier.example",
                credentialOptions = listOf(
                    WalletDemoPresentationCredentialOption(
                        queryId = "pid",
                        credentialId = "cred-1",
                        label = "Example Credential",
                        issuer = "Example Issuer",
                        format = "jwt_vc_json",
                        credentialDataJson = "{}",
                        disclosures = emptyList(),
                    )
                ),
                credentialRequirements = listOf(
                    WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))
                ),
            )
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.updateOfferUrl(offerUrl)
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)

        controller.updatePresentationRequestUrl(presentationUrl)
        controller.previewPresentation()
        runCurrent()
        controller.submitReviewedPresentation()
        runCurrent()
        assertTrue(controller.state.value.presentationCompleted)
        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)

        val presentationResetKeyBeforeOfferLink = controller.state.value.presentationNavigationResetKey
        controller.handleDeepLink(offerUrl)

        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals(offerUrl, controller.state.value.requestDrafts.offerUrl)
        assertEquals(2, controller.state.value.receiveNavigationResetKey)
        assertEquals(presentationResetKeyBeforeOfferLink + 1, controller.state.value.presentationNavigationResetKey)
        assertEquals(emptyList(), controller.state.value.lastReceivedCredentialIds)
        assertFalse(controller.state.value.receiveCompleted)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertTrue(controller.state.value.receiveActionEnabled)
        assertEquals("Wallet ready", controller.state.value.statusText)

        val presentationResetKeyBeforePresentationLink = controller.state.value.presentationNavigationResetKey
        val receiveResetKeyBeforePresentationLink = controller.state.value.receiveNavigationResetKey
        controller.handleDeepLink(presentationUrl)

        assertEquals(WalletDemoTab.Present, controller.state.value.selectedTab)
        assertEquals(presentationUrl, controller.state.value.requestDrafts.presentationRequestUrl)
        assertEquals(receiveResetKeyBeforePresentationLink + 1, controller.state.value.receiveNavigationResetKey)
        assertEquals(presentationResetKeyBeforePresentationLink + 1, controller.state.value.presentationNavigationResetKey)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertFalse(controller.state.value.presentationCompleted)
        assertEquals(WalletOperationState.Idle, controller.state.value.operation)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)
        assertTrue(controller.state.value.presentationPreviewActionEnabled)
        assertEquals("Wallet ready", controller.state.value.statusText)

        controller.handleDeepLink(presentationUrl)

        // Duplicate delivery preserves the same external request and its review.
        assertEquals(receiveResetKeyBeforePresentationLink + 1, controller.state.value.receiveNavigationResetKey)
        assertEquals(presentationResetKeyBeforePresentationLink + 1, controller.state.value.presentationNavigationResetKey)
    }

    @Test
    fun receiveCompletionTracksReceivedCredentialsAndCanStartNewFlow() = runTest {
        val wallet = FakeDemoWallet(receivedCredentialIds = listOf("cred-1"))
        val controller = unlockedControllerWith(wallet, this)

        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertFalse(controller.state.value.receiveActionEnabled)

        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://example")
        assertTrue(controller.state.value.receiveActionEnabled)

        wallet.credentials = listOf(sampleCredential)
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertTrue(controller.state.value.receiveCompleted)
        assertNotNull(controller.state.value.issuanceReceipt)
        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertFalse(controller.state.value.receiveActionEnabled)
        assertEquals(listOf("cred-1"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals("", controller.state.value.requestDrafts.offerUrl)
        assertEquals("Received 1 credential(s)", controller.state.value.statusText)

        controller.selectTab(WalletDemoTab.Receive)
        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertEquals("", controller.state.value.requestDrafts.offerUrl)
        assertFalse(controller.state.value.receiveActionEnabled)
    }

    @Test
    fun receiveCompletionDerivesNewCredentialsWhenWalletReturnsNoIds() = runTest {
        val existingCredential = sampleCredential.copy(id = "old-cred", label = "Existing Credential")
        val newCredential = sampleCredential.copy(id = "new-cred", label = "New Credential")
        val wallet = FakeDemoWallet(credentials = listOf(existingCredential), receivedCredentialIds = emptyList())
        val controller = unlockedControllerWith(wallet, this)

        wallet.credentials = listOf(existingCredential, newCredential)
        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertTrue(controller.state.value.receiveCompleted)
        assertEquals(WalletDemoTab.Receive, controller.state.value.selectedTab)
        assertEquals(listOf("new-cred"), controller.state.value.lastReceivedCredentialIds)
        assertEquals("Received 1 credential(s)", controller.state.value.statusText)
        assertEquals(listOf(newCredential), controller.state.value.receivedCredentials())
    }

    @Test
    fun receiveDoesNotCompleteWhenNoDisplayableCredentialIsAvailable() = runTest {
        val wallet = FakeDemoWallet(credentials = emptyList(), receivedCredentialIds = listOf("missing-cred"))
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Receive)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertFalse(controller.state.value.receiveCompleted)
        assertEquals(listOf("missing-cred"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(setOf("missing-cred"), controller.state.value.missingReceivedCredentialIds())
        assertNotNull(controller.state.value.issuanceReceipt)
        assertTrue(controller.state.value.receiveUrlEntryEnabled)
        assertEquals(
            WalletOperationState.Succeeded(
                "Received 1 credential(s)",
                WalletDemoTab.Receive,
            ),
            controller.state.value.operation,
        )
        assertEquals(
            "Received 1 credential(s)",
            controller.state.value.statusText,
        )
    }

    @Test
    fun incompleteSavedReceiptKeepsAllIdsAndRefreshesWithoutRepeatingIssuance() = runTest {
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-1", "cred-2", "cred-2")))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()

        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(setOf("cred-2"), controller.state.value.missingReceivedCredentialIds())
        assertFalse(controller.state.value.receiveCompleted)
        assertFalse(controller.state.value.issuanceReceiptComplete())
        assertNull(controller.state.value.offerPreview)
        val issuanceCalls = wallet.receiveCalls
        controller.refreshIssuanceStatus()
        runCurrent()
        assertFalse(controller.state.value.issuanceReceiptComplete())

        wallet.credentials = listOf(sampleCredential, sampleCredential.copy(id = "cred-2"))
        controller.refreshIssuanceStatus()
        runCurrent()
        assertTrue(controller.state.value.receiveCompleted)
        assertTrue(controller.state.value.issuanceReceiptComplete())
        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.receivedCredentials().map { it.id })
        assertEquals(issuanceCalls, wallet.receiveCalls)
    }

    @Test
    fun failedPostIssuanceReadRetainsTheConfirmedReceiptForLocalRefresh() = runTest {
        val delegate = FakeDemoWallet(credentials = listOf(sampleCredential, sampleCredential.copy(id = "cred-2")),
            receivedCredentialIds = listOf("cred-1", "cred-2"))
        var failRead = false
        val wallet = object : DemoWallet by delegate {
            override suspend fun credential(id: String): WalletDemoCredential? {
                check(!failRead || id != "cred-1") { "Unreadable row" }
                return delegate.credential(id)
            }

            override suspend fun listCredentialSummaries(): List<WalletDemoCredential> {
                check(!failRead) { "Storage read unavailable" }
                return delegate.listCredentialSummaries()
            }
        }
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        failRead = true
        controller.acceptOffer()
        runCurrent()
        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.lastReceivedCredentialIds)
        assertEquals(listOf("cred-2"), controller.state.value.receivedCredentials().map { it.id })
        assertNotNull(controller.state.value.issuanceReceipt?.detailsError)
        assertFalse(controller.state.value.receiveCompleted)
        assertFalse(controller.state.value.issuanceReceiptComplete())
        assertNull(controller.state.value.offerPreview)
        failRead = false
        controller.refreshIssuanceStatus()
        runCurrent()
        assertNull(controller.state.value.issuanceReceipt?.detailsError)
        assertTrue(controller.state.value.issuanceReceiptComplete())
    }

    @Test
    fun resumedBatchCannotCompleteWithOnlySomeConfirmedDetails() = runTest {
        val pending = WalletDemoDeferredCredential("pending", "ExampleCredential", null, status = WalletDemoContinuationStatus.AwaitingLocalSave)
        val wallet = FakeDemoWallet(credentials = listOf(sampleCredential), pendingCredentials = listOf(pending),
            preAuthorizedOutcome = WalletDemoIssuanceOutcome.Deferred(emptyList(), listOf(pending)),
            deferredOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-1", "cred-2")))
        val controller = unlockedControllerWith(wallet, this)
        controller.updateOfferUrl("openid-credential-offer://example")
        controller.previewOffer()
        runCurrent()
        controller.acceptOffer()
        runCurrent()
        controller.resumeDeferredCredential(pending.id)
        runCurrent()
        assertEquals(listOf("cred-1", "cred-2"), controller.state.value.lastReceivedCredentialIds)
        assertFalse(controller.state.value.receiveCompleted)
        assertFalse(controller.state.value.issuanceReceiptComplete())
        assertEquals(setOf("cred-2"), controller.state.value.missingReceivedCredentialIds())
    }

    @Test
    fun presentationCompletionKeepsItsResultUntilANewFlow() = runTest {
        val preview = WalletDemoPresentationPreview(
            previewHandle = presentationPreviewHandle,
            responseEncryption = WalletDemoResponseEncryption.NotRequired,
            verifierMetadata = verifierMetadata("Example Verifier"),
            clientId = "https://verifier.example",
            credentialOptions = listOf(
                WalletDemoPresentationCredentialOption(
                    queryId = "pid",
                    credentialId = "cred-1",
                    label = "Example Credential",
                    issuer = "Example Issuer",
                    format = "jwt_vc_json",
                    credentialDataJson = "{}",
                    disclosures = emptyList(),
                )
            ),
            credentialRequirements = listOf(
                WalletDemoPresentationCredentialRequirement(options = listOf(listOf("pid")))
            ),
        )
        val wallet = FakeDemoWallet(presentationPreview = preview)
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        assertTrue(controller.state.value.presentationUrlEntryEnabled)
        assertTrue(controller.state.value.presentationPreviewActionEnabled)

        controller.previewPresentation()
        runCurrent()
        assertFalse(controller.state.value.presentationUrlEntryEnabled)
        assertFalse(controller.state.value.presentationPreviewActionEnabled)

        controller.submitReviewedPresentation()
        runCurrent()

        assertTrue(controller.state.value.presentationCompleted)
        assertEquals(null, controller.state.value.presentationPreview)
        assertEquals(emptySet(), controller.state.value.selectedPresentationCredentialOptions)
        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)
        assertFalse(controller.state.value.presentationPreviewActionEnabled)
        assertEquals(WalletDemoTab.Present, controller.state.value.selectedTab)
        assertEquals(
            WalletOperationState.Succeeded("Presentation sent", WalletDemoTab.Present),
            controller.state.value.operation,
        )
        assertEquals("Presentation sent", controller.state.value.statusText)
    }

    @Test
    fun rejectionSurfacesVerifierContinuationExactlyOnce() = runTest {
        val continuationUrl = "wallet-demo://presentation-complete"
        val wallet = FakeDemoWallet(
            rejectionResult = WalletDemoOperationResult.Success(
                WalletDisplayText.PresentationRejected,
                WalletDemoPresentationContinuation.Url(continuationUrl),
            ),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        controller.rejectPresentation()
        runCurrent()

        assertEquals(
            WalletDemoPresentationContinuation.Url(continuationUrl),
            controller.state.value.pendingPresentationContinuation?.continuation,
        )
        assertFalse(controller.state.value.presentationCompleted)
        assertTrue(controller.state.value.operation is WalletOperationState.DecliningPresentation)

        controller.completePresentationContinuation()

        assertEquals(null, controller.state.value.pendingPresentationContinuation)
        assertTrue(controller.state.value.presentationCompleted)
        assertEquals("", controller.state.value.requestDrafts.presentationRequestUrl)
        assertTrue(controller.state.value.presentationUrlEntryEnabled)
        assertEquals(
            WalletOperationState.Succeeded(WalletDisplayText.PresentationRejected, WalletDemoTab.Present),
            controller.state.value.operation,
        )
    }

    @Test
    fun formPostRejectionRemainsPendingUntilDeliveryAndSurfacesFailure() = runTest {
        val html = "<form method=\"post\" action=\"https://verifier.example/response\"></form>"
        val wallet = FakeDemoWallet(
            rejectionResult = WalletDemoOperationResult.Success(
                WalletDisplayText.PresentationRejected,
                WalletDemoPresentationContinuation.FormPostHtml(html),
            ),
        )
        val controller = unlockedControllerWith(wallet, this)

        controller.selectTab(WalletDemoTab.Present)
        controller.updatePresentationRequestUrl("openid4vp://example")
        controller.previewPresentation()
        runCurrent()
        controller.rejectPresentation()
        runCurrent()

        assertEquals(
            WalletDemoPresentationContinuation.FormPostHtml(html),
            controller.state.value.pendingPresentationContinuation?.continuation,
        )
        assertFalse(controller.state.value.presentationCompleted)

        controller.failPresentationContinuation("network unavailable")

        assertEquals(null, controller.state.value.pendingPresentationContinuation)
        assertTrue(controller.state.value.presentationCompleted)
        assertEquals(
            WalletOperationState.Failed(
                "Could not deliver the verifier response: network unavailable",
                WalletDemoTab.Present,
            ),
            controller.state.value.operation,
        )
    }

    @Test
    fun changingPinCommitsOnlyAfterConfirmationAndPreservesWallet() = runTest {
        val store = InMemoryDemoPinStore().also { it.setPin("1234"); it.setBiometricUnlockEnabled(true) }
        val wallet = FakeDemoWallet()
        val controller = controllerWith(wallet, this, store)
        controller.updatePin("1234")
        runCurrent()
        val ready = controller.state.value.session
        val bootstraps = wallet.bootstrapCalls
        controller.startPinChange()
        controller.updatePin("0000")
        runCurrent()
        assertEquals("", (controller.state.value.access.pinChange as WalletPinChange.Current).pin)
        controller.updatePin("1234")
        runCurrent()
        assertIs<WalletPinChange.NewPin>(controller.state.value.access.pinChange)
        controller.updatePin("5678")
        assertEquals(PinSetupStep.Confirm, (controller.state.value.access.pinChange as WalletPinChange.NewPin).setup.step)
        assertTrue(store.verifyPin("1234"))
        controller.updatePinConfirmation("9999")
        assertEquals("", (controller.state.value.access.pinChange as WalletPinChange.NewPin).setup.confirmation)
        assertTrue(store.verifyPin("1234"))
        controller.updatePinConfirmation("5678")
        controller.submitPin()
        runCurrent()
        assertNull(controller.state.value.access.pinChange)
        assertFalse(store.verifyPin("1234"))
        assertTrue(store.verifyPin("5678"))
        assertTrue(store.isBiometricUnlockEnabled())
        assertEquals(ready, controller.state.value.session)
        assertEquals(bootstraps, wallet.bootstrapCalls)
        controller.lock()
        controller.updatePin("5678")
        runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
    }

    @Test
    fun cancellingAndFailedPinReplacementLeaveTheOldPinUsable() = runTest {
        val stored = InMemoryDemoPinStore().also { it.setPin("1234") }
        var fail = true
        var saves = 0
        val store = object : DemoPinStore by stored {
            override suspend fun setPin(pin: String) { check(!fail); saves += 1; stored.setPin(pin) }
        }
        val controller = controllerWith(FakeDemoWallet(), this, store)
        controller.updatePin("1234"); runCurrent()
        controller.startPinChange()
        controller.updatePin("1234"); runCurrent()
        controller.updatePin("5678")
        controller.cancelPinChange()
        assertNull(controller.state.value.access.pinChange)
        assertTrue(stored.verifyPin("1234"))
        controller.startPinChange()
        controller.updatePin("1234"); runCurrent()
        controller.updatePin("5678"); controller.updatePinConfirmation("5678"); runCurrent()
        assertIs<WalletAccessOperation.RetryPin>(controller.state.value.access.operation)
        assertTrue(stored.verifyPin("1234"))
        assertFalse(stored.verifyPin("5678"))
        fail = false
        controller.submitPin(); controller.submitPin(); runCurrent()
        assertEquals(1, saves)
        assertTrue(stored.verifyPin("5678"))
    }

    @Test
    fun lateCurrentPinVerificationCannotAuthorizeANewChangeFlow() = runTest {
        val stored = InMemoryDemoPinStore().also { it.setPin("1234") }
        val gate = CompletableDeferred<Boolean>()
        var wait = false
        val store = object : DemoPinStore by stored {
            override suspend fun verifyPin(pin: String): Boolean = if (wait) withContext(NonCancellable) { gate.await() } else stored.verifyPin(pin)
        }
        val controller = controllerWith(FakeDemoWallet(), this, store)
        controller.updatePin("1234"); runCurrent()
        controller.startPinChange(); wait = true
        controller.updatePin("1234"); runCurrent()
        controller.cancelPinChange(); controller.startPinChange()
        gate.complete(true); runCurrent()
        assertEquals(WalletPinChange.Current(), controller.state.value.access.pinChange)
        assertEquals(WalletAccessOperation.Idle, controller.state.value.access.operation)
    }

    @Test
    fun biometricSettingsRequireSuccessfulOsAuthAndPersistAcrossRestart() = runTest {
        val store = InMemoryDemoPinStore().also { it.setPin("1234") }
        val biometrics = FakeDemoBiometricAuthenticator(result = DemoBiometricResult.Cancelled)
        val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
        controller.updatePin("1234"); runCurrent()
        controller.setBiometricUnlockEnabled(true); runCurrent()
        assertFalse(store.isBiometricUnlockEnabled())
        assertFalse(controller.state.value.access.biometricEnabled)
        biometrics.result = DemoBiometricResult.Succeeded
        controller.setBiometricUnlockEnabled(true); controller.setBiometricUnlockEnabled(true); runCurrent()
        assertEquals(2, biometrics.authenticateCalls)
        assertTrue(store.isBiometricUnlockEnabled())
        assertTrue(controllerWith(FakeDemoWallet(), this, store, biometrics).state.value.access.biometricEnabled)
        controller.setBiometricUnlockEnabled(false)
        assertFalse(controllerWith(FakeDemoWallet(), this, store, biometrics).state.value.access.biometricEnabled)
        assertTrue(store.verifyPin("1234"))
    }

    @Test
    fun biometricPreferenceFailureIsVisibleWithoutChangingThePreference() = runTest {
        val stored = InMemoryDemoPinStore().also { it.setPin("1234") }
        val store = object : DemoPinStore by stored {
            override fun setBiometricUnlockEnabled(enabled: Boolean) { error("Write failed") }
        }
        val controller = controllerWith(FakeDemoWallet(), this, store, FakeDemoBiometricAuthenticator())
        controller.updatePin("1234"); runCurrent()
        controller.setBiometricUnlockEnabled(true); runCurrent()
        assertFalse(controller.state.value.access.biometricEnabled)
        assertEquals(WalletAccessNotice.Kind.Error, controller.state.value.access.settingsNotice?.kind)
        assertFalse(controller.state.value.access.isBusy)
    }

    @Test
    fun leavingAccessSettingsIgnoresLateBiometricOptIn() = runTest {
        val store = InMemoryDemoPinStore().also { it.setPin("1234") }
        val gate = CompletableDeferred<DemoBiometricResult>()
        val biometrics = object : DemoBiometricAuthenticator {
            override fun availability() = DemoBiometricAvailability.Available
            override suspend fun authenticate(reason: String) = withContext(NonCancellable) { gate.await() }
        }
        val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
        controller.updatePin("1234"); runCurrent()
        controller.setBiometricUnlockEnabled(true); runCurrent()
        controller.cancelPinChange()
        gate.complete(DemoBiometricResult.Succeeded); runCurrent()
        assertFalse(store.isBiometricUnlockEnabled())
        assertFalse(controller.state.value.access.isBusy)
    }

    @Test
    fun temporaryBiometricUnavailabilityKeepsPreferenceAndAllowsPin() = runTest {
        val store = InMemoryDemoPinStore().also { it.setPin("1234"); it.setBiometricUnlockEnabled(true) }
        val biometrics = FakeDemoBiometricAuthenticator(available = false)
        val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
        controller.unlockWithBiometrics(); runCurrent()
        assertTrue(controller.state.value.access.biometricEnabled)
        assertTrue(store.isBiometricUnlockEnabled())
        assertEquals(0, biometrics.authenticateCalls)
        controller.updatePin("1234"); runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
    }

    @Test
    fun biometricCancelThenExplicitRetryUnlocksWithoutAutomaticLoop() = runTest {
        val store = InMemoryDemoPinStore().also { it.setPin("1234"); it.setBiometricUnlockEnabled(true) }
        val biometrics = FakeDemoBiometricAuthenticator(result = DemoBiometricResult.Cancelled)
        val controller = controllerWith(FakeDemoWallet(), this, store, biometrics)
        controller.unlockWithBiometrics(); runCurrent()
        repeat(3) { controller.handleApplicationForegrounded(); controller.unlockWithBiometrics() }
        runCurrent()
        assertEquals(1, biometrics.authenticateCalls)
        assertEquals(DemoBiometricResult.Cancelled, (controller.state.value.auth as WalletAuthState.Login).biometricOutcome)
        biometrics.result = DemoBiometricResult.Succeeded
        controller.unlockWithBiometrics(force = true); runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
        assertEquals(2, biometrics.authenticateCalls)
    }

    @Test
    fun operationalPinVerificationFailureIsRetryableWithoutClaimingWrongPin() = runTest {
        val stored = InMemoryDemoPinStore().also { it.setPin("1234") }
        var fail = true
        val store = object : DemoPinStore by stored {
            override suspend fun verifyPin(pin: String): Boolean { check(!fail); return stored.verifyPin(pin) }
        }
        val controller = controllerWith(FakeDemoWallet(), this, store)
        controller.updatePin("1234"); runCurrent()
        assertIs<WalletAccessOperation.RetryPin>(controller.state.value.access.operation)
        assertEquals("1234", (controller.state.value.auth as WalletAuthState.Login).pin)
        fail = false; controller.submitPin(); runCurrent()
        assertIs<WalletAuthState.Unlocked>(controller.state.value.auth)
    }

    @Test
    fun statusKindUsesOperationAndSessionStateIndependentlyOfMessageText() = runTest {
        val controller = unlockedControllerWith(FakeDemoWallet(), this)
        val ready = controller.state.value
        WalletDemoTab.entries.forEach { assertNull(ready.statusBanner(it)) }
        assertEquals(WalletStatusKind.Info, ready.copy(operation = WalletOperationState.OfferPreview)
            .statusBanner(WalletDemoTab.Receive)?.kind)
        assertEquals(WalletStatusKind.Success, ready.copy(operation = WalletOperationState.Succeeded("Erfolgreich", WalletDemoTab.Receive))
            .statusBanner(WalletDemoTab.Receive)?.kind)
        assertEquals(WalletStatusKind.Error, ready.copy(operation = WalletOperationState.Failed("Received invalid data", WalletDemoTab.Receive))
            .statusBanner(WalletDemoTab.Receive)?.kind)
        assertEquals(WalletStatusKind.Busy, ready.copy(operation = WalletOperationState.Receiving)
            .statusBanner(WalletDemoTab.Receive)?.kind)
    }

    private fun controllerWith(
        wallet: DemoWallet,
        scope: TestScope,
        pinStore: DemoPinStore = InMemoryDemoPinStore(),
        biometricAuthenticator: DemoBiometricAuthenticator = UnavailableDemoBiometricAuthenticator,
        signingProtectionMode: WalletDemoSigningProtectionMode = WalletDemoSigningProtectionMode.Optional,
        signingProtectionStore: WalletDemoSigningProtectionStore = InMemoryWalletDemoSigningProtectionStore(),
        sharingSettings: DemoSharingSettingsStore = InMemoryDemoSharingSettingsStore(),
        initialForeground: Boolean = true,
        reconcileBackgroundStatusSchedule: (suspend (String?) -> Unit)? = null,
    ): WalletDemoController =
        WalletDemoController(
            wallet = wallet,
            pinStore = pinStore,
            biometricAuthenticator = biometricAuthenticator,
            signingProtectionMode = signingProtectionMode,
            signingProtectionStore = signingProtectionStore,
            sharingSettings = sharingSettings,
            initialForeground = initialForeground,
            reconcileBackgroundStatusSchedule = reconcileBackgroundStatusSchedule,
            scope = scope.backgroundScope,
            dispatcher = StandardTestDispatcher(scope.testScheduler),
        )

    private fun runManualRefresh(
        wallet: DemoWallet,
        dispatcher: ManualDispatcher = ManualDispatcher(),
        body: (WalletDemoController, ManualDispatcher) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val controller = WalletDemoController(
                wallet = wallet,
                pinStore = InMemoryDemoPinStore(),
                scope = scope,
                dispatcher = dispatcher,
            )
            dispatcher.drain()
            body(controller, dispatcher)
        } finally {
            scope.cancel()
        }
    }

    private fun unlockedControllerWith(
        wallet: DemoWallet,
        scope: TestScope,
        initialForeground: Boolean = true,
        reconcileBackgroundStatusSchedule: (suspend (String?) -> Unit)? = null,
    ): WalletDemoController {
        val controller = controllerWith(wallet, scope, initialForeground = initialForeground,
            reconcileBackgroundStatusSchedule = reconcileBackgroundStatusSchedule)
        controller.updatePin("1234")
        controller.submitPin()
        controller.updatePinConfirmation("1234")
        scope.runCurrent()
        return controller
    }

    private companion object {
        val sampleCredential = WalletDemoCredential(
            id = "cred-1",
            format = "jwt_vc_json",
            issuer = "Example Issuer",
            subject = "did:key:holder",
            label = "Example Credential",
            addedAt = "2026-06-17",
            credentialDataJson = WalletDemoSampleCredentialData.credentialDataJsonWithPortrait,
        )
    }
}

private class ManualDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    var executing: Boolean = false
        private set

    override fun isDispatchNeeded(context: kotlin.coroutines.CoroutineContext): Boolean = true

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun runLatest() {
        check(queue.isNotEmpty()) { "expected a queued biometric refresh" }
        run(queue.removeLast())
    }

    fun drain() {
        var steps = 0
        while (queue.isNotEmpty()) {
            run(queue.removeFirst())
            steps += 1
            check(steps < 100) { "biometric refresh dispatcher did not settle" }
        }
    }

    private fun run(block: Runnable) {
        executing = true
        try {
            block.run()
        } finally {
            executing = false
        }
    }
}

private class RecoverableDemoPinStore : DemoPinStore {
    var isAvailable = false
    var setPinCalls = 0

    override fun hasPin(): Boolean {
        check(isAvailable) { "PIN storage is unavailable" }
        return true
    }

    override suspend fun setPin(pin: String) {
        setPinCalls += 1
    }

    override suspend fun verifyPin(pin: String): Boolean = true

    override fun isBiometricUnlockEnabled(): Boolean = false

    override fun setBiometricUnlockEnabled(enabled: Boolean) = Unit

    override fun isBiometricSetupPending(): Boolean = false

    override fun setBiometricSetupPending(pending: Boolean) = Unit

    override fun clear() = Unit
}

private class FakeDemoBiometricAuthenticator(
    var available: Boolean = true,
    var result: DemoBiometricResult = DemoBiometricResult.Succeeded,
) : DemoBiometricAuthenticator {
    var authenticateCalls = 0

    override fun availability() = if (available) DemoBiometricAvailability.Available else DemoBiometricAvailability.Unavailable

    override suspend fun authenticate(reason: String): DemoBiometricResult {
        authenticateCalls += 1
        return result
    }
}

private fun offerPreview(
    transactionCode: WalletDemoTransactionCodeRequirement? = null,
): WalletDemoOfferPreview = WalletDemoOfferPreview(
    issuer = WalletDemoIssuerMetadata(
        credentialIssuer = "https://issuer.example",
        display = WalletDemoMetadataDisplay(
            name = "Example Issuer",
            logoUri = null,
            logoAltText = null,
        ),
    ),
    offeredCredentials = listOf(
        WalletDemoOfferedCredentialMetadata(
            configurationId = "ExampleCredential",
            format = "vc+sd-jwt",
            vct = "ExampleCredential",
            doctype = null,
            display = null,
            claims = emptyList(),
        )
    ),
    transactionCode = transactionCode,
)

private fun textTransactionCode(): WalletDemoTransactionCodeRequirement =
    WalletDemoTransactionCodeRequirement(
        inputMode = WalletDemoTransactionCodeInputMode.Text,
        length = null,
        description = "Enter the code from the issuer",
    )

private fun verifierMetadata(name: String): WalletDemoVerifierMetadata =
    WalletDemoVerifierMetadata(
        display = WalletDemoMetadataDisplay(
            name = name,
            logoUri = null,
            logoAltText = null,
        ),
        clientUri = "https://verifier.example",
        policyUri = null,
        termsOfServiceUri = null,
    )

private class FakeDemoWallet(
    var credentials: List<WalletDemoCredential> = emptyList(),
    var pendingCredentials: List<WalletDemoDeferredCredential> = emptyList(),
    private val receivedCredentialIds: List<String> = listOf("cred-1"),
    private val offerResolution: WalletDemoOfferPreview = offerPreview(),
    private val issuanceGrant: WalletDemoIssuanceGrant = WalletDemoIssuanceGrant.PreAuthorizedCode,
    var preAuthorizedOutcome: WalletDemoIssuanceOutcome? = null,
    private var authorizationFailure: Exception? = null,
    private val reviewState: IssuanceReviewState = IssuanceReviewState.Editable,
    private var lookupFailures: Int = 0,
    var authorizationOutcome: WalletDemoIssuanceOutcome =
        WalletDemoIssuanceOutcome.Failed("Authorization code is not configured"),
    private val deferredOutcome: WalletDemoIssuanceOutcome =
        WalletDemoIssuanceOutcome.Failed("Deferred issuance is not configured"),
    private val deferredGate: CompletableDeferred<Unit>? = null,
    private val startIssuanceGate: CompletableDeferred<Unit>? = null,
    private val ignoreStartIssuanceCancellation: Boolean = false,
    private val startIssuanceError: Throwable? = null,
    private val receiveGate: CompletableDeferred<Unit>? = null,
    private val ignoreReceiveCancellation: Boolean = false,
    private val presentationResult: WalletDemoOperationResult = WalletDemoOperationResult.Success(WalletDisplayText.PresentationSent),
    private val rejectionResult: WalletDemoOperationResult = WalletDemoOperationResult.Success(WalletDisplayText.PresentationRejected),
    private val presentationPreviewGate: CompletableDeferred<Unit>? = null,
    private val ignorePresentationPreviewCancellation: Boolean = false,
    private val presentationSubmitGate: CompletableDeferred<Unit>? = null,
    private val ignorePresentationSubmitCancellation: Boolean = false,
    private val presentationPreview: WalletDemoPresentationPreview = WalletDemoPresentationPreview(
        previewHandle = presentationPreviewHandle,
        responseEncryption = WalletDemoResponseEncryption.NotRequired,
        verifierMetadata = null,
        clientId = null,
        credentialOptions = emptyList(),
    ),
    private val presentationError: WalletDemoPresentationError? = null,
) : DemoWallet {
    override fun credentialStatusSnapshots() = flow { emit(credentialStatusSnapshot()) }
    override suspend fun credentialStatusSnapshot() = WalletDemoCredentialStatuses(
        (credentials.map { it.id } + presentationPreview.credentialOptions.map { it.credentialId }).associateWith {
            WalletDemoCredentialStatus("NOT_PROVIDED", "NONE", "UNKNOWN", "NONE", "no-reference", storeIndex = 0)
        })
    var listDeferredGate: CompletableDeferred<Unit>? = null
    var deliveryResults = emptyList<WalletDemoDeliveryResult>()
    override suspend fun deliveryResults(sessionId: String) = if (sessionId == "issuance-session") deliveryResults else emptyList()
    var listDeferredCalls = 0
        private set
    var listDeferredError: Throwable? = null
    var bootstrapCalls = 0
    var bootstrapError: Throwable? = null
    var reportedSigningProtection: WalletDemoSigningProtection? = null
    var signingProtectionAvailability = WalletDemoSigningProtectionAvailability.Available
    var signingProtectionAvailabilityError: Throwable? = null
    val bootstrappedSigningProtections = mutableListOf<WalletDemoSigningProtection>()
    val preflightedSigningProtections = mutableListOf<WalletDemoSigningProtection>()
    var startIssuanceCalls = 0
    var resolvedOfferUrl: String? = null
    val receivedTxCodes = mutableListOf<String?>()
    val receivedTxCode: String? get() = receivedTxCodes.lastOrNull()
    var signingApprovals = 0
    var signingApprovalOutcome: WalletDemoIssuanceOutcome = WalletDemoIssuanceOutcome.Stored(listOf("cred-1"))
    var savedAuthorizationId: String? = null
    override fun pendingAuthorizationId(): String? = savedAuthorizationId
    var signingReadFails = false
    override suspend fun pendingReview(retry: WalletDemoIssuanceRetry): WalletDemoIssuanceReview? {
        check(!signingReadFails)
        return if (retry.sessionId == "issuance-session") WalletDemoIssuanceReview(
            WalletDemoIssuanceSession(retry.sessionId, issuanceGrant, offerResolution),
            if (retry is WalletDemoIssuanceRetry.Signing) mapOf("remaining" to 2) else mapOf("ExampleCredential" to 1),
        ) else null
    }

    override suspend fun approveSigning(sessionId: String): WalletDemoIssuanceOutcome {
        signingApprovals++
        return signingApprovalOutcome
    }
    val signingDeclineSessionIds = mutableListOf<String>()
    var signingDeclineOutcome: WalletDemoIssuanceOutcome = WalletDemoIssuanceOutcome.Cancelled
    override suspend fun declineSigning(sessionId: String): WalletDemoIssuanceOutcome {
        signingDeclineSessionIds += sessionId
        return signingDeclineOutcome
    }
    var receiveCalls = 0
    val receivedIssuanceSelections = mutableListOf<List<WalletDemoCredentialSelection>>()
    var previewedRequestUrl: String? = null
    var previewPresentationCalls = 0
    var submitPresentationCalls = 0
    var submittedPreviewHandle: WalletDemoPresentationPreviewHandle? = null
    var submittedCredentialOptions: List<WalletDemoPresentationCredentialSelection>? = null
    var submittedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>? = null
    val cancelledIssuanceSessionIds = mutableListOf<String>()
    val authorizationCallbackUris = mutableListOf<String>()
    val completedAuthorizationIds = mutableListOf<String>()
    val resumedDeferredCredentialIds = mutableListOf<String>()
    val discardedPresentationPreviewHandles = mutableListOf<WalletDemoPresentationPreviewHandle>()
    val rejectedPresentationPreviewHandles = mutableListOf<WalletDemoPresentationPreviewHandle>()
    val deletedCredentialIds = mutableListOf<String>()
    var deleteWalletCalls = 0
    var deleteWalletError: Throwable? = null

    override suspend fun bootstrap(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoBootstrapResult {
        bootstrapCalls += 1
        bootstrappedSigningProtections += signingProtection
        bootstrapError?.let { throw it }
        return WalletDemoBootstrapResult(
            keyId = "key-1",
            did = "did:key:test",
            publicJwk = """{"kty":"OKP","crv":"Ed25519","x":"test"}""",
            signingProtection = reportedSigningProtection ?: signingProtection,
        )
    }

    override suspend fun signingProtectionAvailability(
        signingProtection: WalletDemoSigningProtection,
    ): WalletDemoSigningProtectionAvailability {
        preflightedSigningProtections += signingProtection
        signingProtectionAvailabilityError?.let { throw it }
        return signingProtectionAvailability
    }

    override suspend fun credential(id: String): WalletDemoCredential? = credentials.firstOrNull { it.id == id }

    override suspend fun listCredentialSummaries(): List<WalletDemoCredential> = credentials

    override suspend fun startIssuance(
        offerUrl: String,
        redirectUri: String,
        did: String?,
    ): WalletDemoIssuanceSession {
        startIssuanceCalls += 1
        resolvedOfferUrl = offerUrl
        if (ignoreStartIssuanceCancellation) {
            withContext(NonCancellable) { startIssuanceGate?.await() }
        } else {
            startIssuanceGate?.await()
        }
        startIssuanceError?.let { throw it }
        return WalletDemoIssuanceSession(
            id = "issuance-session",
            grant = issuanceGrant,
            preview = offerResolution,
        )
    }

    var offerLookupError: Exception? = null

    override suspend fun issuanceReviewState(sessionId: String): IssuanceReviewState {
        if (lookupFailures > 0) {
            lookupFailures--
            error("Store unavailable")
        }
        return reviewState
    }

    val browserRedirects = mutableListOf<String>()
    override suspend fun beginAuthorizationIssuance(sessionId: String, redirectUri: String, credentials: List<WalletDemoCredentialSelection>): WalletDemoIssuanceAuthorization {
        browserRedirects += redirectUri
        receivedIssuanceSelections += credentials
        authorizationFailure?.let {
            authorizationFailure = null
            throw it
        }
        offerLookupError?.let { throw it }
        return WalletDemoIssuanceAuthorization("browser-authorization", "openid://authorization")
    }

    override suspend fun continuePreAuthorizedIssuance(
        sessionId: String,
        transactionCode: String?,
        credentials: List<WalletDemoCredentialSelection>,
    ): WalletDemoIssuanceOutcome {
        receiveCalls += 1
        receivedIssuanceSelections += credentials
        offerLookupError?.let { throw it }
        receivedTxCodes += transactionCode
        if (ignoreReceiveCancellation) {
            withContext(NonCancellable) { receiveGate?.await() }
        } else {
            receiveGate?.await()
        }
        return preAuthorizedOutcome ?: WalletDemoIssuanceOutcome.Stored(receivedCredentialIds)
    }

    override suspend fun completeAuthorization(
        authorizationId: String,
        callbackUri: String,
    ): WalletDemoIssuanceOutcome {
        completedAuthorizationIds += authorizationId
        authorizationCallbackUris += callbackUri
        if (savedAuthorizationId == authorizationId && !authorizationOutcome.retainsBrowserAuthorization) {
            savedAuthorizationId = null
        }
        return authorizationOutcome
    }

    override suspend fun cancelIssuance(sessionId: String): WalletDemoIssuanceOutcome {
        cancelledIssuanceSessionIds += sessionId
        return WalletDemoIssuanceOutcome.Cancelled
    }


    override suspend fun listDeferredIssuance(): List<WalletDemoDeferredCredential> {
        listDeferredCalls++
        listDeferredGate?.await()
        listDeferredError?.let { throw it }
        return pendingCredentials
    }

    override suspend fun resumeDeferredIssuance(deferredCredentialId: String): WalletDemoIssuanceOutcome {
        resumedDeferredCredentialIds += deferredCredentialId
        withContext(NonCancellable) { deferredGate?.await() }
        return deferredOutcome
    }

    override suspend fun previewPresentation(requestUrl: String): WalletDemoPresentationPreviewResult {
        previewPresentationCalls += 1
        previewedRequestUrl = requestUrl
        if (ignorePresentationPreviewCancellation) {
            withContext(NonCancellable) { presentationPreviewGate?.await() }
        } else {
            presentationPreviewGate?.await()
        }
        return presentationError?.let(WalletDemoPresentationPreviewResult::Invalid)
            ?: WalletDemoPresentationPreviewResult.Ready(presentationPreview)
    }

    override suspend fun submitPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
        selectedCredentialOptions: List<WalletDemoPresentationCredentialSelection>,
        selectedDisclosureOptions: List<WalletDemoPresentationDisclosureSelection>,
        did: String?,
        paymentConsentRevision: String?,
    ): WalletDemoOperationResult {
        submitPresentationCalls += 1
        submittedPreviewHandle = previewHandle
        submittedCredentialOptions = selectedCredentialOptions
        submittedDisclosureOptions = selectedDisclosureOptions
        if (ignorePresentationSubmitCancellation) {
            withContext(NonCancellable) { presentationSubmitGate?.await() }
        } else {
            presentationSubmitGate?.await()
        }
        return presentationResult
    }

    override suspend fun discardPresentationPreview(previewHandle: WalletDemoPresentationPreviewHandle) {
        discardedPresentationPreviewHandles += previewHandle
    }

    override suspend fun rejectPresentation(
        previewHandle: WalletDemoPresentationPreviewHandle,
    ): WalletDemoOperationResult {
        rejectedPresentationPreviewHandles += previewHandle
        return rejectionResult
    }

    override suspend fun deleteCredential(credentialId: String): Boolean {
        deletedCredentialIds += credentialId
        val remaining = credentials.filterNot { it.id == credentialId }
        val removed = remaining.size != credentials.size
        credentials = remaining
        return removed
    }

    var identityDetailsValue: WalletDemoIdentityDetails? = null
    var identityDetailsGate: CompletableDeferred<Unit>? = null
    var identityDetailsError: Exception? = null
    var identityDetailsCalls = 0
    override suspend fun identityDetails(): WalletDemoIdentityDetails? {
        identityDetailsCalls++
        identityDetailsGate?.await()
        identityDetailsError?.let { throw it }
        return identityDetailsValue
    }

    var identitySetupValue: WalletDemoIdentitySetup? = null
    var identitySetupGate: CompletableDeferred<Unit>? = null
    var identitySetupError: Exception? = null
    var identitySetupCalls = 0
    override suspend fun identitySetup(): WalletDemoIdentitySetup? {
        identitySetupCalls++
        identitySetupGate?.await()
        identitySetupError?.let { throw it }
        return identitySetupValue
    }

    override suspend fun deleteWallet() {
        deleteWalletCalls += 1
        deleteWalletError?.let { throw it }
        credentials = emptyList()
    }
}

/** Captures the unit-test review at its explicit submit action, just as the UI host does. */
private fun WalletDemoController.submitReviewedPresentation() {
    val reviewed = state.value
    reviewed.presentationSubmission(reviewed.credentialStatuses.credentials.mapValues { it.value.advisoryRevision })
        ?.let(::submitPresentation)
}
