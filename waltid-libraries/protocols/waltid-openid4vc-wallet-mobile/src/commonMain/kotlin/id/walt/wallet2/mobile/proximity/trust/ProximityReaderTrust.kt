package id.walt.wallet2.mobile.proximity.trust

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.dn.DistinguishedName
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.certificate.x509.validation.X509SingleCertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateHasIaCaContactInformationValidator
import id.walt.cose.coseCompliantCbor
import id.walt.mdoc.proximity.RicalEvaluationState
import id.walt.mdoc.proximity.RicalPolicy
import id.walt.mdoc.proximity.RicalProviderResult
import id.walt.mdoc.proximity.RicalReaderPathResult
import id.walt.mdoc.proximity.RicalReaderTrustEvaluator
import id.walt.mdoc.proximity.RicalSignatureValidator
import id.walt.mdoc.proximity.RicalTrustConstraint
import id.walt.mdoc.proximity.SignedRical
import id.walt.mdoc.proximity.X509RicalReaderPathValidator
import id.walt.mdoc.proximity.X509RicalSignatureValidator
import id.walt.mdoc.readertrust.MdocReaderAuthenticationCertificateValidationResult
import id.walt.mdoc.readertrust.MdocReaderAuthenticationTrustEvaluator
import id.walt.mdoc.readertrust.ReaderAuthenticationEvidence
import id.walt.mdoc.readertrust.ReaderAuthenticationScope
import id.walt.mdoc.readertrust.ReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityReaderAuthenticationScope
import id.walt.wallet2.mobile.proximity.ProximityReaderCertificatePathState
import id.walt.wallet2.mobile.proximity.ProximityReaderEvidence
import id.walt.wallet2.mobile.proximity.ProximityReaderRevocationState
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustDecision
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustEvaluator
import id.walt.wallet2.mobile.proximity.ProximityReaderTrustState
import id.walt.wallet2.mobile.proximity.ProximityRicalState
import id.walt.wallet2.mobile.proximity.snapshot
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborElement

/**
 * Explicit application-provisioned Reader CA certificate and optional display label.
 *
 * @constructor Supply an X.509 Reader CA certificate as unpadded Base64URL DER. A custom display name must be
 * nonblank.
 */
public data class ProximityReaderTrustAnchor(
    /** DER certificate encoded as unpadded Base64URL. */
    public val certificateDerBase64Url: String,
    /** Display-safe authority label. This label is evidence and never establishes trust by itself. */
    public val displayName: String? = null,
) {
    init {
        require(runCatching { certificateDerBase64Url.toX509Certificate() }.isSuccess) {
            "A reader trust anchor must be a DER X.509 certificate encoded as unpadded Base64URL"
        }
        require(displayName == null || displayName.isNotBlank())
    }
}

/** Result returned by an application-owned certificate-revocation source. */
public sealed interface ProximityCertificateRevocationResult {
    /** Current evidence cleared every certificate in the configured scope. */
    public data object Good : ProximityCertificateRevocationResult

    /**
     * The configured source established that the certificate is revoked.
     *
     * @constructor Report established revocation. If supplied, the explanation must be nonblank.
     */
    public data class Revoked(
        /** Optional display-safe reason supplied by the configured revocation source. */
        public val reason: String? = null,
    ) : ProximityCertificateRevocationResult {
        init {
            require(reason == null || reason.isNotBlank())
        }
    }

    /**
     * The configured source could not establish current revocation status.
     *
     * @constructor Supply a nonblank explanation when available evidence cannot settle revocation.
     */
    public data class Indeterminate(
        /** Display-safe reason why current revocation status could not be established. */
        public val reason: String,
    ) : ProximityCertificateRevocationResult {
        init {
            require(reason.isNotBlank())
        }
    }
}

