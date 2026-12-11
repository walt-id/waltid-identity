@file:OptIn(ExperimentalSerializationApi::class, ExperimentalCoroutinesApi::class)

package id.walt.wallet2.mobile

import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto.utils.Base64Utils.decodeFromBase64Url
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.engagement.BleCentralMode
import id.walt.mdoc.objects.engagement.BlePeripheralMode
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.proximity.FakeProximityLoopback
import id.walt.mdoc.proximity.FakeTransportProvider
import id.walt.mdoc.proximity.MdocSessionCipher
import id.walt.mdoc.proximity.ProximityCloseReason
import id.walt.mdoc.proximity.ProximityTransportKind
import id.walt.mdoc.proximity.ReaderSelectedTransportProvider
import id.walt.mdoc.proximity.mobile.BleMdocRoleSelection
import id.walt.mdoc.proximity.mobile.BleMdocRoles
import id.walt.mdoc.proximity.mobile.BleProximityAvailability
import id.walt.mdoc.proximity.mobile.BleProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.NfcHostApduRouter
import id.walt.mdoc.proximity.mobile.NfcHostAvailability
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.NfcHostPreparation
import id.walt.mdoc.proximity.mobile.PreparedNfcHostSession
import id.walt.mdoc.proximity.mobile.WifiAwareProximityAvailability
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.mobile.proximity.ProximityAction
import id.walt.wallet2.mobile.proximity.ProximityActionResult
import id.walt.wallet2.mobile.proximity.ProximityApproval
import id.walt.wallet2.mobile.proximity.ProximityApprovalScope
import id.walt.wallet2.mobile.proximity.ProximityBleConfiguration
import id.walt.wallet2.mobile.proximity.ProximityConfiguration
import id.walt.wallet2.mobile.proximity.ProximityConnectedRoute
import id.walt.wallet2.mobile.proximity.ProximityCoordinator
import id.walt.wallet2.mobile.proximity.ProximityCredentialOption
import id.walt.wallet2.mobile.proximity.ProximityDeviceAuthenticationMethod
import id.walt.wallet2.mobile.proximity.ProximityDocumentReview
import id.walt.wallet2.mobile.proximity.ProximityDocumentSubmission
import id.walt.wallet2.mobile.proximity.ProximityElementReference
import id.walt.wallet2.mobile.proximity.ProximityEngagement
import id.walt.wallet2.mobile.proximity.ProximityEngagementMethod
import id.walt.wallet2.mobile.proximity.ProximityHostActionResult
import id.walt.wallet2.mobile.proximity.ProximityNfcHandover
import id.walt.wallet2.mobile.proximity.ProximityNfcRetrievalConfiguration
import id.walt.wallet2.mobile.proximity.ProximityPreparationResult
import id.walt.wallet2.mobile.proximity.ProximityProfile
import id.walt.wallet2.mobile.proximity.ProximityRecovery
import id.walt.wallet2.mobile.proximity.ProximityRemediationAction
import id.walt.wallet2.mobile.proximity.ProximityRequestedElement
import id.walt.wallet2.mobile.proximity.ProximityRetrievalOptions
import id.walt.wallet2.mobile.proximity.ProximityReview
import id.walt.wallet2.mobile.proximity.ProximityReviewId
import id.walt.wallet2.mobile.proximity.ProximityRuntimeObservation
import id.walt.wallet2.mobile.proximity.ProximitySession
import id.walt.wallet2.mobile.proximity.ProximitySessionConfiguration
import id.walt.wallet2.mobile.proximity.ProximitySharingPlan
import id.walt.wallet2.mobile.proximity.ProximityState
import id.walt.wallet2.mobile.proximity.ProximitySubmission
import id.walt.wallet2.mobile.proximity.ProximityTransport
import id.walt.wallet2.mobile.proximity.legalActions
import id.walt.wallet2.mobile.proximity.nfcRetrieval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

