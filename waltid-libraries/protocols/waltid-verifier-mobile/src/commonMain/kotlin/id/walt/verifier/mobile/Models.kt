package id.walt.verifier.mobile

import id.walt.mdoc.proximity.ReaderPolicies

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
 * Checks the application can turn on or off. Issuer signature, data integrity, device authentication,
 * key authorization and age proofs always run and have no setting.
 * @property id Stable identifier, shared with the walt.id verification policies where one exists.
 * @property enabledByDefault Whether [ProximityVerificationConfiguration] runs the policy unless told otherwise.
 */
public enum class VerificationPolicy(public val id: String, public val enabledByDefault: Boolean) {
    /** Signer certificate rules for the document type: ISO 18013-5 for mDLs and ETSI for EU PIDs. */
    CERTIFICATE_PROFILE(ReaderPolicies.CERTIFICATE_PROFILE, true),
    /** The signed document is inside its validity period. */
    DOCUMENT_VALIDITY(ReaderPolicies.DOCUMENT_VALIDITY, true),
    /** The issuing country or state agrees between the certificates and the document. */
    ISSUER_JURISDICTION(ReaderPolicies.ISSUER_JURISDICTION, true),
    /** The issuer has not revoked the document. Needs a network connection. */
    CREDENTIAL_STATUS(ReaderPolicies.CREDENTIAL_STATUS, false);

    /** Default selection. */
    public companion object {
        /** Policies that run without a network connection. */
        public val defaults: Set<VerificationPolicy> = entries.filter { it.enabledByDefault }.toSet()
    }
}

/** What happened to one policy for one document. */
public enum class PolicyOutcome {
    /** The policy accepted the document. */
    PASSED,
    /** The policy rejected the document. */
    FAILED,
    /** The policy was turned off, or an earlier result made it unnecessary. */
    SKIPPED,
    /** The policy has nothing to check for this document. */
    NOT_APPLICABLE,
    /** The policy could not reach a decision, for example without a network connection. */
    UNAVAILABLE,
}

/**
 * Outcome of one policy for one presented document.
 * @property docType Document type the policy looked at.
 * @property policy Policy that produced the outcome.
 * @property outcome What happened.
 * @property detail Stable reason identifiers without certificate contents or disclosed values.
 */
public data class PolicyResult(
    public val docType: String,
    public val policy: VerificationPolicy,
    public val outcome: PolicyOutcome,
    public val detail: String? = null,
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
 * @property policies Policies to run. A policy left out is reported as skipped and cannot reject a document.
 */
public data class ProximityVerificationConfiguration(
    public val documents: List<RequestedDocument>,
    public val issuerRoots: List<ByteArray>,
    public val engagement: Engagement,
    public val identity: ReaderIdentity? = null,
    public val central: Boolean = true,
    public val peripheral: Boolean = true,
    public val timeoutSeconds: Int = 120,
    public val policies: Set<VerificationPolicy> = VerificationPolicy.defaults,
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
    /** The request was sent, but no response data has arrived. */
    AWAITING_RESPONSE,
    /** The first Bluetooth fragment arrived. The message is not yet complete. */
    RECEIVING_RESPONSE,
    /** A complete message arrived. Authenticating and decoding the encrypted response. */
    DECODING_RESPONSE,
    /** Checking the response against the session and configured trust. */
    VERIFYING,
    /** A trusted document has reached the optional credential status policy. */
    CHECKING_STATUS,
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
    /** Every mandatory check and enabled policy passed. Applications still evaluate claim values. */
    VERIFIED,
    /** The supplied issuer path did not establish local trust. */
    UNTRUSTED,
    /** Document or authentication validation failed. */
    INVALID,
    /** A mandatory disclosure was missing. */
    INCOMPLETE,
    /** The holder supplied no documents. */
    DECLINED,
    /** An enabled policy could not reach a decision. Do not accept the presentation. */
    INDETERMINATE,
}

/**
 * Final decision.
 * @property verdict Combined outcome across documents.
 * @property documents Per-document evidence, possibly empty after rejection.
 * @property failedCheck Sanitized failing check identifier when a document is invalid.
 * @property policies Outcome of every policy for each presented document, including rejected documents.
 * @property revocationChecked True only when the issuer's status was read for every presented document.
 */
public class VerificationResult internal constructor(
    public val verdict: VerificationVerdict,
    public val documents: List<VerifiedDocument>,
    public val failedCheck: String?,
    public val policies: List<PolicyResult>,
    public val revocationChecked: Boolean,
)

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
 * @property message Sanitized progress, prerequisite or failure detail.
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