/** Explicit application boundary for OCSP, CRL, or another reader-certificate status source. */
public fun interface ProximityReaderRevocationEvaluator {
    /**
     * Checks status for the supplied reader chain after a direct or list match. Calls can repeat before
     * consent and delivery. Bound any I/O, return an indeterminate result on uncertainty and propagate
     * cancellation. Only the built-in CRL evaluator installed directly receives the validated path.
     */
    public suspend fun evaluate(
        evidence: ProximityReaderEvidence,
    ): ProximityCertificateRevocationResult
}

/** Revocation behavior selected for reader trust. */
public sealed interface ProximityReaderRevocationPolicy {
    /** Do not perform revocation lookup; the resulting trust fact remains `NotChecked`. */
    public data object NotChecked : ProximityReaderRevocationPolicy

    /**
     * Require the supplied source to return a conclusive result before the reader can be trusted.
     *
     * @constructor Supply the application evaluator to consult for reader certificate revocation.
     */
    public data class Check(
        /** Application-owned reader-certificate revocation source. */
        public val evaluator: ProximityReaderRevocationEvaluator,
    ) : ProximityReaderRevocationPolicy
}

/**
 * Exact RICAL signer evidence passed to an application-owned revocation source.
 *
 * @constructor Identify the provider with a nonblank ID and supply a nonempty encoded signer chain for
 * revocation checking.
 */
public data class ProximityRicalSignerEvidence(
    /** Stable application-configured identifier for the RICAL provider. */
    public val providerId: String,
    /** DER certificates in leaf-first order, encoded as unpadded Base64URL. */
    public val certificateChainDerBase64Url: List<String>,
) {
    init {
        require(providerId.isNotBlank())
        require(certificateChainDerBase64Url.isNotEmpty())
        require(certificateChainDerBase64Url.all(String::isTrustBase64Url))
    }
}

/** Explicit application boundary for RICAL-signer OCSP, CRL, or another status source. */
public fun interface ProximityRicalSignerRevocationEvaluator {
    /**
     * Checks the ordered, signature-verified list signer chain. Only a good result allows this list.
     * Failure disqualifies the list without marking the reader revoked. Calls may repeat. Propagate cancellation.
     */
    public suspend fun evaluate(
        evidence: ProximityRicalSignerEvidence,
    ): ProximityCertificateRevocationResult
}

/** Revocation behavior selected for one RICAL provider's signer certificate. */
public sealed interface ProximityRicalSignerRevocationPolicy {
    /** Do not perform a signer-revocation lookup. */
    public data object NotChecked : ProximityRicalSignerRevocationPolicy

    /**
     * Require the supplied source to establish that the RICAL signer is not revoked.
     *
     * @constructor Supply the evaluator for the list signer's certificate. Reader certificate checks use their
     * own policy.
     */
    public data class Check(
        /** Application-owned RICAL-signer revocation source. */
        public val evaluator: ProximityRicalSignerRevocationEvaluator,
    ) : ProximityRicalSignerRevocationPolicy
}

/**
 * Explicit application-provisioned root for one RICAL provider.
 *
 * @constructor Supply an X.509 root for the list signer as unpadded Base64URL DER. Reader authorities are
 * evaluated separately.
 */
public data class ProximityRicalProviderTrustAnchor(
    /** DER certificate encoded as unpadded Base64URL. */
    public val certificateDerBase64Url: String,
) {
    init {
        require(runCatching { certificateDerBase64Url.toX509Certificate() }.isSuccess) {
            "A RICAL provider trust anchor must be a DER X.509 certificate encoded as unpadded Base64URL"
        }
    }
}

/** Exact active RICAL supplied by an application-owned provider boundary. */
public sealed interface ProximityRicalProviderResult {
    /**
     * Untagged COSE_Sign1 bytes encoded as unpadded Base64URL.
     *
     * @constructor Return the current signed list in unpadded Base64URL form for validation against provider
     * policy.
     */
    public data class Available(
        /** Untagged COSE_Sign1 bytes encoded as unpadded Base64URL. */
        public val signedRicalBase64Url: String,
    ) : ProximityRicalProviderResult {
        init {
            require(signedRicalBase64Url.isTrustBase64Url())
        }
    }

