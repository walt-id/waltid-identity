@file:OptIn(
    ExperimentalSerializationApi::class,
    ExperimentalCoroutinesApi::class,
    ExperimentalUnsignedTypes::class,
)

package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.cose.CoseKey
import id.walt.cose.coseCompliantCbor
import id.walt.cose.toCoseKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.toPublicJwk
import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.encoding.ExactCbor
import id.walt.mdoc.objects.SessionTranscript
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceResponse
import id.walt.mdoc.objects.edition2.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.engagement.BlePeripheralEndpoint
import id.walt.mdoc.objects.engagement.DeviceEngagement
import id.walt.mdoc.objects.engagement.DeviceEngagementSecurity
import id.walt.mdoc.objects.engagement.DeviceRetrievalMethod
import id.walt.mdoc.objects.session.SessionData
import id.walt.mdoc.objects.session.SessionEstablishment
import id.walt.mdoc.objects.session.SessionStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.io.encoding.Base64
import kotlin.time.Duration

/**
 * Encoded holder engagement and optional QR representation.
 *
 * @constructor Keep the exact bytes used to create the reader-facing representation.
 */
data class MdocEngagement(
    /** Original DeviceEngagement bytes and decoded fields. */
    val engagement: ExactCbor<DeviceEngagement>,
    /** Exact QR text, or null when the engagement travels over NFC. */
    val qrPayload: String?,
)

/** Exact placement rules for retrieval methods and QR encoding in one Device Engagement. */
enum class MdocDeviceEngagementPlacement {
    /** Embed the advertised retrieval methods in a QR engagement. */
    QR,
    /** Use the conventional NFC Connection Handover representation. */
    NFC_CONNECTION_HANDOVER,
    /** Use the provisional NFCv2 representation for compatible peers. */
    PROVISIONAL_NFC_V2,
}

/**
 * Encodes the holder's ephemeral public key and session capabilities.
 *
 * @constructor Create a stateless encoder for fresh engagements.
 */
class MdocDeviceEngagementFactory {
    /** Encodes the complete `EDeviceKeyBytes = #6.24(bstr .cbor EDeviceKey)` value. */
    suspend fun encodeEDeviceKeyBytes(eDeviceKey: Key): ByteString =
        ByteString(
            coseCompliantCbor.encodeToByteArray(
                CborElement.serializer(),
                CborByteString(encodePublicDeviceKey(eDeviceKey).encoded, 24u),
            )
        )

    /** Creates the placement-specific engagement. Use its exact encoded bytes throughout this session. */
    suspend fun create(
        eDeviceKey: Key,
        methods: List<DeviceRetrievalMethod>,
        context: EngagementContext,
        capabilities: MdocSessionCapabilities,
        placement: MdocDeviceEngagementPlacement = if (context.engagementMode is MdocEngagementMode.Qr) {
            MdocDeviceEngagementPlacement.QR
        } else {
            MdocDeviceEngagementPlacement.NFC_CONNECTION_HANDOVER
        },
    ): MdocEngagement {
        val methods = methods.map { it.snapshot() }
        require(methods.isNotEmpty()) { "At least one retrieval method is required" }
        require(capabilities.profile == context.profile) { "Capability profile must match the engagement profile" }
        require(eDeviceKey.spec.toMdocSessionCurve() == capabilities.selectedCurve) {
            "Selected session curve does not match the ephemeral device key"
        }
        require(
            methods.none { it is DeviceRetrievalMethod.NfcV2 } ||
                placement == MdocDeviceEngagementPlacement.PROVISIONAL_NFC_V2
        ) {
            "NFCv2 retrieval requires provisional NFCv2 placement"
        }
        require(
            methods.none {
                it is DeviceRetrievalMethod.Ble && it.peripheralEndpoint is BlePeripheralEndpoint.Reader
            } || placement != MdocDeviceEngagementPlacement.QR
        ) {
            "QR Device Engagement cannot advertise a reader-owned BLE endpoint"
        }
        require(
            placement != MdocDeviceEngagementPlacement.QR || methods.none { method ->
                method is DeviceRetrievalMethod.Ble && listOfNotNull(
                    method.peripheralMode?.uuid,
                    method.centralMode?.uuid,
                ).any { uuid -> (uuid[8].toInt() and 0xc0) != 0x80 }
            }
        ) {
            "QR Device Engagement BLE UUIDs must use the RFC 4122 variant-1 encoding"
        }
        require(placement != MdocDeviceEngagementPlacement.PROVISIONAL_NFC_V2 || methods.size == 1) {
            "Provisional NFCv2 Device Engagement must select exactly one retrieval method"
        }
        val (publicCose, encodedCose) = encodePublicDeviceKey(eDeviceKey)
        val engagementCapabilities = capabilities.toDeviceEngagementCapabilities()
        val usesEdition2Fields = engagementCapabilities != null
        val engagement = DeviceEngagement(
            version = if (usesEdition2Fields) DeviceEngagement.VERSION_1_1 else DeviceEngagement.VERSION_1_0,
            security = DeviceEngagementSecurity(1u, ByteStringWrapper(publicCose, encodedCose)),
            deviceRetrievalMethods = methods.toList().takeIf {
                placement != MdocDeviceEngagementPlacement.NFC_CONNECTION_HANDOVER
            },
            originInfos = emptyList<CborElement>().takeIf { usesEdition2Fields },
            capabilities = engagementCapabilities,
        )
        val exact = ExactCbor.of(
            engagement,
            coseCompliantCbor.encodeToByteArray(DeviceEngagement.serializer(), engagement),
        )
        val qrPayload = if (placement == MdocDeviceEngagementPlacement.QR) {
            "mdoc:" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(exact.encodedCopy())
        } else null
        return MdocEngagement(exact, qrPayload)
    }

    private suspend fun encodePublicDeviceKey(eDeviceKey: Key): EncodedDeviceKey {
        MdocSessionKeyValidator.requireSupportedLocalKey(eDeviceKey)
        val publicJwk = requireNotNull(eDeviceKey.capabilities.publicKeyExporter) {
            "Ephemeral device key cannot export public material"
        }.exportPublicKey().toPublicJwk(eDeviceKey.spec)
        val publicCose = publicJwk.toCoseKey()
        return EncodedDeviceKey(
            publicCose,
            coseCompliantCbor.encodeToByteArray(CoseKey.serializer(), publicCose),
        )
    }

