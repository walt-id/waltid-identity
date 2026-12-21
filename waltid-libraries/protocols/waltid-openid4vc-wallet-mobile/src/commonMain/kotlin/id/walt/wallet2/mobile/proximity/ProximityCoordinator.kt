package id.walt.wallet2.mobile.proximity

import id.walt.cose.Cose
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.proximity.EngagementContext
import id.walt.mdoc.proximity.MdocDeviceEngagementFactory
import id.walt.mdoc.proximity.MdocEngagementMode
import id.walt.mdoc.proximity.MdocEngagementSource
import id.walt.mdoc.proximity.MdocHolderProtocolEngine
import id.walt.mdoc.proximity.MdocHolderSessionResult
import id.walt.mdoc.proximity.MdocHolderSessionState
import id.walt.mdoc.proximity.MdocProtocolFeature
import id.walt.mdoc.proximity.MdocProximityProfile
import id.walt.mdoc.proximity.MdocSessionCapabilities
import id.walt.mdoc.proximity.ProximityException
import id.walt.mdoc.proximity.ProximityTransportKind
import id.walt.mdoc.proximity.ProximityTransportProvider
import id.walt.mdoc.proximity.QrMdocEngagementSource
import id.walt.mdoc.proximity.mobile.BleBearerPolicy
import id.walt.mdoc.proximity.mobile.BleMdocRoleSelection
import id.walt.mdoc.proximity.mobile.BleMdocRoles
import id.walt.mdoc.proximity.mobile.BleProximityAvailability
import id.walt.mdoc.proximity.mobile.BleProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.BleProximityTransportFactory
import id.walt.mdoc.proximity.mobile.BleServiceUuid
import id.walt.mdoc.proximity.mobile.NfcHostAvailability
import id.walt.mdoc.proximity.mobile.NfcHostPlatformAdapter
import id.walt.mdoc.proximity.mobile.NfcMdocEngagementConfiguration
import id.walt.mdoc.proximity.mobile.NfcMdocEngagementProfile
import id.walt.mdoc.proximity.mobile.NfcMdocEngagementScope
import id.walt.mdoc.proximity.mobile.NfcMdocEngagementSource
import id.walt.mdoc.proximity.mobile.NfcV2MaximumCommandDataLength
import id.walt.mdoc.proximity.mobile.WifiAwareProximityAvailability
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportConfiguration
import id.walt.mdoc.proximity.mobile.WifiAwareProximityTransportFactory
import id.walt.wallet2.data.Wallet
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi

@OptIn(ExperimentalSerializationApi::class)
private fun ProximityNfcRetrievalConfiguration.toTransportMethod(): DeviceRetrievalMethod.Nfc =
    DeviceRetrievalMethod.Nfc(maximumCommandDataLength.toUInt(), maximumResponseDataLength.toUInt())