    /**
     * No active list is available.
     *
     * @constructor Supply a nonblank explanation when the provider cannot return its current signed list.
     */
    public data class Unavailable(
        /** Display-safe reason why the provider has no active list. */
        public val reason: String,
    ) : ProximityRicalProviderResult {
        init {
            require(reason.isNotBlank())
        }
    }

    /**
     * The application detected conflicting active list state.
     *
     * @constructor Explain the conflicting list state with a nonblank reason so the caller can resolve it before
     * relying on the provider.
     */
    public data class Conflict(
        /** Display-safe description of the conflicting provider state. */
        public val reason: String,
    ) : ProximityRicalProviderResult {
        init {
            require(reason.isNotBlank())
        }
    }
}

/** Supplies the latest application-selected RICAL without an implicit SDK network request. */
public fun interface ProximityRicalProvider {
    /**
     * Return the active signed list, absence or conflict. Own refresh deadlines, rollback protection
     * and bounded I/O. Calls may repeat before consent. Propagate cancellation.
     */
    public suspend fun current(): ProximityRicalProviderResult
}

/**
 * One RICAL trust constraint, with each value CBOR-encoded as unpadded Base64URL.
 *
 * @constructor Supply one or more nonblank constraint names paired with their Base64URL-encoded CBOR values.
 */
public data class ProximityRicalTrustConstraint(
    /** Constraint name to its CBOR-encoded value, using unpadded Base64URL. */
    public val valuesCborBase64Url: Map<String, String>,
) {
    init {
        require(valuesCborBase64Url.isNotEmpty())
        require(valuesCborBase64Url.keys.none(String::isBlank))
        require(valuesCborBase64Url.values.all(String::isTrustBase64Url))
    }
}

/** Application-owned evaluator for ecosystem-specific RICAL trust-constraint semantics. */
public fun interface ProximityRicalConstraintEvaluator {
    /** Returns true only when at least one complete constraint is understood and satisfied. */
    public suspend fun accepts(
        constraints: List<ProximityRicalTrustConstraint>,
        reader: ProximityReaderEvidence,
    ): Boolean
}

/**
 * Policy for one explicitly configured RICAL provider. The configured evaluator snapshots collections.
 *
 * @constructor Supply accepted types, distinct signer roots and allowed certificate-policy OIDs. By default
 * signer revocation is unchecked and a matching list alone grants no reader trust.
 */
public data class ProximityRicalConfiguration(
    /** Stable application-configured provider identifier. */
    public val providerId: String,
    /** Application-owned source of the current signed RICAL. */
    public val provider: ProximityRicalProvider,
    /** RICAL type identifiers accepted from this provider. */
    public val acceptedTypes: Set<String>,
    /** Explicit X.509 trust anchors accepted for this provider's signer. */
    public val providerTrustAnchors: List<ProximityRicalProviderTrustAnchor>,
    /** Certificate-policy OIDs accepted on this provider's signer certificate. */
    public val acceptedSignerCertificatePolicyOids: Set<String>,
    /** Revocation behavior for this provider's verified signer certificate. */
    public val signerRevocationPolicy: ProximityRicalSignerRevocationPolicy =
        ProximityRicalSignerRevocationPolicy.NotChecked,
    /** Whether an accepted matching authority may establish product reader trust. */
    public val establishReaderTrust: Boolean = false,
    /** Null rejects any non-empty, ecosystem-specific constraint as unsupported. */
    public val constraintEvaluator: ProximityRicalConstraintEvaluator? = null,
) {
    init {
        require(providerId.isNotBlank())
        require(acceptedTypes.isNotEmpty() && acceptedTypes.none(String::isBlank))
        require(providerTrustAnchors.isNotEmpty())
        require(
            providerTrustAnchors.distinctBy { it.certificateDerBase64Url }.size == providerTrustAnchors.size
        ) { "RICAL provider trust anchors must be unique" }
        require(
            acceptedSignerCertificatePolicyOids.isNotEmpty() &&
                    acceptedSignerCertificatePolicyOids.none(String::isBlank)
        ) { "Accepted RICAL signer certificate-policy OIDs are required" }
    }
}