    private data class EncodedDeviceKey(val coseKey: CoseKey, val encoded: ByteArray)
}

/**
 * One requested field as presented for consent.
 *
 * @constructor Preserve the reader's retention declaration alongside the qualified field name.
 */
data class PreviewElement(
    /** Issuer namespace containing this field. */
    val namespace: String,
    /** Field identifier within the issuer namespace. */
    val elementIdentifier: String,
    /** The reader declares it intends to keep the value. The holder cannot enforce subsequent deletion. */
    val intentToRetain: Boolean,
) {
    init {
        require(namespace.isNotBlank() && elementIdentifier.isNotBlank())
    }
}

/**
 * Eligible local credentials and requested fields for one document.
 *
 * @constructor Keep the document type, eligible local IDs and requested fields together for consent.
 */
class PreviewDocument(
    /** Requested mdoc type. */
    val docType: String,
    credentialIds: List<String>,
    elements: List<PreviewElement>,
) {
    private val ownedCredentialIds: List<String> = credentialIds.toList()
    /** Local credential choices. Never transmit these wallet identifiers as requested claims. */
    val credentialIds: List<String> get() = ownedCredentialIds.toList()
    private val ownedElements: List<PreviewElement> = elements.toList()
    /** Fields and retention declarations to show before selecting disclosures. */
    val elements: List<PreviewElement> get() = ownedElements.toList()

    init {
        require(docType.isNotBlank() && this.credentialIds.isNotEmpty() && this.elements.isNotEmpty())
        require(this.credentialIds.none(String::isBlank) && this.credentialIds.distinct().size == this.credentialIds.size)
        require(this.elements.distinctBy { it.namespace to it.elementIdentifier }.size == this.elements.size)
    }
}

/**
 * Request facts the wallet must present and bind to the eventual disclosure.
 *
 * @constructor Bind the eligible documents, reader evidence, purpose and profile details to the wallet's submission digest.
 */
class MdocRequestPreview(
    documents: List<PreviewDocument>,
    purposeHints: Map<String, Int> = emptyMap(),
    /** Reader evidence for display. Absence gives no assurance about recipient identity. */
    val readerAuthentication: DeviceRequestReaderAuthenticationDisplay? = null,
    /**
     * SHA-256 digest over the wallet-owned trust snapshot, eligible credentials, selected use-case/elements,
     * retention flags, authentication method, holder-key reference, validated application-profile results,
     * and selected device-signed response mappings.
     */
    val submissionBindingDigest: ByteString,
    applicationAuthorizations: List<MdocApplicationAuthorization> = emptyList(),
) {
    private val ownedDocuments: List<PreviewDocument> = documents.toList()
    /** Document choices for this request. */
    val documents: List<PreviewDocument> get() = ownedDocuments.toList()
    private val ownedPurposeHints: Map<String, Int> = purposeHints.toMap()
    /** Reader-supplied purpose codes. Evaluate them as assertions. */
    val purposeHints: Map<String, Int> get() = ownedPurposeHints.toMap()
    /** Wallet-profile results already validated and normalized for display during holder consent. */
    private val ownedApplicationAuthorizations: List<MdocApplicationAuthorization> = applicationAuthorizations.toList()
    /** Profile contributions to review alongside the selected documents. */
    val applicationAuthorizations: List<MdocApplicationAuthorization> get() = ownedApplicationAuthorizations.toList()

    init {
        require(this.documents.isNotEmpty()) { "A request preview must contain at least one document" }
        require(submissionBindingDigest.size == SHA256_BYTES) { "Submission binding must be a SHA-256 digest" }
    }

    private companion object { const val SHA256_BYTES = 32 }
}

/**
 * Exact protocol inputs remain owned even when a processor inspects or modifies a decoded projection.
 *
 * @constructor Keep the original request, transcript and reader key bound to the current exchange.
 */
class MdocHolderRequestContext(
    request: ExactCbor<DeviceRequest>,
    transcript: ExactCbor<SessionTranscript>,
    readerEphemeralKey: ExactCbor<CoseKey>,
    /** One-based request number within this connection. */
    val exchange: Int,
) {
    private val requestBytes = request.encodedCopy()
    private val transcriptBytes = transcript.encodedCopy()
    private val readerKeyBytes = readerEphemeralKey.encodedCopy()

    /** Original encoded reader request. Each access decodes a separate projection. */
    val request: ExactCbor<DeviceRequest>
        get() = ExactCbor.of(coseCompliantCbor.decodeFromByteArray(requestBytes), requestBytes)
    /** Exact SessionTranscriptBytes, including the tag-24 byte-string wrapper. */
    val transcript: ExactCbor<SessionTranscript>
        get() = ExactCbor.of(
            decodeProximitySessionTranscript(transcriptBytes),
            transcriptBytes,
        )
    /** Exact reader ephemeral COSE_Key from SessionEstablishment, available for device-MAC selection. */
    val readerEphemeralKey: ExactCbor<CoseKey>
        get() = ExactCbor.of(coseCompliantCbor.decodeFromByteArray(readerKeyBytes), readerKeyBytes)

    init { require(exchange > 0) }
}

/** What the engine should do after sending the approved response. */
enum class MdocSessionContinuation {
    /** Wait for a fresh independently reviewed request within the session limits. */
    CONTINUE,
    /** End this session after the current response. */
    TERMINATE,
}

/** Wallet decision after consent and revalidation. */
sealed interface MdocResponseResolution {
    /** Freshly recomputed wallet-owned binding; must still equal the preview binding before submission. */
    val submissionBindingDigest: ByteString

    /**
     * Return the approved response to the reader.
     *
     * @constructor Provide an encoded DeviceResponse and the fresh consent binding.
     */
    data class Send(
        /** Complete DeviceResponse bytes before session encryption. */
        val exactResponse: ByteString,
        /** Whether to await another request after sending. */
        val continuation: MdocSessionContinuation,
        /** Fresh digest that must match the review. */
        override val submissionBindingDigest: ByteString,
    ) : MdocResponseResolution

    /**
     * End this exchange without sending a document response.
     *
     * @constructor Supply the freshly checked submission binding.
     */
    data class TerminateWithoutResponse(
        /** Fresh digest that must match the review. */
        override val submissionBindingDigest: ByteString,
    ) : MdocResponseResolution
}