internal class ProximityCoordinator(
    private val wallet: Wallet,
    private val bleTransportFactory: BleProximityTransportFactory?,
    private val nfcHostPlatformAdapter: NfcHostPlatformAdapter? = null,
    private val sessionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val wifiAwareTransportFactory: WifiAwareProximityTransportFactory? = null,
) {
    /** Permanently closes admission before wallet material is removed. Never await under activeMutex. */
    suspend fun shutdown() {
        val closing = activeMutex.withLock { closed = true; active }
        closing?.close()
    }
    suspend fun capabilities(
        configuration: ProximityConfiguration,
    ): ProximityCapabilities {
        val owned = configuration.snapshot()
        val bleConfiguration = owned.session.bleConfiguration
        val bleSelected = bleConfiguration != null
        val bleAvailability = if (bleSelected) {
            bleTransportFactory?.capability(bleConfiguration.roles.toTransportSelection())
                ?: BleProximityAvailability.Unavailable(
                    code = "ble_transport_unavailable",
                    message = "BLE proximity presentation is unavailable on this wallet platform",
                )
        } else null
        val nfcEngagementSelected = owned.session !is ProximitySessionConfiguration.Qr
        val nfcRetrievalSelected = owned.session.nfcRetrieval?.nfc != null || owned.session.qrRetrieval?.nfc != null
        val nfcV2RetrievalSelected =
            owned.session is ProximitySessionConfiguration.ProvisionalNfcV2
        val nfcSelected = nfcEngagementSelected || nfcRetrievalSelected
        val nfcAvailability = if (nfcSelected) {
            nfcHostPlatformAdapter?.capability()
                ?: NfcHostAvailability.Unavailable(
                    code = "nfc_host_unavailable",
                    message = "NFC host-card presentation is unavailable on this wallet platform",
                )
        } else null
        val wifiAwareSelected = owned.session.wifiAwareSelected
        val wifiAwareAvailability = if (wifiAwareSelected) {
            wifiAwareTransportFactory?.capability()
                ?: WifiAwareProximityAvailability.Unavailable(
                    implemented = false,
                    code = "wifi_aware_platform_unsupported",
                    message = "Wi-Fi Aware proximity presentation is not implemented on this wallet platform",
                )
        } else null
        return ProximityCapabilities(
            profile = owned.profile,
            session = owned.session,
            qrEngagement = availableCapability(owned.session.qrRetrieval != null),
            nfcEngagement = nfcCapability(
                nfcEngagementSelected,
                nfcHostPlatformAdapter != null,
                nfcAvailability,
            ),
            bluetoothLowEnergy = bleCapability(
                bleSelected,
                bleTransportFactory != null,
                bleAvailability,
            ),
            nfcRetrieval = nfcCapability(
                nfcRetrievalSelected,
                nfcHostPlatformAdapter != null,
                nfcAvailability,
            ),
            nfcV2Retrieval = nfcCapability(
                nfcV2RetrievalSelected,
                nfcHostPlatformAdapter != null,
                nfcAvailability,
            ).copy(profilePermitted = owned.profile != ProximityProfile.Iso1801352021),
            wifiAwareRetrieval = wifiAwareCapability(
                selected = wifiAwareSelected,
                implemented = wifiAwareTransportFactory != null,
                availability = wifiAwareAvailability,
            ),
        )
    }
    suspend fun start(
        configuration: ProximityConfiguration,
    ): ProximitySession {
        val owned = configuration.snapshot()
        return activeMutex.withLock {
            check(!closed) { "This wallet has been closed for deletion" }
            check(active == null) { "A proximity presentation session is already active for this wallet" }
            val initialCapabilities = capabilities(owned)
            val session = ProximitySessionImpl(
                wallet = wallet,
                configuration = owned,
                bleTransportFactory = bleTransportFactory,
                nfcHostPlatformAdapter = nfcHostPlatformAdapter,
                wifiAwareTransportFactory = wifiAwareTransportFactory,
                capabilityCheck = { capabilities(owned) },
                initialCapabilities = initialCapabilities,
                sessionDispatcher = sessionDispatcher,
                onTerminal = { completed ->
                    activeMutex.withLock {
                        if (active === completed) active = null
                    }
                },
            )
            active = session
            session.start()
            session
        }
    }

    private val activeMutex = Mutex()


    private var active: ProximitySessionImpl? = null

    private var closed = false
}