/**
 * Shared reader policy. See [the restricted deployment guide](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status).
 *
 * Direct Reader CA anchors and RICAL provider roots are always application-provisioned. Certificates
 * carried by a reader or a RICAL are path inputs only and never become implicit SDK trust anchors.
 * Direct anchors take precedence over ordered lists. The first matching path controls the result,
 * even for an evidence-only list or a subsequent failed reader status check.
 *
 * @constructor Supply at least one explicit Reader CA or RICAL provider. Anchor certificates and provider IDs
 * must be unique. Revocation checking defaults to off.
 */
public data class ProximityReaderTrustConfiguration(
    /** Explicit application-provisioned Reader CA trust anchors. */
    public val trustAnchors: List<ProximityReaderTrustAnchor> = emptyList(),
    /** Ordered application-configured RICAL provider policies. */
    public val ricalProviders: List<ProximityRicalConfiguration> = emptyList(),
    /**
     * Reader status for the selected direct or list-derived path. The default permits trust without
     * checking status. Required indeterminate status withholds trust. Verified revocation blocks either
     * disclosure policy. List signer status is independent.
     */
    public val revocationPolicy: ProximityReaderRevocationPolicy =
        ProximityReaderRevocationPolicy.NotChecked,
    /**
     * Optional application-identified IACA direct issuer, encoded as unpadded Base64URL DER.
     * When set, require that exact direct issuer on the validated path and an issuer-alternative-name
     * email or URI contact in the reader certificate. The application identifies the issuer's IACA
     * role; this restriction does not add trust. Invalid DER is reported as an invalid certificate
     * path during evaluation, including through Swift.
     */
    public val requiredIacaIssuerCertificateDerBase64Url: String? = null,
) {
    init {
        require(trustAnchors.isNotEmpty() || ricalProviders.isNotEmpty()) {
            "At least one explicit Reader CA anchor or RICAL provider is required"
        }
        require(trustAnchors.distinctBy { it.certificateDerBase64Url }.size == trustAnchors.size) {
            "Reader CA trust anchors must be unique"
        }
        require(ricalProviders.distinctBy { it.providerId }.size == ricalProviders.size) {
            "RICAL provider identifiers must be unique"
        }
    }
}

/**
 * Checks reader certificate evidence after request verification. See the
 * [restricted deployment guide](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#require-a-trusted-reader-and-current-status) and
 * [shared Kotlin reader contracts](https://docs.walt.id/community-stack/mobile-wallet/proximity-sharing#shared-kotlin-reader-integrations).
 */