/** Outcome of evaluating the decrypted request before prompting the holder. */
sealed interface MdocRequestPreparation {
    /**
     * Ask the holder to decide this request.
     *
     * @constructor Bind the pending decision to this preview.
     */
    data class Review(
        /** Choices and reader information to display. */
        val preview: MdocRequestPreview,
    ) : MdocRequestPreparation
    /** A valid request has no returnable data; no holder consent or key authorization is needed. */
    data object NoData : MdocRequestPreparation
    /**
     * Policy rejected disclosure; retain the local failure while returning no credential data.
     *
     * @constructor Return the local policy error while withholding credentials.
     */
    data class Rejected(
        /** Reason the wallet refused the request. */
        val error: ProximityError,
    ) : MdocRequestPreparation
}

/** Wallet-owned matching, trust checks and response construction for a single holder session. */
interface MdocHolderRequestProcessor {
    /** The holder has refused this request, before the independent transport notification. */
    suspend fun declined(context: MdocHolderRequestContext) {}
    /** The bearer accepted a response for this exchange. Reader receipt is unconfirmed. */
    suspend fun responseSent(context: MdocHolderRequestContext) {}
    /** Returns a review by default. Override to distinguish an unmatched request from a policy refusal. */
    suspend fun prepare(context: MdocHolderRequestContext): MdocRequestPreparation =
        MdocRequestPreparation.Review(preview(context))
    /** Build the holder's choices and a fresh digest of the facts being reviewed. */
    suspend fun preview(context: MdocHolderRequestContext): MdocRequestPreview
    /** Revalidate the approved choice against the current context before resolving a response. */
    suspend fun resolve(
        context: MdocHolderRequestContext,
        preview: MdocRequestPreview,
    ): MdocResponseResolution
}

/**
 * A pending decision bound to this request and connection.
 *
 * @constructor Supply a 32-byte binding and positive exchange number.
 */
data class MdocConsentPrompt(
    /** Opaque token to echo unchanged in the holder's decision. */
    val bindingToken: ByteString,
    /** One-based exchange awaiting consent. */
    val exchange: Int,
    /** Request and wallet choices the decision must cover. */
    val preview: MdocRequestPreview,
) {
    init {
        require(bindingToken.size == 32) { "Consent binding must be a SHA-256 digest" }
        require(exchange > 0)
    }
}

/** Exactly one answer to a pending consent prompt. */
sealed interface MdocConsentDecision {
    /** Token from the prompt the holder actually reviewed. */
    val bindingToken: ByteString
    /**
     * Permit resolution of the reviewed choice. The response can still fail.
     *
     * @constructor Echo the displayed prompt token after approval.
     */
    data class Approve(
        /** Binding of the approved prompt. */
        override val bindingToken: ByteString,
    ) : MdocConsentDecision
    /**
     * End without disclosing the requested documents.
     *
     * @constructor Echo the displayed prompt token after refusal.
     */
    data class Deny(
        /** Binding of the declined prompt. */
        override val bindingToken: ByteString,
    ) : MdocConsentDecision
}

/** Collects the holder's decision while the engine waits within its consent deadline. */
fun interface MdocConsentHandler {
    /** Show the pending review and return a decision bound to its token. Propagate cancellation. */
    suspend fun decide(prompt: MdocConsentPrompt): MdocConsentDecision
}

/**
 * Optional callbacks for a [MdocConsentHandler] that records local disclosure. Called synchronously,
 * in order, independently of state observation. Keep both callbacks brief and nonthrowing.
 */
interface MdocResponseObserver {
    /** The approved response passed all limits and is about to enter the transport for this one-based exchange. */
    fun sending(exchange: Int)

    /** The transport accepted the complete local response. Reader receipt and verification remain unknown. */
    fun sent(exchange: Int)
}

/**
 * Winning engagement and last incoming-message bearer, retained after connection and termination.
 *
 * @constructor Record the winning mode and latest incoming bearer together.
 */
data class MdocConnectedRoute(
    /** How the reader engaged the holder. */
    val engagement: MdocEngagementMode,
    /** Bearer of the latest incoming session message. */
    val transport: ProximityTransportKind,
)

/** Latest engine phase. Slow state observers can miss intermediate phases and should use [MdocResponseObserver] for local handoffs. */
sealed interface MdocHolderSessionState {
    /** This single-use engine has not started. */
    data object Idle : MdocHolderSessionState
    /**
     * Preparing the selected engagement methods.
     *
     * @constructor Identify the active protocol profile.
     */
    data class Preparing(
        /** Stable identifier of the selected profile. */
        val profileId: String,
    ) : MdocHolderSessionState
    /**
     * Engagement methods are ready to present.
     *
     * @constructor Report at least one prepared mode and the bearers available to it.
     */
    data class EngagementReady(
        /** Exact QR text when that route is available. */
        val qrPayload: String?,
        /** Nonempty set of engagement methods still offered. */
        val engagementModes: Set<MdocEngagementMode>,
        /** Prepared bearers offered to the reader. */
        val availableTransports: Set<ProximityTransportKind>,
        /** Preparation failures for other bearers. */
        val unavailableTransports: Map<ProximityTransportKind, ProximityError>,
    ) : MdocHolderSessionState {
        init { require(engagementModes.isNotEmpty()) }
    }
    /**
     * Waiting for a reader connection. Keep any offered QR visible.
     *
     * @constructor Preserve the active engagement payloads while connecting.
     */
    data class Connecting(
        /** Exact QR text when that route is available. */
        val qrPayload: String?,
        /** Nonempty set of engagement methods still offered. */
        val engagementModes: Set<MdocEngagementMode>,
        /** Prepared bearers offered to the reader. */
        val availableTransports: Set<ProximityTransportKind>,
        /** Preparation failures for other bearers. */
        val unavailableTransports: Map<ProximityTransportKind, ProximityError>,
    ) : MdocHolderSessionState {
        init { require(engagementModes.isNotEmpty()) }
    }
    /**
     * Waiting for the reader's request.
     *
     * @constructor Identify the next positive exchange number.
     */
    data class AwaitingRequest(
        /** One-based request number. */
        val exchange: Int,
    ) : MdocHolderSessionState {
        init { require(exchange > 0) }
    }
    /**
     * The consent handler is awaiting a decision.
     *
     * @constructor Supply the current pending prompt.
     */
    data class ReviewRequired(
        /** Only this prompt's token can answer the review. */
        val prompt: MdocConsentPrompt,
    ) : MdocHolderSessionState
    /**
     * A send is in progress and may still fail.
     *
     * @constructor Identify the positive exchange number being sent.
     */
    data class SendingResponse(
        /** One-based exchange in progress. */
        val exchange: Int,
    ) : MdocHolderSessionState {
        init { require(exchange > 0) }
    }
    /**
     * The session remains open for another independently reviewed request.
     *
     * @constructor Supply a positive count of completed exchanges.
     */
    data class AwaitingNextRequest(
        /** Number already completed on this connection. */
        val completedExchanges: Int,
    ) : MdocHolderSessionState {
        init { require(completedExchanges > 0) }
    }
    /**
     * Ending the session. No new decisions are accepted.
     *
     * @constructor Identify the positive exchange number being closed.
     */
    data class Terminating(
        /** One-based exchange being closed. */
        val exchange: Int,
    ) : MdocHolderSessionState {
        init { require(exchange > 0) }
    }
    /**
     * The holder refused the final request. Earlier disclosures can remain.
     *
     * @constructor Identify the positive exchange number declined.
     */
    data class Declined(
        /** One-based declined request. */
        val exchange: Int,
    ) : MdocHolderSessionState {
        init { require(exchange > 0) }
    }
    /**
     * The final request ended without disclosure; earlier exchanges may have sent approved data.
     *
     * @constructor Identify the positive exchange with no returnable data.
     */
    data class NoData(
        /** One-based final request. */
        val exchange: Int,
    ) : MdocHolderSessionState {
        init { require(exchange > 0) }
    }
    /**
     * Local session processing ended successfully. Reader verification is independent.
     *
     * @constructor Supply the positive number of completed exchanges.
     */
    data class Completed(
        /** Completed request count. */
        val exchanges: Int,
    ) : MdocHolderSessionState {
        init { require(exchanges > 0) }
    }
    /**
     * Processing stopped with a local failure. Earlier sends remain possible.
     *
     * @constructor Report the failure that stopped the session.
     */
    data class Failed(
        /** Machine-readable cause for recovery decisions. */
        val error: ProximityError,
    ) : MdocHolderSessionState
    /** The caller cancelled. Await engine shutdown before reusing platform resources. */
    data object Cancelled : MdocHolderSessionState
}

