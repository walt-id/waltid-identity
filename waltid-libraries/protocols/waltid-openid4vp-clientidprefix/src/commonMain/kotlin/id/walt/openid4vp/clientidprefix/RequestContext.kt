@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.openid4vp.clientidprefix

import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.trust.decision.TrustPurpose
import id.walt.trust.decision.TrustRequirement
import id.walt.trust.model.TrustedEntityType
import id.walt.verifier.openid.models.authorization.ClientMetadata
import kotlinx.serialization.Serializable

/**
 * Holds all necessary parameters from the authorization request for client ID validation.
 */
data class RequestContext(
    val clientId: String,
    val clientMetadata: ClientMetadata? = null,
    val requestObjectJws: String? = null, // The full, signed Request Object JWT
    val redirectUri: String? = null,
    val responseUri: String? = null,
) {
    constructor(
        clientId: String,
        clientMetadataString: String?,
        requestObjectJws: String? = null, // The full, signed Request Object JWT
        redirectUri: String? = null,
        responseUri: String? = null,
    ) : this(clientId, clientMetadataString?.let { ClientMetadata.fromJson(it).getOrThrow() }, requestObjectJws, redirectUri, responseUri)
}

/**
 * Wallet trust inputs for [OpenID4VP Client Identifier Prefixes](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-5.9).
 * Configuring a certificate authority does not restrict all requests to that authority. DID resolution,
 * registered clients and unsigned redirect-bound requests have separate rules. Check the authenticated
 * identity and response destination against the app's policy before sharing or replying.
 *
 * @constructor Supply independently trusted keys, registrations or registry policy for the methods in use.
 */
data class ClientIdTrustConfiguration(
    /**
     * Wallet-controlled X.509 trust store for a `verifier_attestation` signed with `x5c`, and for
     * `x509_hash` / `x509_san_dns` Request Objects while [x509TrustRegistry][ClientIdTrustConfiguration.x509TrustRegistry] is not set. Callers typically
     * wrap PEM pins in [InMemoryTrustStore]. With neither this nor [x509TrustRegistry][ClientIdTrustConfiguration.x509TrustRegistry], the x509 prefixes
     * fail closed.
     */
    val x509TrustAnchors: X509CertificateTrustStore? = null,
    /** Exact issuer identifiers allowed to attest verifiers. Empty rejects verifier attestations. */
    val trustedVerifierAttestationIssuers: Set<String> = emptySet(),
    /** Trusted metadata by exact client ID. Supply signing keys for signed requests and allowed destinations for unsigned ones. */
    val preRegisteredClients: Map<String, ClientMetadata> = emptyMap(),
    /**
     * Decides `x509_hash` / `x509_san_dns` trust through a trust registry. When set, those prefixes ignore
     * [x509TrustAnchors][ClientIdTrustConfiguration.x509TrustAnchors], so a registry denial never falls through to a pinned anchor. A
     * `verifier_attestation` `x5c` chain is still checked only against [x509TrustAnchors][ClientIdTrustConfiguration.x509TrustAnchors].
     */
    val x509TrustRegistry: ClientIdX509TrustRegistry? = null,
    /** When a registration is presented it must validate against these wallet-controlled anchors. */
    val registrationCertificates: RegistrationCertificateTrust? = null,
) {
    /** Constructs the original anchor-based configuration with no registry evaluator. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        x509TrustAnchors: X509CertificateTrustStore? = null,
        trustedVerifierAttestationIssuers: Set<String> = emptySet(),
        preRegisteredClients: Map<String, ClientMetadata> = emptyMap(),
        x509TrustRegistry: ClientIdX509TrustRegistry? = null,
    ) : this(x509TrustAnchors, trustedVerifierAttestationIssuers, preRegisteredClients, x509TrustRegistry, null)

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        x509TrustAnchors: X509CertificateTrustStore? = null,
        trustedVerifierAttestationIssuers: Set<String> = emptySet(),
        preRegisteredClients: Map<String, ClientMetadata> = emptyMap(),
    ) : this(x509TrustAnchors, trustedVerifierAttestationIssuers, preRegisteredClients, x509TrustRegistry = null)

    /** Copies the original trust fields while retaining the current registry evaluator. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        x509TrustAnchors: X509CertificateTrustStore? = this.x509TrustAnchors,
        trustedVerifierAttestationIssuers: Set<String> = this.trustedVerifierAttestationIssuers,
        preRegisteredClients: Map<String, ClientMetadata> = this.preRegisteredClients,
    ): ClientIdTrustConfiguration =
        ClientIdTrustConfiguration(x509TrustAnchors, trustedVerifierAttestationIssuers, preRegisteredClients, x509TrustRegistry, registrationCertificates)

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        x509TrustAnchors: X509CertificateTrustStore? = this.x509TrustAnchors,
        trustedVerifierAttestationIssuers: Set<String> = this.trustedVerifierAttestationIssuers,
        preRegisteredClients: Map<String, ClientMetadata> = this.preRegisteredClients,
        x509TrustRegistry: ClientIdX509TrustRegistry? = this.x509TrustRegistry,
    ): ClientIdTrustConfiguration =
        ClientIdTrustConfiguration(x509TrustAnchors, trustedVerifierAttestationIssuers, preRegisteredClients, x509TrustRegistry, registrationCertificates)

    /** Configured certificate anchors, or an empty store when none were supplied. */
    val x509TrustStore: X509CertificateTrustStore
        get() = x509TrustAnchors ?: InMemoryTrustStore()

    /**
     * Whether `x509_hash` / `x509_san_dns` have a trust source: [x509TrustRegistry], or [x509TrustAnchors] that are
     * not an empty [InMemoryTrustStore]. Without one those prefixes fail closed and are not advertised.
     */
    val hasX509Trust: Boolean
        get() = x509TrustRegistry != null || !x509TrustAnchors.isMissing()
}

