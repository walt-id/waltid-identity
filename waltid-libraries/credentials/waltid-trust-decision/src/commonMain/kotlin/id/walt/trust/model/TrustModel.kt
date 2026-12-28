package id.walt.trust.model

import kotlinx.serialization.Serializable
import kotlin.time.Instant

// ---------------------------------------------------------------------------
// Source families
// ---------------------------------------------------------------------------

/** Trust-list family from which a registry obtained its records. */
@Serializable
enum class SourceFamily {
    /** Trust service status lists and the lists that point to them. */
    TSL,

    /** Lists of trusted entities, including providers identified by role. */
    LOTE
}

/** Concrete syntax and role of an ingested trust-list artifact. */
@Serializable
enum class TrustListFormat {
    /** An XML trust list containing providers and services under [ETSI TS 119 612](https://www.etsi.org/deliver/etsi_ts/119600_119699/119612/02.04.01_60/ts_119612v020401p.pdf). */
    ETSI_TS_119_612_TRUST_LIST_XML,

    /** An ETSI TS 119 612 XML list of pointers to other trust lists. Each referenced source needs its own evaluation. */
    ETSI_TS_119_612_LIST_OF_TRUST_LISTS_XML,

    /** A JSON list of trusted entities under [ETSI TS 119 602, Annex A.1](https://www.etsi.org/deliver/etsi_ts/119600_119699/119602/01.01.01_60/ts_119602v010101p.pdf). */
    ETSI_TS_119_602_JSON,

    /** An XML list of trusted entities under ETSI TS 119 602, Annex A.2.1. */
    ETSI_TS_119_602_XML,

    /** No supported syntax was identified or reported. */
    UNKNOWN
}

// ---------------------------------------------------------------------------
// Source assurance / freshness state
// ---------------------------------------------------------------------------

/** What signature checks established about the trust-list source, independently of admission policy. */
@Serializable
enum class AuthenticityState {
    /** Signature is valid and the signer chains to an independently trusted certificate. */
    AUTHENTICATED,

    /** Signature integrity is valid, but signer authorization was not established. */
    INTEGRITY_VERIFIED,

    /** Source is unsigned or signature verification was explicitly disabled. */
    UNVERIFIED,

    /** Signature, signer trust, or source verification failed. */
    FAILED,

    /** No source authentication result was available. */
    UNKNOWN
}

/** Result of checking the signature on the trust-list artifact. */
@Serializable
enum class SignatureStatus {
    /** The artifact had no signature. */
    NOT_PRESENT,

    /** Verification was skipped or no result was supplied. */
    NOT_CHECKED,

    /** The signature verified. Check signer authorization separately. */
    VALID,

    /** Signature verification failed. */
    INVALID,

    /** The verifier could not handle this signature format or algorithm. */
    UNSUPPORTED
}

/** Whether the trust-list signer was independently authorized. */
@Serializable
enum class SignerTrust {
    /** There was no signer to authorize. */
    NOT_APPLICABLE,

    /** The evaluator did not establish a signer trust result. */
    NOT_EVALUATED,

    /** The signer matched the configured trust policy. */
    TRUSTED,

    /** The signer failed the configured trust policy. */
    UNTRUSTED
}

/**
 * Controls which sources may become active in the registry.
 * Invalid signatures are rejected whenever verification is enabled.
 */
@Serializable
enum class SourceAcceptancePolicy {
    /** Require a valid signature from an independently trusted signer. */
    REQUIRE_AUTHENTICATED,

    /** Require signature integrity even when signer authorization cannot be established. */
    REQUIRE_VALID_SIGNATURE,

    /** Allow an unsigned artifact. Verify any signature that is present. */
    ALLOW_UNSIGNED,

    /** Permit loading without verifying the source. A successful load gives no authentication guarantee. */
    ALLOW_UNVERIFIED
}

/**
 * Evidence and admission policy for a trust-list artifact. A permissive policy can admit an unauthenticated source.
 *
 * @constructor Record what was checked separately from the admission decision. Defaults convey no acceptance.
 */
@Serializable
data class SourceAssurance(
    /** Integrity check on the artifact itself. */
    val signatureStatus: SignatureStatus = SignatureStatus.NOT_CHECKED,
    /** Independent authorization of the artifact signer. */
    val signerTrust: SignerTrust = SignerTrust.NOT_EVALUATED,
    /** Combined assurance established by the verifier. */
    val authenticityState: AuthenticityState = AuthenticityState.UNKNOWN,
    /** Rule applied when deciding whether to activate the source. */
    val acceptancePolicy: SourceAcceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
    /** Whether the source met that rule. Still check its freshness and the requested role. */
    val accepted: Boolean = false,
    /** Optional diagnostic from ingestion. Avoid logging source or certificate details indiscriminately. */
    val details: String? = null
)

