@file:OptIn(ExperimentalSerializationApi::class)

package id.walt.mdoc.proximity

import kotlinx.io.bytestring.ByteString
import id.walt.certificate.x509.X509Certificate
import id.walt.cose.Cose
import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.encoding.ExactCbor
import id.walt.mdoc.objects.MdocVersion
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborElement
import kotlinx.serialization.decodeFromByteArray
import kotlin.time.Clock
import kotlin.time.Instant
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderTrustDecision
import id.walt.mdoc.readertrust.ReaderTrustEvaluator
import id.walt.mdoc.readertrust.ReaderTrustState

/**
 * Reader Identity Certificate Authority List (RICAL) payload from the informative edition-2 draft.
 * Authenticate the original [SignedRical] before using entries. Treat input collections as immutable.
 *
 * @constructor Requires a nonblank provider and type, ordered validity dates and at least one anchor.
 * Each entry must have a unique key identifier and reach an included anchor without a cycle.
 */
@Serializable(with = RicalSerializer::class)
data class Rical(
    /** List format version. Only major version 1 is supported. */
    val version: String,
    /** Provider identifier matched exactly against independent policy. */
    val provider: String,
    /** Issue time. A future issue time prevents current use. */
    val date: Instant,
    /** Optional expected refresh time after issue. Enforce refresh policy in the provider. */
    val nextUpdate: Instant? = null,
    /** Optional exclusive list expiry, later than issue. */
    val notAfter: Instant? = null,
    /** Reader authorities used to construct paths and select constraints. */
    val certificateInfos: List<RicalCertificateInfo>,
    /** Optional monotonically increasing update identifier within a provider and type. */
    val id: ULong? = null,
    /** Optional HTTPS refresh hint. Authenticate the source and restrict destinations before following it. */
    val latestRicalUrl: String? = null,
    /** List type permitted by the host profile. */
    val type: String,
    /** Additional extension values retained as CBOR. Apply profile-specific rules before relying on them. */
    val extensions: Map<String, CborElement> = emptyMap(),
    /** Other preserved fields. Names must not collide with defined fields. */
    val reserved: Map<String, CborElement> = emptyMap(),
) {
    init {
        require(MdocVersion.parse(version).major == 1u) { "Unsupported RICAL major version" }
        require(provider.isNotBlank() && type.isNotBlank())
        require(certificateInfos.isNotEmpty()) { "RICAL certificateInfos must not be empty" }
        require(certificateInfos.any { it.isTrustAnchor }) { "RICAL must contain at least one trust anchor" }
        require(certificateInfos.map { it.subjectKeyIdentifier }.distinct().size == certificateInfos.size) {
            "RICAL subject key identifiers must be unique"
        }
        require(certificateInfos.all { it.reachesTrustAnchor(certificateInfos) }) {
            "Every RICAL CA must reach an included trust anchor"
        }
        require(nextUpdate == null || nextUpdate > date)
        require(notAfter == null || notAfter > date)
        require(latestRicalUrl == null || latestRicalUrl.startsWith("https://"))
        require(reserved.keys.none { it in RICAL_FIELD_NAMES })
    }

    /** Companion for the generated list serializer. */
    companion object {
        private val RICAL_FIELD_NAMES = setOf(
            "version", "provider", "date", "nextUpdate", "notAfter", "certificateInfos", "id",
            "latestRicalUrl", "extensions", "type",
        )
    }
}

/**
 * One listed reader CA. Verify the certificate and its actual path independently of descriptive fields. Treat
 * nested collections as immutable.
 *
 * @constructor Supply nonempty certificate bytes, serial number and subject key identifier. A subordinate
 * CA needs an issuer key identifier. If supplied, expiry must follow the start of validity.
 */