private class ProximitySessionImpl(
    private val wallet: Wallet,
    private val configuration: ProximityConfiguration,
    private val bleTransportFactory: BleProximityTransportFactory?,
    private val nfcHostPlatformAdapter: NfcHostPlatformAdapter?,
    private val wifiAwareTransportFactory: WifiAwareProximityTransportFactory?,
    private val capabilityCheck: suspend () -> ProximityCapabilities,
    initialCapabilities: ProximityCapabilities,
    sessionDispatcher: CoroutineDispatcher,
    private val onTerminal: suspend (ProximitySessionImpl) -> Unit,
) : ProximitySession {
    @OptIn(DelicateCoroutinesApi::class)
    fun start() {
        // Admission already belongs to this session. Enter its finally block even if cancelled before dispatch.
        sessionJob = scope.launch(start = CoroutineStart.ATOMIC) { runSession() }
    }
    override suspend fun dispatchStatusReviewed(action: ProximityAction, reviewedStatus: Map<String, String>): ProximityActionResult =
        if (action is ProximityAction.Approve) owner.dispatch(action, reviewedStatus.toMap()) else dispatch(action)
    override suspend fun dispatch(action: ProximityAction): ProximityActionResult {
        val result = owner.dispatch(action)
        if (action is ProximityAction.Cancel && result is ProximityActionResult.Accepted) {
            close()
        }
        return result
    }
    override suspend fun close(): Unit = withContext(NonCancellable) {
        owner.cancel()
        (configuration.approval as? ProximityApproval.Prepared)?.sharing?.revoke()
        sessionJob.cancelAndJoin()
    }
    private val lifecycleJob = SupervisorJob()
    private val scope = CoroutineScope(lifecycleJob + sessionDispatcher)
    private val prerequisiteRetry = Channel<Unit>(Channel.CONFLATED)
    private val owner = ProximitySessionOwner(
        ProximityState.CheckingPrerequisites(initialCapabilities), prerequisiteRetry,
        approval = configuration.approval,
        canReviewWhileConnected = {
            nfcHostPlatformAdapter?.isUserInteractionBlocked != true
        },
    )
    private val initialCapabilities = initialCapabilities
    override val state: StateFlow<ProximityState> = owner.state

    override val sharingPlan: ProximitySharingPlan? get() = owner.sharingPlan
    override val delivery: ProximityDelivery get() = owner.delivery

    private lateinit var sessionJob: Job

    private val engineReference = MutableStateFlow<MdocHolderProtocolEngine?>(null)

    override val connectedRoute: ProximityConnectedRoute?
        get() = engineReference.value?.connectedRoute?.let { route ->
            ProximityConnectedRoute(
                engagement = when (route.engagement) {
                    MdocEngagementMode.Qr -> ProximityEngagementMethod.Qr
                    MdocEngagementMode.Nfc -> ProximityEngagementMethod.Nfc
                },
                transport = when (route.transport) {
                    ProximityTransportKind.BLE -> ProximityTransport.BluetoothLowEnergy
                    ProximityTransportKind.NFC -> ProximityTransport.Nfc
                    ProximityTransportKind.WIFI_AWARE -> ProximityTransport.WifiAware
                },
            )
        }

    private suspend fun runSession() {
        var runtime: CryptoRuntime? = null
        var eDeviceKey: Key? = null
        var qrDeviceKey: Key? = null
        var expiryJob: Job? = null
        var revocationJob: Job? = null
        try {
            currentCoroutineContext().ensureActive()
            val prepared = (configuration.approval as? ProximityApproval.Prepared)?.sharing
            if (prepared != null) {
                prepared.claim(wallet)?.let {
                    owner.publish(ProximityState.Failed(it))
                    return
                }
                val worker = currentCoroutineContext().job
                expiryJob = scope.launch {
                    delay(prepared.remaining)
                    if (owner.invalidatePrepared(approvalError("prepared_sharing_expired", "Prepared sharing expired. Approve again before connecting."))) {
                        worker.cancel()
                    }
                }
                revocationJob = scope.launch {
                    prepared.revoked.first { it }
                    if (owner.invalidatePrepared(approvalError("prepared_sharing_cancelled", "Prepared sharing was cancelled."))) {
                        worker.cancel()
                    }
                }
            }
            var prerequisites = initialCapabilities
            while (!prerequisites.mayStart) {
                prerequisites.permanentFailure?.let {
                    owner.publish(ProximityState.Failed(it))
                    return
                }
                owner.publish(ProximityState.CheckingPrerequisites(prerequisites))
                prerequisiteRetry.receive()
                prerequisites = capabilityCheck()
            }
            owner.publish(ProximityState.Preparing(configuration.profile))
            runtime = CryptoRuntime(defaultSoftwareKeyProviders())
            eDeviceKey = runtime.generateSoftwareKey(
                GenerateSoftwareKeyRequest(
                    id = KeyId("mdoc-session-${Uuid.random()}"),
                    spec = KeySpec.Ec(EcCurve.P256),
                    usages = setOf(KeyUsage.KEY_AGREEMENT),
                )
            )
            // Distinct keys yield distinct mandatory-derived NAN service names for concurrent routes.
            if (configuration.session.nfcWifiAware && configuration.session.qrRetrieval?.wifiAware == true &&
                prerequisites.nfcMayStart && prerequisites.qrMayStart && prerequisites.wifiAwareRetrieval.mayStart
            ) {
                qrDeviceKey = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
                    id = KeyId("mdoc-qr-session-${Uuid.random()}"),
                    spec = KeySpec.Ec(EcCurve.P256),
                    usages = setOf(KeyUsage.KEY_AGREEMENT),
                ))
            }
            val engagementFactory = MdocDeviceEngagementFactory()
            val eDeviceKeyBytes = engagementFactory.encodeEDeviceKeyBytes(eDeviceKey)
            val profile = configuration.profile.toEngineProfile()
            val capabilities = MdocSessionCapabilities.forSession(
                profile = profile,
                key = eDeviceKey,
                selectedFeatures = when (configuration.profile) {
                    ProximityProfile.Iso1801352021 -> emptySet()
                    ProximityProfile.Iso180135Edition2Dis2026,
                    ProximityProfile.EudiArf3Fcaf202608 -> setOf(
                        MdocProtocolFeature.READER_AUTH_ALL,
                        MdocProtocolFeature.EXTENDED_REQUESTS,
                    )
                },
            )
            val processor = ProximityRequestProcessor(
                wallet = wallet,
                configuration = configuration,
                readerAuthenticationAlgorithms = READER_AUTHENTICATION_ALGORITHMS,
            )
            owner.attach(processor)
            val engagementSources = buildEngagementSources(
                prerequisites = prerequisites,
                eDeviceKeyBytes = eDeviceKeyBytes,
                qrDeviceKey = qrDeviceKey,
                qrDeviceKeyBytes = qrDeviceKey?.let { engagementFactory.encodeEDeviceKeyBytes(it) } ?: eDeviceKeyBytes,
                engagementFactory = engagementFactory,
            )
            val engine = MdocHolderProtocolEngine(
                eDeviceKey = eDeviceKey,
                engagementSources = engagementSources,
                requestProcessor = processor,
                consentHandler = owner,
                engagementContext = EngagementContext(
                    profile = profile,
                    maximumMessageBytes = configuration.maximumMessageBytes,
                    engagementMode = if (configuration.session.qrRetrieval != null) {
                        MdocEngagementMode.Qr
                    } else {
                        MdocEngagementMode.Nfc
                    },
                ),
                capabilities = capabilities,
            )
            engineReference.value = engine
            val stateCollector = scope.launch {
                engine.state.collect(::publishEngineState)
            }
            val result = try {
                engine.run()
            } finally {
                withContext(NonCancellable) { stateCollector.cancelAndJoin() }
            }
            when (result) {
                is MdocHolderSessionResult.NoData -> owner.publish(ProximityState.NoData(
                    result.exchange, checkNotNull(processor.takeUnsatisfiedRequest(result.exchange)) {
                        "An unmatched request must retain its requested-document context"
                    },
                ))
                is MdocHolderSessionResult.Completed -> owner.publish(
                    ProximityState.Completed(result.exchanges, declined = false))
                is MdocHolderSessionResult.Declined -> owner.publish(
                    ProximityState.Completed(result.exchange, declined = true))
                is MdocHolderSessionResult.Failed -> owner.publish(
                    ProximityState.Failed(result.error.toWalletError()))
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { owner.cancel() }
            throw cancelled
        } catch (failure: ProximityException) {
            owner.publish(ProximityState.Failed(failure.error.toWalletError()))
        } catch (_: Throwable) {
            owner.publish(ProximityState.Failed(
                ProximityError(
                    category = ProximityErrorCategory.Internal,
                    code = "session_preparation_failed",
                    message = "The proximity presentation session could not be prepared",
                    recovery = ProximityRecovery.StartNewSession,
                )
            ))
        } finally {
            withContext(NonCancellable) {
                expiryJob?.cancelAndJoin()
                revocationJob?.cancelAndJoin()
                owner.cancel()
                qrDeviceKey?.capabilities?.deleter?.let { deleter -> runCatching { deleter.delete() } }
                eDeviceKey?.capabilities?.deleter?.let { deleter -> runCatching { deleter.delete() } }
                runtime?.let { runCatching { it.close() } }
                prerequisiteRetry.close()
                onTerminal(this@ProximitySessionImpl)
                lifecycleJob.complete()
            }
        }
    }

    private fun buildEngagementSources(
        prerequisites: ProximityCapabilities,
        eDeviceKeyBytes: ByteString,
        qrDeviceKey: Key?,
        qrDeviceKeyBytes: ByteString,
        engagementFactory: MdocDeviceEngagementFactory,
    ): List<MdocEngagementSource> {
        val selected = configuration.session
        fun newProviders(
            ble: ProximityBleConfiguration?, wifiAware: Boolean, keyBytes: ByteString, sharedBleUuid: Boolean = false,
        ): List<ProximityTransportProvider> = buildList {
            if (ble != null && prerequisites.bluetoothLowEnergy.mayStart) add(
                requireNotNull(bleTransportFactory).create(BleProximityTransportConfiguration(
                    roles = ble.roles.createTransactionRoles(sharedBleUuid),
                    bearerPolicy = ble.bearerPolicy.toTransportPolicy(),
                    eDeviceKeyBytes = keyBytes,
                ))
            )
            if (wifiAware && prerequisites.wifiAwareRetrieval.mayStart) add(
                requireNotNull(wifiAwareTransportFactory).create(WifiAwareProximityTransportConfiguration(keyBytes))
            )
        }
        val qrPlan = selected.qrRetrieval
        val nfcDirect = selected.nfcRetrieval?.nfc?.takeIf { prerequisites.nfcRetrieval.mayStart }?.toTransportMethod()
        val qrDirect = qrPlan?.nfc?.takeIf { prerequisites.nfcRetrieval.mayStart }?.toTransportMethod()
        fun nfcSource(scope: NfcMdocEngagementScope): NfcMdocEngagementSource = NfcMdocEngagementSource(
            configuration = NfcMdocEngagementConfiguration(
                scope = scope,
                conventionalRetrieval = nfcDirect.takeUnless { scope is NfcMdocEngagementScope.QrOnly },
                qrRetrieval = qrDirect.takeUnless { scope is NfcMdocEngagementScope.NfcOnly },
            ),
            platform = requireNotNull(nfcHostPlatformAdapter),
            alternateTransportProviders = if (scope is NfcMdocEngagementScope.QrOnly) emptyList() else newProviders(selected.nfcBle, selected.nfcWifiAware, eDeviceKeyBytes,
                sharedBleUuid = selected is ProximitySessionConfiguration.ConventionalNfc &&
                    selected.handover == ProximityNfcHandover.Static),
            qrTransportProviders = if (scope is NfcMdocEngagementScope.NfcOnly) emptyList() else newProviders(qrPlan?.bluetoothLowEnergy, qrPlan?.wifiAware == true, qrDeviceKeyBytes),
            engagementFactory = engagementFactory,
            qrDeviceKey = qrDeviceKey.takeIf { scope is NfcMdocEngagementScope.QrAndNfc },
        )
        val source = when {
            prerequisites.nfcMayStart -> {
                val profile = when (selected) {
                    is ProximitySessionConfiguration.Qr -> error("QR configuration cannot start NFC engagement")
                    is ProximitySessionConfiguration.ConventionalNfc -> when (selected.handover) {
                        ProximityNfcHandover.Static -> NfcMdocEngagementProfile.Static
                        ProximityNfcHandover.Negotiated -> NfcMdocEngagementProfile.Negotiated
                    }
                    is ProximitySessionConfiguration.ProvisionalNfcV2 ->
                        NfcMdocEngagementProfile.ProvisionalV2(NfcV2MaximumCommandDataLength(selected.maximumCommandDataLength))
                }
                nfcSource(if (prerequisites.qrMayStart) NfcMdocEngagementScope.QrAndNfc(profile) else NfcMdocEngagementScope.NfcOnly(profile))
            }
            prerequisites.qrMayStart && qrDirect != null -> nfcSource(NfcMdocEngagementScope.QrOnly)
            prerequisites.qrMayStart -> QrMdocEngagementSource(newProviders(qrPlan?.bluetoothLowEnergy, qrPlan?.wifiAware == true, qrDeviceKeyBytes), engagementFactory = engagementFactory)
            else -> error("Proximity prerequisites passed without a viable selected route")
        }
        return listOf(source)
    }

    private suspend fun publishEngineState(engineState: MdocHolderSessionState) {
        val next = when (engineState) {
            MdocHolderSessionState.Idle -> return
            is MdocHolderSessionState.Preparing -> ProximityState.Preparing(configuration.profile)
            is MdocHolderSessionState.EngagementReady -> ProximityState.EngagementReady(
                engineState.toWalletEngagements()
            )
            is MdocHolderSessionState.Connecting -> ProximityState.Connecting(
                engineState.toWalletEngagements()
            )
            is MdocHolderSessionState.AwaitingRequest ->
                ProximityState.AwaitingRequest(engineState.exchange)
            is MdocHolderSessionState.ReviewRequired -> return // Published by the consent gate after it is dispatchable.
            is MdocHolderSessionState.SendingResponse ->
                ProximityState.SendingResponse(engineState.exchange)
            is MdocHolderSessionState.AwaitingNextRequest ->
                ProximityState.AwaitingNextRequest(engineState.completedExchanges)
            is MdocHolderSessionState.Terminating ->
                ProximityState.Terminating(engineState.exchange)
            // A protocol result can precede physical response draining, notably Core NFC GET RESPONSE.
            // Publish terminal results only after engine.run() has closed the winning bearer.
            is MdocHolderSessionState.Declined,
            is MdocHolderSessionState.NoData,
            is MdocHolderSessionState.Completed,
            is MdocHolderSessionState.Failed,
            MdocHolderSessionState.Cancelled -> return
        }
        owner.publish(next)
    }

    private fun MdocHolderSessionState.EngagementReady.toWalletEngagements():
        List<ProximityEngagement> = walletEngagements(qrPayload, engagementModes)

    private fun MdocHolderSessionState.Connecting.toWalletEngagements():
        List<ProximityEngagement> = walletEngagements(qrPayload, engagementModes)

    private fun walletEngagements(
        qrPayload: String?,
        modes: Set<MdocEngagementMode>,
    ): List<ProximityEngagement> = buildList {
        if (MdocEngagementMode.Qr in modes) {
            add(ProximityEngagement.Qr(requireNotNull(qrPayload) { "QR engagement payload is missing" }))
        }
        if (MdocEngagementMode.Nfc in modes) add(ProximityEngagement.Nfc)
    }

    private companion object {
        val READER_AUTHENTICATION_ALGORITHMS: Set<Int> = setOf(
            Cose.Algorithm.ES256,
            Cose.Algorithm.ESP256,
            Cose.Algorithm.ES384,
            Cose.Algorithm.ESP384,
            Cose.Algorithm.ES512,
            Cose.Algorithm.ESP512,
            Cose.Algorithm.EdDSA,
            Cose.Algorithm.Ed25519,
            Cose.Algorithm.Ed448,
        )
    }
}