@Serializable
data class SourceLoadOptions(
    val acceptancePolicy: SourceAcceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
    /** PEM or Base64-DER certificates authorized to sign the source. */
    val trustedSignerCertificates: List<String> = emptyList()
)

/** How current a source was at the relevant evaluation time. Adapters determine the refresh window. */
@Serializable
enum class FreshnessState {
    /** Within the source’s normal update window. */
    FRESH,

    /** Due for refresh. A policy requiring a fresh registry must reject this state. */
    STALE,

    /** Past the source’s allowed update deadline. */
    EXPIRED,

    /** No usable freshness information, as with static anchors. */
    UNKNOWN
}

// ---------------------------------------------------------------------------
// Trust source
// ---------------------------------------------------------------------------

/**
 * Registry metadata for one ingested source. For a decision, use the freshness evaluated for that request.
 *
 * @constructor Keep the source identifier stable across refreshes and preserve unknown dates as null.
 */
@Serializable
data class TrustSource(
    /** Registry identifier used to join entities and services to this source. */
    val sourceId: String,
    /** Kind of list that supplied the records. */
    val sourceFamily: SourceFamily,
    /** Human-readable label supplied for the source. */
    val displayName: String,
    /** Specific document syntax and, for XML trust lists, the role of the document. */
    val format: TrustListFormat = TrustListFormat.UNKNOWN,
    /** Optional origin of the artifact. Apply local network policy before following it. */
    val sourceUrl: String? = null,
    /** Jurisdiction reported for the source, when available. */
    val territory: String? = null,
    /** Time the publisher issued this version, if supplied. */
    val issueDate: Instant? = null,
    /** Publisher’s next update time, if supplied. A missing time cannot establish freshness. */
    val nextUpdate: Instant? = null,
    /** Publisher’s version identifier, preserved as supplied. */
    val sequenceNumber: String? = null,
    /** Verification and admission evidence captured for this version. */
    val assurance: SourceAssurance = SourceAssurance(),
    /** Freshness recorded with this source snapshot. It can change by the time of a later decision. */
    val freshnessState: FreshnessState = FreshnessState.UNKNOWN,
    /** Optional storage reference to the original artifact. Its interpretation belongs to the registry. */
    val rawArtifactRef: String? = null,
    /** Additional source-specific fields. Use typed assurance and freshness fields for policy checks. */
    val metadata: Map<String, String> = emptyMap()
)

// ---------------------------------------------------------------------------
// Trusted entity
// ---------------------------------------------------------------------------

/** Registry role. Choose the acceptable roles for each operation from local policy. */
@Serializable
enum class TrustedEntityType {
    /** Provider of a trust service listed by the source. */
    TRUST_SERVICE_PROVIDER,

    /** Provider that issues person identification data. */
    PID_PROVIDER,

    /** Provider responsible for a wallet solution. */
    WALLET_PROVIDER,

    /** Provider that issues attestations of attributes. */
    ATTESTATION_PROVIDER,

    /** Provider of access certificates used to identify participants. */
    ACCESS_CERTIFICATE_PROVIDER,

    /** Provider of relying-party registration certificates, distinct from access certificates. */
    REGISTRATION_CERTIFICATE_PROVIDER,

    /** Provider listed in a relying party role. */
    RELYING_PARTY_PROVIDER,

    /** A role outside the named categories. Do not treat it as a wildcard. */
    OTHER
}

/**
 * Organization and role recorded by a trust source. A listing alone cannot establish trust for a request.
 *
 * @constructor Associate the entity with its source and normalized role. Keep display labels separate from matching identifiers.
 */
@Serializable
data class TrustedEntity(
    /** Registry identifier referenced by services belonging to this entity. */
    val entityId: String,
    /** Identifier of the source that supplied the listing. */
    val sourceId: String,
    /** Role to compare with the caller’s permitted entity types. */
    val entityType: TrustedEntityType,
    /** Legal name reported in the listing. */
    val legalName: String,
    /** Optional trading or display name. */
    val tradeName: String? = null,
    /** Registration identifier reported by the source, if available. */
    val registrationNumber: String? = null,
    /** Country reported for the entity, if available. */
    val country: String? = null,
    /** Additional fields specific to this listing. */
    val metadata: Map<String, String> = emptyMap()
)