/**
 * Trust-registry decisions for `x509_hash` / `x509_san_dns` Request Objects.
 *
 * The wallet still checks the leaf certificate profile, the request signature and the binding of the
 * certificate to the client id itself. Only then it asks [evaluator] whether the whole `x5c` chain is
 * trusted for [TrustPurpose.WALLET_PRESENTATION_AUTH_REQUEST], under [TrustRequirement.RegistryFresh]:
 * `TRUSTED` for one of [expectedEntityTypes][ClientIdX509TrustRegistry.expectedEntityTypes], from an accepted, `FRESH` source.
 *
 * @constructor Configure the evaluator and the accepted roles from wallet policy.
 */
class ClientIdX509TrustRegistry(
    /**
     * Validates the certificate path and reports the matched registry listing. The wallet orders
     * the chain by issuer, subject and available key identifiers and verifies the request signature
     * with the leaf key. Before reporting `TRUSTED`, validate the cryptographic path from that leaf
     * to a certificate in an accepted source. The walt.id Trust Registry supports PKIX validation
     * through `resolve/certificate-chain`.
     */
    val evaluator: TrustDecisionEvaluator,
    expectedEntityTypes: Set<TrustedEntityType> = RELYING_PARTY_ENTITY_TYPES,
    /** If true, accept listings only from authenticated sources. Freshness and acceptance still apply. */
    val requireAuthenticatedSource: Boolean = false,
) {
    /** Immutable snapshot of the registry roles permitted for the verifier chain. */
    val expectedEntityTypes: Set<TrustedEntityType> = expectedEntityTypes.toReadOnlySet()

    init {
        require(this.expectedEntityTypes.isNotEmpty()) { "expectedEntityTypes must name at least one entity type" }
    }

    /** Describes the allowed roles and source requirement without printing evaluator internals. */
    override fun toString(): String =
        "ClientIdX509TrustRegistry(expectedEntityTypes=$expectedEntityTypes, requireAuthenticatedSource=$requireAuthenticatedSource)"

    /** Default roles for relying-party certificate decisions. */
    companion object {
        /** A relying party listed itself, or by the provider of its access certificate. Rejects changes. */
        val RELYING_PARTY_ENTITY_TYPES: Set<TrustedEntityType> = setOf(
            TrustedEntityType.RELYING_PARTY_PROVIDER,
            TrustedEntityType.ACCESS_CERTIFICATE_PROVIDER,
        ).toReadOnlySet()
    }
}

/**
 * A copy that rejects changes, also through `java.util.Set` from Java: [buildSet] returns a read-only
 * implementation that throws on any change, while [setOf] and [toSet] return a `LinkedHashSet` that a cast can change.
 */
private fun Set<TrustedEntityType>.toReadOnlySet(): Set<TrustedEntityType> {
    val source = this
    return buildSet { addAll(source) }
}

internal fun X509CertificateTrustStore?.isMissing(): Boolean =
    this == null || (this is InMemoryTrustStore && isEmpty())

/**
 * A sealed class representing all possible validation errors for clear, type-safe error handling.
 *
 * Every subtype is `@Serializable`, including the parameterless ones. kotlinx.serialization does not
 * inherit the annotation from the sealed parent, so leaving them plain made
 * `Json.encodeToString(ClientValidationResult.Failure(...))` throw for exactly the errors the X.509
 * prefixes raise most often ([X509HashMismatch], [MissingX509TrustAnchors]).
 */
@Serializable
sealed class ClientIdError(val message: String) {
    @Serializable
    data object MissingRequestObject : ClientIdError("Signed request object is required but was not provided.")

    @Serializable
    data object InvalidSignature : ClientIdError("Request object signature validation failed.")

    @Serializable
    data object DoesNotSupportSignature : ClientIdError("This client id prefix does not support signatures.")