private fun ProximityBleBearerPolicy.toTransportPolicy(): BleBearerPolicy = when (this) {
    ProximityBleBearerPolicy.GattOnly -> BleBearerPolicy.GattOnly
    ProximityBleBearerPolicy.PreferL2cap -> BleBearerPolicy.PreferL2cap
}

private fun ProximityBleRoles.toTransportSelection(): BleMdocRoleSelection = when (this) {
    ProximityBleRoles.CentralClient -> BleMdocRoleSelection.CENTRAL_CLIENT
    ProximityBleRoles.PeripheralServer -> BleMdocRoleSelection.PERIPHERAL_SERVER
    ProximityBleRoles.Dual -> BleMdocRoleSelection.DUAL
}

private fun ProximityBleRoles.createTransactionRoles(sharedUuid: Boolean): BleMdocRoles = when (this) {
    ProximityBleRoles.CentralClient -> BleMdocRoles.CentralClient(transactionUuid())
    ProximityBleRoles.PeripheralServer -> BleMdocRoles.PeripheralServer(transactionUuid())
    ProximityBleRoles.Dual -> {
        val reader = transactionUuid()
        var holder = if (sharedUuid) reader else transactionUuid()
        while (!sharedUuid && holder == reader) holder = transactionUuid()
        BleMdocRoles.Dual(reader, holder)
    }
}