public class ProximityConfiguredReaderTrustEvaluator internal constructor(
    configuration: ProximityReaderTrustConfiguration,
    private val clock: Clock,
) : ProximityReaderTrustEvaluator {
    /**
     * Captures the supplied policy and uses the system clock. The application owns any configured providers and
     * revocation checks.
     */
    public constructor(
        configuration: ProximityReaderTrustConfiguration,
    ) : this(configuration, Clock.System)

    /**
     * Checks direct anchors first, then ordered lists until a path matches. Applies any issuer pin and
     * required reader status to that path. A separate failed signer check disqualifies only its list.
     * This call does not verify a request signature or grant consent. Providers may run on each call.
     * Ordinary reader status errors become indeterminate. Cancellation propagates.
     */
    override suspend fun evaluate(
        evidence: ProximityReaderEvidence,
    ): ProximityReaderTrustDecision {
        val ownedEvidence = evidence.snapshot()
        val chain =
            runCatching { ownedEvidence.certificateChainDerBase64Url.map(String::toX509Certificate) }
                .getOrElse { return invalidPathDecision("Failed to parse certificate: ${it.message}") }
        val leaf = chain.first()
        val readerName = runCatching {
            leaf.mdocReaderAuthenticationCommonName
        }.getOrElse { return invalidPathDecision("Failed to evaluate reader name from leaf certificate") }

        val preview = readerAuthenticationTrustEvaluator.validateReaderCertificateChain(chain, trustStore = null)
        if (preview is MdocReaderAuthenticationCertificateValidationResult.InvalidCertificate) {
            return invalidPathDecision(preview.reason)
        }

        for (anchor in ownedConfiguration.trustAnchors) {
            val anchorCert = anchor.certificateDerBase64Url.toX509Certificate()
            val validation = readerAuthenticationTrustEvaluator.validateReaderCertificateChain(
                chain,
                trustStore = InMemoryTrustStore(listOf(anchorCert)),
            )
            if (validation != MdocReaderAuthenticationCertificateValidationResult.Trusted) continue
            val path = if (chain.any { it.encodedDer == anchorCert.encodedDer }) chain else chain + anchorCert
            return decisionForValidatedPath(
                evidence = ownedEvidence,
                path = path,
                readerName = readerName,
                authorityName = anchor.displayName ?: anchorCert.data.subjectDn.takeIf(String::isNotBlank),
                rical = ProximityRicalState.NotEvaluated,
                establishesTrust = true,
            )
        }

        var fallback: RicalFallback? = null
        for (rical in ownedConfiguration.ricalProviders) {
            val result = evaluateRical(rical, ownedEvidence)
            result.matched?.let { matched ->
                return when (matched) {
                    is RicalMatch.Revoked -> ProximityReaderTrustDecision(
                        state = ProximityReaderTrustState.Revoked,
                        certificatePath = ProximityReaderCertificatePathState.Valid,
                        revocation = ProximityReaderRevocationState.Revoked,
                        rical = ProximityRicalState.Matched,
                        authorityName = matched.authorityName,
                        reason = matched.reason ?: "Reader authentication certificate is revoked",
                    )

                    is RicalMatch.Valid -> decisionForValidatedPath(
                        evidence = ownedEvidence,
                        path = matched.path,
                        readerName = readerName,
                        authorityName = matched.authorityName,
                        rical = ProximityRicalState.Matched,
                        establishesTrust = matched.establishesTrust,
                    )
                }
            }
            fallback = fallback.prefer(result.fallback)
        }

        return ProximityReaderTrustDecision(
            state = ProximityReaderTrustState.ValidButUntrusted,
            certificatePath = ProximityReaderCertificatePathState.UnknownAuthority,
            rical = fallback?.state ?: ProximityRicalState.NotEvaluated,
            reason = fallback?.reason
                ?: "Reader authentication is valid, but its authority is not configured",
        )
    }

    /** Detached view of the application-provisioned trust policy retained by this instance. */
    public val configuration: ProximityReaderTrustConfiguration get() = ownedConfiguration.snapshot()

    private val ownedConfiguration = configuration.snapshot()

    private val readerAuthenticationTrustEvaluator = MdocReaderAuthenticationTrustEvaluator(clock)

    private suspend fun evaluateRical(
        configuration: ProximityRicalConfiguration,
        evidence: ProximityReaderEvidence,
    ): RicalAttempt {
        var validated: RicalReaderPathResult.Valid? = null
        val evaluator = RicalReaderTrustEvaluator(
            provider = {
                when (val result = configuration.provider.current()) {
                    is ProximityRicalProviderResult.Available -> RicalProviderResult.Available(
                        SignedRical.decode(result.signedRicalBase64Url.decodeTrustBase64Url())
                    )

                    is ProximityRicalProviderResult.Unavailable ->
                        RicalProviderResult.Unavailable(result.reason)

                    is ProximityRicalProviderResult.Conflict ->
                        RicalProviderResult.Conflict(result.reason)
                }
            },
            policy = RicalPolicy(
                providerId = configuration.providerId,
                acceptedTypes = configuration.acceptedTypes,
                trustedProviderRootsDer = configuration.providerTrustAnchors.map {
                    ByteString(it.certificateDerBase64Url.decodeTrustBase64Url())
                },
                establishReaderTrust = configuration.establishReaderTrust,
            ),
            signatureValidator = configuration.signatureValidator(),
            constraintEvaluator = { constraints, _ ->
                if (constraints.isEmpty()) true
                else configuration.constraintEvaluator?.accepts(
                    constraints.map(RicalTrustConstraint::toPublic),
                    evidence.snapshot(),
                ) == true
            },
            clock = clock,
            pathValidator = { reader, rical ->
                X509RicalReaderPathValidator(clock)
                    .validate(reader, rical)
                    .also { result ->
                        if (result is RicalReaderPathResult.Valid) {
                            validated = result
                        }
                    }
            },
        )
        val result = try {
            evaluator.evaluateDetailed(evidence.toRicalEvidence())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return RicalAttempt(
                fallback = RicalFallback(
                    ProximityRicalState.Invalid,
                    "RICAL provider data is invalid",
                )
            )
        }
        return when (result.state) {
            RicalEvaluationState.MATCHED -> RicalAttempt(
                matched = if (result.decision.state == ReaderTrustState.REVOKED) {
                    RicalMatch.Revoked(null, result.decision.reason)
                } else {
                    val match = checkNotNull(validated) { "No validated certificate path" }
                    RicalMatch.Valid(
                        match.authority.name?.takeIf(String::isNotBlank),
                        result.decision.state == ReaderTrustState.TRUSTED,
                        match.validatedPath,
                    )
                }
            )

            RicalEvaluationState.UNAVAILABLE -> RicalAttempt(
                fallback = RicalFallback(
                    ProximityRicalState.Unavailable,
                    result.decision.reason ?: "RICAL provider is unavailable",
                )
            )

            RicalEvaluationState.INVALID -> RicalAttempt(
                fallback = RicalFallback(
                    ProximityRicalState.Invalid,
                    result.decision.reason ?: "RICAL provider data is invalid",
                )
            )

            RicalEvaluationState.NO_MATCHING_AUTHORITY -> RicalAttempt(
                fallback = RicalFallback(
                    ProximityRicalState.NoMatchingAuthority,
                    result.decision.reason ?: "RICAL has no matching reader authority",
                )
            )
        }
    }

    private fun ProximityRicalConfiguration.signatureValidator(): RicalSignatureValidator {
        val x509 = X509RicalSignatureValidator(acceptedSignerCertificatePolicyOids, clock)
        return RicalSignatureValidator { signed, roots ->
            if (!x509.validate(signed, roots)) {
                false
            } else {
                when (val policy = signerRevocationPolicy) {
                    ProximityRicalSignerRevocationPolicy.NotChecked -> true
                    is ProximityRicalSignerRevocationPolicy.Check -> try {
                        policy.evaluator.evaluate(
                            ProximityRicalSignerEvidence(
                                providerId = providerId,
                                certificateChainDerBase64Url = signed.signerChainDer.map {
                                    it.toByteArray().encodeTrustBase64Url()
                                },
                            )
                        ) == ProximityCertificateRevocationResult.Good
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        false
                    }
                }
            }
        }
    }

    private suspend fun decisionForValidatedPath(
        evidence: ProximityReaderEvidence,
        path: List<X509Certificate>,
        readerName: String,
        authorityName: String?,
        rical: ProximityRicalState,
        establishesTrust: Boolean,
    ): ProximityReaderTrustDecision {
        ownedConfiguration.requiredIacaIssuerCertificateDerBase64Url?.let { issuer ->
            runCatching {
                val requiredIssuer = issuer.toX509Certificate()
                if (path.getOrNull(1)?.encodedDer != requiredIssuer.encodedDer) {
                    //issuer is not equal to the required issuer
                    return invalidPathDecision("Issuer certificate doesn't equal to requiredIacaIssuerCertificate")
                }
                if (!iaCaContactInformationValidator.validate(path.first()).valid) {
                    //reader certificate lacks the issuing CA's contact information (IssuerAltName with email or URI)
                    return invalidPathDecision("Reader certificate doesn't contain issuing CA's contact information")
                }
            }.getOrElse { return invalidPathDecision(null) }
        }
        //issuer is required issuer, or no required issuer is set
        return when (val revocation = evaluateRevocation(evidence, path)) {
            is EvaluatedRevocation.Good -> ProximityReaderTrustDecision(
                state = if (establishesTrust) ProximityReaderTrustState.Trusted
                else ProximityReaderTrustState.ValidButUntrusted,
                certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = revocation.state,
                rical = rical,
                authorityName = authorityName,
                displayName = readerName.takeIf { establishesTrust },
                reason = if (establishesTrust) null
                else "RICAL evidence is valid but the active policy does not establish reader trust",
            )

            is EvaluatedRevocation.Revoked -> ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.Revoked,
                certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = ProximityReaderRevocationState.Revoked,
                rical = rical,
                authorityName = authorityName,
                reason = revocation.reason ?: "Reader authentication certificate is revoked",
            )

            is EvaluatedRevocation.Indeterminate -> ProximityReaderTrustDecision(
                state = ProximityReaderTrustState.ValidButUntrusted,
                certificatePath = ProximityReaderCertificatePathState.Valid,
                revocation = ProximityReaderRevocationState.Indeterminate,
                rical = rical,
                authorityName = authorityName,
                reason = revocation.reason,
            )
        }
    }

    private suspend fun evaluateRevocation(
        evidence: ProximityReaderEvidence,
        path: List<X509Certificate>,
    ): EvaluatedRevocation = when (val policy = ownedConfiguration.revocationPolicy) {
        ProximityReaderRevocationPolicy.NotChecked ->
            EvaluatedRevocation.Good(ProximityReaderRevocationState.NotChecked)

        is ProximityReaderRevocationPolicy.Check -> try {
            when (val result = if (policy.evaluator is ProximityCrlRevocationEvaluator) {
                policy.evaluator.evaluateValidatedPath(evidence.snapshot(), path)
            } else policy.evaluator.evaluate(evidence.snapshot())) {
                ProximityCertificateRevocationResult.Good ->
                    EvaluatedRevocation.Good(ProximityReaderRevocationState.Good)

                is ProximityCertificateRevocationResult.Revoked ->
                    EvaluatedRevocation.Revoked(result.reason)

                is ProximityCertificateRevocationResult.Indeterminate ->
                    EvaluatedRevocation.Indeterminate(result.reason)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: NotImplementedError) {
            EvaluatedRevocation.Indeterminate("Reader certificate revocation is unsupported by the provider")
        } catch (_: Exception) {
            EvaluatedRevocation.Indeterminate("Reader certificate revocation status is unavailable")
        }
    }

    private sealed interface EvaluatedRevocation {
        data class Good(val state: ProximityReaderRevocationState) : EvaluatedRevocation
        data class Revoked(val reason: String?) : EvaluatedRevocation
        data class Indeterminate(val reason: String) : EvaluatedRevocation
    }

    private sealed interface RicalMatch {
        val authorityName: String?

        data class Valid(
            override val authorityName: String?,
            val establishesTrust: Boolean,
            val path: List<X509Certificate>,
        ) : RicalMatch

        data class Revoked(
            override val authorityName: String?,
            val reason: String?,
        ) : RicalMatch
    }

    private data class RicalFallback(val state: ProximityRicalState, val reason: String)
    private data class RicalAttempt(
        val matched: RicalMatch? = null,
        val fallback: RicalFallback? = null
    )

    private fun RicalFallback?.prefer(candidate: RicalFallback?): RicalFallback? {
        candidate ?: return this
        this ?: return candidate
        fun ProximityRicalState.priority(): Int = when (this) {
            ProximityRicalState.Invalid -> 3
            ProximityRicalState.Unavailable -> 2
            ProximityRicalState.NoMatchingAuthority -> 1
            ProximityRicalState.NotEvaluated, ProximityRicalState.Matched -> 0
        }
        return if (candidate.state.priority() > state.priority()) candidate else this
    }

    private fun invalidPathDecision(reason: String?): ProximityReaderTrustDecision =
        ProximityReaderTrustDecision(
            state = ProximityReaderTrustState.ValidButUntrusted,
            certificatePath = ProximityReaderCertificatePathState.Invalid,
            reason = reason ?: "Reader authentication certificate path or profile is invalid",
        )

    private companion object {
        private val iaCaContactInformationValidator = X509SingleCertificateValidator(
            listOf(
                X509CertificateHasIaCaContactInformationValidator(true)
            )
        )
    }
}