    @Serializable
    data object InvalidJws : ClientIdError("JWS cannot be parsed.")

    @Serializable
    data object MissingX5cHeader : ClientIdError("Missing 'x5c' header in JWS.")

    @Serializable
    data object EmptyX5cHeader : ClientIdError("Empty 'x5c' header in JWS.")

    @Serializable
    data object MissingClientMetadata :
        ClientIdError("client_metadata parameter is required for this prefix but was not provided.")

    @Serializable
    data object CannotExtractSanDnsNamesFromDer :
        ClientIdError("Could not extract SAN dNSNames from DER (leaf cert DER of x5c header).")

    @Serializable
    data object X509HashMismatch :
        ClientIdError("The client_id hash does not match the hash of the provided certificate.")

    /**
     * The wallet has no X.509 trust anchors for the check: for `x509_hash` / `x509_san_dns` that means no trust
     * registry either, for a `verifier_attestation` `x5c` chain no anchors.
     */
    @Serializable
    data object MissingX509TrustAnchors : ClientIdError("No X.509 trust anchors are configured.")

    /**
     * Anchors are configured, but the presented chain does not reach one of them.
     * Distinct from [MissingX509TrustAnchors], which means the wallet has none.
     */
    @Serializable
    data object X509TrustAnchorMismatch :
        ClientIdError("The certificate chain does not reach a configured X.509 trust anchor.")

    /**
     * The trust registry answered, but its decision does not meet
     * [id.walt.trust.decision.TrustRequirement.RegistryFresh]: [reason] says why, e.g. the decision code, the matched
     * entity type, or the source's freshness or authenticity.
     */
    @Serializable
    data class X509TrustRegistryRejected(val reason: String) :
        ClientIdError("The trust registry did not trust the certificate chain: $reason")

    /**
     * The trust registry could not be asked or did not answer ([id.walt.trust.model.TrustDecisionCode.UNKNOWN]).
     * Distinct from [X509TrustRegistryRejected], which is a denial.
     */
    @Serializable
    data object X509TrustSourceUnavailable :
        ClientIdError("The X.509 trust source is unavailable.")

    /**
     * The `redirect_uri`'s FQDN did not match an `x509_san_dns` Client Identifier.
     *
     * Only ever raised for `redirect_uri`; see the OpenID4VP 1.0 §5.9.3 / §14.3.1 split documented in
     * [id.walt.openid4vp.clientidprefix.prefixes.X509SanDns].
     */
    @Serializable
    data class RedirectUriHostMismatch(val expectedDnsName: String, val actualHost: String) :
        ClientIdError("The redirect URI host '$actualHost' is not within '$expectedDnsName'.")

    @Serializable
    data class DidResolutionFailed(val reason: String) : ClientIdError("DID resolution failed: $reason")

    @Serializable
    data class AttestationError(val reason: String) : ClientIdError("Verifier Attestation JWT is invalid: $reason")

    @Serializable
    data class FederationError(val reason: String) : ClientIdError("OpenID Federation trust chain resolution failed: $reason")

    @Serializable
    data class PreRegisteredClientNotFound(val id: String) : ClientIdError("Pre-registered client '$id' not found.")

    /**
     * OpenID4VP 1.0 §8.5: the Wallet already has metadata for this Client Identifier and the
     * request also carried `client_metadata`. In-band metadata must not override registration.
     */
    object InvalidClient : ClientIdError(
        "client_metadata must not be present when the Wallet already has metadata for this Client Identifier.",
    )

    /**
     * OpenID4VP 1.0 §14.3.1 / RFC 9700: the request destination is not in the registered
     * `redirect_uris`.
     */
    @Serializable
    data class UnregisteredRedirectUri(val actual: String?, val registered: List<String>) :
        ClientIdError(
            "Response/redirect URI '$actual' is not in the pre-registered redirect_uris $registered.",
        )

    @Serializable
    data class UnsupportedPrefix(val prefix: String) : ClientIdError("Client ID prefix '$prefix' is not supported.")

    @Serializable
    data class InvalidMetadata(val reason: String) : ClientIdError("Client metadata is invalid: $reason")

    @Serializable
    data class SanDnsMismatch(val clientIdDnsName: String, val certificateDnsNames: List<String>) :
        ClientIdError("The client_id DNS name does not match any dNSName SAN in the certificate: Client ID DNS name '${clientIdDnsName}' not found in certificate SANs ($certificateDnsNames).")
}

/**
 * Represents the result of the client ID processing and validation.
 */
@Serializable
sealed class ClientValidationResult {
    @Serializable
    data class Success(val clientMetadata: ClientMetadata, val relyingParty: AuthenticatedRelyingParty? = null) : ClientValidationResult()

    @Serializable
    data class Failure(val error: ClientIdError) : ClientValidationResult()
}
