package id.walt.wallet2.mobile.digitalcredentials

import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.wallet2.mobile.Wallet
import id.walt.wallet2.mobile.presentation.PresentationCredentialOption
import id.walt.wallet2.mobile.presentation.PresentationCredentialRequirement
import id.walt.wallet2.mobile.presentation.PresentationRequest
import id.walt.wallet2.mobile.presentation.PresentationTransactionData
import id.walt.wallet2.mobile.presentation.VerifierMetadata

/**
 * Platform-neutral request passed by Android Credential Manager or an Apple provider extension.
 *
 * @constructor Supply a platform-authenticated origin. An empty selection lets the wallet match across all
 * eligible credentials.
 */
public data class DigitalCredentialRequest(
    /** Platform protocol identifier. */
    public val protocol: String,
    /** Protocol request data encoded as JSON. */
    public val dataJson: String,
    /** Authenticated origin reported by the platform. */
    public val verifiedOrigin: String,
    /**
     * Nonempty matcher IDs restrict review to currently eligible entries. A missing card fails
     * the request. A changed OpenID4VP card needs app review. Empty searches the whole wallet,
     * including unregistered cards. Never substitute it for a missing or stale picker selection.
     */
    public val selectedRegistryEntryIds: List<String> = emptyList(),
)

/**
 * Verifier and transaction metadata extracted from an OpenID4VP request received through a
 * Digital Credentials API.
 *
 * Unlike [PresentationRequest], [clientId] is nullable: the OpenID4VP DC API
 * requires unsigned requests to omit and ignore `client_id`. The authenticated platform origin
 * is exposed separately by [DigitalCredentialPreview.verifiedOrigin] and is the
 * authoritative requester identity for those requests.
 *
 * @constructor Require a nonblank nonce. Omit the client ID for unsigned requests and use the platform origin
 * when identifying the requester.
 */
public data class DigitalCredentialRequestInfo(
    /**
     * Authenticated signed-request client ID, or null for unsigned requests. Show
     * [DigitalCredentialPreview.verifiedOrigin] for those requests.
     */
    public val clientId: String?,
    /** Typed verifier metadata supplied by the request, when available. */
    public val verifierMetadata: VerifierMetadata?,
    /** Required OpenID4VP nonce value supplied by the verifier. */
    public val nonce: String,
    /** Serialized OpenID4VP DC API response mode, when provided. */
    public val responseMode: String?,
    /** Decoded transaction data items requested by the verifier. */
    public val transactionData: List<PresentationTransactionData> = emptyList(),
) {
    init {
        require(clientId == null || clientId.isNotBlank()) {
            "A Digital Credentials request client ID must not be blank."
        }
        require(nonce.isNotBlank()) { "A Digital Credentials request nonce must not be blank." }
    }
}

/**
 * Consent preview retained by the SDK until [Wallet.submitDigitalCredentialPresentation].
 *
 * @constructor Keep the retained request ID with its platform origin and the exact options offered for review.
 */
public data class DigitalCredentialPreview(
    /**
     * Opaque token for [Wallet.reviewDigitalCredentialPresentation] or local dismissal on the same open wallet.
     * Keep it private and preview again after reopening.
     */
    public val requestId: String,
    /** Platform protocol identifier. */
    public val protocol: String,
    /**
     * Requester origin authenticated by the platform. Show it even when the unsigned request has no client ID.
     */
    public val verifiedOrigin: String,
    /** Parsed presentation request metadata. */
    public val request: DigitalCredentialRequestInfo,
    /** Matching wallet credentials. */
    public val credentialOptions: List<PresentationCredentialOption>,
    /** DCQL credential sets, including optional sets. Respect each requirement’s required flag. */
    public val credentialRequirements: List<PresentationCredentialRequirement>,
    /** Whether and how the reader authenticated the request. */
    public val readerAuthentication: DigitalCredentialReaderAuthentication,
)

/**
 * Reader authentication state of a presentation request.
 *
 * A request whose reader authentication fails cryptographic verification is rejected and produces no
 * state at all, so every state here describes a still-processable request. Only [Verified] comes with
 * a trust decision, and only a [ReaderTrustState.TRUSTED] decision means a reader was identified.
 */
public sealed class DigitalCredentialReaderAuthentication {
    /** The protocol carries no reader authentication, as with the OpenID4VP Digital Credentials API. */
    public data object NotApplicable : DigitalCredentialReaderAuthentication()

    /** The request supports reader authentication but carried none, so the reader is anonymous. */
    public data object NotAuthenticated : DigitalCredentialReaderAuthentication()

    /**
     * Reader authentication has not been checked yet because the platform withholds the raw request
     * until the user consents.
     *
     * Apple exposes only a parsed request before consent. At submission the wallet checks any
     * signatures and applies the reader policy, which can permit an unsigned request. A consent
     * dialog cannot yet name a verified reader.
     */
    public data object PendingRawRequest : DigitalCredentialReaderAuthentication()

    /**
     * Every reader authentication signature verified.
     *
     * @constructor Supply the trust decision after verifying signatures. Only a trusted decision identifies the
     * reader.
     */
    public data class Verified(
        /** The configured reader trust policy's decision for the verified signer. */
        public val trust: ReaderTrustDecision,
    ) : DigitalCredentialReaderAuthentication()
}

/**
 * OS-mediated response. [dataJson] is returned to the platform and is never direct-posted over HTTP.
 * Successful preparation consumes the review before the host delivers these bytes. Keep the
 * original response with its request. Local preparation cannot establish verifier acceptance.
 */
public class DigitalCredentialResponse internal constructor(
    internal val requestId: String?,
    /** Protocol identifier from the request. */
    public val protocol: String,
    /** Platform response data encoded as JSON. */
    public val dataJson: String,
    /** Hand back before this instant. Null when the request supplied no deadline. */
    public val deliverBefore: kotlin.time.Instant? = null,
) {
    /** Omits the protocol response. */
    override fun toString(): String = "DigitalCredentialResponse(<redacted>)"
}

/**
 * Selected platform registry entry no longer maps to a current wallet credential.
 *
 * @constructor Identify the obsolete picker entry so the host can refresh registrations and ask for a new
 * selection.
 */
public class StaleRegistryEntryException(
    /** Stale platform registry entry identifier. */
    public val registryEntryId: String,
) :
    IllegalArgumentException("Selected credential registry entry is stale")