// ---------------------------------------------------------------------------
// Trusted service / role
// ---------------------------------------------------------------------------

/** Service status normalized from the listing. The registry treats granted, recognized, accredited and supervised as positive statuses. */
@Serializable
enum class TrustStatus {
    /** The authority granted the service its listed status. */
    GRANTED,

    /** The authority recognizes the service. */
    RECOGNIZED,

    /** The listing records accreditation for this service. */
    ACCREDITED,

    /** The listing records the service as under supervision. */
    SUPERVISED,

    /** The source marks the service as deprecated. */
    DEPRECATED,

    /** The authority suspended the service’s status. */
    SUSPENDED,

    /** The authority revoked the service’s status. */
    REVOKED,

    /** The source records withdrawal of the service’s status. */
    WITHDRAWN,

    /** The listed service status has expired independently of source freshness. */
    EXPIRED,

    /** No recognized service status was available. */
    UNKNOWN
}

/**
 * A service offered by a listed entity, with its status in one source.
 *
 * @constructor Preserve the source’s service type so a resolver can match the requested role.
 */
@Serializable
data class TrustedService(
    /** Registry identifier for this service. */
    val serviceId: String,
    /** Source that reported the service and status. */
    val sourceId: String,
    /** Identifier of the entity offering this service. */
    val entityId: String,
    /** Source-defined service type used for service-specific matching. */
    val serviceType: String,
    /** Normalized status of the listing. */
    val status: TrustStatus,
    /** Time the reported status took effect, when supplied. */
    val statusStart: Instant? = null,
    /** Additional service-specific fields from the source. */
    val metadata: Map<String, String> = emptyMap()
)

// ---------------------------------------------------------------------------
// Service identity (the cryptographic handles used for matching)
// ---------------------------------------------------------------------------

@Serializable
data class ServiceIdentity(
    val identityId: String,
    val sourceId: String,
    val entityId: String,
    val serviceId: String? = null,
    /** Base64-encoded DER certificate retained for PKIX path construction. */
    val certificateDerBase64: String? = null,
    val certificateSha256Hex: String? = null,
    val subjectDn: String? = null,
    val issuerDn: String? = null,
    val serialNumber: String? = null,
    val subjectKeyIdentifierHex: String? = null,
    val publicKeyJwkThumbprint: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    /**
     * Lowercase hex SHA-256 of the UTF-8 RFC 2253 canonical form of the subject of [certificateDerBase64][ServiceIdentity.certificateDerBase64],
     * so two identities share it exactly when their certificate subjects are equal names under PKIX.
     *
     * Derived from the certificate, independently of `subjectDn` or trust-list metadata, and set when a source is
     * loaded. Stores use it only to narrow the anchors a chain resolution reads; the resolution itself still
     * compares the parsed subject, so a stale or missing value can lose a match but never add one.
     */
    val canonicalSubjectSha256Hex: String? = null,
)

// ---------------------------------------------------------------------------
// Trust decision
// ---------------------------------------------------------------------------

/** Evaluator outcome before the caller applies its trust requirement. Only TRUSTED can satisfy a required check. */
@Serializable
enum class TrustDecisionCode {
    /** The evaluator found support for trust. Apply the required role, freshness and assurance checks. */
    TRUSTED,

    /** The subject did not meet the evaluator’s trust criteria. */
    NOT_TRUSTED,

    /** No reliable decision was available, for example because the remote registry was unreachable. */
    UNKNOWN,

    /** The matching source was too old for this decision. Refresh the source before relying on it. */
    STALE_SOURCE,

    /** The evaluator could not select a unique match. Do not choose an arbitrary listing. */
    MULTIPLE_MATCHES,

    /** The evaluator cannot cover this request, for example because the purpose has no configured anchors. */
    UNSUPPORTED_SOURCE,

    /** The evaluator could not process the evidence, for example a malformed chain. */
    PROCESSING_ERROR
}

/**
 * One item supporting a decision. Only a trusted evaluator should supply evidence used by policy.
 *
 * @constructor Preserve the evaluator’s evidence type and its associated value together.
 */
