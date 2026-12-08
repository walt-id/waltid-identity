package id.walt.wallet2.mobile.presentation

import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialRequestInfo

/**
 * Partial request context retained when an OpenID4VP request is invalid.
 *
 * A reportable invalid request has a validated, non-blank [clientId]. Its [nonce] remains nullable
 * because a missing nonce can itself be the validation error. A ready preview instead exposes a
 * validated, non-null nonce through [PresentationRequest].
 *
 * @constructor Keep the nonblank client ID and response destination for the error review. A missing nonce can
 * itself explain the invalid request.
 */
public data class PartialPresentationRequest(
    /** Required OpenID4VP `client_id` value identifying the verifier. */
    val clientId: String,
    /** Authentication established for the Authorization Request or its Request Object. */
    val requestAuthentication: PresentationRequestAuthentication,
    /** Response-encryption state selected for this request. */
    val responseEncryption: PresentationResponseEncryption,
    /** Effective verifier metadata, including registration data when applicable. */
    val verifierMetadata: VerifierMetadata? = null,
    /**
     * Destination for the wallet response. For direct post this is `response_uri`. For redirects it is the
     * resolved `redirect_uri`, before response parameters are added. Show this address when asking the holder to
     * reply.
     */
    val responseUri: String,
    /** OpenID4VP state value supplied by the verifier, when provided. */
    val state: String? = null,
    /**
     * OpenID4VP nonce value supplied by the verifier, when provided. May be null if the missing nonce is the
     * validation error.
     */
    val nonce: String? = null,
) {
    /** Omits request parameters, destinations and verifier identifiers from diagnostic output. */
    override fun toString(): String = "PartialPresentationRequest(<redacted>)"

    init {
        require(responseUri.isNotBlank()) { "A presentation response destination must not be blank." }
        require(clientId.isNotBlank()) {
            "A reportable presentation request client ID must not be blank."
        }
    }
}

/**
 * A DCQL credential set. Each option is one complete combination of credential queries.
 *
 * Each inner option contains DCQL credential query IDs that must all be selected together.
 * Satisfy every required set. Optional sets may be omitted.
 *
 * @constructor Copies one or more alternatives. Each must contain at least one nonblank query ID. Satisfy all
 * IDs in any one alternative.
 */
public class PresentationCredentialRequirement(
    options: List<List<String>>,
    /** Whether this set needs a complete option. False lets the holder skip the whole set. */
    public val required: Boolean = true,
) {
    /**
     * Each alternative lists DCQL query IDs that must all be selected together. Satisfy at least one
     * alternative.
     */
    public val options: List<List<String>> = buildList { options.forEach { option -> add(buildList { addAll(option) }) } }

    /** Compares the captured alternatives in their declared order. */
    public override fun equals(other: Any?): Boolean = other is PresentationCredentialRequirement &&
        required == other.required && options == other.options
    /** Hash of the captured query alternatives. */
    public override fun hashCode(): Int = 31 * options.hashCode() + required.hashCode()

    init {
        require(this.options.isNotEmpty()) {
            "A presentation credential requirement must contain at least one option."
        }
        require(this.options.all { it.isNotEmpty() }) {
            "Each presentation credential requirement option must contain at least one query ID."
        }
        require(this.options.flatten().all(String::isNotBlank)) {
            "Presentation credential requirement query IDs must not be blank."
        }
    }
}

/**
 * Verifier and transaction metadata extracted from a presentation request.
 *
 * @constructor Supply nonblank client ID, nonce and response destination. Show the destination and
 * authentication evidence before asking the holder to reply.
 */
public data class PresentationRequest(
    /**
     * Required OpenID4VP `client_id` value identifying the verifier. Digital Credentials API previews use
     * [DigitalCredentialRequestInfo] instead because unsigned requests intentionally have no trusted
     * request-supplied `client_id`.
     */
    val clientId: String,
    /** Authentication established for the Authorization Request or its Request Object. */
    val requestAuthentication: PresentationRequestAuthentication,
    /** Required OpenID4VP nonce value supplied by the verifier. */
    val nonce: String,
    /** Response-encryption state selected for this request. */
    val responseEncryption: PresentationResponseEncryption,
    /** Effective verifier metadata, including registration data when applicable. */
    val verifierMetadata: VerifierMetadata? = null,
    /**
     * Destination for the wallet response. For direct post this is `response_uri`. For redirects it is the
     * resolved `redirect_uri`, before response parameters are added. Show this address when asking the holder to
     * reply.
     */
    val responseUri: String,
    /** OpenID4VP state value supplied by the verifier, when provided. */
    val state: String? = null,
    /** Serialized OpenID4VP response mode. An omitted mode defaults to fragment on this URL path. */
    val responseMode: String? = null,
    /** Decoded transaction data items requested by the verifier. */
    val transactionData: List<PresentationTransactionData> = emptyList(),
) {
    /** Omits request parameters, destinations and verifier identifiers from diagnostic output. */
    override fun toString(): String = "PresentationRequest(<redacted>)"

    init {
        require(responseUri.isNotBlank()) { "A presentation response destination must not be blank." }
        require(clientId.isNotBlank()) { "A presentation request client ID must not be blank." }
        require(nonce.isNotBlank()) { "A presentation request nonce must not be blank." }
    }
}

/**
 * Authentication established for an OpenID4VP Authorization Request or Request Object.
 *
 * Apply [your verifier policy](https://docs.walt.id/community-stack/mobile-wallet/security#authenticate-a-remote-verifier) before replying. A verifier can use a [Client Identifier Prefix](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-5.9) or an identifier registered with the wallet.
 */
public sealed interface PresentationRequestAuthentication {
    /** The request was not authenticated by a signed Request Object. */
    public data object Unauthenticated : PresentationRequestAuthentication

    /**
     * The Request Object was authenticated by the OpenID4VP client-ID layer.
     *
     * @constructor Preserve the exact compact object and the scheme and algorithm used to verify it. The signer
     * may omit a key ID.
     */
    public data class Authenticated(
        /** Exact compact Request Object received from the verifier. */
        public val compactRequestObject: String,
        /** JWS algorithm established by request authentication. */
        public val algorithm: String,
        /** Request-object signing key identifier, when supplied. */
        public val keyId: String?,
        /** How the wallet identified the signer, including registration without a prefix. */
        public val clientIdentificationMethod: ClientIdentificationMethod,
    ) : PresentationRequestAuthentication {
        /** Omits the signed request and signing key identifier. */
        override fun toString(): String = "Authenticated(<redacted>)"
    }
}

/**
 * How the wallet identified the verifier that signed an OpenID4VP request.
 * Redirect-bound requests are unsigned. The wallet rejects OpenID Federation requests.
 */
public enum class ClientIdentificationMethod {
    /** The verifier is identified by an exact match to pre-registered metadata, without a Client Identifier Prefix. */
    PRE_REGISTERED,
    /** The verifier is identified by an X.509 SAN DNS name. */
    X509_SAN_DNS,
    /** The verifier is identified by an X.509 certificate hash. */
    X509_HASH,
    /** The verifier is identified by a decentralized identifier. */
    DECENTRALIZED_IDENTIFIER,
    /** The verifier is identified by a verifier attestation. */
    VERIFIER_ATTESTATION,
}
