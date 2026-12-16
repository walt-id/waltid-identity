package id.walt.walletdemo.compose.logic

import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedDocument
import id.walt.wallet2.mobile.proximity.ProximityUnsatisfiedRequest
import kotlinx.io.bytestring.ByteString
import id.walt.wallet2.mobile.proximity.ProximityApproval
import id.walt.wallet2.mobile.proximity.ProximityBleConfiguration
import id.walt.wallet2.mobile.proximity.ProximityNfcRetrievalConfiguration
import id.walt.wallet2.mobile.proximity.ProximityRetrievalOptions
import id.walt.wallet2.mobile.proximity.ProximitySharingPlan
import id.walt.wallet2.mobile.proximity.ProximityConnectedRoute
import id.walt.wallet2.mobile.proximity.ProximityEngagementMethod
import id.walt.wallet2.mobile.proximity.ProximityTransport
import id.walt.wallet2.mobile.proximity.ProximityReviewId
import id.walt.wallet2.mobile.proximity.ProximityRecovery
import id.walt.wallet2.mobile.proximity.ProximityRuntimeObservation
import id.walt.wallet2.mobile.proximity.ProximityAction
import id.walt.wallet2.mobile.proximity.ProximityActionResult
import id.walt.wallet2.mobile.proximity.ProximityCapabilities
import id.walt.wallet2.mobile.proximity.ProximityBleBearerPolicy
import id.walt.wallet2.mobile.proximity.ProximityBleRoles
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityCredentialOption
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationMethod
import id.walt.wallet2.mobile.proximity.ProximityDocumentReview
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityError
import id.walt.wallet2.mobile.proximity.ProximityEngagement
import id.walt.wallet2.mobile.proximity.ProximityErrorCategory
import id.walt.wallet2.mobile.proximity.ProximitySessionConfiguration
import id.walt.wallet2.mobile.proximity.ProximityHostActionResult
import id.walt.wallet2.mobile.proximity.ProximityNfcHandover
import id.walt.wallet2.mobile.proximity.ProximityProfile
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderEvidence
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityReaderPolicy
import id.walt.wallet2.mobile.proximity.trust.ProximityReaderTrustSettings
import id.walt.wallet2.mobile.proximity.ProximityRemediationAction
import id.walt.wallet2.mobile.proximity.ProximityRequestedElement
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximitySession
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximityTransportCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class WalletDemoProximityControllerTest {
    @Test
    fun `one close cancels once and stays visible until cleanup has drained`() = runTest {
        val closeGate = CompletableDeferred<Unit>()
        val session = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:test"))), closeGate = closeGate)
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        controller.requestClose()
        controller.requestClose()
        advanceUntilIdle()
        assertEquals(listOf<ProximityAction>(ProximityAction.Cancel), session.actions)
        assertEquals(1, session.closeCalls)
        assertTrue(controller.state.value.active)
        assertTrue(controller.state.value.closing)
        assertFalse(controller.state.value.canClose)
        closeGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(controller.state.value.active)
        assertFalse(controller.state.value.closing)
    }

    @Test
    fun `rejected close keeps the current task and surfaces the actual rejection`() = runTest {
        val engagement = ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:test")))
        val error = ProximityError(ProximityErrorCategory.Transport, "close_rejected", "The request is still active", ProximityRecovery.StartNewSession)
        val session = FakeSession(engagement, ProximityActionResult.Rejected(error))
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        controller.requestClose()
        advanceUntilIdle()
        assertTrue(controller.state.value.active)
        assertFalse(controller.state.value.closing)
        assertEquals(engagement, controller.state.value.sessionState)
        assertEquals(error, controller.state.value.actionError)
        assertEquals(0, session.closeCalls)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `close respects terminating state and terminal acknowledgement sends no new cancel`() = runTest {
        val session = FakeSession(ProximityState.Terminating(1))
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        assertFalse(controller.state.value.canClose)
        controller.requestClose()
        advanceUntilIdle()
        assertTrue(controller.state.value.active)
        assertTrue(session.actions.isEmpty())
        session.mutableState.value = ProximityState.Cancelled
        advanceUntilIdle()
        assertTrue(controller.state.value.canClose)
        controller.requestClose()
        advanceUntilIdle()
        assertTrue(session.actions.isEmpty())
        assertEquals(1, session.closeCalls)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun `reset drains a late startup and its asynchronous close even after settings dismissal`() = runTest {
        val startGate = CompletableDeferred<Unit>()
        val closeGate = CompletableDeferred<Unit>()
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026), closeGate = closeGate)
        val controller = controller(FakeBackend(session, startGate = startGate))
        startExchange(controller)
        advanceUntilIdle()
        controller.dismiss() // Opening Settings has already hidden the presentation route.
        var deleted = false
        val reset = launch { controller.closeAndAwait(); deleted = true }
        advanceUntilIdle()
        assertFalse(deleted)
        startGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(deleted)
        assertEquals(1, session.closeCalls)
        closeGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(deleted)
        reset.join()
    }

    @Test
    fun `pending decision excludes duplicate and conflicting actions and ignores an old rejection`() = runTest {
        val oldReview = review()
        val gate = CompletableDeferred<Unit>()
        val error = ProximityError(ProximityErrorCategory.Internal, "late", "Late rejection", ProximityRecovery.StartNewSession)
        val session = FakeSession(ProximityState.ReviewRequired(oldReview), ProximityActionResult.Rejected(error), dispatchGate = gate)
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        controller.selectCredential(0, "credential-a")
        controller.approve()
        controller.approve()
        controller.decline()
        advanceUntilIdle()
        assertEquals(1, session.actions.size)
        assertFalse(controller.state.value.canApprove)
        session.mutableState.value = ProximityState.ReviewRequired(review())
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(controller.state.value.actionError)
        assertNull(controller.state.value.pendingReviewId)
        controller.selectCredential(0, "credential-a")
        controller.approve()
        advanceUntilIdle()
        assertEquals(2, session.actions.size)
        assertEquals(error, controller.state.value.actionError)
        assertTrue(controller.state.value.canApprove) // A current rejected decision is retryable.
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `selected runtime permission is resolved before the SDK session starts`() = runTest {
        var capabilities = blockedCapabilities
        val session = FakeSession(
            ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026)
        )
        val backend = FakeBackend(session = session, capabilities = { capabilities })
        val controller = controller(backend)
        val performed = mutableListOf<ProximityRemediationAction>()

        controller.start()
        advanceUntilIdle()

        assertEquals(1, backend.capabilityCalls)
        assertEquals(0, backend.startCalls)
        assertEquals(
            ProximityState.CheckingPrerequisites(blockedCapabilities),
            controller.state.value.sessionState,
        )

        controller.remediate(
            ProximityRemediationAction.RequestBluetoothPermission,
            WalletDemoProximityHostActionExecutor { action ->
                performed += action
                capabilities = readyCapabilities
                ProximityHostActionResult.Completed
            },
        )
        advanceUntilIdle()

        assertEquals(listOf(ProximityRemediationAction.RequestBluetoothPermission), performed)
        assertEquals(2, backend.capabilityCalls)
        assertEquals(0, backend.startCalls)
        chooseConnection(controller)
        assertEquals(1, backend.startCalls)
        assertEquals(session.state.value, controller.state.value.sessionState)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `selected BLE permission is offered even when NFC can start and decline allows fallback`() = runTest {
        assertTrue(fallbackCapabilities.mayStart)
        val session = FakeSession(
            ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026)
        )
        val backend = FakeBackend(session = session, capabilities = { fallbackCapabilities })
        val controller = controller(backend)
        controller.start()
        advanceUntilIdle()
        assertEquals(1, backend.capabilityCalls)
        assertEquals(0, backend.startCalls)
        assertEquals(ProximityRemediationAction.RequestBluetoothPermission, controller.state.value.automaticPermissionAction)
        controller.remediate(ProximityRemediationAction.RequestBluetoothPermission,
            WalletDemoProximityHostActionExecutor { ProximityHostActionResult.Cancelled })
        advanceUntilIdle()
        assertEquals(0, backend.startCalls)
        chooseConnection(controller)
        assertEquals(1, backend.startCalls)
        assertEquals(session.state.value, controller.state.value.sessionState)
        assertNull(controller.state.value.automaticPermissionAction)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `optional permission setup can be skipped only with a complete viable route`() = runTest {
        for (capabilities in listOf(fallbackCapabilities, blockedCapabilities)) {
            val session = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc)))
            val backend = FakeBackend(session, capabilities = { capabilities })
            val controller = controller(backend)
            controller.start()
            advanceUntilIdle()
            assertEquals(0, backend.startCalls)
            controller.continueWithAvailableConnection()
            advanceUntilIdle()
            assertEquals(0, backend.startCalls)
            if (capabilities.mayStart) chooseConnection(controller)
            assertEquals(if (capabilities.mayStart) 1 else 0, backend.startCalls)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `selected WiFi permission is offered once even when BLE can start`() = runTest {
        listOf(
            ProximityRemediationAction.RequestNearbyWifiPermission,
            ProximityRemediationAction.RequestLocalNetworkPermission,
        ).forEach { permissionAction ->
            val capabilities = wifiPermissionCapabilities(permissionAction)
            assertTrue(capabilities.mayStart)
            val backend = FakeBackend(
                session = FakeSession(
                    ProximityState.Preparing(
                        ProximityProfile.Iso180135Edition2Dis2026
                    )
                ),
                capabilities = { capabilities },
            )
            val controller = controller(backend)

            controller.start()
            advanceUntilIdle()

            assertEquals(0, backend.startCalls)
            assertEquals(permissionAction, controller.state.value.automaticPermissionAction)
            controller.remediate(permissionAction,
                WalletDemoProximityHostActionExecutor { ProximityHostActionResult.Cancelled })
            advanceUntilIdle()
            assertEquals(0, backend.startCalls)
            chooseConnection(controller)
            assertEquals(1, backend.startCalls)
            assertNull(controller.state.value.automaticPermissionAction)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `required WiFi permission is repaired before a WiFi-only session starts`() = runTest {
        for (action in listOf(
            ProximityRemediationAction.RequestNearbyWifiPermission,
            ProximityRemediationAction.RequestLocalNetworkPermission,
        )) {
            var capabilities = wifiPermissionCapabilities(action, bleSelected = false)
            assertFalse(capabilities.mayStart)
            val backend = FakeBackend(session = FakeSession(
                ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026),
            ), capabilities = { capabilities })
            val controller = controller(backend)
            controller.start()
            advanceUntilIdle()
            assertEquals(0, backend.startCalls)
            assertEquals(action, controller.state.value.automaticPermissionAction)
            controller.remediate(action, WalletDemoProximityHostActionExecutor {
                capabilities = capabilities.copy(wifiAwareRetrieval = availableSelected)
                ProximityHostActionResult.Completed
            })
            advanceUntilIdle()
            assertEquals(0, backend.startCalls)
            chooseConnection(controller)
            assertEquals(1, backend.startCalls)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `start observes the SDK session without copying protocol state`() = runTest {
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
        val backend = FakeBackend(session = session)
        val controller = controller(backend)

        startExchange(controller)
        advanceUntilIdle()

        assertEquals(1, backend.startCalls)
        val configuration = requireNotNull(backend.lastConfiguration)
        val engagement = assertIs<ProximitySessionConfiguration.ConventionalNfc>(
            configuration.session,
        )
        assertEquals(ProximityNfcHandover.Negotiated, engagement.handover)
        assertEquals(engagement.retrieval, engagement.qrFallback)
        val retrieval = engagement.retrieval
        assertNotNull(retrieval.bluetoothLowEnergy)
        assertNotNull(retrieval.nfc)
        assertEquals(session.state.value, controller.state.value.sessionState)
        assertTrue(controller.state.value.active)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `provisional NFCv2 hybrid profile selects only NFC engagement with alternate GATT BLE`() {
        val configuration = WalletDemoProximityTransportProfile.ProvisionalNfcV2Hybrid.configuration()

        val engagement = assertIs<ProximitySessionConfiguration.ProvisionalNfcV2>(
            configuration.session,
        )
        val retrieval = engagement
        val bluetooth = assertNotNull(retrieval.bluetoothLowEnergy)
        assertEquals(ProximityBleRoles.CentralClient, bluetooth.roles)
        assertEquals(ProximityBleBearerPolicy.GattOnly, bluetooth.bearerPolicy)
        assertNull(retrieval.qrFallback)
    }

    @Test
    fun `provisional NFCv2 direct profile has no fallback bearer`() {
        val configuration = WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct.configuration()

        val engagement = assertIs<ProximitySessionConfiguration.ProvisionalNfcV2>(
            configuration.session,
        )
        val retrieval = engagement
        assertNull(retrieval.bluetoothLowEnergy)
        assertNull(retrieval.qrFallback)
    }

    @Test
    fun `compatibility profiles preserve engagement choice and narrow data transfer`() {
        for (profile in listOf(WalletDemoProximityTransportProfile.Bluetooth, WalletDemoProximityTransportProfile.WifiAware)) {
            val session = assertIs<ProximitySessionConfiguration.ConventionalNfc>(profile.configuration().session)
            assertEquals(ProximityNfcHandover.Negotiated, session.handover)
            assertEquals(session.retrieval, session.qrFallback)
            assertNull(session.retrieval.nfc)
            assertEquals(profile == WalletDemoProximityTransportProfile.Bluetooth, session.retrieval.bluetoothLowEnergy != null)
            assertEquals(profile == WalletDemoProximityTransportProfile.WifiAware, session.retrieval.wifiAware)
        }
        val nfc = assertIs<ProximitySessionConfiguration.ProvisionalNfcV2>(
            WalletDemoProximityTransportProfile.ProvisionalNfcV2WifiAware.configuration().session)
        assertTrue(nfc.wifiAware)
        assertNull(nfc.bluetoothLowEnergy)
        assertNull(nfc.qrFallback)
    }

    @Test
    fun `start snapshots the selected profile before launching the session`() = runTest {
        var selected = WalletDemoProximityTransportProfile.Default
        val session = FakeSession(
            ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026)
        )
        val backend = FakeBackend(session = session)
        val controller = controller(backend) { selected }

        startExchange(controller)
        selected = WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct
        advanceUntilIdle()

        assertIs<ProximitySessionConfiguration.ConventionalNfc>(
            requireNotNull(backend.lastConfiguration).session,
        )
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `only unambiguous credentials are selected and approval contains the explicit holder choices`() = runTest {
        val session = FakeSession(ProximityState.ReviewRequired(review()))
        val controller = controller(FakeBackend(session = session))
        startExchange(controller)
        advanceUntilIdle()

        assertEquals(setOf("proof-credential"), controller.state.value.displayedCredentialIds)
        assertFalse(controller.state.value.canApprove)
        assertEquals(1, controller.state.value.selections.size)
        assertTrue(controller.state.value.selections.none { it.requestIndex == 0 })
        controller.approve()
        advanceUntilIdle()
        assertTrue(session.actions.isEmpty())

        controller.selectCredential(requestIndex = 0, credentialId = "credential-b")
        val details = withTimeout(1_000) {
            loadProximityCredentialDetails(controller.state.value.displayedReview!!, controller.state.value.displayedCredentialIds) { id ->
                if (id == "credential-a") awaitCancellation()
                if (id == "proof-credential") return@loadProximityCredentialDetails null
                WalletDemoCredential(id, "mso_mdoc", null, label = id,
                    credentialDataJson = """{"org.iso.18013.5.1":{"family_name":"Replaced"}}""")
            }
        }
        assertEquals(setOf("credential-b", "proof-credential"), details.keys)
        assertEquals(DisplayValue.Text("Example"), details.getValue("credential-b").groups
            .flatMap { it.items }.single { it.pathComponents.last() == "family_name" }.value)
        assertEquals(
            "credential-b",
            controller.state.value.selections.single { it.requestIndex == 0 }.credentialId,
        )
        assertEquals(
            setOf(familyName),
            controller.state.value.selections.single { it.requestIndex == 0 }.disclosedElements,
        )

        controller.toggleElement(requestIndex = 0, element = familyName)
        assertFalse(controller.state.value.canApprove)
        controller.approve()
        advanceUntilIdle()
        assertTrue(session.actions.isEmpty())

        controller.toggleElement(requestIndex = 0, element = familyName)
        controller.toggleElement(requestIndex = 0, element = unoffered)
        controller.approve()
        advanceUntilIdle()

        val approval = session.actions.single() as ProximityAction.Approve
        assertEquals(controller.state.value.review?.reviewId, approval.reviewId)
        assertEquals(2, approval.submission.documents.size)
        val primary = approval.submission.documents.single { it.requestIndex == 0 }
        assertEquals("credential-b", primary.credentialId)
        assertEquals(setOf(familyName), primary.disclosedElements)
        val proof = approval.submission.documents.single { it.requestIndex == 1 }
        assertEquals("proof-credential", proof.credentialId)
        assertEquals(setOf(eligibility), proof.disclosedElements)
        assertFalse(approval.submission.continueAfterResponse)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `repeated requests require an explicit choice and reset it for fresh consent`() = runTest {
        val session = FakeSession(ProximityState.ReviewRequired(review()))
        val controller = controller(FakeBackend(session = session))
        startExchange(controller)
        advanceUntilIdle()

        assertFalse(controller.state.value.continueAfterResponse)
        controller.selectCredential(0, "credential-a")
        controller.setContinueAfterResponse(true)
        controller.approve()
        advanceUntilIdle()

        val firstApproval = session.actions.single() as ProximityAction.Approve
        assertTrue(firstApproval.submission.continueAfterResponse)

        session.mutableState.value = ProximityState.AwaitingNextRequest(completedExchanges = 1)
        advanceUntilIdle()
        assertEquals(
            ProximityState.AwaitingNextRequest(completedExchanges = 1),
            controller.state.value.sessionState,
        )
        session.mutableState.value = ProximityState.ReviewRequired(review().copy(exchange = 2))
        advanceUntilIdle()

        assertFalse(controller.state.value.continueAfterResponse)
        assertFalse(controller.state.value.canApprove)
        assertTrue(controller.state.value.selections.none { it.requestIndex == 0 })
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `lifecycle interruption preserves prerequisite remediation but cancels an active exchange`() = runTest {
        val session = FakeSession(ProximityState.CheckingPrerequisites(blockedCapabilities))
        val controller = controller(FakeBackend(session = session))
        startExchange(controller)
        advanceUntilIdle()

        controller.handleLifecycleInterruption()
        advanceUntilIdle()
        assertTrue(session.actions.isEmpty())

        session.mutableState.value = ProximityState.AwaitingRequest(exchange = 1)
        advanceUntilIdle()
        controller.handleLifecycleInterruption()
        advanceUntilIdle()
        assertEquals(listOf<ProximityAction>(ProximityAction.Cancel), session.actions)
    }

    @Test
    fun `only actual system presentment exempts NFC sessions from background interruption`() = runTest {
        for (state in listOf(
            ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026),
            ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:test"))),
            ProximityState.AwaitingRequest(1),
            ProximityState.ReviewRequired(review()),
        )) {
            var presenting = false
            val session = FakeSession(state)
            val controller = WalletDemoProximityController(
                wallet = FakeBackend(session),
                scope = this,
                dispatcher = StandardTestDispatcher(testScheduler),
                systemPresentationActive = { presenting },
            )
            startExchange(controller)
            advanceUntilIdle()
            presenting = true
            controller.handleLifecycleInterruption()
            advanceUntilIdle()
            assertTrue(session.actions.isEmpty())
            presenting = false
            controller.handleLifecycleInterruption()
            advanceUntilIdle()
            assertEquals(listOf<ProximityAction>(ProximityAction.Cancel), session.actions)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `remediation dispatches only an advertised privacy-safe result and surfaces rejection`() = runTest {
        val rejection = ProximityError(
            category = ProximityErrorCategory.Capability,
            code = "bluetooth_still_unavailable",
            message = "Bluetooth is still unavailable",
            recovery = ProximityRecovery.RetryPrerequisites,
        )
        val session = FakeSession(
            initialState = ProximityState.CheckingPrerequisites(blockedCapabilities),
            actionResult = ProximityActionResult.Rejected(rejection),
        )
        val controller = controller(FakeBackend(session = session))
        startExchange(controller)
        advanceUntilIdle()

        controller.remediate(
            ProximityRemediationAction.RequestBluetoothPermission,
            WalletDemoProximityHostActionExecutor { ProximityHostActionResult.Completed },
        )
        advanceUntilIdle()

        assertEquals(
            listOf<ProximityAction>(
                ProximityAction.ReportRemediation(
                    ProximityRemediationAction.RequestBluetoothPermission,
                    ProximityHostActionResult.Completed,
                )
            ),
            session.actions,
        )
        assertEquals(rejection, controller.state.value.actionError)

        controller.remediate(
            ProximityRemediationAction.OpenApplicationSettings,
            WalletDemoProximityHostActionExecutor { ProximityHostActionResult.Completed },
        )
        advanceUntilIdle()
        assertEquals(1, session.actions.size)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `dismiss cancels an in-flight host action without reporting a late result`() = runTest {
        val session = FakeSession(ProximityState.CheckingPrerequisites(blockedCapabilities))
        val controller = controller(FakeBackend(session = session))
        val cancelled = CompletableDeferred<Unit>()
        startExchange(controller)
        advanceUntilIdle()

        controller.remediate(
            ProximityRemediationAction.RequestBluetoothPermission,
            WalletDemoProximityHostActionExecutor {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        advanceUntilIdle()
        assertEquals(
            ProximityRemediationAction.RequestBluetoothPermission,
            controller.state.value.hostActionInProgress,
        )

        controller.dismiss()
        advanceUntilIdle()

        assertTrue(cancelled.isCompleted)
        assertTrue(session.actions.isEmpty())
        assertNull(controller.state.value.hostActionInProgress)
    }

    @Test
    fun `startup cancellation closes a session returned by a cancellation-insensitive late start`() = runTest {
        val startGate = CompletableDeferred<Unit>()
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
        val backend = FakeBackend(session = session, startGate = startGate)
        val controller = controller(backend)

        startExchange(controller)
        advanceUntilIdle()
        assertEquals(1, backend.startCalls)
        controller.cancel()
        startGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, session.closeCalls)
        assertFalse(controller.state.value.active)
        assertNull(controller.state.value.sessionState)
        assertTrue(controller.state.value.selections.isEmpty())
    }

    @Test
    fun `an unreadable policy stops startup and restart before the wallet opens a session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = DemoReaderTrustSettingsController(
            PersistentDemoReaderTrustSettingsStore({ "invalid" }, {}), this, dispatcher, dispatcher,
        )
        val backend = FakeBackend(FakeSession(ProximityState.Completed(1, declined = false)))
        val controller = WalletDemoProximityController(wallet = backend,
            readerTrustSettingsProvider = settings::sessionSnapshot, scope = this, dispatcher = dispatcher)
        advanceUntilIdle()
        settings.dismissError()
        controller.start()
        controller.restart()
        advanceUntilIdle()
        assertEquals("reader_settings_unavailable", assertIs<ProximityState.Failed>(controller.state.value.sessionState).error.code)
        assertEquals(0, backend.startCalls)
    }

    @Test
    fun `reader supplied name is taken from the signing leaf without granting trust`() = runTest {
        val backend = FakeBackend(FakeSession(ProximityState.Completed(exchanges = 1, declined = true)))
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        fun encoded(pem: String) = pem.lineSequence().map(String::trim).filterNot { it.startsWith("-----") }.joinToString("")
            .replace('+', '-').replace('/', '_').trimEnd('=')
        val leaf = encoded(DemoClientIdTrust.VERIFIER2_EXAMPLE_LEAF_PEM)
        val authority = encoded(DemoClientIdTrust.PID_CZ_CA_PEM)
        val evidence = ProximityReaderEvidence(ProximityReaderAuthenticationScope.WholeRequest, listOf(leaf, authority))
        val evaluator = requireNotNull(backend.lastConfiguration).readerTrustEvaluator
        val decision = evaluator.evaluate(evidence)
        assertEquals("verifier.example.com", decision.displayName)
        assertEquals(ProximityReaderTrustState.ValidButUntrusted, decision.state)
        assertNull(evaluator.evaluate(evidence.copy(certificateChainDerBase64Url = listOf("AA", authority))).displayName)
        controller.dismiss()
    }

    @Test
    fun `transport and reader settings are combined once for each new session`() = runTest {
        val session = FakeSession(
            ProximityState.Completed(
                exchanges = 1,
                declined = false,
            )
        )
        val backend = FakeBackend(session)
        var profile = WalletDemoProximityTransportProfile.Default
        var policy = ProximityReaderPolicy.AllowAnonymousOrUntrusted
        val controller = WalletDemoProximityController(
            wallet = backend,
            profileProvider = { profile },
            readerTrustSettingsProvider = {
                ProximityReaderTrustSettings(readerPolicy = policy)
            },
            scope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        startExchange(controller)
        advanceUntilIdle()
        profile = WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct
        policy = ProximityReaderPolicy.RequireTrusted
        val first = backend.configurations.single()
        assertIs<ProximitySessionConfiguration.ConventionalNfc>(first.session)
        assertEquals(
            ProximityReaderPolicy.AllowAnonymousOrUntrusted,
            first.readerPolicy,
        )

        controller.dismiss()
        advanceUntilIdle()
        startExchange(controller)
        advanceUntilIdle()
        val second = backend.configurations.last()
        assertIs<ProximitySessionConfiguration.ProvisionalNfcV2>(second.session)
        assertEquals(
            ProximityReaderPolicy.RequireTrusted,
            second.readerPolicy,
        )
    }

    @Test
    fun `revealing prepared QR and NFC never restarts the session and QR brightness follows visibility`() = runTest {
        val qr = ProximityEngagement.Qr("mdoc:stable")
        val session = FakeSession(ProximityState.EngagementReady(listOf(qr, ProximityEngagement.Nfc)))
        val backend = FakeBackend(session)
        val controller = controller(backend)
        controller.start()
        advanceUntilIdle()
        assertEquals(0, backend.startCalls)
        assertNull(controller.state.value.displayedEngagement)
        assertFalse(controller.state.value.qrVisible)
        repeat(3) {
            controller.showEngagement(ProximityEngagementMethod.Qr)
            advanceUntilIdle()
            assertTrue(controller.state.value.qrVisible)
            assertEquals(listOf(qr, ProximityEngagement.Nfc),
                (controller.state.value.sessionState as ProximityState.EngagementReady).engagements)
            controller.showEngagement(ProximityEngagementMethod.Nfc)
            advanceUntilIdle()
            assertFalse(controller.state.value.qrVisible)
        }
        assertEquals(1, backend.startCalls)
        assertEquals(0, session.closeCalls)
        session.mutableState.value = ProximityState.EngagementReady(listOf(qr))
        advanceUntilIdle()
        assertEquals(ProximityEngagementMethod.Qr, controller.state.value.displayedEngagement)
        controller.showEngagement(ProximityEngagementMethod.Nfc)
        advanceUntilIdle()
        assertEquals(listOf(ProximityEngagementMethod.Qr), controller.state.value.engagementChoices)
        assertTrue(controller.state.value.qrVisible)
        controller.dismiss()
        advanceUntilIdle()
        assertFalse(controller.state.value.qrVisible)
    }

    @Test
    fun `connection controls cannot replace a connecting or consent exchange`() = runTest {
        val ready = listOf(ProximityEngagement.Qr("mdoc:stable"), ProximityEngagement.Nfc)
        val session = FakeSession(ProximityState.EngagementReady(ready))
        val backend = FakeBackend(session)
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        controller.showEngagement(ProximityEngagementMethod.Qr)
        advanceUntilIdle()
        for (state in listOf(ProximityState.Connecting(ready), ProximityState.ReviewRequired(review()))) {
            session.mutableState.value = state
            advanceUntilIdle()
            val before = controller.state.value
            controller.showEngagement(ProximityEngagementMethod.Nfc)
            advanceUntilIdle()
            assertEquals(before, controller.state.value)
            assertFalse(controller.state.value.qrVisible)
            assertTrue(controller.state.value.engagementChoices.isEmpty())
            assertEquals(1, backend.startCalls)
            assertEquals(0, session.closeCalls)
        }
        assertFalse(controller.state.value.canApprove)
        controller.selectCredential(0, "credential-a")
        assertTrue(controller.state.value.canApprove)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `single prepared NFC does not advertise QR merely because QR capability exists`() {
        val state = WalletDemoProximityUiState(sessionState = ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc)))
        assertEquals(listOf(ProximityEngagementMethod.Nfc), state.engagementChoices)
        assertEquals(ProximityEngagementMethod.Nfc, state.displayedEngagement)
        assertFalse(state.qrVisible)
    }

    @Test
    fun `mode refresh preserves layout and selection but removes old QR until cleanup completes`() = runTest {
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        val closed = CompletableDeferred<Unit>()
        val first = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:old"), ProximityEngagement.Nfc)), closeGate = closed)
        val next = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
        val backend = FakeBackend(first, nextSession = next)
        val controller = controller(backend, approvalModeProvider = { mode })
        startExchange(controller)
        advanceUntilIdle()
        controller.showEngagement(ProximityEngagementMethod.Qr)
        advanceUntilIdle()
        controller.refreshPreferences()
        assertEquals(1, backend.startCalls)
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        controller.refreshPreferences()
        advanceUntilIdle()
        assertTrue(controller.state.value.showsEngagement)
        assertTrue(controller.state.value.refreshingEngagement)
        assertTrue(controller.state.value.qrVisible)
        assertNull(controller.state.value.sessionState)
        controller.showEngagement(ProximityEngagementMethod.Nfc)
        advanceUntilIdle()
        controller.refreshPreferences()
        assertEquals(ProximityEngagementMethod.Qr, controller.state.value.displayedEngagement)
        assertEquals(WalletDemoProximityApprovalMode.PrepareSharing, controller.state.value.approvalMode)
        assertEquals(1, backend.startCalls)
        closed.complete(Unit)
        advanceUntilIdle()
        assertTrue(controller.state.value.refreshingEngagement)
        assertIs<ProximityApproval.PrepareBeforeSharing>(backend.lastConfiguration?.approval)
        next.mutableState.value = ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:new"), ProximityEngagement.Nfc))
        advanceUntilIdle()
        assertFalse(controller.state.value.refreshingEngagement)
        assertEquals(ProximityEngagementMethod.Qr, controller.state.value.displayedEngagement)
        assertEquals(2, backend.startCalls)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `transport changes discard stale choices and recheck the selected profile after cleanup`() = runTest {
        for ((initial, target) in listOf(
            WalletDemoProximityTransportProfile.Default to WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct,
            WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct to WalletDemoProximityTransportProfile.Default,
        )) {
            var profile = initial
            var mode = WalletDemoProximityApprovalMode.AskEachTime
            val closed = CompletableDeferred<Unit>()
            fun engagements(profile: WalletDemoProximityTransportProfile) =
                if (profile == WalletDemoProximityTransportProfile.Default) listOf(ProximityEngagement.Qr("mdoc:new"), ProximityEngagement.Nfc)
                else listOf(ProximityEngagement.Nfc)
            val first = FakeSession(ProximityState.EngagementReady(engagements(initial)), closeGate = closed)
            val next = FakeSession(ProximityState.EngagementReady(engagements(target)))
            val backend = FakeBackend(first, nextSession = next)
            val controller = controller(backend, profileProvider = { profile }, approvalModeProvider = { mode })
            startExchange(controller)
            advanceUntilIdle()
            controller.showEngagement(ProximityEngagementMethod.Qr)
            advanceUntilIdle()
            profile = target
            mode = WalletDemoProximityApprovalMode.PrepareSharing
            controller.refreshPreferences()
            assertFalse(controller.state.value.showsEngagement)
            assertTrue(controller.state.value.engagementChoices.isEmpty())
            assertFalse(controller.state.value.qrVisible)
            advanceUntilIdle()
            assertEquals(1, backend.startCalls)
            closed.complete(Unit)
            advanceUntilIdle()
            chooseConnection(controller)
            assertEquals(target.configuration().session, backend.lastConfiguration?.session)
            assertIs<ProximityApproval.PrepareBeforeSharing>(backend.lastConfiguration?.approval)
            assertEquals(target == WalletDemoProximityTransportProfile.Default,
                ProximityEngagementMethod.Qr in controller.state.value.engagementChoices)
            controller.refreshPreferences()
            assertEquals(2, backend.startCalls)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `settings changed during startup replace a blocked preflight before any session starts`() = runTest {
        var profile = WalletDemoProximityTransportProfile.Default
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        var checks = 0
        val backend = FakeBackend(FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc))),
            capabilities = { if (checks++ == 0) blockedCapabilities else readyCapabilities })
        val controller = controller(backend, profileProvider = { profile }, approvalModeProvider = { mode })
        controller.start()
        profile = WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        advanceUntilIdle()
        assertEquals(2, backend.capabilityCalls)
        assertEquals(0, backend.startCalls)
        chooseConnection(controller)
        assertEquals(1, backend.startCalls)
        assertEquals(profile.configuration().session, backend.lastConfiguration?.session)
        assertIs<ProximityApproval.PrepareBeforeSharing>(backend.lastConfiguration?.approval)
        assertEquals(listOf(ProximityEngagementMethod.Nfc), controller.state.value.engagementChoices)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `mode refresh keeps iOS NFC available for an explicit new system sheet`() = runTest {
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        var presentations = 0
        val ready = ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc))
        val backend = FakeBackend(FakeSession(ready), nextSession = FakeSession(ready),
            capabilities = { readyCapabilities.copy(session = ProximitySessionConfiguration.ProvisionalNfcV2(),
                qrEngagement = availableUnselected, nfcEngagement = availableSelected,
                bluetoothLowEnergy = availableUnselected, nfcV2Retrieval = availableSelected) })
        val controller = controller(backend, requestNfcPresentment = { presentations++ }, approvalModeProvider = { mode })
        startExchange(controller)
        advanceUntilIdle()
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        controller.refreshPreferences()
        advanceUntilIdle()
        assertNull(controller.state.value.displayedEngagement)
        assertEquals(listOf(ProximityEngagementMethod.Nfc), controller.state.value.engagementChoices)
        assertEquals(1, presentations)
        controller.showEngagement(ProximityEngagementMethod.Nfc)
        advanceUntilIdle()
        assertEquals(2, presentations)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `dismiss during mode refresh prevents a replacement session and clears layout`() = runTest {
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        val closed = CompletableDeferred<Unit>()
        val first = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:old"))), closeGate = closed)
        val backend = FakeBackend(first)
        val controller = controller(backend, approvalModeProvider = { mode })
        startExchange(controller)
        advanceUntilIdle()
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        controller.refreshPreferences()
        advanceUntilIdle()
        controller.dismiss()
        closed.complete(Unit)
        advanceUntilIdle()
        assertFalse(controller.state.value.showsEngagement)
        assertEquals(1, backend.startCalls)
    }

    @Test
    fun `failed mode refresh leaves the engagement layout and shows the failure`() = runTest {
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        var fail = false
        val backend = FakeBackend(FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:old")))),
            capabilities = { if (fail) error("unavailable") else readyCapabilities })
        val controller = controller(backend, approvalModeProvider = { mode })
        startExchange(controller)
        advanceUntilIdle()
        fail = true
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        controller.refreshPreferences()
        advanceUntilIdle()
        assertFalse(controller.state.value.showsEngagement)
        assertIs<ProximityState.Failed>(controller.state.value.sessionState)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `retry uses a preference changed while the previous exchange was connected`() = runTest {
        var mode = WalletDemoProximityApprovalMode.AskEachTime
        var profile = WalletDemoProximityTransportProfile.Default
        val session = FakeSession(ProximityState.Connecting(listOf(ProximityEngagement.Nfc)))
        val backend = FakeBackend(session)
        val controller = WalletDemoProximityController(backend, approvalModeProvider = { mode }, profileProvider = { profile },
            scope = this, dispatcher = StandardTestDispatcher(testScheduler))
        startExchange(controller)
        advanceUntilIdle()
        mode = WalletDemoProximityApprovalMode.PrepareSharing
        profile = WalletDemoProximityTransportProfile.ProvisionalNfcV2Direct
        controller.refreshPreferences()
        assertEquals(1, backend.startCalls)
        session.mutableState.value = ProximityState.Completed(1, false)
        advanceUntilIdle()
        controller.restart()
        advanceUntilIdle()
        assertEquals(mode, controller.state.value.approvalMode)
        chooseConnection(controller)
        assertEquals(profile.configuration().session, backend.lastConfiguration?.session)
        assertIs<ProximityApproval.PrepareBeforeSharing>(backend.lastConfiguration?.approval)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `retry waits for old session cleanup before starting`() = runTest {
        val closed = CompletableDeferred<Unit>()
        val session = FakeSession(ProximityState.Failed(
            ProximityError(ProximityErrorCategory.Transport, "nfc_failed", "Connection failed", ProximityRecovery.StartNewSession)), closeGate = closed)
        val backend = FakeBackend(session)
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        controller.restart()
        advanceUntilIdle()
        assertEquals(1, session.closeCalls)
        assertEquals(1, backend.startCalls)
        assertTrue(controller.state.value.selections.isEmpty())
        closed.complete(Unit)
        advanceUntilIdle()
        chooseConnection(controller)
        assertEquals(2, backend.startCalls)
        assertIs<ProximitySessionConfiguration.ConventionalNfc>(backend.lastConfiguration?.session)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `terminal NFC denial keeps its settings action available and settings recovery starts a fresh session`() = runTest {
        val denied = ProximityError(ProximityErrorCategory.Capability,
            "nfc_access_not_accepted", "NFC access was not accepted", ProximityRecovery.StartNewSession)
        val session = FakeSession(ProximityState.Failed(denied))
        val backend = FakeBackend(session)
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        val returned = CompletableDeferred<Unit>()
        controller.remediate(ProximityRemediationAction.OpenApplicationSettings, WalletDemoProximityHostActionExecutor { action ->
            assertEquals(ProximityRemediationAction.OpenApplicationSettings, action)
            assertEquals(1, session.closeCalls)
            returned.await()
            ProximityHostActionResult.Completed
        })
        advanceUntilIdle()
        assertEquals(1, backend.startCalls)
        returned.complete(Unit)
        advanceUntilIdle()
        chooseConnection(controller)
        assertEquals(2, backend.startCalls)
        assertTrue(session.actions.isEmpty())
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `actual route is visible in review even when connecting state was never observed`() = runTest {
        val route = ProximityConnectedRoute(ProximityEngagementMethod.Nfc,
            ProximityTransport.BluetoothLowEnergy)
        val session = FakeSession(ProximityState.ReviewRequired(review()), connectedRoute = route)
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        assertEquals(route, controller.state.value.connectedRoute)
        session.mutableState.value = ProximityState.Completed(1, false)
        advanceUntilIdle()
        assertEquals(route, controller.state.value.connectedRoute)
        controller.dismiss()
        advanceUntilIdle()
        assertNull(controller.state.value.connectedRoute)
    }

    @Test
    fun `no-data ends the session and keeps its result available until dismissal`() = runTest {
        val session = FakeSession(ProximityState.AwaitingRequest(2))
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        val summary = ProximityUnsatisfiedRequest(listOf(
            ProximityUnsatisfiedDocument(0, "org.example.photoid", listOf(
                ProximityRequestedElement("org.example.identity", "portrait", true),
            )),
        ))
        session.mutableState.value = ProximityState.NoData(2, summary)
        advanceUntilIdle()
        assertEquals(ProximityState.NoData(2, summary), controller.state.value.sessionState)
        assertTrue(controller.state.value.isTerminal)
        controller.dismiss()
        advanceUntilIdle()
        assertEquals(1, session.closeCalls)
        assertNull(controller.state.value.sessionState)
    }

    @Test
    fun `dismissing and reopening also waits for radio cleanup`() = runTest {
        val closeGate = CompletableDeferred<Unit>()
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026), closeGate = closeGate)
        val backend = FakeBackend(session)
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        controller.dismiss()
        controller.start()
        advanceUntilIdle()
        assertEquals(1, backend.startCalls)
        closeGate.complete(Unit)
        advanceUntilIdle()
        chooseConnection(controller)
        assertEquals(2, backend.startCalls)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `dismiss after owner cancellation still closes the session`() = runTest {
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
        val owner = SupervisorJob()
        val controller = ownedController(session, owner)
        startExchange(controller)
        advanceUntilIdle()
        owner.cancel()
        controller.dismiss()
        advanceUntilIdle()
        assertEquals(1, session.closeCalls)
        assertEquals(1, session.closeCompletions)
    }

    @Test
    fun `close cancelled before dispatch still closes the session`() = runTest {
        val session = FakeSession(ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026))
        val owner = SupervisorJob()
        val controller = ownedController(session, owner)
        startExchange(controller)
        advanceUntilIdle()
        controller.dismiss()
        owner.cancel()
        advanceUntilIdle()
        assertEquals(1, session.closeCalls)
        assertEquals(1, session.closeCompletions)
    }

    @Test
    fun `owner cancellation still finishes a suspending session close`() = runTest {
        val closeGate = CompletableDeferred<Unit>()
        val session = FakeSession(
            ProximityState.Preparing(ProximityProfile.Iso180135Edition2Dis2026),
            closeGate = closeGate,
        )
        val owner = SupervisorJob()
        val controller = ownedController(session, owner)
        startExchange(controller)
        advanceUntilIdle()
        controller.dismiss()
        advanceUntilIdle()
        assertEquals(1, session.closeCalls)
        assertEquals(0, session.closeCompletions)
        owner.cancel()
        closeGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, session.closeCompletions)
    }

    @Test
    fun `reader tap starts NFC once from idle or the chooser and never approves a request`() = runTest {
        for (chooserOpen in listOf(false, true)) {
            val session = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc)))
            val backend = FakeBackend(session)
            val controller = controller(backend)
            if (chooserOpen) {
                controller.start()
                advanceUntilIdle()
            }
            controller.startFromNfcTap()
            advanceUntilIdle()
            assertEquals(ProximityEngagementMethod.Nfc, controller.state.value.displayedEngagement)
            session.mutableState.value = ProximityState.ReviewRequired(review())
            advanceUntilIdle()
            controller.startFromNfcTap()
            advanceUntilIdle()
            assertEquals(1, backend.startCalls)
            assertTrue(session.actions.isEmpty())
            assertIs<ProximityState.ReviewRequired>(controller.state.value.sessionState)
            controller.dismiss()
            advanceUntilIdle()
        }
    }

    @Test
    fun `explicit NFC host action is available for NFC-only sessions and ignores QR and connected states`() = runTest {
        val nfc = ProximityEngagement.Nfc
        val session = FakeSession(ProximityState.EngagementReady(listOf(nfc)))
        val backend = FakeBackend(session)
        var requests = 0
        val controller = controller(backend, requestNfcPresentment = { requests += 1 })
        controller.start()
        advanceUntilIdle()
        assertNull(controller.state.value.displayedEngagement)
        assertEquals(0, requests)
        controller.showEngagement(ProximityEngagementMethod.Nfc)
        advanceUntilIdle()
        assertEquals(1, requests)
        assertEquals(ProximityEngagementMethod.Nfc, controller.state.value.displayedEngagement)
        for (next in listOf(
            ProximityState.EngagementReady(listOf(ProximityEngagement.Qr("mdoc:stable"))),
            ProximityState.Connecting(listOf(nfc)),
            ProximityState.ReviewRequired(review()),
        )) {
            session.mutableState.value = next
            advanceUntilIdle()
            controller.showEngagement(ProximityEngagementMethod.Nfc)
            advanceUntilIdle()
            assertEquals(1, requests)
        }
        assertEquals(1, backend.startCalls)
        assertEquals(0, session.closeCalls)
        controller.dismiss()
        advanceUntilIdle()
    }

    @Test
    fun `preparing creates one new session resumes NFC and retries return to explicit review`() = runTest {
        val plan = fixtureSharingPlan(review())
        val first = FakeSession(ProximityState.PreparationRequired(plan), connectedRoute =
            ProximityConnectedRoute(ProximityEngagementMethod.Nfc, ProximityTransport.Nfc))
        val next = FakeSession(ProximityState.EngagementReady(listOf(ProximityEngagement.Nfc)))
        val backend = FakeBackend(first, nextSession = next)
        var presentCalls = 0
        val controller = controller(backend, requestNfcPresentment = { presentCalls++ })
        startExchange(controller)
        advanceUntilIdle()
        assertTrue(controller.state.value.preparingApproval)
        assertFalse(controller.state.value.canApprove)
        controller.selectCredential(0, "credential-a")
        controller.setContinueAfterResponse(true)
        assertFalse(controller.state.value.continueAfterResponse)
        controller.approve()
        controller.approve()
        advanceUntilIdle()
        assertEquals(2, backend.startCalls)
        assertTrue(first.actions.isEmpty())
        assertIs<ProximityApproval.Prepared>(backend.lastConfiguration!!.approval)
        assertEquals(1, presentCalls)
        assertEquals(1, first.closeCalls)
        next.mutableState.value = ProximityState.Failed(ProximityError(ProximityErrorCategory.Policy,
            "prepared_sharing_expired", "Expired", ProximityRecovery.StartNewSession))
        advanceUntilIdle()
        controller.restart()
        advanceUntilIdle()
        assertTrue(controller.state.value.preparingApproval)
        assertFalse(controller.state.value.canApprove)
        assertEquals(2, backend.startCalls)
        assertNull(controller.state.value.preparedSharing)
        controller.dismiss()
        advanceUntilIdle()
        assertNull(controller.state.value.review)
    }

    @Test
    fun `backgrounding revokes preparation even while the new session waits for permissions`() = runTest {
        val plan = fixtureSharingPlan(review())
        val first = FakeSession(ProximityState.PreparationRequired(plan))
        val next = FakeSession(ProximityState.CheckingPrerequisites(blockedCapabilities))
        val backend = FakeBackend(first, nextSession = next)
        val controller = controller(backend)
        startExchange(controller)
        advanceUntilIdle()
        controller.selectCredential(0, "credential-a")
        controller.approve()
        advanceUntilIdle()
        assertIs<ProximityState.CheckingPrerequisites>(controller.state.value.sessionState)
        assertNotNull(controller.state.value.preparedSharing)
        controller.handleLifecycleInterruption()
        advanceUntilIdle()
        assertFalse(controller.state.value.active)
        assertNull(controller.state.value.preparedSharing)
        assertEquals(1, next.closeCalls)
    }

    @Test
    fun `requested required fields cannot be deselected and incomplete credentials cannot be approved`() = runTest {
        val required = review().let { it.copy(documents = it.documents.map { document ->
            if (document.requestIndex == 0) document.copy(requiredElements = setOf(portrait)) else document
        }) }
        val session = FakeSession(ProximityState.ReviewRequired(required))
        val controller = controller(FakeBackend(session))
        startExchange(controller)
        advanceUntilIdle()
        controller.selectCredential(0, "credential-a")
        controller.toggleElement(0, portrait)
        assertTrue(controller.state.value.canApprove)
        assertTrue(portrait in controller.state.value.selections.first().disclosedElements)
        controller.selectCredential(0, "credential-b")
        assertFalse(controller.state.value.canApprove)
        controller.approve()
        advanceUntilIdle()
        assertTrue(session.actions.isEmpty())
        controller.dismiss()
        advanceUntilIdle()
    }

    private fun TestScope.ownedController(
        session: ProximitySession,
        owner: Job,
    ): WalletDemoProximityController = WalletDemoProximityController(
        wallet = FakeBackend(session),
        scope = CoroutineScope(owner),
        dispatcher = StandardTestDispatcher(testScheduler),
    )

    private fun TestScope.startExchange(controller: WalletDemoProximityController) {
        controller.start()
        advanceUntilIdle()
        chooseConnection(controller)
    }

    private fun TestScope.chooseConnection(controller: WalletDemoProximityController) {
        val choices = controller.state.value.pendingEngagementChoices
        assertTrue(choices.isNotEmpty(), "A session starts only after a connection choice")
        controller.showEngagement(choices.firstOrNull { it == ProximityEngagementMethod.Qr } ?: choices.first())
        advanceUntilIdle()
    }

    private fun TestScope.controller(
        backend: ProximityPresentationBackend,
        requestNfcPresentment: (() -> Unit)? = null,
        approvalModeProvider: () -> WalletDemoProximityApprovalMode = { WalletDemoProximityApprovalMode.AskEachTime },
        profileProvider: () -> WalletDemoProximityTransportProfile = {
            WalletDemoProximityTransportProfile.Default
        },
    ): WalletDemoProximityController = WalletDemoProximityController(
        wallet = backend,
        profileProvider = profileProvider,
        scope = this,
        dispatcher = StandardTestDispatcher(testScheduler),
        requestNfcPresentment = requestNfcPresentment,
        approvalModeProvider = approvalModeProvider,
    )
}

private class FakeBackend(
    private val session: ProximitySession,
    private val startGate: CompletableDeferred<Unit>? = null,
    private val nextSession: ProximitySession? = null,
    private val capabilities: (() -> ProximityCapabilities)? = null,
) : ProximityPresentationBackend {
    var capabilityCalls: Int = 0
        private set
    var startCalls: Int = 0
        private set
    val configurations = mutableListOf<ProximityConfiguration>()
    val lastConfiguration: ProximityConfiguration?
        get() = configurations.lastOrNull()

    override suspend fun proximityPresentationCapabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities {
        capabilityCalls += 1
        return capabilities?.invoke() ?: readyCapabilities(configuration.session)
    }

    override suspend fun startProximityPresentation(
        configuration: ProximityConfiguration,
    ): ProximitySession {
        startCalls += 1
        configurations += configuration
        startGate?.let { withContext(NonCancellable) { it.await() } }
        return if (startCalls > 1) nextSession ?: session else session
    }
}

private class FakeSession(
    initialState: ProximityState,
    private val actionResult: ProximityActionResult = ProximityActionResult.Accepted,
    private val closeGate: CompletableDeferred<Unit>? = null,
    override val connectedRoute: ProximityConnectedRoute? = null,
    private val dispatchGate: CompletableDeferred<Unit>? = null,
) : ProximitySession {
    val mutableState = MutableStateFlow(initialState)
    override val state: StateFlow<ProximityState> = mutableState
    val actions = mutableListOf<ProximityAction>()
    var closeCalls = 0
        private set
    var closeCompletions = 0
        private set

    override suspend fun dispatch(action: ProximityAction): ProximityActionResult {
        actions += action
        dispatchGate?.await()
        if (action == ProximityAction.Cancel && actionResult == ProximityActionResult.Accepted) {
            mutableState.value = ProximityState.Cancelled
        }
        return actionResult
    }

    override suspend fun close() {
        closeCalls += 1
        closeGate?.await()
        closeCompletions += 1
    }
}

private val familyName = ProximityElementReference("org.iso.18013.5.1", "family_name")
private val portrait = ProximityElementReference("org.iso.18013.5.1", "portrait")
private val eligibility = ProximityElementReference("org.waltid.example.proof", "eligible")
private val unoffered = ProximityElementReference("org.iso.18013.5.1", "age_over_18")

private fun review(): ProximityReview = ProximityReview(
    reviewId = ProximityReviewId(Uuid.random().toString()),
    exchange = 1,
    documents = listOf(
        ProximityDocumentReview(
            requestIndex = 0,
            docType = "org.iso.18013.5.1.mDL",
            credentialOptions = listOf(
                credential("credential-a", listOf(familyName, portrait)),
                credential("credential-b", listOf(familyName)),
            ),
        ),
        ProximityDocumentReview(
            requestIndex = 1,
            docType = "org.waltid.example.proof",
            credentialOptions = listOf(credential("proof-credential", listOf(eligibility))),
        ),
    ),
    readerAuthentication = emptyList(),
    useCases = emptyList(),
    applicationAuthorizations = emptyList(),
    issuerClaimsJson = mapOf("credential-b" to """{"org.iso.18013.5.1":{"family_name":"Example"}}""",
        "proof-credential" to """{"org.waltid.example":{"eligible":true}}"""),
)

private fun credential(
    id: String,
    elements: List<ProximityElementReference>,
): ProximityCredentialOption = ProximityCredentialOption(
    credentialId = id,
    label = id,
    issuer = "Example issuer",
    validUntil = Instant.DISTANT_FUTURE,
    deviceAuthentication = ProximityDeviceAuthenticationMethod.Signature,
    requestedElements = elements.map {
        ProximityRequestedElement(
            namespace = it.namespace,
            elementIdentifier = it.elementIdentifier,
            intentToRetain = it == portrait,
        )
    },
)

private val availableSelected = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = true,
        runtime = ProximityRuntimeObservation.Available,
    )

private val availableUnselected = availableSelected.copy(selected = false)

private val readyCapabilities = ProximityCapabilities(
    session = ProximitySessionConfiguration.Qr(),
    profile = ProximityProfile.Iso180135Edition2Dis2026,
    qrEngagement = availableSelected,
    nfcEngagement = availableUnselected,
    bluetoothLowEnergy = availableSelected,
    nfcRetrieval = availableUnselected,
    nfcV2Retrieval = availableUnselected,
    wifiAwareRetrieval = availableUnselected,
)

private fun readyCapabilities(session: ProximitySessionConfiguration): ProximityCapabilities {
    val qr = when (session) {
        is ProximitySessionConfiguration.Qr -> session.retrieval
        is ProximitySessionConfiguration.ConventionalNfc -> session.qrFallback
        is ProximitySessionConfiguration.ProvisionalNfcV2 -> session.qrFallback
    }
    val nfc = (session as? ProximitySessionConfiguration.ConventionalNfc)?.retrieval
    val v2 = session as? ProximitySessionConfiguration.ProvisionalNfcV2
    return readyCapabilities.copy(
        session = session,
        qrEngagement = availableSelected.copy(selected = qr != null),
        nfcEngagement = availableSelected.copy(selected = session !is ProximitySessionConfiguration.Qr),
        bluetoothLowEnergy = availableSelected.copy(selected = qr?.bluetoothLowEnergy != null || nfc?.bluetoothLowEnergy != null || v2?.bluetoothLowEnergy != null),
        nfcRetrieval = availableSelected.copy(selected = qr?.nfc != null || nfc?.nfc != null),
        nfcV2Retrieval = availableSelected.copy(selected = v2 != null),
        wifiAwareRetrieval = availableSelected.copy(selected = qr?.wifiAware == true || nfc?.wifiAware == true || v2?.wifiAware == true),
    )
}

private val bluetoothUnavailable = ProximityError(
    category = ProximityErrorCategory.Capability,
    code = "bluetooth_permission_required",
    message = "Bluetooth permission is required",
    recovery = ProximityRecovery.RetryPrerequisites,
)

private val blockedCapabilities = readyCapabilities.copy(
    bluetoothLowEnergy = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = true,
        runtime = ProximityRuntimeObservation.Unavailable(bluetoothUnavailable, listOf(ProximityRemediationAction.RequestBluetoothPermission)),
    )
)

private val fallbackCapabilities = blockedCapabilities.copy(
    session = ProximitySessionConfiguration.ConventionalNfc(
        handover = ProximityNfcHandover.Static,
        retrieval = ProximityRetrievalOptions(
            nfc = ProximityNfcRetrievalConfiguration(),
        ),
        qrFallback = ProximityRetrievalOptions(),
    ),
    nfcEngagement = availableSelected,
    nfcRetrieval = availableSelected,
)

private val wifiPermissionUnavailable = ProximityError(
    category = ProximityErrorCategory.Capability,
    code = "wifi_permission_required",
    message = "WiFi permission is required",
    recovery = ProximityRecovery.RetryPrerequisites,
)

private fun wifiPermissionCapabilities(
    action: ProximityRemediationAction,
    bleSelected: Boolean = true,
): ProximityCapabilities = readyCapabilities.copy(
    bluetoothLowEnergy = availableSelected.copy(selected = bleSelected),
    session = ProximitySessionConfiguration.Qr(
        ProximityRetrievalOptions(
            bluetoothLowEnergy = if (bleSelected) ProximityBleConfiguration() else null,
            wifiAware = true,
        ),
    ),
    wifiAwareRetrieval = ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        selected = true,
        runtime = ProximityRuntimeObservation.Unavailable(wifiPermissionUnavailable, listOf(action)),
    )
)

/** Host-only fixture. Permission invariants are covered by real signed-request tests in the SDK module. */
private fun fixtureSharingPlan(review: ProximityReview): ProximitySharingPlan {
    val scopeType = Class.forName("id.walt.wallet2.mobile.proximity.ProximityApprovalScope")
    val digest = ByteString(ByteArray(32) { 1 })
    val credentials = review.documents.flatMap { it.credentialOptions }.associate { it.credentialId to digest }
    val scope = scopeType.declaredConstructors.single().apply { isAccessible = true }.newInstance(
        ProximityProfile.Iso180135Edition2Dis2026, "fixture-reader", digest, credentials, emptyList<Any>(),
    )
    return ProximitySharingPlan::class.java.declaredConstructors.single { it.parameterCount == 8 }
        .apply { isAccessible = true }.newInstance(Any(), review, scope, null, null, null, 56, null) as ProximitySharingPlan
}