@Serializable
data class TrustEvidence(
    /** Evaluator-defined evidence kind. Some kinds identify adapters that carry no registry roles. */
    val type: String,
    /** Evidence payload interpreted according to its type. It can contain identifying data. */
    val value: String,
    /** Additional context such as a leaf certificate fingerprint. Treat it as potentially identifying. */
    val metadata: Map<String, String> = emptyMap()
) {
    companion object {
        /**
         * The matched certificate belongs to one entry of an ETSI TS 119 602 Annex E wallet provider list, and the
         * matched entity ID identifies that provider alone. A registry must not report it when providers can share
         * the ID, for example when the ID is the information URI of a country.
         */
        const val WALLET_PROVIDER_ENTRY = "WALLET_PROVIDER_ENTRY"
        /** Metadata on the entry identifying the signed Annex E ServiceName across both roles. */
        const val WALLET_SOLUTION = "walletSolution"
        const val WALLET_ISSUANCE = "http://uri.etsi.org/19602/SvcType/WalletSolution/Issuance"
        const val WALLET_REVOCATION = "http://uri.etsi.org/19602/SvcType/WalletSolution/Revocation"
    }
}

/**
 * Trust evidence for one subject and purpose. Apply the caller’s [trust requirement][id.walt.trust.decision.TrustRequirement] before proceeding.
 *
 * @constructor Report only the checks the evaluator performed. Missing source data defaults to unknown freshness and no admission.
 */
@Serializable
data class TrustDecision(
    /** Outcome before applying the caller’s required role and source policy. */
    val decision: TrustDecisionCode,
    /** Freshness at evaluation time. Static anchors report unknown freshness. */
    val sourceFreshness: FreshnessState = FreshnessState.UNKNOWN,
    /** Integrity, signer authorization and admission evidence for the source behind this decision. */
    val sourceAssurance: SourceAssurance = SourceAssurance(),
    /** Registry source behind the match, if one was identified. */
    val matchedSource: TrustSource? = null,
    /** Entity whose role supports the match, when available. Static anchors carry no registry entity. */
    val matchedEntity: TrustedEntity? = null,
    /** Specific matched service, if the decision identified one. */
    val matchedService: TrustedService? = null,
    /** Supporting details from the evaluator. Treat identifiers and certificate material as sensitive. */
    val evidence: List<TrustEvidence> = emptyList(),
    /** Informational diagnostics that can accompany any outcome. Branch on typed fields. */
    val warnings: List<String> = emptyList()
) {
    /** Compatibility projection; prefer [sourceAssurance]. */
    val authenticity: AuthenticityState get() = sourceAssurance.authenticityState
}

// ---------------------------------------------------------------------------
// Query filters
// ---------------------------------------------------------------------------

@Serializable
data class EntityFilter(
    val sourceFamily: SourceFamily? = null,
    val entityType: TrustedEntityType? = null,
    val country: String? = null,
    val onlyCurrentlyTrusted: Boolean = false
)

// ---------------------------------------------------------------------------
// Source health
// ---------------------------------------------------------------------------

@Serializable
data class TrustSourceHealth(
    val sourceId: String,
    val displayName: String,
    val sourceFamily: SourceFamily,
    val format: TrustListFormat = TrustListFormat.UNKNOWN,
    val freshnessState: FreshnessState,
    val assurance: SourceAssurance,
    val nextUpdate: Instant? = null,
    val entityCount: Int = 0,
    val serviceCount: Int = 0
)

// ---------------------------------------------------------------------------
// Refresh result
// ---------------------------------------------------------------------------

@Serializable
data class RefreshResult(
    val sourceId: String,
    val success: Boolean,
    val entitiesLoaded: Int = 0,
    val servicesLoaded: Int = 0,
    val identitiesLoaded: Int = 0,
    val pointersLoaded: Int = 0,
    val error: String? = null,
    val errorCode: SourceLoadErrorCode? = null,
    val assurance: SourceAssurance? = null,
    /**
     * True when a refresh found the same content the stored source was loaded from and did not load it again.
     * The stored source stays as it is, and the counts are zero.
     */
    val unchanged: Boolean = false
)

@Serializable
enum class SourceLoadErrorCode {
    FETCH_FAILED,
    UNKNOWN_FORMAT,
    SOURCE_NOT_ACCEPTED,
    SIGNATURE_VALIDATION_FAILED,
    PARSE_FAILED,
    /** A refresh fetched a list older than the stored one, and the stored list was kept. */
    SOURCE_NOT_NEWER,
    /**
     * The stored source changed while a refresh ran, for example because it was loaded again or another refresh
     * stored a newer list, so the refresh stored nothing. The source as it is now is what counts.
     */
    SOURCE_CHANGED
}