data class RicalCertificateInfo(
    /** Nonempty DER certificate for this authority. */
    val certificateDer: ByteString,
    /** Nonempty serial number bytes from the list. */
    val serialNumber: ByteString,
    /** Nonempty key identifier, unique within this list. */
    val subjectKeyIdentifier: ByteString,
    /** Whether this entry can terminate a path under an authenticated provider policy. */
    val isTrustAnchor: Boolean,
    /** Issuer key identifier. Required for a subordinate CA. */
    val authorityKeyIdentifier: ByteString? = null,
    /** Optional authority type asserted by the provider. */
    val type: String? = null,
    /** Profile restrictions for the matched authority. Reject unsupported constraints. */
    val trustConstraints: List<RicalTrustConstraint> = emptyList(),
    /** Optional authority label. It never names the signing reader. */
    val name: String? = null,
    /** Optional issuing country reported by the provider. */
    val issuingCountry: String? = null,
    /** Optional issuing state or province. */
    val stateOrProvinceName: String? = null,
    /** Optional DER issuer name supplied alongside the certificate. */
    val issuerDer: ByteString? = null,
    /** Optional DER subject name supplied alongside the certificate. */
    val subjectDer: ByteString? = null,
    /** Optional reported start of certificate validity. Validate the certificate itself. */
    val notBefore: Instant? = null,
    /** Optional reported certificate expiry. Must follow the start when both are supplied. */
    val notAfter: Instant? = null,
    /** Additional extension values retained as CBOR. Apply profile-specific rules before relying on them. */
    val extensions: Map<String, CborElement> = emptyMap(),
    /** Other preserved fields. Names must not collide with defined fields. */
    val reserved: Map<String, CborElement> = emptyMap(),
) {
    init {
        require(certificateDer.size > 0 && serialNumber.size > 0 && subjectKeyIdentifier.size > 0)
        require(authorityKeyIdentifier == null || authorityKeyIdentifier.size > 0)
        require(isTrustAnchor || authorityKeyIdentifier != null) {
            "A RICAL sub-CA must contain an authority key identifier"
        }
        require(notBefore == null || notAfter == null || notAfter > notBefore)
        require(reserved.keys.none { it in CERTIFICATE_INFO_FIELD_NAMES })
    }

    private companion object {
        val CERTIFICATE_INFO_FIELD_NAMES = setOf(
            "certificate", "serialNumber", "isTrustAnchor", "ski", "aki", "type", "trustConstraints",
            "trustContraints", "name", "issuingCountry", "stateOrProvinceName", "issuer", "subject",
            "notBefore", "notAfter", "extensions",
        )
    }
}

private fun RicalCertificateInfo.reachesTrustAnchor(all: List<RicalCertificateInfo>): Boolean {
    var current = this
    val visited = mutableSetOf<ByteString>()
    while (visited.add(current.subjectKeyIdentifier)) {
        if (current.isTrustAnchor) return true
        val authority = current.authorityKeyIdentifier ?: return false
        current = all.singleOrNull { it.subjectKeyIdentifier == authority } ?: return false
    }
    return false
}

/**
 * A provider restriction interpreted by the application profile.
 *
 * @constructor Supply a nonempty map with nonblank keys. Keep its values stable during evaluation.
 */
data class RicalTrustConstraint(
    /** Nonempty CBOR field map with nonblank keys. Reject unrecognized required restrictions. */
    val values: Map<String, CborElement>,
) {
    init {
        require(this.values.isNotEmpty()) { "RICAL trust constraint must not be empty" }
        require(this.values.keys.all { it.isNotBlank() }) { "RICAL trust constraint keys must not be blank" }
    }
}

