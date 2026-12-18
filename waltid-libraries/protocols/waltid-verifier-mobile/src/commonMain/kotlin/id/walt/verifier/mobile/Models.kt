package id.walt.verifier.mobile

/** The holder supplies engagement. Both methods use BLE GATT for retrieval. */
public enum class Engagement {
    /** The host scans a holder-displayed mdoc URI. */
    QR,
    /** Read static or negotiated NFC connection handover. */
    NFC,
}

/**
 * One requested data element.
 * @property namespace ISO namespace containing the element.
 * @property name Element identifier within the namespace.
 * @property required Missing disclosure prevents local acceptance when true.
 * @property intentToRetain Retention declaration transmitted to the holder.
 */
public data class RequestedElement(
    public val namespace: String,
    public val name: String,
    public val required: Boolean = true,
    public val intentToRetain: Boolean = false,
)

/**
 * One document in a request.
 * @property docType ISO document type identifier.
 * @property elements Distinct namespace and identifier pairs.
 */
public data class RequestedDocument(public val docType: String, public val elements: List<RequestedElement>)

/**
 * Optional reader authentication independent of the ephemeral session key.
 * @property chain Leaf-first DER certificates.
 * @property sign Sign the supplied COSE structure and return the 64-byte ES256 r || s signature.
 */
public class ReaderIdentity(
    public val chain: List<ByteArray>,
    public val sign: suspend (ByteArray) -> ByteArray,
)

/**
 * Inputs are snapshotted on session start.
 * @property documents Distinct document types to request.
 * @property issuerRoots Trusted DER IACA roots. An empty list can never produce VERIFIED.
 * @property engagement How to receive the holder's engagement bytes.
 * @property identity Optional signer. Omission produces unsigned requests.
 * @property central Allow the reader to scan and connect as a GATT client.
 * @property peripheral Allow the reader to advertise as a GATT server.
 * @property timeoutSeconds Positive total deadline including permissions and scanning.
 */
public data class ProximityVerificationConfiguration(
    public val documents: List<RequestedDocument>,
    public val issuerRoots: List<ByteArray>,
    public val engagement: Engagement,
    public val identity: ReaderIdentity? = null,
    public val central: Boolean = true,
    public val peripheral: Boolean = true,
    public val timeoutSeconds: Int = 120,
)

/**
 * Platform availability at the time of the check.
 * @property unavailableReason Actionable prerequisite, or null when available.
 * @property unavailableCode Stable platform prerequisite code for host remediation.
 */
public data class ProximityVerificationCapabilities(
    public val unavailableReason: String?,
    public val unavailableCode: String? = null,
)

/** Current exchange phase. Observers may skip intermediate states. */
public enum class VerificationPhase {
    /** Inspecting permission and radio availability. */
    CHECKING_PREREQUISITES,
    /** Waiting for the host to resolve a prerequisite and retry. */
    PREREQUISITES_REQUIRED,
    /** Waiting for a holder QR or NFC tap. */
    AWAITING_ENGAGEMENT,
    /** Opening the selected BLE channel. */
    CONNECTING,
    /** Signing if configured and transmitting the encrypted request. */
    SENDING_REQUEST,
    /** Waiting for the holder to review the request. */
    AWAITING_RESPONSE,
    /** Checking the response against the session and configured trust. */
    VERIFYING,
    /** Releasing session resources. */
    CLOSING,
    /** Terminal. Inspect the result verdict before using any field. */
    COMPLETED,
    /** Terminal. An operational failure prevented a verdict. */
    FAILED,
    /** Terminal. The session was cancelled. */
    CANCELLED,
}

/** Combined decision for all requested documents. */
public enum class VerificationVerdict {
    /** Every mandatory offline check passed. Applications still evaluate claim values. */
    VERIFIED,
    /** The supplied issuer path did not establish local trust. */
    UNTRUSTED,
    /** Document or authentication validation failed. */
    INVALID,
    /** A mandatory disclosure was missing. */
    INCOMPLETE,
    /** The holder supplied no documents. */
    DECLINED,
}