private fun ProximityReaderEvidence.toRicalEvidence(): ReaderAuthenticationEvidence =
    ReaderAuthenticationEvidence(
        scope = when (val scope = scope) {
            is ProximityReaderAuthenticationScope.Document ->
                ReaderAuthenticationScope.Document(scope.index)

            ProximityReaderAuthenticationScope.WholeRequest ->
                ReaderAuthenticationScope.WholeRequest
        },
        authenticationIndex = authenticationIndex,
        certificateChainDer = certificateChainDerBase64Url.map {
            ByteString(it.decodeTrustBase64Url())
        },
    )

@OptIn(ExperimentalSerializationApi::class)
private fun RicalTrustConstraint.toPublic(): ProximityRicalTrustConstraint =
    ProximityRicalTrustConstraint(
        valuesCborBase64Url = values.mapValues { (_, value) -> value.toTrustBase64Url() }
    )

@OptIn(ExperimentalSerializationApi::class)
private fun CborElement.toTrustBase64Url(): String =
    coseCompliantCbor.encodeToByteArray(CborElement.serializer(), this).encodeTrustBase64Url()

private fun String.toX509Certificate(): X509Certificate =
    ByteString(decodeTrustBase64Url()).let {
        X509CertificateUtil.parseCertificateDerEncoded(it)
    }

private fun String.decodeTrustBase64Url(): ByteArray =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(this)

private fun ByteArray.encodeTrustBase64Url(): String =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(this)

private fun String.isTrustBase64Url(): Boolean =
    isNotBlank() && !contains('=') && runCatching { decodeTrustBase64Url().isNotEmpty() }.getOrDefault(
        false
    )

private fun ProximityReaderTrustConfiguration.snapshot() = copy(
    trustAnchors = trustAnchors.toList(),
    ricalProviders = ricalProviders.map { provider ->
        provider.copy(
            acceptedTypes = provider.acceptedTypes.toSet(),
            providerTrustAnchors = provider.providerTrustAnchors.toList(),
            acceptedSignerCertificatePolicyOids = provider.acceptedSignerCertificatePolicyOids.toSet(),
        )
    },
)

private fun ProximityReaderEvidence.snapshot() = copy(
    certificateChainDerBase64Url = certificateChainDerBase64Url.toList(),
)

private val X509Certificate.mdocReaderAuthenticationCommonName: String
    get() =
        DistinguishedName.ofString(data.subjectDn).rdnList
            .flatten()
            .single { it.type.name == "cn" }
            .value