class ProximityCoordinatorTest {
    @Test
    fun `encrypted unmatched request reaches the public terminal state after closing the session`() = runTest {
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) {
                val factory = RecordingTransportFactory(BleProximityAvailability.Available)
                val coordinator = ProximityCoordinator(Wallet("unmatched-request"), factory)
                val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
                val session = coordinator.start(ProximityConfiguration())
                try {
                    val qr = session.awaitEngagements().filterIsInstance<ProximityEngagement.Qr>().single()
                    val engagementBytes = qr.payload.removePrefix("mdoc:").decodeFromBase64Url()
                    val engagement = coseCompliantCbor.decodeFromByteArray<DeviceEngagement>(engagementBytes)
                    val readerKey = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                        KeyId("unmatched-reader"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.KEY_AGREEMENT),
                    ))
                    val readerPublic = assertIs<EncodedKey.Jwk>(readerKey.capabilities.publicKeyExporter!!.exportPublicKey()).toCoseKey()
                    val readerBytes = coseCompliantCbor.encodeToByteArray(readerPublic)
                    val transcript = SessionTranscript.forQr(engagementBytes, readerBytes)
                    val cipher = MdocSessionCipher.establishForReader(readerKey, engagement.security.eDeviceKey.value,
                        MdocCryptoHelper.buildSessionTranscriptBytes(transcript))
                    try {
                        val reader = factory.loopbacks.single().reader
                        val request = DeviceRequest("org.example.photoid", mapOf("org.example.identity" to listOf("portrait")), intentToRetain = true)
                        reader.send(ByteString(coseCompliantCbor.encodeToByteArray(SessionEstablishment(
                            ByteStringWrapper(readerPublic, readerBytes), cipher.encrypt(coseCompliantCbor.encodeToByteArray(request)),
                        ))))
                        val terminal = assertIs<ProximityState.NoData>(session.state.first {
                            it is ProximityState.NoData || it is ProximityState.Failed
                        })
                        assertEquals(1, terminal.exchange)
                        val document = terminal.unsatisfiedRequest.documents.single()
                        assertEquals("org.example.photoid", document.docType)
                        assertEquals(listOf(ProximityRequestedElement("org.example.identity", "portrait", true)), document.requestedElements)
                        val messages = mutableListOf<SessionData>()
                        while (true) messages += coseCompliantCbor.decodeFromByteArray<SessionData>((reader.receive() ?: break).toByteArray())
                        assertEquals(20u, messages.last().status)
                        val response = coseCompliantCbor.decodeFromByteArray<DeviceResponse>(cipher.decrypt(messages.mapNotNull { it.data }.single()))
                        assertEquals(0u, response.status)
                        assertEquals(null, response.documents)
                        assertTrue(terminal.legalActions.isEmpty())
                        session.close()
                        assertEquals(terminal, session.state.value)
                    } finally { cipher.close() }
                } finally {
                    session.close()
                    runtime.close()
                }
            }
        }
    }

    @Test
    fun `wallet shutdown closes the session and permanently rejects new admission`() = runTest {
        val coordinator = ProximityCoordinator(Wallet("deleting"), RecordingTransportFactory(
            BleProximityAvailability.Unavailable("ble_powered_off", "Bluetooth is off")),
            sessionDispatcher = StandardTestDispatcher(testScheduler))
        val session = coordinator.start(ProximityConfiguration())
        coordinator.shutdown()
        assertIs<ProximityState.Cancelled>(session.state.value)
        assertFailsWith<IllegalStateException> { coordinator.start(ProximityConfiguration()) }
        coordinator.shutdown() // idempotent without holding the admission lock while closing.
    }

    @Test
    fun `prepared deadline and revocation close a permission-blocked session and release admission`() = runTest {
        for (cancel in listOf(false, true)) {
            val wallet = Wallet("prepared-blocked-$cancel")
            val factory = RecordingTransportFactory(BleProximityAvailability.Unavailable("ble_powered_off", "Bluetooth is off"))
            val coordinator = ProximityCoordinator(wallet, factory, sessionDispatcher = StandardTestDispatcher(testScheduler))
            val reference = ProximityElementReference("org.iso.18013.5.1", "given_name")
            val review = ProximityReview(ProximityReviewId(Uuid.random().toString()), 1, listOf(
                ProximityDocumentReview(0, "org.iso.18013.5.1.mDL", listOf(ProximityCredentialOption(
                    "credential", "Identity", null, Instant.DISTANT_FUTURE, ProximityDeviceAuthenticationMethod.Signature,
                    listOf(ProximityRequestedElement(reference.namespace, reference.elementIdentifier, false)),
                ))),
            ), emptyList(), emptyList(), emptyList())
            val digest = ByteString(ByteArray(32))
            val time = TestTimeSource()
            val plan = ProximitySharingPlan(wallet, review, ProximityApprovalScope(ProximityProfile.Iso180135Edition2Dis2026,
                "reader", digest, mapOf("credential" to digest), emptyList()), timeSource = time)
            val sharing = assertIs<ProximityPreparationResult.Prepared>(plan.approve(ProximitySubmission(listOf(
                ProximityDocumentSubmission(0, "credential", setOf(reference)),
            )))).sharing
            val session = coordinator.start(ProximityConfiguration(approval = ProximityApproval.Prepared(sharing)))
            runCurrent()
            assertIs<ProximityState.CheckingPrerequisites>(session.state.value)
            if (cancel) sharing.revoke() else {
                time += 60.seconds
                advanceTimeBy(60_000)
            }
            runCurrent()
            assertEquals(if (cancel) "prepared_sharing_cancelled" else "prepared_sharing_expired",
                assertIs<ProximityState.Failed>(session.state.value).error.code)
            assertTrue(factory.configurations.isEmpty())
            val fresh = coordinator.start(ProximityConfiguration())
            fresh.close()
        }
    }

    @Test
    fun `closing or cancelling before the worker starts releases the wallet for a fresh session`() = runTest {
        for (dispatchCancel in listOf(false, true)) {
            val factory = RecordingTransportFactory(
                BleProximityAvailability.Unavailable("ble_powered_off", "Bluetooth is off"),
            )
            val coordinator = ProximityCoordinator(
                Wallet("cancel-before-worker-$dispatchCancel"), factory,
                sessionDispatcher = StandardTestDispatcher(testScheduler),
            )
            val first = coordinator.start(ProximityConfiguration())
            if (dispatchCancel) {
                assertEquals(ProximityActionResult.Accepted, first.dispatch(ProximityAction.Cancel))
            } else {
                first.close()
            }
            assertIs<ProximityState.Cancelled>(first.state.value)
            val restarted = coordinator.start(ProximityConfiguration())
            assertIs<ProximityState.CheckingPrerequisites>(restarted.state.value)
            restarted.close()
            assertTrue(factory.configurations.isEmpty())
        }
    }

    @Test
    fun `capability preflight is side effect free and maps remediation`() = runTest {
        val factory = RecordingTransportFactory(
            BleProximityAvailability.Unavailable(
                code = "ble_permission_missing",
                message = "Bluetooth permission is missing",
            )
        )
        val coordinator = ProximityCoordinator(Wallet("preflight"), factory)

        val capabilities = coordinator.capabilities(ProximityConfiguration())

        assertEquals(1, factory.capabilityCalls)
        assertTrue(factory.configurations.isEmpty())
        assertFalse(capabilities.mayStart)
        assertEquals("ble_permission_missing", capabilities.bluetoothLowEnergy.unavailable?.code)
        assertEquals(
            listOf(ProximityRemediationAction.RequestBluetoothPermission),
            capabilities.bluetoothLowEnergy.remediationActions,
        )
    }

    @Test
    fun `NFC capability preflight is side effect free and does not invent entitlement remediation`() = runTest {
        val nfc = RecordingNfcHostAdapter(
            NfcHostAvailability.Unavailable(
                code = "nfc_entitlement_missing",
                message = "The signed application is missing the managed HCE entitlement",
            )
        )
        val coordinator = ProximityCoordinator(
            Wallet("nfc-preflight"),
            RecordingTransportFactory(BleProximityAvailability.Available),
            nfc,
        )
        val configuration = ProximityConfiguration(
            session = ProximitySessionConfiguration.ConventionalNfc(
                handover = ProximityNfcHandover.Negotiated,
                retrieval = ProximityRetrievalOptions(
                    nfc = ProximityNfcRetrievalConfiguration(),
                ),
                qrFallback = ProximityRetrievalOptions(
                    nfc = ProximityNfcRetrievalConfiguration(),
                )
            ),
        )

        val capabilities = coordinator.capabilities(configuration)

        assertTrue(capabilities.mayStart)
        assertEquals(1, nfc.capabilityCalls)
        assertEquals(0, nfc.prepareCalls)
        assertFalse(capabilities.nfcEngagement.mayStart)
        assertFalse(capabilities.nfcRetrieval.mayStart)
        assertEquals("nfc_entitlement_missing", capabilities.nfcEngagement.unavailable?.code)
        assertTrue(capabilities.nfcEngagement.remediationActions.isEmpty())
        assertEquals(ProximityRecovery.None, capabilities.nfcEngagement.unavailable?.recovery)
    }

    @Test
    fun `NFC-only configuration remains blocked when the host is unavailable`() = runTest {
        val nfc = RecordingNfcHostAdapter(
            NfcHostAvailability.Unavailable("nfc_powered_off", "NFC is powered off")
        )
        val coordinator = ProximityCoordinator(Wallet("nfc-only-blocked"), null, nfc)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.ConventionalNfc(
                    handover = ProximityNfcHandover.Static,
                    retrieval = ProximityRetrievalOptions(
                        bluetoothLowEnergy = null,
                        nfc = ProximityNfcRetrievalConfiguration(),
                    )
                ),
            )
        )

        val state = assertIs<ProximityState.CheckingPrerequisites>(session.state.value)
        assertFalse(state.capabilities.mayStart)
        assertEquals(
            listOf(ProximityRemediationAction.EnableNfc),
            state.capabilities.remediationActions,
        )
        assertEquals(0, nfc.prepareCalls)
        session.close()
    }

    @Test
    fun `NFCv2-only session reports its same-channel retrieval independently of conventional NFC`() = runTest {
        val ble = RecordingTransportFactory(
            BleProximityAvailability.Unavailable("ble_powered_off", "Bluetooth is powered off")
        )
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("nfc-v2-capability"), ble, nfc)
        val configuration = ProximityConfiguration(
            session = ProximitySessionConfiguration.ProvisionalNfcV2(bluetoothLowEnergy = null),
        )

        val capabilities = coordinator.capabilities(configuration)

        assertTrue(capabilities.mayStart)
        assertTrue(capabilities.nfcEngagement.mayStart)
        assertTrue(capabilities.nfcV2Retrieval.mayStart)
        assertFalse(capabilities.nfcRetrieval.selected)
        assertFalse(capabilities.nfcRetrieval.mayStart)
        assertFalse(capabilities.bluetoothLowEnergy.selected)
        assertFalse(capabilities.bluetoothLowEnergy.mayStart)
        assertEquals(0, ble.capabilityCalls)
    }

    @Test
    fun `QR engagement with NFC retrieval arms one NFC host without exposing NFC engagement`() = runTest {
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("qr-nfc"), null, nfc)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.Qr(
                    ProximityRetrievalOptions(
                    bluetoothLowEnergy = null,
                    nfc = ProximityNfcRetrievalConfiguration(),
                )
                ),
            )
        )

        val engagements = session.awaitEngagements()
        assertEquals(1, nfc.prepareCalls)
        assertEquals(1, engagements.size)
        assertIs<ProximityEngagement.Qr>(engagements.single())
        session.close()
    }

    @Test
    fun `combined engagement falls back to QR and BLE when NFC is unavailable`() = runTest {
        val ble = RecordingTransportFactory(BleProximityAvailability.Available)
        val nfc = RecordingNfcHostAdapter(
            NfcHostAvailability.Unavailable("nfc_system_ineligible", "NFC HCE is ineligible")
        )
        val coordinator = ProximityCoordinator(Wallet("combined-fallback"), ble, nfc)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.ConventionalNfc(
                    handover = ProximityNfcHandover.Negotiated,
                    retrieval = ProximityRetrievalOptions(),
                    qrFallback = ProximityRetrievalOptions()
                ),
            )
        )

        val engagements = session.awaitEngagements()
        assertEquals(1, ble.configurations.size)
        assertEquals(0, nfc.prepareCalls)
        assertEquals(1, engagements.size)
        assertIs<ProximityEngagement.Qr>(engagements.single())
        session.close()
    }

    @Test
    fun `unimplemented Wi-Fi Aware remains truthful without blocking or instantiating BLE fallback`() = runTest {
        val ble = RecordingTransportFactory(BleProximityAvailability.Available)
        val coordinator = ProximityCoordinator(
            wallet = Wallet("wifi-aware-ios-fallback"),
            bleTransportFactory = ble,
        )
        val unselected = coordinator.capabilities(ProximityConfiguration(profile = ProximityProfile.Iso1801352021))
        assertFalse(unselected.wifiAwareRetrieval.implemented)
        assertIs<ProximityRuntimeObservation.NotChecked>(unselected.wifiAwareRetrieval.runtime)
        assertFalse(unselected.nfcV2Retrieval.profilePermitted)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.Qr(ProximityRetrievalOptions(
                    wifiAware = true,
                ))
            )
        )

        val engagements = session.awaitEngagements()
        assertTrue(ble.configurations.isNotEmpty())
        assertTrue(engagements.any { it is ProximityEngagement.Qr })
        session.close()

        val only = ProximityConfiguration(session = ProximitySessionConfiguration.Qr(
            ProximityRetrievalOptions(bluetoothLowEnergy = null, wifiAware = true)))
        val capabilities = coordinator.capabilities(only)
        assertFalse(capabilities.wifiAwareRetrieval.implemented)
        assertEquals("wifi_aware_platform_unsupported", capabilities.wifiAwareRetrieval.unavailable?.code)
        assertTrue(capabilities.remediationActions.isEmpty())
        val unsupported = coordinator.start(only)
        val failed = assertIs<ProximityState.Failed>(unsupported.state.first { it is ProximityState.Failed })
        assertEquals("wifi_aware_platform_unsupported", failed.error.code)
        unsupported.close()
    }

    @Test
    fun `Wi-Fi Aware can be the only QR retrieval and receives session-bound key bytes`() = runTest {
        val wifiAware = RecordingWifiAwareTransportFactory(WifiAwareProximityAvailability.Available)
        val coordinator = ProximityCoordinator(
            wallet = Wallet("wifi-aware-only"),
            bleTransportFactory = null,
            wifiAwareTransportFactory = wifiAware,
        )
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.Qr(ProximityRetrievalOptions(
                    bluetoothLowEnergy = null,
                    wifiAware = true,
                ))
            )
        )

        val engagements = session.awaitEngagements()
        assertEquals(1, wifiAware.configurations.size)
        assertTrue(wifiAware.configurations.single().eDeviceKeyBytes.size > 0)
        assertIs<ProximityEngagement.Qr>(engagements.single())
        session.close()
    }

    @Test
    fun `concurrent QR and NFC Wi-Fi use distinct device keys and matching BLE Ident inputs`() = runTest {
        for (handover in ProximityNfcHandover.entries) {
            val ble = RecordingTransportFactory(BleProximityAvailability.Available)
            val wifi = RecordingWifiAwareTransportFactory(WifiAwareProximityAvailability.Available)
            val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
            val coordinator = ProximityCoordinator(Wallet("isolated-wifi-$handover"), ble, nfc,
                wifiAwareTransportFactory = wifi)
            val plan = ProximityRetrievalOptions(wifiAware = true)
            val session = coordinator.start(ProximityConfiguration(
                session = ProximitySessionConfiguration.ConventionalNfc(handover, plan, plan)))
            val engagements = session.awaitEngagements()
            assertEquals(2, engagements.size)
            assertEquals(2, wifi.configurations.size)
            assertEquals(2, ble.configurations.size)
            assertNotEquals(wifi.configurations[0].eDeviceKeyBytes, wifi.configurations[1].eDeviceKeyBytes)
            assertEquals(wifi.configurations.map { it.eDeviceKeyBytes }, ble.configurations.map { it.eDeviceKeyBytes })
            val nfcRoles = assertIs<BleMdocRoles.Dual>(ble.configurations[0].roles)
            val qrRoles = assertIs<BleMdocRoles.Dual>(ble.configurations[1].roles)
            assertEquals(handover == ProximityNfcHandover.Static, nfcRoles.readerServiceUuid == nfcRoles.mdocServiceUuid)
            assertNotEquals(qrRoles.readerServiceUuid, qrRoles.mdocServiceUuid)
            session.close()
        }
    }

    @Test
    fun `Wi-Fi-only QR fallback and NFCv2 derive independent viable routes`() = runTest {
        for (nfcAvailable in listOf(false, true)) for (wifiAvailable in listOf(false, true)) {
            val nfc = RecordingNfcHostAdapter(if (nfcAvailable) NfcHostAvailability.Available
                else NfcHostAvailability.Unavailable("nfc_unavailable", "Unavailable"))
            val wifi = RecordingWifiAwareTransportFactory(if (wifiAvailable) WifiAwareProximityAvailability.Available
                else WifiAwareProximityAvailability.Unavailable(true, "wifi_unavailable", "Unavailable"))
            val coordinator = ProximityCoordinator(Wallet("wifi-route-$nfcAvailable-$wifiAvailable"), null, nfc,
                wifiAwareTransportFactory = wifi)
            val result = coordinator.capabilities(ProximityConfiguration(
                session = ProximitySessionConfiguration.ProvisionalNfcV2(
                    qrFallback = ProximityRetrievalOptions(bluetoothLowEnergy = null, wifiAware = true),
                    wifiAware = true,
                )))
            assertEquals(wifiAvailable, result.qrMayStart)
            assertEquals(nfcAvailable, result.nfcMayStart)
            assertEquals(nfcAvailable || wifiAvailable, result.mayStart)
            assertTrue(wifi.configurations.isEmpty())
            assertEquals(0, nfc.prepareCalls)
        }
    }

    @Test
    fun `unselected Wi-Fi is not probed or reported unavailable`() = runTest {
        val wifi = RecordingWifiAwareTransportFactory(WifiAwareProximityAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("wifi-not-checked"), null,
            wifiAwareTransportFactory = wifi)
        val capabilities = coordinator.capabilities(ProximityConfiguration())
        assertEquals(0, wifi.capabilityCalls)
        assertFalse(capabilities.wifiAwareRetrieval.selected)
        assertTrue(capabilities.wifiAwareRetrieval.implemented)
        assertIs<ProximityRuntimeObservation.NotChecked>(capabilities.wifiAwareRetrieval.runtime)
    }

    @Test
    fun `combined QR and NFC engagement gets distinct BLE transaction configurations`() = runTest {
        val ble = RecordingTransportFactory(BleProximityAvailability.Available)
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("combined-uuids"), ble, nfc)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.ProvisionalNfcV2(
                    bluetoothLowEnergy = ProximityBleConfiguration(),
                    qrFallback = ProximityRetrievalOptions(
                        bluetoothLowEnergy = ProximityBleConfiguration(),
                        nfc = null
                    )
                ),
            )
        )

        val engagements = session.awaitEngagements()
        assertEquals(2, ble.configurations.size)
        assertEquals(1, nfc.prepareCalls)
        assertEquals(2, engagements.size)
        assertTrue(engagements.any { it is ProximityEngagement.Qr })
        assertTrue(engagements.any { it is ProximityEngagement.Nfc })
        assertEquals(
            ble.configurations[0].eDeviceKeyBytes,
            ble.configurations[1].eDeviceKeyBytes,
        )
        assertNotEquals(ble.configurations[0].roles, ble.configurations[1].roles)
        session.close()
    }

    @Test
    fun `static NFC dual-role BLE uses the shared carrier UUID while QR stays distinct`() = runTest {
        val ble = RecordingTransportFactory(BleProximityAvailability.Available)
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("static-dual-role"), ble, nfc)
        val session = coordinator.start(ProximityConfiguration(
            session = ProximitySessionConfiguration.ConventionalNfc(
                handover = ProximityNfcHandover.Static,
                retrieval = ProximityRetrievalOptions(),
                qrFallback = ProximityRetrievalOptions(),
            ),
        ))
        try {
            val engagements = session.awaitEngagements()
            assertEquals(2, engagements.size)
            assertEquals(1, nfc.prepareCalls)
            val nfcRoles = assertIs<BleMdocRoles.Dual>(ble.configurations[0].roles)
            val qrRoles = assertIs<BleMdocRoles.Dual>(ble.configurations[1].roles)
            assertEquals(nfcRoles.readerServiceUuid, nfcRoles.mdocServiceUuid)
            assertNotEquals(qrRoles.readerServiceUuid, qrRoles.mdocServiceUuid)
        } finally { session.close() }
    }

    @Test
    fun `combined NFCv2 session omits an unusable QR path instead of failing preparation`() = runTest {
        val ble = RecordingTransportFactory(
            BleProximityAvailability.Unavailable("ble_powered_off", "Bluetooth is powered off")
        )
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("combined-nfc-v2-only"), ble, nfc)
        val session = coordinator.start(
            ProximityConfiguration(
                session = ProximitySessionConfiguration.ProvisionalNfcV2(
                    bluetoothLowEnergy = ProximityBleConfiguration(),
                    qrFallback = ProximityRetrievalOptions(
                        bluetoothLowEnergy = ProximityBleConfiguration(),
                        nfc = null
                    )
                ),
            )
        )

        val engagements = session.awaitEngagements()

        assertEquals(1, nfc.prepareCalls)
        assertEquals(1, engagements.size)
        assertIs<ProximityEngagement.Nfc>(engagements.single())
        session.close()
    }

    @Test
    fun `both close callers wait for platform cleanup even when the first caller is cancelled`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available) {
            entered.complete(Unit)
            release.await()
        }
        val coordinator = ProximityCoordinator(Wallet("drain"), null, nfc)
        val configuration = ProximityConfiguration(session = ProximitySessionConfiguration.ProvisionalNfcV2())
        val session = coordinator.start(configuration)
        session.awaitEngagements()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
        try {
            entered.await()
            first.cancel()
            val second = launch(start = CoroutineStart.UNDISPATCHED) { session.close() }
            runCurrent()
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            assertFailsWith<IllegalStateException> { coordinator.start(configuration) }
            release.complete(Unit)
            second.join()
            val fresh = coordinator.start(configuration)
            fresh.awaitEngagements()
            fresh.close()
            first.join()
            assertEquals(2, nfc.prepareCalls)
        } finally {
            release.complete(Unit)
            session.close()
        }
    }

    @Test
    fun `wallet admits one active session and rotates session key and UUIDs`() = runTest {
        val factory = RecordingTransportFactory(BleProximityAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("single-session"), factory)

        val first = coordinator.start(ProximityConfiguration())
        first.awaitConnection()
        assertEquals(ProximityConnectedRoute(
            ProximityEngagementMethod.Qr, ProximityTransport.BluetoothLowEnergy,
        ), first.connectedRoute)
        assertFailsWith<IllegalStateException> {
            coordinator.start(ProximityConfiguration())
        }
        val retainedRoute = first.connectedRoute
        first.close()
        assertEquals(retainedRoute, first.connectedRoute)

        val second = coordinator.start(ProximityConfiguration())
        second.awaitConnection()
        second.close()

        assertEquals(2, factory.configurations.size)
        val firstConfiguration = factory.configurations[0]
        val secondConfiguration = factory.configurations[1]
        assertFalse(
            firstConfiguration.eDeviceKeyBytes.toByteArray()
                .contentEquals(secondConfiguration.eDeviceKeyBytes.toByteArray())
        )
        val firstRoles = assertIs<BleMdocRoles.Dual>(firstConfiguration.roles)
        val secondRoles = assertIs<BleMdocRoles.Dual>(secondConfiguration.roles)
        assertNotEquals(firstRoles.readerServiceUuid, secondRoles.readerServiceUuid)
        assertNotEquals(firstRoles.mdocServiceUuid, secondRoles.mdocServiceUuid)
        assertNotEquals(firstRoles.readerServiceUuid, firstRoles.mdocServiceUuid)
        assertTrue(firstConfiguration.eDeviceKeyBytes.size > 0)
    }

    @Test
    fun `unavailable session accepts only current remediation and retries without session material`() = runTest {
        val factory = RecordingTransportFactory(
            BleProximityAvailability.Unavailable(
                code = "ble_powered_off",
                message = "Bluetooth is powered off",
            )
        )
        val coordinator = ProximityCoordinator(Wallet("remediation"), factory)
        val session = coordinator.start(ProximityConfiguration())
        val blocked = assertIs<ProximityState.CheckingPrerequisites>(session.state.value)

        assertFalse(blocked.capabilities.mayStart)
        assertTrue(factory.configurations.isEmpty())
        assertIs<ProximityActionResult.Rejected>(
            session.dispatch(
                ProximityAction.ReportRemediation(
                    ProximityRemediationAction.OpenApplicationSettings,
                    ProximityHostActionResult.Completed,
                )
            )
        )
        assertEquals(
            ProximityActionResult.Accepted,
            session.dispatch(
                ProximityAction.ReportRemediation(
                    ProximityRemediationAction.EnableBluetooth,
                    ProximityHostActionResult.Failed,
                )
            )
        )
        assertTrue(factory.configurations.isEmpty())

        factory.availability = BleProximityAvailability.Available
        assertEquals(
            ProximityActionResult.Accepted,
            session.dispatch(
                ProximityAction.ReportRemediation(
                    ProximityRemediationAction.EnableBluetooth,
                    ProximityHostActionResult.Completed,
                )
            )
        )
        session.awaitConnection()
        assertEquals(1, factory.configurations.size)
        session.close()
    }

    @Test
    fun `unavailable NFC cannot lend its BLE bearer to an NFC-only QR fallback`() = runTest {
        val ble = RecordingTransportFactory(BleProximityAvailability.Available)
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Unavailable("nfc_powered_off", "NFC is off"))
        val coordinator = ProximityCoordinator(Wallet("crossed-routes"), ble, nfc)
        for (handover in ProximityNfcHandover.entries) {
            val configuration = ProximityConfiguration(
                session = ProximitySessionConfiguration.ConventionalNfc(
                    handover = handover,
                    retrieval = ProximityRetrievalOptions(),
                    qrFallback = ProximityRetrievalOptions(
                        bluetoothLowEnergy = null,
                        nfc = ProximityNfcRetrievalConfiguration(),
                    ),
                ),
            )
            val capabilities = coordinator.capabilities(configuration)
            assertTrue(capabilities.bluetoothLowEnergy.mayStart)
            assertFalse(capabilities.qrMayStart)
            assertFalse(capabilities.nfcMayStart)
            assertFalse(capabilities.mayStart)
            val session = coordinator.start(configuration)
            assertIs<ProximityState.CheckingPrerequisites>(session.state.value)
            session.close()
        }
        assertTrue(ble.configurations.isEmpty())
        assertEquals(0, nfc.prepareCalls)
    }

    @Test
    fun `missing optional BLE factory does not block a usable direct NFC route`() = runTest {
        val nfc = RecordingNfcHostAdapter(NfcHostAvailability.Available)
        val coordinator = ProximityCoordinator(Wallet("nfc-without-ble"), null, nfc)
        for (handover in ProximityNfcHandover.entries) {
            val configuration = ProximityConfiguration(
                session = ProximitySessionConfiguration.ConventionalNfc(
                    handover = handover,
                    retrieval = ProximityRetrievalOptions(
                        nfc = ProximityNfcRetrievalConfiguration(),
                    ),
                    qrFallback = ProximityRetrievalOptions(),
                ),
            )
            val capabilities = coordinator.capabilities(configuration)
            assertFalse(capabilities.qrMayStart)
            assertTrue(capabilities.nfcMayStart)
            val session = coordinator.start(configuration)
            assertIs<ProximityEngagement.Nfc>(session.awaitEngagements().single())
            session.close()
        }
        assertEquals(2, nfc.prepareCalls)
    }

    private suspend fun ProximitySession.awaitConnection() {
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) {
                state.first { it is ProximityState.Connecting }
            }
        }
    }

    private suspend fun ProximitySession.awaitEngagements(): List<ProximityEngagement> =
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) {
                when (val current = state.first {
                    it is ProximityState.EngagementReady ||
                        it is ProximityState.Connecting || it is ProximityState.Failed
                }) {
                    is ProximityState.EngagementReady -> current.engagements
                    is ProximityState.Connecting -> current.engagements
                    else -> error("Unexpected proximity state $current")
                }
            }
        }

    private class RecordingNfcHostAdapter(
        var availability: NfcHostAvailability,
        private val onClose: suspend () -> Unit = {},
    ) : NfcHostPlatformAdapter {
        var capabilityCalls: Int = 0
        var prepareCalls: Int = 0
        val routers: MutableList<NfcHostApduRouter> = mutableListOf()

        override suspend fun capability(): NfcHostAvailability {
            capabilityCalls++
            return availability
        }

        override suspend fun prepare(
            router: NfcHostApduRouter,
            sessionScope: CoroutineScope,
        ): NfcHostPreparation {
            prepareCalls++
            routers += router
            return NfcHostPreparation.Ready(
                object : PreparedNfcHostSession {
                    override suspend fun close(reason: ProximityCloseReason) = onClose()
                }
            )
        }
    }

    private class RecordingTransportFactory(
        var availability: BleProximityAvailability,
    ) : BleProximityTransportFactory {
        var capabilityCalls: Int = 0
        val configurations: MutableList<BleProximityTransportConfiguration> = mutableListOf()
        val loopbacks: MutableList<FakeProximityLoopback> = mutableListOf()

        override suspend fun capability(roles: BleMdocRoleSelection): BleProximityAvailability {
            capabilityCalls++
            return availability
        }

        override fun create(configuration: BleProximityTransportConfiguration): ReaderSelectedTransportProvider {
            configurations += configuration
            val loopback = FakeProximityLoopback.create()
            loopbacks += loopback
            return FakeTransportProvider(
                method = when (val roles = configuration.roles) {
                    is BleMdocRoles.CentralClient -> DeviceRetrievalMethod.Ble(
                        centralMode = BleCentralMode(roles.readerServiceUuid.encoded().toByteArray()),
                    )
                    is BleMdocRoles.PeripheralServer -> DeviceRetrievalMethod.Ble(
                        peripheralMode = BlePeripheralMode(roles.mdocServiceUuid.encoded().toByteArray()),
                    )
                    is BleMdocRoles.Dual -> DeviceRetrievalMethod.Ble(
                        centralMode = BleCentralMode(roles.readerServiceUuid.encoded().toByteArray()),
                        peripheralMode = BlePeripheralMode(roles.mdocServiceUuid.encoded().toByteArray()),
                    )
                },
                connection = loopback.holder,
            )
        }
    }

    private class RecordingWifiAwareTransportFactory(
        var availability: WifiAwareProximityAvailability,
    ) : WifiAwareProximityTransportFactory {
        var capabilityCalls = 0
        val configurations = mutableListOf<WifiAwareProximityTransportConfiguration>()

        override suspend fun capability(): WifiAwareProximityAvailability {
            capabilityCalls++
            return availability
        }

        override fun create(
            configuration: WifiAwareProximityTransportConfiguration,
        ): ReaderSelectedTransportProvider {
            configurations += configuration
            return FakeTransportProvider(
                method = DeviceRetrievalMethod.WifiAware(
                    passphraseInfo = "holder-secret-123456",
                    supportedBands = byteArrayOf(0x04),
                ),
                connection = FakeProximityLoopback.create(kind = ProximityTransportKind.WIFI_AWARE).holder,
            )
        }
    }
}