/** Parsed COSE_Sign1 with the original payload bytes. Parsing alone does not authenticate a list. */
class SignedRical private constructor(
    encodedMessage: ByteArray,
    payload: ExactCbor<Rical>,
    signerChainDer: List<ByteString>,
) {
    private val messageBytes = ByteString(encodedMessage)
    private val payloadBytes = payload.encodedCopy()
    private val signerChain = signerChainDer.toList()

    /** Detached protected chain as supplied. Require the verified signing leaf first before using it. */
    val signerChainDer: List<ByteString> get() = signerChain.toList()
    /** A newly decoded payload with its original signed bytes. */
    val payload: ExactCbor<Rical>
        get() = ExactCbor.of(coseCompliantCbor.decodeFromByteArray(payloadBytes), payloadBytes)
    /** Freshly decoded list. The caller must still verify the provider and signature. */
    val rical: Rical get() = payload.value
    /** Reparsed signed message for verification against the profiled signer. */
    val coseSign1: CoseSign1 get() = CoseSign1.fromTagged(messageBytes.toByteArray())
    /** Original untagged message bytes, suitable for storage after authentication. */
    val exactMessage: ByteString get() = messageBytes

    init {
        require(this.signerChainDer.isNotEmpty()) { "Signed RICAL must contain a provider certificate chain" }
    }

    /** Parsers for signed list messages. */
    companion object {
        /**
         * Parses an untagged four-item COSE_Sign1. Rejects missing payload, unsupported protected algorithm,
         * missing protected chain and malformed CBOR. Verify the signature separately.
         */
        fun decode(encodedMessage: ByteArray): SignedRical {
            require(encodedMessage.firstOrNull() == 0x84.toByte()) {
                "RICAL must use an untagged COSE_Sign1 message"
            }
            return create(CoseSign1.fromTagged(encodedMessage), encodedMessage)
        }

        /**
         * Serializes an existing message and applies the structural checks of [decode]. Use [decode] directly
         * to preserve incoming wire bytes.
         */
        fun fromCoseSign1(message: CoseSign1): SignedRical = create(message, message.serialize())

        private fun create(message: CoseSign1, encodedMessage: ByteArray): SignedRical {
            val payloadBytes = requireNotNull(message.payload) { "RICAL COSE_Sign1 must use an attached payload" }
            val rical = coseCompliantCbor.decodeFromByteArray<Rical>(payloadBytes)
            val protected = if (message.protected.isEmpty()) CoseHeaders()
            else coseCompliantCbor.decodeFromByteArray(CoseHeaders.serializer(), message.protected)
            require(protected.algorithm in RICAL_SIGNATURE_ALGORITHMS) {
                "RICAL protected algorithm must be ES256, ES384, ES512, or EdDSA"
            }
            require(message.unprotected.algorithm == null) { "RICAL algorithm must not be unprotected" }
            require(message.unprotected.x5chain == null) { "RICAL x5chain must be protected" }
            val chain = protected.x5chain
                ?: throw IllegalArgumentException("RICAL COSE_Sign1 has no protected provider x5chain")
            return SignedRical(
                encodedMessage,
                ExactCbor.of(rical, payloadBytes),
                chain.map { ByteString(it.rawBytes) },
            )
        }

        private val RICAL_SIGNATURE_ALGORITHMS = setOf(
            Cose.Algorithm.ES256,
            Cose.Algorithm.ES384,
            Cose.Algorithm.ES512,
            Cose.Algorithm.EdDSA,
        )
    }
}

/** Availability of a single active list for one provider. */
sealed interface RicalProviderResult {
    /**
     * One candidate is available for verification.
     *
     * @constructor Return the exact signed candidate selected under the provider’s update policy.
     */
    data class Available(
        /** Exact signed candidate. Its signature and freshness still require validation. */
        val signed: SignedRical,
    ) : RicalProviderResult
    /**
     * No usable candidate is available. Retry under the host refresh policy.
     *
     * @constructor Supply a nonblank explanation of why there is no current candidate.
     */
    data class Unavailable(
        /** Diagnostic detail for the host. Sanitize before display or logging. */
        val reason: String,
    ) : RicalProviderResult {
        init {
            require(reason.isNotBlank())
        }
    }

    /**
     * The provider cannot select one current candidate. Resolve the conflict before relying on it.
     *
     * @constructor Supply a nonblank explanation of the conflicting provider state.
     */
    data class Conflict(
        /** Diagnostic detail for the host. Sanitize before display or logging. */
        val reason: String,
    ) : RicalProviderResult {
        init {
            require(reason.isNotBlank())
        }
    }
}