private fun transactionUuid(): BleServiceUuid = BleServiceUuid.parse(Uuid.random().toString())

private fun availableCapability(selected: Boolean): ProximityTransportCapability =
    ProximityTransportCapability(
        implemented = true,
        profilePermitted = true,
        runtime = ProximityRuntimeObservation.Available,
        selected = selected,
    )

private fun bleCapability(
    selected: Boolean,
    implemented: Boolean,
    availability: BleProximityAvailability?,
): ProximityTransportCapability = when (availability) {
    BleProximityAvailability.Available -> availableCapability(selected)
    is BleProximityAvailability.Unavailable -> unavailableCapability(
        selected = selected,
        implemented = implemented,
        code = availability.code,
        message = availability.message,
        remediationActions = availability.code.toRemediationActions(),
    )
    null -> ProximityTransportCapability(
        implemented = implemented, profilePermitted = true, selected = selected,
        runtime = ProximityRuntimeObservation.NotChecked,
    )
}

private fun nfcCapability(
    selected: Boolean,
    implemented: Boolean,
    availability: NfcHostAvailability?,
): ProximityTransportCapability = when (availability) {
    NfcHostAvailability.Available -> availableCapability(selected)
    is NfcHostAvailability.Unavailable -> unavailableCapability(
        selected = selected,
        implemented = implemented,
        code = availability.code,
        message = availability.message,
        remediationActions = availability.code.toRemediationActions(),
    )
    null -> ProximityTransportCapability(
        implemented = implemented, profilePermitted = true, selected = selected,
        runtime = ProximityRuntimeObservation.NotChecked,
    )
}