/**
 * Final offline decision.
 * @property verdict Combined outcome across documents.
 * @property documents Per-document evidence, possibly empty after rejection.
 * @property failedCheck Sanitized failing check identifier when a document is invalid.
 */
public class VerificationResult internal constructor(
    public val verdict: VerificationVerdict,
    public val documents: List<VerifiedDocument>,
    public val failedCheck: String?,
) {
    /** Always false in the initial offline profile. */
    public val revocationChecked: Boolean get() = false
}

/**
 * Evidence for one requested document.
 * @property docType Requested document type.
 * @property trusted Whether the supplied issuer path reached a configured root.
 * @property authentication DeviceSignature, DeviceMac or empty for absent documents.
 * @property elements Disclosed and missing requested elements.
 */
public class VerifiedDocument internal constructor(
    public val docType: String,
    public val trusted: Boolean,
    public val authentication: String,
    public val elements: List<VerifiedElement>,
)

/**
 * Evidence for one requested field. Treat disclosed values as sensitive.
 * @property namespace Requested namespace.
 * @property name Requested identifier.
 * @property source One of issuer, device, missing or refused.
 */
public class VerifiedElement internal constructor(
    public val namespace: String,
    public val name: String,
    public val source: String,
    valueCbor: ByteArray?,
    /** Actual signed identifier, including a substitute age threshold. */
    public val signedName: String? = name.takeIf { valueCbor != null },
    /** Authenticated answer to the requested mDL age threshold. */
    public val ageOver: Boolean? = null,
) {
    private val bytes = valueCbor?.copyOf()
    /** Encoded CBOR value, absent for missing or refused fields. */
    public val valueCbor: ByteArray? get() = bytes?.copyOf()
    /** Scalar preview where supported. */
    public val displayText: String? get() = elementText(bytes)
    /** Byte string contents, for example a portrait. */
    public val binaryValue: ByteArray? get() = elementBinary(bytes)
}

/** Operational failure preventing a document verdict. */
public enum class VerificationFailure {
    /** Session deadline elapsed. */
    TIMEOUT,
    /** The submitted engagement was unusable. */
    INVALID_ENGAGEMENT,
    /** The reader could not process the presentation. */
    PROTOCOL,
    /** The wallet returned a DeviceResponse error status. */
    PEER_RESPONSE,
    /** Reader authentication signing failed. */
    SIGNING,
    /** Platform or connection failure. */
    TRANSPORT,
}

/**
 * Latest observable state of one exchange.
 * @property phase Current phase or terminal outcome.
 * @property message Sanitized prerequisite or failure detail.
 * @property result Present on completion, including unsuccessful verdicts.
 * @property failure Present on operational failure.
 */
public class ProximityVerificationState internal constructor(
    public val phase: VerificationPhase,
    public val message: String? = null,
    public val result: VerificationResult? = null,
    public val failure: VerificationFailure? = null,
)

/** Host input for a live session. */
public sealed interface ProximityVerificationAction {
    /**
     * Deliver a scanned holder QR once.
     * @property payload Complete mdoc URI. Avoid logging it.
     */
    public data class SubmitQr(public val payload: String) : ProximityVerificationAction {
        /** Omit the engagement payload from diagnostic output. */
        override fun toString(): String = "SubmitQr(redacted)"
    }
    /** Recheck platform readiness after host remediation. */
    public data object RetryPrerequisites : ProximityVerificationAction
    /** End the session and release its resources. */
    public data object Cancel : ProximityVerificationAction
}

/** Whether the current phase accepted the action. */
public enum class ProximityVerificationActionResult {
    /** The session accepted the action. Processing may still fail. */
    ACCEPTED,
    /** The action was stale, duplicated or unavailable. */
    REJECTED,
}