/** Supplies the provider's active candidate. The host owns refresh, rollback protection and conflict resolution. */
fun interface RicalProvider {
    /**
     * Return the active candidate, absence or conflict. Calls can repeat before consent. Bound any I/O and
     * propagate cancellation.
     */
    suspend fun current(): RicalProviderResult
}

/** Provider authentication boundary. Add any required signer status policy here. */
fun interface RicalSignatureValidator {
    /**
     * Require the exact signed payload, signing leaf profile and path to independently provisioned provider
     * roots. Return false for unverified candidates.
     */
    suspend fun validate(signed: SignedRical, trustedProviderRootsDer: List<ByteString>): Boolean
}

/** Host interpretation of the selected authority’s ecosystem rules. */
fun interface RicalConstraintEvaluator {
    /** Apply the profile to the supplied alternatives. Require a fully understood and satisfied alternative when restrictions exist. */
    suspend fun accepts(constraints: List<RicalTrustConstraint>, reader: ReaderAuthenticationEvidence): Boolean
}

/** Path outcome before applying the selected authority’s constraints. */
sealed interface RicalReaderPathResult {
    /** No acceptable path to a listed authority was found. */
    data object NoMatch : RicalReaderPathResult

    /** The supplied evidence is invalid. Discard this path. */
    data object Invalid : RicalReaderPathResult

    /** Verified revocation on the reader path. Reject the request regardless of other coverage. */
    data object Revoked : RicalReaderPathResult

    /**
     * Valid path to an applicable authority. Apply constraints and explicit trust policy next.
     *
     * @constructor Identify the lowest applicable authority and include the validated path if later
     * checks require it.
     */
    data class Valid(
        /** Lowest matching listed authority above the reader leaf. Its constraints govern this path. */
        val authority: RicalCertificateInfo,
        /**
         * Verified leaf-first path including its anchor. An empty list means the adapter supplied no path for
         * further checks.
         */
        val validatedPath: List<X509Certificate> = emptyList(),
    ) : RicalReaderPathResult
}

/**
 * Profile-owned path validation against the complete active RICAL. The lowest matching authority
 * supplies the applicable constraints. Configure any required revocation policy independently.
 */
fun interface RicalReaderPathValidator {
    /**
     * Validate the original signing leaf against the authenticated list, including any status checks required
     * by the host.
     */
    suspend fun validate(
        reader: ReaderAuthenticationEvidence,
        rical: Rical,
    ): RicalReaderPathResult
}

/**
 * Acceptance policy for one independent provider.
 *
 * @constructor Copies nonempty accepted types and provider roots. Obtain both through an authenticated
 * channel.
 */
class RicalPolicy(
    /** Nonblank provider identifier required on each list. */
    val providerId: String,
    acceptedTypes: Set<String>,
    trustedProviderRootsDer: List<ByteString>,
    /** Allow a matching reader to be trusted after validation. Defaults to recording evidence only. */
    val establishReaderTrust: Boolean = false,
) {
    private val types = acceptedTypes.toSet()
    private val providerRoots = trustedProviderRootsDer.toList()

    /** Detached set of permitted list types. */
    val acceptedTypes: Set<String> get() = types.toSet()
    /** Detached DER roots for the list signer, independent of the reader authorities in the payload. */
    val trustedProviderRootsDer: List<ByteString> get() = providerRoots.toList()

    init {
        require(providerId.isNotBlank() && types.isNotEmpty() && providerRoots.isNotEmpty())
        require(types.none(String::isBlank))
    }
}

/** Ordering result only. No decision authenticates or stores the candidate. */
sealed interface RicalUpdateDecision {
    /** No accepted predecessor exists. Authenticate before first use. */
    data object Initial : RicalUpdateDecision

    /** Candidate advances the current sequence consistently. */
    data object Accepted : RicalUpdateDecision