/** Actions the host may expose for the current phase. */
enum class MdocHolderAction {
    /** Stop the session. An in-flight response may already have left the device. */
    CANCEL,
    /** Authorize the displayed request for resolution. */
    APPROVE,
    /** Refuse the current request and end the exchange without disclosing credentials. */
    DENY,
}

/** Legal user actions for a display-safe session state. */
val MdocHolderSessionState.legalActions: Set<MdocHolderAction>
    get() = when (this) {
        MdocHolderSessionState.Idle,
        is MdocHolderSessionState.Declined,
        is MdocHolderSessionState.Completed,
        is MdocHolderSessionState.NoData,
        is MdocHolderSessionState.Failed,
        is MdocHolderSessionState.Terminating,
        MdocHolderSessionState.Cancelled -> emptySet()
        is MdocHolderSessionState.ReviewRequired -> setOf(
            MdocHolderAction.APPROVE,
            MdocHolderAction.DENY,
            MdocHolderAction.CANCEL,
        )
        is MdocHolderSessionState.Preparing,
        is MdocHolderSessionState.EngagementReady,
        is MdocHolderSessionState.Connecting,
        is MdocHolderSessionState.AwaitingRequest,
        is MdocHolderSessionState.AwaitingNextRequest,
        is MdocHolderSessionState.SendingResponse -> setOf(MdocHolderAction.CANCEL)
    }

/** Final local outcome. Cancellation propagates to the caller instead of returning a result. */
sealed interface MdocHolderSessionResult {
    /**
     * The holder declined the final request.
     *
     * @constructor Identify the declined request.
     */
    data class Declined(
        /** One-based final exchange. */
        val exchange: Int,
    ) : MdocHolderSessionResult
    /**
     * No data was disclosed for the final request; this does not describe earlier exchanges.
     *
     * @constructor Identify the positive exchange with no returnable data.
     */
    data class NoData(
        /** One-based final request. */
        val exchange: Int,
    ) : MdocHolderSessionResult {
        init { require(exchange > 0) }
    }
    /**
     * Local processing finished. Check the reader independently.
     *
     * @constructor Report the number of completed exchanges.
     */
    data class Completed(
        /** Completed request count. */
        val exchanges: Int,
    ) : MdocHolderSessionResult
    /**
     * Original failure is retained for diagnostics; never render its message as user-facing text.
     *
     * @constructor Supply the protocol error and optional diagnostic cause.
     */
    data class Failed(
        /** Stable error category and code. */
        val error: ProximityError,
        /** Optional internal cause that may contain sensitive data. */
        val cause: Throwable? = null,
    ) : MdocHolderSessionResult
}

/**
 * Radio-independent holder state machine. Platform adapters only prepare transports and move complete messages.
 *
 * @constructor Use a fresh ephemeral key and disjoint engagement sources with matching profile decisions for each run.
 */