private fun wifiAwareCapability(
    selected: Boolean,
    implemented: Boolean,
    availability: WifiAwareProximityAvailability?,
): ProximityTransportCapability = when (availability) {
    WifiAwareProximityAvailability.Available -> availableCapability(selected)
    is WifiAwareProximityAvailability.Unavailable -> unavailableCapability(
        selected = selected,
        implemented = implemented && availability.implemented,
        code = availability.code,
        message = availability.message,
        remediationActions = availability.code.toRemediationActions(),
    )
    null -> ProximityTransportCapability(
        implemented = implemented, profilePermitted = true, selected = selected,
        runtime = ProximityRuntimeObservation.NotChecked,
    )
}

private fun unavailableCapability(
    selected: Boolean,
    implemented: Boolean = false,
    code: String,
    message: String,
    remediationActions: List<ProximityRemediationAction> = emptyList(),
): ProximityTransportCapability {
    val actions = if (implemented) remediationActions else emptyList()
    val retry = actions.any { it != ProximityRemediationAction.UseSupportedDevice }
    return ProximityTransportCapability(
        implemented = implemented,
        profilePermitted = true,
        selected = selected,
        runtime = ProximityRuntimeObservation.Unavailable(
            error = ProximityError(
                category = ProximityErrorCategory.Capability,
                code = code,
                message = message,
                recovery = if (retry) ProximityRecovery.RetryPrerequisites else ProximityRecovery.None,
            ),
            remediationActions = actions,
        ),
    )
}

private fun ProximityProfile.toEngineProfile(): MdocProximityProfile = when (this) {
    ProximityProfile.Iso1801352021 -> MdocProximityProfile.ISO_18013_5_2021
    ProximityProfile.Iso180135Edition2Dis2026 -> MdocProximityProfile.ISO_18013_5_ED2_DIS_2026
    ProximityProfile.EudiArf3Fcaf202608 -> MdocProximityProfile.EUDI_ARF_3_FCAF_2026_08
}