    /** Same sequence position and exact payload. The surrounding signature may differ. */
    data object Unchanged : RicalUpdateDecision

    /**
     * Candidate moves backwards. Keep the accepted list and enforce its expiry.
     *
     * @constructor Identify which version, sequence or date moved backwards.
     */
    data class Stale(
        /** Diagnostic detail for the host. Sanitize before display or logging. */
        val reason: String,
    ) : RicalUpdateDecision
    /**
     * The update conflicts with the accepted history. Resolve independently before replacement.
     *
     * @constructor Explain why this candidate cannot consistently extend the accepted history.
     */
    data class Conflict(
        /** Diagnostic detail for the host. Sanitize before display or logging. */
        val reason: String,
    ) : RicalUpdateDecision
}

/**
 * Compares one candidate with the last accepted list by provider, type, version, identifier and date.
 * A repeated identifier (or date without identifiers) must retain the exact payload. The caller must
 * verify signatures, paths and freshness separately before replacing the stored value atomically.
 */
fun validateRicalUpdate(previous: SignedRical?, candidate: SignedRical): RicalUpdateDecision {
    previous ?: return RicalUpdateDecision.Initial
    val old = previous.rical
    val new = candidate.rical
    if (new.provider != old.provider || new.type != old.type) {
        return RicalUpdateDecision.Conflict("RICAL provider and type must remain stable across an update")
    }
    val oldVersion = MdocVersion.parse(old.version)
    val newVersion = MdocVersion.parse(new.version)
    if (newVersion < oldVersion) return RicalUpdateDecision.Stale("RICAL version moved backwards")
    if (newVersion.major != oldVersion.major) {
        return RicalUpdateDecision.Conflict("RICAL major version changed")
    }
    val exactSame = previous.payload == candidate.payload
    if (old.id != null || new.id != null) {
        if (old.id == null || new.id == null) {
            return RicalUpdateDecision.Conflict("RICAL update identifier presence changed")
        }
        return when {
            new.id < old.id -> RicalUpdateDecision.Stale("RICAL update identifier moved backwards")
            new.id == old.id && exactSame -> RicalUpdateDecision.Unchanged
            new.id == old.id -> RicalUpdateDecision.Conflict("Different RICAL payloads use the same update identifier")
            new.date < old.date -> RicalUpdateDecision.Conflict("A newer RICAL identifier has an older issue date")
            else -> RicalUpdateDecision.Accepted
        }
    }
    return when {
        new.date < old.date -> RicalUpdateDecision.Stale("RICAL issue date moved backwards")
        new.date == old.date && exactSame -> RicalUpdateDecision.Unchanged
        new.date == old.date -> RicalUpdateDecision.Conflict("Different RICAL payloads use the same issue date")
        else -> RicalUpdateDecision.Accepted
    }
}

/**
 * Evaluates one provider for an already verified reader statement. A matched authority name cannot identify
 * the reader.
 *
 * @constructor Supply a current-list source, independent policy, signature and path validators, constraint
 * rules and a clock. Enforce any required status checks in those callbacks.
 */