class MdocHolderProtocolEngine(
    private val eDeviceKey: Key,
    engagementSources: List<MdocEngagementSource>,
    private val requestProcessor: MdocHolderRequestProcessor,
    private val consentHandler: MdocConsentHandler,
    private val engagementContext: EngagementContext,
    private val capabilities: MdocSessionCapabilities,
    private val limits: MdocProximityLimits = MdocProximityLimits(),
    private val timeouts: MdocProximityTimeouts = MdocProximityTimeouts(),
    private val engagementCoordinator: MdocEngagementCoordinator = MdocEngagementCoordinator(),
) {
    private val engagementSources = engagementSources.toList()
    private val mutableState = MutableStateFlow<MdocHolderSessionState>(MdocHolderSessionState.Idle)
    /** Latest phase. Observation can skip updates and does not own the running session. */
    val state: StateFlow<MdocHolderSessionState> = mutableState.asStateFlow()
    private val mutableConnectedRoute = MutableStateFlow<MdocConnectedRoute?>(null)
    /** Selected engagement and latest incoming bearer, or null before a connection wins. */
    val connectedRoute: MdocConnectedRoute? get() = mutableConnectedRoute.value
    private val startMutex = Mutex()
    private var started = false
    private var terminalReplyQueued = false
    private lateinit var messageSequencer: MdocSessionMessageSequencer

    init {
        require(capabilities.profile == engagementContext.profile) {
            "Capability profile must match the engagement profile"
        }
        require(engagementSources.isNotEmpty()) { "At least one engagement source is required" }
        require(engagementSources.all { it.modes.isNotEmpty() }) {
            "An engagement source must own at least one mode"
        }
        require(
            engagementSources.flatMap { it.modes }.distinct().size == engagementSources.sumOf { it.modes.size }
        ) {
            "An engagement mode may be configured by only one source"
        }
    }

    /**
     * Runs this single-use session until completion, decline, or failure.
     *
     * Caller cancellation is rethrown after the state becomes [MdocHolderSessionState.Cancelled];
     * prepared transports, the active connection, and session keys are then closed before return.
     */
    suspend fun run(): MdocHolderSessionResult {
        startMutex.withLock {
            check(!started) { "An mdoc holder protocol engine is single-use" }
            started = true
        }
        return try {
            withTotalSessionTimeout()
        } catch (cancelled: CancellationException) {
            mutableState.value = MdocHolderSessionState.Cancelled
            throw cancelled
        } catch (failure: ProximityException) {
            mutableState.value = MdocHolderSessionState.Failed(failure.error)
            MdocHolderSessionResult.Failed(failure.error, failure)
        } catch (failure: Exception) {
            val error = unexpectedFailure(mutableState.value)
            mutableState.value = MdocHolderSessionState.Failed(error)
            MdocHolderSessionResult.Failed(error, failure)
        }
    }

    private fun unexpectedFailure(state: MdocHolderSessionState): ProximityError = when (state) {
        is MdocHolderSessionState.Preparing -> ProximityError.Capability(
            "session_preparation_failed", "The selected presentation methods could not be prepared",
        )
        is MdocHolderSessionState.EngagementReady,
        is MdocHolderSessionState.Connecting -> ProximityError.Transport(
            "session_connection_failed", "The reader connection could not be established",
        )
        is MdocHolderSessionState.AwaitingRequest,
        is MdocHolderSessionState.AwaitingNextRequest -> ProximityError.Protocol(
            "request_processing_failed", "The reader request could not be processed",
        )
        is MdocHolderSessionState.ReviewRequired,
        is MdocHolderSessionState.SendingResponse -> ProximityError.Protocol(
            "response_processing_failed", "The presentation response could not be prepared or sent",
        )
        is MdocHolderSessionState.Terminating -> ProximityError.Transport(
            "session_termination_failed", "The presentation session could not be closed normally",
        )
        else -> ProximityError.Protocol("session_failed", "The proximity session failed")
    }

    private suspend fun withTotalSessionTimeout(): MdocHolderSessionResult = phase(
        timeouts.totalSession,
        ProximityError.Protocol("session_timeout", "The proximity session exceeded its time limit"),
    ) { coroutineScope { runSession(this) } }

    private suspend fun runSession(scope: CoroutineScope): MdocHolderSessionResult {
        mutableState.value = MdocHolderSessionState.Preparing(engagementContext.profile.id)
        var prepared: PreparedMdocEngagements? = null
        var winningSource: PreparedMdocEngagement? = null
        var cipher: MdocSessionCipher? = null
        var closeReason = ProximityCloseReason.PROTOCOL_ERROR
        val budget = MdocSessionBudget(limits.maximumCumulativeSessionBytes)
        try {
            prepared = engagementCoordinator.prepare(
                sources = engagementSources,
                context = MdocEngagementPreparationContext(
                    eDeviceKey = eDeviceKey,
                    engagementContext = engagementContext,
                    capabilities = capabilities,
                    limits = limits,
                ),
                sessionScope = scope,
            )
            val readiness = prepared.readiness
            val engagementModes = prepared.sources.flatMap { it.modes }.toSet()
            mutableState.value = MdocHolderSessionState.EngagementReady(
                readiness.qrPayload,
                engagementModes,
                readiness.availableTransports,
                readiness.unavailableTransports,
            )
            val onConnected = {
                mutableState.value = MdocHolderSessionState.Connecting(
                    readiness.qrPayload,
                    engagementModes,
                    readiness.availableTransports,
                    readiness.unavailableTransports,
                )
            }
            val (winner, firstBytes) = if (readiness.qrPayload != null) {
                phase(
                    timeouts.qrEngagementLifetime,
                    ProximityError.Protocol("engagement_timeout", "The QR engagement expired before session establishment"),
                ) {
                    connectAndReceiveEstablishment(
                        prepared = prepared,
                        budget = budget,
                        onConnected = onConnected,
                        awaitConnection = { engagementCoordinator.awaitWinner(prepared) },
                    )
                }
            } else {
                connectAndReceiveEstablishment(
                    prepared = prepared,
                    budget = budget,
                    onConnected = onConnected,
                    awaitConnection = {
                        phase(
                            timeouts.transportConnection,
                            ProximityError.Transport("connection_timeout", "No reader connected in time"),
                        ) { engagementCoordinator.awaitWinner(prepared) }
                    },
                )
            }
            winningSource = winner.source
            val engaged = winner.engaged
            val connection = engaged.connection
            val engagementBytes = engaged.deviceEngagement
            val sessionHandover = engaged.sessionHandover
            limits.requireEngagementOrHandover(engagementBytes)
            when (sessionHandover) {
                MdocSessionHandover.Qr -> Unit
                is MdocSessionHandover.NfcConnection -> {
                    limits.requireEngagementOrHandover(sessionHandover.handoverSelect)
                    sessionHandover.handoverRequest?.let(limits::requireEngagementOrHandover)
                }
                is MdocSessionHandover.ProvisionalNfcV2 -> {
                    limits.requireEngagementOrHandover(sessionHandover.handoverSelect)
                    limits.requireEngagementOrHandover(sessionHandover.handoverRequest)
                }
            }
            messageSequencer = MdocSessionMessageSequencer(sessionHandover.sessionMessageProfile)
            val establishment = decodeEstablishmentOrReport(connection, firstBytes)
            messageSequencer.validateIncoming(establishment)
            val transcript = sessionHandover.createTranscript(
                engagementBytes,
                ByteString(establishment.eReaderKey.serialized),
            )
            val transcriptBytes = MdocCryptoHelper.buildSessionTranscriptBytes(transcript)
            val exactTranscript = ByteString(transcriptBytes)
            limits.requireEngagementOrHandover(exactTranscript)
            MdocCborGuard.validate(transcriptBytes, limits.maximumCborDepth, limits.maximumCborItems)
            cipher = try {
                MdocSessionCipher.establishForHolder(engaged.eDeviceKey, establishment.eReaderKey.value, transcriptBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // WebCrypto can reject malformed peer keys with a native JavaScript error.
                trySendStatus(connection, SessionStatusCode.SESSION_ENCRYPTION_ERROR)
                throw ProximityException(ProximityError.Security("invalid_reader_key", "Reader session key is invalid"), failure)
            }

            var incoming = decryptOrReport(connection, cipher, ByteString(establishment.data))
            var terminateAfterResponse = false
            var exchange = 0
            while (true) {
                exchange++
                if (exchange > limits.maximumExchanges) throw ProximityException(
                    ProximityError.Protocol("exchange_limit", "The session exceeded the configured exchange limit")
                )
                mutableState.value = MdocHolderSessionState.AwaitingRequest(exchange)
                limits.requireRequest(incoming)
                val request = decodeRequestOrReport(connection, cipher, incoming, budget)
                val context = MdocHolderRequestContext(
                    request = ExactCbor.of(request, incoming.toByteArray()),
                    transcript = ExactCbor.of(transcript, exactTranscript.toByteArray()),
                    readerEphemeralKey = ExactCbor.of(
                        establishment.eReaderKey.value,
                        establishment.eReaderKey.serialized,
                    ),
                    exchange = exchange,
                )
                val preparation = phase(
                    timeouts.request,
                    ProximityError.Protocol("request_processing_timeout", "Request preview processing timed out"),
                ) { whileConnected(connection) { requestProcessor.prepare(context) } }
                if (preparation !is MdocRequestPreparation.Review) {
                    mutableState.value = MdocHolderSessionState.Terminating(exchange)
                    phase(timeouts.gracefulTermination, ProximityError.Transport("termination_timeout", "Session termination timed out")) {
                        sendEmptyResponse(connection, cipher, 0u, budget)
                    }
                    if (preparation is MdocRequestPreparation.Rejected) throw ProximityException(preparation.error)
                    closeReason = ProximityCloseReason.COMPLETED
                    mutableState.value = MdocHolderSessionState.NoData(exchange)
                    return MdocHolderSessionResult.NoData(exchange)
                }
                val preview = preparation.preview
                val token = consentBinding(incoming, exactTranscript, exchange, preview)
                val prompt = MdocConsentPrompt(token, exchange, preview)
                mutableState.value = MdocHolderSessionState.ReviewRequired(prompt)
                val decision = phase(
                    timeouts.consent,
                    ProximityError.Policy("consent_timeout", "Holder consent timed out"),
                ) { whileConnected(connection) { consentHandler.decide(prompt) } }
                if (decision.bindingToken != token) throw ProximityException(
                    ProximityError.Security("stale_consent", "Consent does not belong to the active request preview")
                )
                if (decision is MdocConsentDecision.Deny) {
                    requestProcessor.declined(context)
                    mutableState.value = MdocHolderSessionState.Terminating(exchange)
                    phase(
                        timeouts.gracefulTermination,
                        ProximityError.Transport("termination_timeout", "Session termination timed out"),
                    ) { sendEmptyResponse(connection, cipher, 0u, budget) }
                    closeReason = ProximityCloseReason.COMPLETED
                    mutableState.value = MdocHolderSessionState.Declined(exchange)
                    return MdocHolderSessionResult.Declined(exchange)
                }
                val resolution = phase(
                    timeouts.keyAuthorization,
                    ProximityError.Policy("response_authorization_timeout", "Response authorization timed out"),
                ) { whileConnected(connection) { requestProcessor.resolve(context, preview) } }
                if (resolution.submissionBindingDigest != preview.submissionBindingDigest) throw ProximityException(
                    ProximityError.Security("changed_submission", "The approved request state changed before submission")
                )
                val terminate = resolution is MdocResponseResolution.TerminateWithoutResponse ||
                    resolution is MdocResponseResolution.Send &&
                    resolution.continuation == MdocSessionContinuation.TERMINATE ||
                    terminateAfterResponse
                if (resolution is MdocResponseResolution.Send) {
                    limits.requireResponse(resolution.exactResponse)
                    requireWithinReaderLimit(request, resolution.exactResponse)
                    mutableState.value = MdocHolderSessionState.SendingResponse(exchange)
                    val encrypted = cipher.encrypt(resolution.exactResponse.toByteArray())
                    send(
                        connection,
                        SessionData(
                            data = encrypted,
                            status = SessionStatusCode.SESSION_TERMINATION.code.takeIf { terminate },
                        ),
                        budget,
                        disclosure = exchange,
                    )
                    requestProcessor.responseSent(context)
                    if (terminate) finishBleTransfer(connection)
                }
                if (terminate) {
                    mutableState.value = MdocHolderSessionState.Terminating(exchange)
                    if (resolution !is MdocResponseResolution.Send) {
                        phase(
                            timeouts.gracefulTermination,
                            ProximityError.Transport("termination_timeout", "Session termination timed out"),
                        ) { send(connection, SessionData(status = SessionStatusCode.SESSION_TERMINATION.code), budget) }
                    }
                    closeReason = ProximityCloseReason.COMPLETED
                    if (resolution is MdocResponseResolution.TerminateWithoutResponse) {
                        mutableState.value = MdocHolderSessionState.NoData(exchange)
                        return MdocHolderSessionResult.NoData(exchange)
                    }
                    mutableState.value = MdocHolderSessionState.Completed(exchange)
                    return MdocHolderSessionResult.Completed(exchange)
                }
                mutableState.value = MdocHolderSessionState.AwaitingNextRequest(exchange)
                val nextBytes = phase(
                    timeouts.request,
                    ProximityError.Transport("inactivity_timeout", "The reader did not send another request in time"),
                ) { receive(connection, budget) } ?: throw ProximityException(
                    ProximityError.Transport("peer_disconnected", "Reader disconnected before the next request")
                )
                val next = decodeOrReport<SessionData>(connection, nextBytes)
                messageSequencer.validateIncoming(next)
                if (next.data == null) {
                    when (next.statusCode) {
                        SessionStatusCode.SESSION_TERMINATION -> {
                            finishBleTransfer(connection)
                            closeReason = ProximityCloseReason.COMPLETED
                            mutableState.value = MdocHolderSessionState.Completed(exchange)
                            return MdocHolderSessionResult.Completed(exchange)
                        }
                        SessionStatusCode.SESSION_ENCRYPTION_ERROR -> throw ProximityException(
                            ProximityError.Security("reader_session_encryption_error", "Reader reported a session encryption error")
                        )
                        SessionStatusCode.CBOR_DECODING_ERROR -> throw ProximityException(
                            ProximityError.Protocol("reader_cbor_error", "Reader reported a CBOR decoding error")
                        )
                        null -> throw ProximityException(
                            ProximityError.Protocol("missing_session_data", "SessionData did not contain a request")
                        )
                    }
                }
                terminateAfterResponse = next.statusCode == SessionStatusCode.SESSION_TERMINATION
                val encryptedRequest = next.data ?: throw ProximityException(
                    ProximityError.Protocol("missing_session_data", "SessionData did not contain a request")
                )
                incoming = decryptOrReport(connection, cipher, ByteString(encryptedRequest))
            }
        } catch (failure: ProximityException) {
            closeReason = when {
                terminalReplyQueued -> ProximityCloseReason.COMPLETED
                failure.error.code.endsWith("timeout") -> ProximityCloseReason.TIMEOUT
                failure.error.code == "peer_disconnected" -> ProximityCloseReason.PEER_DISCONNECTED
                else -> closeReason
            }
            throw failure
        } catch (cancelled: CancellationException) {
            closeReason = if (cancelled is TimeoutCancellationException) {
                ProximityCloseReason.TIMEOUT
            } else {
                ProximityCloseReason.CANCELLED
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                cipher?.close()
                val toClose = winningSource?.let(::listOf) ?: prepared?.sources.orEmpty()
                toClose.forEach { source ->
                    try {
                        source.close(closeReason)
                    } catch (_: Exception) {
                        // Continue deterministic cleanup of remaining resources.
                    }
                }
            }
        }
    }

    private suspend fun finishBleTransfer(connection: ProximityConnection) {
        if (connection.kind != ProximityTransportKind.BLE) return
        // Stay in a cancellable phase until queued bytes drain. The source still owns
        // idempotent resource cleanup in finally, including when this wait is cancelled.
        try {
            connection.close(ProximityCloseReason.COMPLETED)
        } catch (_: ProximityException) {
            // A reader can disconnect before GATT End. As in cleanup, keep the send result.
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun connectAndReceiveEstablishment(
        prepared: PreparedMdocEngagements,
        budget: MdocSessionBudget,
        onConnected: () -> Unit,
        awaitConnection: suspend () -> WinningMdocEngagement,
    ): Pair<WinningMdocEngagement, ByteString> {
        val winner = awaitConnection()
        mutableConnectedRoute.value = MdocConnectedRoute(winner.engaged.engagementMode, winner.engaged.connection.kind)
        onConnected()
        val firstBytes = phase(
            establishmentTimeout(winner.engaged.engagementMode),
            ProximityError.Transport("establishment_timeout", "Session establishment timed out"),
        ) { receive(winner.engaged.connection, budget) } ?: throw ProximityException(
            ProximityError.Transport("peer_disconnected", "Reader disconnected before session establishment")
        )
        return winner to firstBytes
    }

    /** A lost selected connection invalidates application work, including pending holder consent. */
    private suspend fun <T> whileConnected(connection: ProximityConnection, block: suspend () -> T): T = supervisorScope {
        val disconnected = async(start = CoroutineStart.UNDISPATCHED) {
            connection.awaitClosed()
            throw ProximityException(
                ProximityError.Transport("peer_disconnected", "The connection to the reader was lost"),
            )
        }
        // Register closure first so an already closed connection cannot start a new review or signing operation.
        val operation = async(start = CoroutineStart.LAZY) { block() }
        try {
            select {
                disconnected.onAwait { it }
                operation.onAwait { it }
            }
        } finally {
            disconnected.cancel()
            operation.cancel()
        }
    }

    private suspend fun receive(connection: ProximityConnection, budget: MdocSessionBudget): ByteString? =
        connection.receive()?.also {
            mutableConnectedRoute.value = mutableConnectedRoute.value?.copy(transport = connection.kind)
            requireWithinTransportLimit(it)
            limits.requireSessionMessage(it)
            budget.account(it)
        }

    private suspend inline fun <reified T> decodeOrReport(
        connection: ProximityConnection,
        bytes: ByteString,
    ): T {
        val encoded = bytes.toByteArray()
        return try {
            MdocCborGuard.validate(encoded, limits.maximumCborDepth, limits.maximumCborItems)
            coseCompliantCbor.decodeFromByteArray<T>(encoded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            trySendStatus(connection, SessionStatusCode.CBOR_DECODING_ERROR)
            throw ProximityException(ProximityError.Protocol("invalid_cbor", "Invalid ${T::class.simpleName}"), failure)
        }
    }

    private suspend fun decodeEstablishmentOrReport(
        connection: ProximityConnection,
        bytes: ByteString,
    ): SessionEstablishment {
        // Classify errors inside a correctly wrapped reader key separately from envelope CBOR errors.
        val envelope = decodeOrReport<CborElement>(connection, bytes) as? CborMap
        val keyBytes = envelope?.get(CborString("eReaderKey")) as? CborByteString
        if (keyBytes != null && 24uL in keyBytes.tags) {
            try {
                val encoded = keyBytes.toByteArray()
                MdocCborGuard.validate(encoded, limits.maximumCborDepth, limits.maximumCborItems)
                require(coseCompliantCbor.decodeFromByteArray<CoseKey>(encoded).d == null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                trySendStatus(connection, SessionStatusCode.SESSION_ENCRYPTION_ERROR)
                throw ProximityException(ProximityError.Security("invalid_reader_key", "Reader session key is invalid"), failure)
            }
        }
        return decodeOrReport(connection, bytes)
    }

    private suspend fun decodeRequestOrReport(
        connection: ProximityConnection,
        cipher: MdocSessionCipher,
        bytes: ByteString,
        budget: MdocSessionBudget,
    ): DeviceRequest = try {
        val encoded = bytes.toByteArray()
        MdocCborGuard.validate(encoded, limits.maximumCborDepth, limits.maximumCborItems, includeEmbeddedCbor = true)
        coseCompliantCbor.decodeFromByteArray<DeviceRequest>(encoded).also {
            validateRequestLimits(it)
            validateAdvertisedFeatures(it)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        try {
            phase(timeouts.gracefulTermination, ProximityError.Transport("termination_timeout", "Session termination timed out")) {
                sendEmptyResponse(connection, cipher, 10u, budget)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Preserve the original request failure if the connection cannot carry the error response.
        }
        throw failure as? ProximityException
            ?: ProximityException(ProximityError.Protocol("invalid_cbor", "Invalid DeviceRequest"), failure)
    }

    private suspend fun sendEmptyResponse(
        connection: ProximityConnection,
        cipher: MdocSessionCipher,
        status: UInt,
        budget: MdocSessionBudget,
    ) {
        val response = ByteString(coseCompliantCbor.encodeToByteArray(
            DeviceResponse.serializer(), DeviceResponse(version = "1.0", status = status),
        ))
        limits.requireResponse(response)
        send(connection, SessionData(data = cipher.encrypt(response.toByteArray()), status = SessionStatusCode.SESSION_TERMINATION.code), budget)
    }

    private suspend fun decryptOrReport(
        connection: ProximityConnection,
        cipher: MdocSessionCipher,
        data: ByteString,
    ): ByteString = try {
        ByteString(cipher.decrypt(data.toByteArray()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        trySendStatus(connection, SessionStatusCode.SESSION_ENCRYPTION_ERROR)
        throw ProximityException(
            ProximityError.Security("session_authentication_failed", "Session message authentication failed"),
            failure,
        )
    }

    private suspend fun send(
        connection: ProximityConnection, message: SessionData, budget: MdocSessionBudget, disclosure: Int? = null,
    ) {
        val sequenced = messageSequencer.sequence(message)
        val encoded = ByteString(coseCompliantCbor.encodeToByteArray(SessionData.serializer(), sequenced))
        requireWithinTransportLimit(encoded)
        limits.requireSessionMessage(encoded)
        budget.account(encoded)
        val observer = consentHandler as? MdocResponseObserver
        if (disclosure != null) observer?.sending(disclosure)
        connection.send(encoded)
        if (message.status != null) terminalReplyQueued = true
        if (disclosure != null) observer?.sent(disclosure)
    }

    private suspend fun trySendStatus(connection: ProximityConnection, status: SessionStatusCode) {
        try {
            val message = messageSequencer.sequence(SessionData(status = status.code))
            val encoded = ByteString(
                coseCompliantCbor.encodeToByteArray(SessionData.serializer(), message)
            )
            requireWithinTransportLimit(encoded)
            limits.requireSessionMessage(encoded)
            connection.send(encoded)
            terminalReplyQueued = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The original protocol/security failure remains authoritative.
        }
    }

    private fun validateRequestLimits(request: DeviceRequest) {
        if (request.docRequests.size > limits.maximumDocuments) throw limit("document_count", "Too many document requests")
        request.docRequests.forEach { docRequest ->
            val namespaces = docRequest.itemsRequest.value.namespaces
            if (namespaces.size > limits.maximumNamespacesPerDocument) throw limit("namespace_count", "Too many namespaces")
            if (namespaces.values.any { it.entries.size > limits.maximumElementsPerNamespace }) {
                throw limit("element_count", "Too many data elements in a namespace")
            }
        }
    }

    private fun validateAdvertisedFeatures(request: DeviceRequest) {
        if (request.readerAuthAll != null && !capabilities.selected(MdocProtocolFeature.READER_AUTH_ALL)) throw ProximityException(
            ProximityError.Protocol("reader_auth_all_not_advertised", "ReaderAuthAll was not advertised for this session")
        )
        val extended = request.deviceRequestInfo != null || request.docRequests.any {
            it.itemsRequest.value.requestInfo != null
        }
        if (extended && !capabilities.selected(MdocProtocolFeature.EXTENDED_REQUESTS)) throw ProximityException(
            ProximityError.Protocol("extended_request_not_advertised", "Extended request processing was not advertised")
        )
    }

    private fun requireWithinReaderLimit(request: DeviceRequest, response: ByteString) {
        val readerLimit = request.docRequests.mapNotNull { it.itemsRequest.value.requestInfo?.maximumResponseSize }
            .minOrNull()?.toLong() ?: return
        if (response.size.toLong() > readerLimit) throw ProximityException(
            ProximityError.Policy("reader_response_limit", "The response exceeds the reader's declared maximum size")
        )
    }

    private fun requireWithinTransportLimit(message: ByteString) {
        if (message.size > engagementContext.maximumMessageBytes) throw ProximityException(
            ProximityError.Transport(
                "transport_message_limit",
                "The session message exceeds the selected transport profile limit",
            )
        )
    }

    private fun limit(code: String, message: String) = ProximityException(ProximityError.Protocol(code, message))

    private fun establishmentTimeout(mode: MdocEngagementMode): Duration = when (mode) {
        is MdocEngagementMode.Qr -> timeouts.qrSessionEstablishment
        is MdocEngagementMode.Nfc -> timeouts.nfcSessionEstablishment
    }

    private fun consentBinding(
        request: ByteString,
        transcript: ByteString,
        exchange: Int,
        preview: MdocRequestPreview,
    ): ByteString {
        val exchangeBytes = byteArrayOf(
            (exchange ushr 24).toByte(),
            (exchange ushr 16).toByte(),
            (exchange ushr 8).toByte(),
            exchange.toByte(),
        )
        return ByteString(
            SHA256().digest(
                "walt.id/mdoc-consent/v2".encodeToByteArray() +
                    bindingLengthPrefixed(request.toByteArray()) +
                    bindingLengthPrefixed(transcript.toByteArray()) +
                    exchangeBytes +
                    preview.submissionBindingDigest.toByteArray() +
                    applicationAuthorizationBindings(preview.applicationAuthorizations)
            )
        )
    }

    private fun applicationAuthorizationBindings(
        authorizations: List<MdocApplicationAuthorization>,
    ): ByteArray = authorizations.fold(bindingIntBytes(authorizations.size)) { bytes, authorization ->
        bytes + authorization.consentBindingDigest().toByteArray()
    }

    private suspend fun <T> phase(duration: Duration, error: ProximityError, block: suspend () -> T): T {
        val completed = withTimeoutOrNull(duration) { CompletedPhase(block()) }
            ?: throw ProximityException(error)
        return completed.value
    }

    /** Distinguishes a completed nullable result from this phase's own timeout. */
    private class CompletedPhase<T>(val value: T)

    private class MdocSessionBudget(private val maximumBytes: Long) {
        private var bytes = 0L
        fun account(message: ByteString) {
            bytes += message.size
            if (bytes > maximumBytes) throw ProximityException(
                ProximityError.Protocol("session_byte_limit", "The session exceeded the cumulative byte limit")
            )
        }
    }
}