class RicalReaderTrustEvaluator(
    private val provider: RicalProvider,
    private val policy: RicalPolicy,
    private val signatureValidator: RicalSignatureValidator,
    private val constraintEvaluator: RicalConstraintEvaluator,
    private val clock: Clock,
    private val pathValidator: RicalReaderPathValidator,
) : ReaderTrustEvaluator {
    /** Returns only the policy decision. Use [evaluateDetailed] to distinguish list failures. */
    override suspend fun evaluate(evidence: ReaderAuthenticationEvidence): ReaderTrustDecision =
        evaluateDetailed(evidence).decision

    /**
     * Loads the active list on each call. Checks provider, type, issue and expiry, signature, reader path and
     * constraints. The provider owns refresh and update history. Callback exceptions and cancellation
     * propagate to direct callers.
     */
    suspend fun evaluateDetailed(evidence: ReaderAuthenticationEvidence): RicalReaderTrustResult {
        val signed = when (val result = provider.current()) {
            is RicalProviderResult.Available -> result.signed
            is RicalProviderResult.Unavailable -> return RicalReaderTrustResult(
                RicalEvaluationState.UNAVAILABLE,
                ReaderTrustDecision(
                    ReaderTrustState.VALID_BUT_UNTRUSTED,
                    "RICAL provider is unavailable: ${result.reason}",
                ),
            )

            is RicalProviderResult.Conflict -> return RicalReaderTrustResult(
                RicalEvaluationState.INVALID,
                ReaderTrustDecision(
                    ReaderTrustState.VALID_BUT_UNTRUSTED,
                    "RICAL provider has conflicting active data: ${result.reason}",
                ),
            )
        }
        val rical = signed.rical
        if (rical.provider != policy.providerId || rical.type !in policy.acceptedTypes) {
            return invalid("RICAL provider or type is not permitted")
        }
        val current = clock.now()
        if (rical.date > current || rical.notAfter?.let { current >= it } == true) {
            return invalid("RICAL is not currently fresh")
        }
        if (!signatureValidator.validate(signed, policy.trustedProviderRootsDer)) {
            return invalid("RICAL signature or provider path is invalid")
        }
        val authority = when (val path = pathValidator.validate(evidence, signed.rical)) {
            RicalReaderPathResult.NoMatch -> return noMatchingAuthority()
            RicalReaderPathResult.Invalid -> return invalid("Reader certificate path through the RICAL is invalid")
            RicalReaderPathResult.Revoked -> return RicalReaderTrustResult(
                RicalEvaluationState.MATCHED,
                ReaderTrustDecision(
                    ReaderTrustState.REVOKED,
                    "Reader authentication certificate is revoked",
                ),
            )

            is RicalReaderPathResult.Valid -> rical.certificateInfos.singleOrNull { it == path.authority }
                ?: return invalid("Reader path selected an authority outside the active RICAL")
        }
        if (!constraintEvaluator.accepts(
                authority.trustConstraints,
                evidence,
            )
        ) {
            return noMatchingAuthority()
        }
        val decision = if (policy.establishReaderTrust) {
            ReaderTrustDecision(ReaderTrustState.TRUSTED)
        } else {
            ReaderTrustDecision(
                ReaderTrustState.VALID_BUT_UNTRUSTED,
                "RICAL evidence is valid but the active policy does not establish reader trust",
            )
        }
        return RicalReaderTrustResult(
            RicalEvaluationState.MATCHED,
            decision,
        )
    }

    private fun invalid(reason: String): RicalReaderTrustResult = RicalReaderTrustResult(
        RicalEvaluationState.INVALID,
        ReaderTrustDecision(ReaderTrustState.VALID_BUT_UNTRUSTED, reason),
    )

    private fun noMatchingAuthority(): RicalReaderTrustResult = RicalReaderTrustResult(
        RicalEvaluationState.NO_MATCHING_AUTHORITY,
        ReaderTrustDecision(
            ReaderTrustState.VALID_BUT_UNTRUSTED,
            "Reader does not satisfy a RICAL authority and its constraints",
        ),
    )
}

/** List outcome independent of the final reader trust decision. */
enum class RicalEvaluationState {
    /** Provider had no active candidate. */
    UNAVAILABLE,
    /** Conflicting, unacceptable or unverifiable data prevented evaluation. */
    INVALID,
    /** No applicable path satisfied the authority and constraint checks. */
    NO_MATCHING_AUTHORITY,
    /** A path matched. Inspect the decision for evidence-only, trusted or revoked status. */
    MATCHED,
}

/**
 * One list evaluation for the supplied reader statement.
 *
 * @constructor Keep the list outcome alongside the decision for the same reader evidence.
 */
data class RicalReaderTrustResult(
    /** Outcome of selecting and checking the list. */
    val state: RicalEvaluationState,
    /** Result to use for request policy. A list match alone cannot authorize disclosure. */
    val decision: ReaderTrustDecision,
)
