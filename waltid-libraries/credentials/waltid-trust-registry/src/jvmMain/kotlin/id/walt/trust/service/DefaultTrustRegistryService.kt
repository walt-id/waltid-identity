package id.walt.trust.service

import id.walt.trust.fetcher.SourceFetcher
import id.walt.trust.fetcher.SourceFormat
import id.walt.trust.fetcher.SourceUrlRedaction
import id.walt.trust.model.*
import id.walt.trust.parser.TrustListXml
import id.walt.trust.parser.lote.LoteJsonParser
import id.walt.trust.parser.lote.LoteXmlParseConfig
import id.walt.trust.parser.lote.LoteXmlParser
import id.walt.trust.parser.tsl.TslXmlParser
import id.walt.trust.signature.CompactJwsValidator
import id.walt.trust.signature.SignatureValidationConfig
import id.walt.trust.store.TrustStore
import id.walt.trust.utils.CanonicalSubjectHash
import id.walt.trust.utils.HashUtils
import id.walt.trust.utils.HashUtils.computeCertificateSha256
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.security.cert.CertPathBuilder
import java.security.cert.CertPathValidator
import java.security.cert.CertStore
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXCertPathBuilderResult
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

private val log = KotlinLogging.logger {}

/**
 * Default implementation of [TrustRegistryService].
 * Storage is supplied by the caller, allowing either in-memory or persistent implementations.
 */
class DefaultTrustRegistryService(
    private val store: TrustStore
) : TrustRegistryService {

    // Configured source URLs (for refresh). Concurrent to tolerate registration
    // from arbitrary coroutine contexts while resolve/refresh calls read it.
    private val configuredSources = ConcurrentHashMap<String, SourceConfig>()

    data class SourceConfig(
        val sourceId: String,
        val url: String,
        val sourceFamily: SourceFamily,
        val options: SourceLoadOptions
    )

    fun registerSource(
        sourceId: String,
        url: String,
        sourceFamily: SourceFamily,
        options: SourceLoadOptions
    ) {
        configuredSources[sourceId] = SourceConfig(sourceId, url, sourceFamily, options)
    }

    @Deprecated("Use registerSource with SourceLoadOptions")
    fun registerSource(
        sourceId: String,
        url: String,
        sourceFamily: SourceFamily,
        validateSignature: Boolean,
        trustedSignerCertificates: List<String>
    ) = registerSource(
        sourceId,
        url,
        sourceFamily,
        legacyOptions(validateSignature, trustedSignerCertificates)
    )

    // ---------------------------------------------------------------------------
    // Resolve operations
    // ---------------------------------------------------------------------------

    override suspend fun resolveCertificateChain(
        certificateChainPemOrDer: List<String>,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?
    ): TrustDecision {
        if (certificateChainPemOrDer.isEmpty()) {
            return TrustDecision(
                decision = TrustDecisionCode.PROCESSING_ERROR,
                warnings = listOf("Certificate chain is empty")
            )
        }

        val presentedCertificates = runCatching {
            certificateChainPemOrDer.map(::parseCertificate)
        }.getOrElse { error ->
            return TrustDecision(
                decision = TrustDecisionCode.PROCESSING_ERROR,
                warnings = listOf("Failed to parse certificate chain: ${error.message}")
            )
        }

        // A path ends at an anchor whose subject issued one of the presented certificates, and an exact
        // pin has the subject of a presented certificate. PKIX chains names with the same X500Principal
        // equality, so any other anchor cannot validate: the store reads only anchors with these subjects,
        // and the parsed subject is compared again because the stored key only narrows.
        val candidateSubjects = presentedCertificates.flatMapTo(HashSet()) {
            listOf(it.issuerX500Principal, it.subjectX500Principal)
        }
        val certificateFactory = CertificateFactory.getInstance("X.509")
        val identitiesByAnchor = store.findCertificateIdentitiesByCanonicalSubject(
            candidateSubjects.mapTo(HashSet(), CanonicalSubjectHash::of)
        ).toList().mapNotNull { identity ->
            val encoded = identity.certificateDerBase64 ?: return@mapNotNull null
            runCatching { identity to parseCertificate(encoded, certificateFactory) }
                .onFailure { log.warn(it) { "Ignoring invalid stored certificate for identity ${identity.identityId}" } }
                .getOrNull()
        }

        // A zero-length path is an exact pin. Only a nonempty path to an eligible CA supplies signer authority.
        val caPaths = mutableMapOf<ServiceIdentity, Int>()
        val verificationTime = Date(instant.toEpochMilliseconds())
        val pathMatches = identitiesByAnchor.mapNotNull { (identity, anchor) ->
            if (anchor.subjectX500Principal !in candidateSubjects) return@mapNotNull null
            val path = validatedCertificatePath(presentedCertificates, anchor, instant) ?: return@mapNotNull null
            if (path.isNotEmpty() && anchor.basicConstraints >= 0 &&
                anchor.keyUsage?.let { it.getOrNull(5) == true } != false &&
                verificationTime >= anchor.notBefore && verificationTime < anchor.notAfter
            ) {
                caPaths[identity] = path.size
            }
            identity
        }

        if (pathMatches.isNotEmpty()) {
            val decision = buildDecisionFromIdentities(
                pathMatches,
                instant,
                expectedEntityType,
                expectedServiceType,
                caPaths = caPaths,
                singleCertificate = presentedCertificates.size == 1,
            )
            if (decision.decision != TrustDecisionCode.NOT_TRUSTED) {
                return decision.copy(
                    evidence = decision.evidence + TrustEvidence(
                        type = "CERTIFICATE_PATH",
                        value = "Validated presented chain against registry-owned trust anchor"
                    )
                )
            }
        }

        // Backwards compatibility for fingerprint-only sources and credentials that
        // still contain their registered root. New sources should retain certificate DER.
        // A registered fingerprint only counts for the leaf itself or for a presented
        // certificate the leaf validates to; any other one says nothing about the signer.
        for ((certificate, presentedCertificate) in certificateChainPemOrDer.zip(presentedCertificates)) {
            if (validatedCertificatePath(presentedCertificates, presentedCertificate, instant) == null) continue
            val decision = resolveByCertificate(
                certificate,
                instant,
                expectedEntityType,
                expectedServiceType
            )
            if (decision.decision == TrustDecisionCode.TRUSTED ||
                decision.decision == TrustDecisionCode.STALE_SOURCE
            ) {
                return decision.copy(
                    warnings = decision.warnings +
                        "Trust was resolved by exact certificate match; no registry-owned path was built"
                )
            }
        }

        return TrustDecision(
            decision = TrustDecisionCode.NOT_TRUSTED,
            evidence = listOf(
                TrustEvidence(
                    "CERTIFICATE_PATH",
                    "No valid path from the presented leaf to an eligible registry certificate"
                )
            )
        )
    }

    override suspend fun resolveByCertificate(
        certificatePemOrDer: String,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?
    ): TrustDecision {
        val sha256 = computeCertificateSha256(certificatePemOrDer)
            ?: return TrustDecision(
                decision = TrustDecisionCode.PROCESSING_ERROR,
                warnings = listOf("Failed to parse certificate")
            )

        return resolveByCertificateSha256(sha256, instant, expectedEntityType, expectedServiceType)
    }

    override suspend fun resolveByCertificateSha256(
        sha256Hex: String,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?
    ): TrustDecision {
        val normalizedSha256 = sha256Hex.lowercase().removePrefix("sha256:").removePrefix("sha256").replace(":", "")

        val matchedIdentities = store.findIdentitiesByCertificateSha256(normalizedSha256).toList()

        if (matchedIdentities.isEmpty()) {
            return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                evidence = listOf(
                    TrustEvidence("LOOKUP", "No identity found for certificate SHA-256: $normalizedSha256")
                )
            )
        }

        return buildDecisionFromIdentities(matchedIdentities, instant, expectedEntityType, expectedServiceType)
    }

    override suspend fun resolveByPublicKey(
        jwk: String,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?
    ): TrustDecision {
        val thumbprint = runCatching { Json.parseToJsonElement(jwk) }
            .getOrNull()
            ?.let(HashUtils::computeJwkSha256Thumbprint)
            ?: return TrustDecision(
                decision = TrustDecisionCode.PROCESSING_ERROR,
                warnings = listOf("Failed to parse public key JWK or compute its thumbprint")
            )

        val matchedIdentities = store.findIdentitiesByJwkThumbprint(thumbprint).toList()

        if (matchedIdentities.isEmpty()) {
            return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                evidence = listOf(
                    TrustEvidence("LOOKUP", "No identity found for public key JWK thumbprint: $thumbprint")
                )
            )
        }

        return buildDecisionFromIdentities(
            matchedIdentities,
            instant,
            expectedEntityType,
            expectedServiceType,
            matchEvidenceType = "PUBLIC_KEY_MATCH"
        )
    }

    override suspend fun resolveByProviderId(
        providerId: String,
        instant: Instant,
        expectedEntityType: TrustedEntityType?
    ): TrustDecision {
        val entity = store.getEntity(providerId)
            ?: return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                evidence = listOf(TrustEvidence("LOOKUP", "Entity not found: $providerId"))
            )

        if (expectedEntityType != null && entity.entityType != expectedEntityType) {
            return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                matchedEntity = entity,
                evidence = listOf(
                    TrustEvidence("TYPE_MISMATCH", "Expected $expectedEntityType but found ${entity.entityType}")
                )
            )
        }

        val source = store.getSource(entity.sourceId)
        if (source?.assurance?.accepted != true) {
            return sourceNotAcceptedDecision(source, entity)
        }
        val trustedService = store.listServicesForEntity(entity.entityId).firstOrNull { it.status in TRUSTED_STATUSES }

        val freshness = evaluateFreshness(source, instant)

        return if (trustedService != null) {
            TrustDecision(
                decision = if (freshness == FreshnessState.EXPIRED) TrustDecisionCode.STALE_SOURCE else TrustDecisionCode.TRUSTED,
                sourceFreshness = freshness,
                sourceAssurance = source.assurance,
                matchedSource = source,
                matchedEntity = entity,
                matchedService = trustedService,
                evidence = listOf(
                    TrustEvidence("ENTITY_MATCH", "Provider ID: ${entity.entityId}"),
                    TrustEvidence("STATUS", "Service status: ${trustedService.status}")
                ),
                warnings = if (freshness == FreshnessState.STALE) listOf("Source is stale") else emptyList()
            )
        } else {
            TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                sourceFreshness = freshness,
                matchedSource = source,
                matchedEntity = entity,
                evidence = listOf(
                    TrustEvidence("STATUS", "No service with trusted status found for entity")
                )
            )
        }
    }

    // ---------------------------------------------------------------------------
    // List operations
    // ---------------------------------------------------------------------------

    override suspend fun listTrustedEntities(filter: EntityFilter): Flow<TrustedEntity> =
        store.listEntities(filter)

    override suspend fun listSources(): Flow<TrustSource> =
        store.listSources()

    override suspend fun getSourceHealth(): Flow<TrustSourceHealth> =
        store.listSources().map { source ->
            TrustSourceHealth(
                sourceId = source.sourceId,
                displayName = source.displayName,
                sourceFamily = source.sourceFamily,
                format = source.format,
                freshnessState = evaluateFreshness(source, now()),
                assurance = source.assurance,
                nextUpdate = source.nextUpdate,
                entityCount = store.countEntities(source.sourceId),
                serviceCount = store.countServices(source.sourceId)
            )
        }

    // ---------------------------------------------------------------------------
    // Refresh operations
    // ---------------------------------------------------------------------------

    override suspend fun refreshSource(sourceId: String): RefreshResult {
        val config = configuredSources[sourceId]
            ?: return RefreshResult(sourceId, success = false, error = "Source not configured: $sourceId")

        return refreshSourceFromUrl(sourceId, config.url, config.options)
    }

    /**
     * Fetches [url] and loads it as the next version of the stored source [sourceId].
     *
     * Unlike [loadSourceFromUrl], which replaces the source with whatever it is given, a refresh never goes back in
     * time: a list older than the stored one is refused with [SourceLoadErrorCode.SOURCE_NOT_NEWER], and the stored
     * list stays. A list is older when its sequence number is lower or, if either list has no numeric sequence
     * number, when it was issued earlier. The comparison is made against the source stored at the moment of the
     * write, in the same [TrustStore.replaceSourceDataIf], so a concurrent refresh cannot slip in between.
     *
     * With [skipUnchanged], content identical to what the stored source was loaded from, from the same URL and
     * admitted under the same acceptance policy, trusted signer certificates and [LOADER_VERSION], is not stored again,
     * and the result is [RefreshResult.unchanged]. It is still parsed and admitted at the current time, as any load
     * is: admission depends on the time, through the validity of the signer's certificates, so a list whose signer
     * expired since it was stored fails as a load would, and the stored list stays. Any difference, or a source
     * stored before these were recorded, is stored again.
     *
     * A caller that read the stored source to decide on the refresh passes it as [replacing]: the refresh then stores
     * nothing, with [SourceLoadErrorCode.SOURCE_CHANGED], when the stored source is no longer that one, for example
     * because it was loaded again from another URL or with other trusted signers, or another refresh stored a list.
     *
     * The URL and [options] are registered for [refreshSource] only once a list was admitted, as stored or unchanged.
     */
    suspend fun refreshSourceFromUrl(
        sourceId: String,
        url: String,
        options: SourceLoadOptions,
        skipUnchanged: Boolean = false,
        replacing: TrustSource? = null
    ): RefreshResult {
        log.info { "Refreshing trust source $sourceId from ${SourceUrlRedaction.describe(url)}" }
        val fetchResult = SourceFetcher.fetch(url)
        if (!fetchResult.success || fetchResult.content == null) {
            return RefreshResult(
                sourceId = sourceId,
                success = false,
                error = fetchResult.error ?: "Failed to fetch from ${SourceUrlRedaction.describe(url)}",
                errorCode = SourceLoadErrorCode.FETCH_FAILED
            )
        }
        return refreshSourceFromFetchedContent(sourceId, fetchResult.content, url, options, skipUnchanged, replacing)
    }

    internal suspend fun refreshSourceFromFetchedContent(
        sourceId: String,
        content: String,
        url: String,
        options: SourceLoadOptions,
        skipUnchanged: Boolean,
        replacing: TrustSource? = null
    ): RefreshResult = loadSourceFromContentInternal(
        sourceId, content, options, refreshUrl = url, refresh = RefreshCondition(replacing, skipUnchanged)
    )

    override suspend fun loadSourceFromContent(
        sourceId: String,
        content: String,
        sourceUrl: String?,
        options: SourceLoadOptions
    ): RefreshResult = loadSourceFromContentInternal(sourceId, content, options, sourceUrl = sourceUrl)

    override suspend fun loadSourceFromUrl(
        sourceId: String,
        url: String,
        options: SourceLoadOptions
    ): RefreshResult {
        log.info { "Loading trust source $sourceId from ${SourceUrlRedaction.describe(url)}" }
        val fetchResult = SourceFetcher.fetch(url)
        if (!fetchResult.success || fetchResult.content == null) {
            return RefreshResult(
                sourceId = sourceId,
                success = false,
                error = fetchResult.error ?: "Failed to fetch from ${SourceUrlRedaction.describe(url)}",
                errorCode = SourceLoadErrorCode.FETCH_FAILED
            )
        }

        // Registered only once admitted and stored: a rejected load must not change what refreshSource fetches.
        return loadSourceFromContentInternal(sourceId, fetchResult.content, options, refreshUrl = url)
    }

    @Deprecated("Use the SourceLoadOptions overload with an explicit acceptance policy")
    override suspend fun loadSourceFromContent(
        sourceId: String,
        content: String,
        sourceUrl: String?,
        validateSignature: Boolean,
        trustedSignerCertificates: List<String>
    ): RefreshResult {
        return loadSourceFromContent(
            sourceId,
            content,
            sourceUrl,
            legacyOptions(validateSignature, trustedSignerCertificates)
        )
    }

    @Deprecated("Use the SourceLoadOptions overload with an explicit acceptance policy")
    override suspend fun loadSourceFromUrl(
        sourceId: String,
        url: String,
        validateSignature: Boolean,
        trustedSignerCertificates: List<String>
    ): RefreshResult {
        return loadSourceFromUrl(
            sourceId,
            url,
            legacyOptions(validateSignature, trustedSignerCertificates)
        )
    }

    private suspend fun loadSourceFromContentInternal(
        sourceId: String,
        content: String,
        options: SourceLoadOptions,
        refreshUrl: String? = null,
        sourceUrl: String? = refreshUrl,
        refresh: RefreshCondition? = null
    ): RefreshResult {
        val document = content.removePrefix("\uFEFF")
        val signedEnvelope = CompactJwsValidator.isCompactJws(document)
        val verifySignatures = options.acceptancePolicy != SourceAcceptancePolicy.ALLOW_UNVERIFIED
        val envelope = try {
            when {
                !signedEnvelope -> SourceEnvelope(
                    document,
                    SourceAssurance(
                        signatureStatus = SignatureStatus.NOT_PRESENT,
                        signerTrust = SignerTrust.NOT_APPLICABLE,
                        authenticityState = AuthenticityState.UNVERIFIED,
                        details = "Source has no signed envelope"
                    )
                )
                verifySignatures -> {
                    val requireTrustedSigner =
                        options.acceptancePolicy == SourceAcceptancePolicy.REQUIRE_AUTHENTICATED
                    val validation = CompactJwsValidator.validate(
                        document,
                        options.trustedSignerCertificates,
                        requireTrustedSigner = requireTrustedSigner
                    )
                    SourceEnvelope(
                        content = validation.payload,
                        assurance = SourceAssurance(
                            signatureStatus = SignatureStatus.VALID,
                            signerTrust = if (requireTrustedSigner) SignerTrust.TRUSTED else SignerTrust.NOT_EVALUATED,
                            authenticityState = if (requireTrustedSigner) {
                                AuthenticityState.AUTHENTICATED
                            } else {
                                AuthenticityState.INTEGRITY_VERIFIED
                            },
                            details = if (requireTrustedSigner) {
                                "Compact JWS signature and signer trust validated"
                            } else {
                                "Compact JWS signature integrity validated; signer trust was not evaluated"
                            }
                        ),
                        validationMetadata = validation.metadata
                    )
                }
                else -> SourceEnvelope(
                    content = CompactJwsValidator.decodePayloadWithoutValidation(document),
                    assurance = SourceAssurance(
                        signatureStatus = SignatureStatus.NOT_CHECKED,
                        signerTrust = SignerTrust.NOT_EVALUATED,
                        authenticityState = AuthenticityState.UNVERIFIED,
                        details = "Compact JWS verification was explicitly disabled"
                    ),
                    validationMetadata = mapOf("signatureFormat" to "JWS_COMPACT_UNVERIFIED")
                )
            }
        } catch (e: Exception) {
            log.error(e) { "Failed to validate source signature: $sourceId" }
            return RefreshResult(
                sourceId = sourceId,
                success = false,
                error = e.message ?: "Signature validation failed",
                errorCode = SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED,
                assurance = SourceAssurance(
                    signatureStatus = SignatureStatus.INVALID,
                    signerTrust = SignerTrust.UNTRUSTED,
                    authenticityState = AuthenticityState.FAILED,
                    acceptancePolicy = options.acceptancePolicy,
                    accepted = false,
                    details = e.message
                )
            )
        }

        // Only parsing and admission are a failure of the list. A store failure propagates as itself.
        val (parsed, finalAssurance) = try {
            val sourceContent = envelope.content
            val format = SourceFetcher.detectFormat(null, sourceContent)
            val xml = if (!signedEnvelope && format == SourceFormat.XML) TrustListXml(sourceContent) else null

            val parsed = when {
                xml?.root?.localName == "TrustServiceStatusList" -> {
                    log.info { "Parsing TSL XML for source: $sourceId (policy=${options.acceptancePolicy})" }
                    val requireTrustedSigner = options.acceptancePolicy == SourceAcceptancePolicy.REQUIRE_AUTHENTICATED
                    val config = id.walt.trust.parser.tsl.TslParseConfig(
                        validateSignature = verifySignatures,
                        signatureConfig = SignatureValidationConfig(
                            requireTrustedCertificate = requireTrustedSigner,
                            trustedAnchors = options.trustedSignerCertificates.map(::parseCertificate).toSet()
                        ),
                        strictSignatureValidation = false,
                        requireSignature = options.acceptancePolicy in setOf(
                            SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
                            SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE
                        )
                    )
                    val result = TslXmlParser.parse(xml, sourceId, sourceUrl, config)
                    ParsedContent(result.source, result.entities, result.services, result.identities)
                }

                xml?.root?.localName == "ListOfTrustedEntities" -> {
                    log.info { "Parsing LoTE XML for source: $sourceId" }
                    val requireTrustedSigner = options.acceptancePolicy == SourceAcceptancePolicy.REQUIRE_AUTHENTICATED
                    val result = LoteXmlParser.parse(
                        xml, sourceId, sourceUrl,
                        LoteXmlParseConfig(
                            validateSignature = verifySignatures,
                            signatureConfig = SignatureValidationConfig(
                                requireTrustedCertificate = requireTrustedSigner,
                                trustedAnchors = options.trustedSignerCertificates.map(::parseCertificate).toSet()
                            ),
                            requireSignature = options.acceptancePolicy in setOf(
                                SourceAcceptancePolicy.REQUIRE_AUTHENTICATED,
                                SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE
                            )
                        )
                    )
                    ParsedContent(result.source, result.entities, result.services, result.identities)
                }

                format == SourceFormat.JSON -> {
                    log.info { "Parsing LoTE JSON for source: $sourceId" }
                    require(LoteJsonParser.isNormative(sourceContent)) {
                        "Expected the ETSI TS 119 602 Annex A.1 JSON binding"
                    }
                    val result = LoteJsonParser.parse(
                        sourceContent, sourceId, sourceUrl,
                        envelope.assurance, envelope.validationMetadata
                    )
                    ParsedContent(result.source, result.entities, result.services, result.identities)
                }

                else -> {
                    return RefreshResult(
                        sourceId,
                        success = false,
                        error = "Unknown trust-list format; expected ETSI TS 119 612 XML, ETSI TS 119 602 JSON/XML, or compact JWS LoTE JSON",
                        errorCode = SourceLoadErrorCode.UNKNOWN_FORMAT
                    )
                }
            }

            val evaluatedAssurance = parsed.source.assurance.copy(
                acceptancePolicy = options.acceptancePolicy
            )
            val accepted = isAccepted(evaluatedAssurance, options.acceptancePolicy)
            val finalAssurance = evaluatedAssurance.copy(accepted = accepted)
            if (!accepted) {
                return RefreshResult(
                    sourceId = sourceId,
                    success = false,
                    error = rejectionReason(finalAssurance),
                    errorCode = if (finalAssurance.authenticityState == AuthenticityState.FAILED) {
                        SourceLoadErrorCode.SIGNATURE_VALIDATION_FAILED
                    } else {
                        SourceLoadErrorCode.SOURCE_NOT_ACCEPTED
                    },
                    assurance = finalAssurance
                )
            }

            parsed to finalAssurance
        } catch (e: Exception) {
            log.error(e) { "Failed to parse source: $sourceId" }
            return RefreshResult(
                sourceId = sourceId,
                success = false,
                error = e.message ?: "Parse error",
                errorCode = SourceLoadErrorCode.PARSE_FAILED,
                assurance = envelope.assurance.copy(
                    acceptancePolicy = options.acceptancePolicy,
                    accepted = false,
                    details = e.message
                )
            )
        }

        val contentHash = contentSha256(content)
        val admissionHash = admissionSha256(options)

        // Admitted just now, so only the write is saved: the same bytes from the same URL, admitted under the same
        // options and loader version, would store what is stored.
        if (refresh != null && refresh.skipUnchanged && refreshUrl != null) {
            val stored = store.getSource(sourceId)
            if (stored != null && stored.sourceUrl == refreshUrl &&
                stored.metadata[CONTENT_SHA256_METADATA_KEY] == contentHash &&
                stored.metadata[ADMISSION_SHA256_METADATA_KEY] == admissionHash
            ) {
                if (refresh.replacing != null && !isSameRevision(stored, refresh.replacing)) {
                    return sourceChanged(sourceId, finalAssurance)
                }
                log.info { "Trust source $sourceId is unchanged at ${SourceUrlRedaction.describe(refreshUrl)}" }
                registerSource(sourceId, refreshUrl, stored.sourceFamily, options)
                return RefreshResult(sourceId = sourceId, success = true, assurance = stored.assurance, unchanged = true)
            }
        }

        val freshness = evaluateFreshness(parsed.source, now())
        val sourceWithFreshness = parsed.source.copy(
            assurance = finalAssurance,
            freshnessState = freshness,
            metadata = parsed.source.metadata +
                (CONTENT_SHA256_METADATA_KEY to contentHash) +
                (ADMISSION_SHA256_METADATA_KEY to admissionHash)
        )
        // The subject key comes from the certificate itself, replacing whatever a parser or the list put there.
        val identities = parsed.identities.map { identity ->
            identity.copy(canonicalSubjectSha256Hex = identity.certificateDerBase64?.let(CanonicalSubjectHash::ofCertificate))
        }

        // Store everything atomically to prevent partial state on failure. A refresh also decides against the
        // source stored at that moment, in the same write.
        if (refresh == null) {
            store.replaceSourceData(sourceWithFreshness, parsed.entities, parsed.services, identities)
        } else {
            var refusal: RefreshResult? = null
            val written = store.replaceSourceDataIf(sourceWithFreshness, parsed.entities, parsed.services, identities) { stored ->
                refusal = refresh.refusal(sourceWithFreshness, stored, finalAssurance)
                refusal == null
            }
            if (!written) {
                val result = refusal ?: sourceChanged(sourceId, finalAssurance)
                log.warn { "Trust source $sourceId was not refreshed: ${result.error}" }
                return result
            }
        }

        if (refreshUrl != null) {
            registerSource(sourceId, refreshUrl, parsed.source.sourceFamily, options)
        }

        log.info { "Loaded source $sourceId: ${parsed.entities.size} entities, ${parsed.services.size} services, ${parsed.identities.size} identities" }

        return RefreshResult(
            sourceId = sourceId,
            success = true,
            entitiesLoaded = parsed.entities.size,
            servicesLoaded = parsed.services.size,
            identitiesLoaded = parsed.identities.size,
            pointersLoaded = parsed.source.metadata["pointerCount"]?.toIntOrNull() ?: 0,
            assurance = finalAssurance
        )
    }

    /**
     * What a refresh requires of the source stored when it writes, and whether it may leave an unchanged list as
     * stored.
     */
    private data class RefreshCondition(val replacing: TrustSource?, val skipUnchanged: Boolean = false) {
        /** Why [candidate] must not replace [stored], or null when it may. */
        fun refusal(candidate: TrustSource, stored: TrustSource?, assurance: SourceAssurance): RefreshResult? = when {
            replacing != null && (stored == null || !isSameRevision(stored, replacing)) ->
                sourceChanged(candidate.sourceId, assurance)
            stored != null && isOlder(candidate, stored) -> RefreshResult(
                sourceId = candidate.sourceId,
                success = false,
                error = "The fetched list (sequence ${candidate.sequenceNumber}, issued " +
                    "${candidate.issueDate}) is older than the stored one (sequence " +
                    "${stored.sequenceNumber}, issued ${stored.issueDate}); the stored list was kept",
                errorCode = SourceLoadErrorCode.SOURCE_NOT_NEWER,
                assurance = assurance
            )
            else -> null
        }
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private data class ParsedContent(
        val source: TrustSource,
        val entities: List<TrustedEntity>,
        val services: List<TrustedService>,
        val identities: List<ServiceIdentity>
    )

    private data class SourceEnvelope(
        val content: String,
        val assurance: SourceAssurance,
        val validationMetadata: Map<String, String> = emptyMap()
    )

    private fun isAccepted(assurance: SourceAssurance, policy: SourceAcceptancePolicy): Boolean {
        if (assurance.authenticityState == AuthenticityState.FAILED ||
            assurance.signatureStatus in setOf(SignatureStatus.INVALID, SignatureStatus.UNSUPPORTED)
        ) return false

        return when (policy) {
            SourceAcceptancePolicy.REQUIRE_AUTHENTICATED ->
                assurance.authenticityState == AuthenticityState.AUTHENTICATED
            SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE ->
                assurance.authenticityState in setOf(
                    AuthenticityState.AUTHENTICATED,
                    AuthenticityState.INTEGRITY_VERIFIED
                )
            SourceAcceptancePolicy.ALLOW_UNSIGNED ->
                assurance.signatureStatus != SignatureStatus.NOT_CHECKED
            SourceAcceptancePolicy.ALLOW_UNVERIFIED -> true
        }
    }

    private fun rejectionReason(assurance: SourceAssurance): String = when {
        assurance.authenticityState == AuthenticityState.FAILED ->
            assurance.details ?: "Source signature validation failed"
        assurance.acceptancePolicy == SourceAcceptancePolicy.REQUIRE_AUTHENTICATED ->
            "Source is not authenticated by an independently trusted signer"
        assurance.acceptancePolicy == SourceAcceptancePolicy.REQUIRE_VALID_SIGNATURE ->
            "Source does not contain a valid signature"
        else -> "Source does not satisfy ${assurance.acceptancePolicy}"
    }

    private fun legacyOptions(
        validateSignature: Boolean,
        trustedSignerCertificates: List<String>
    ): SourceLoadOptions = SourceLoadOptions(
        acceptancePolicy = when {
            !validateSignature -> SourceAcceptancePolicy.ALLOW_UNVERIFIED
            trustedSignerCertificates.isNotEmpty() -> SourceAcceptancePolicy.REQUIRE_AUTHENTICATED
            else -> SourceAcceptancePolicy.ALLOW_UNSIGNED
        },
        trustedSignerCertificates = trustedSignerCertificates
    )

    /** A matched identity with the entity, service and source it belongs to, read from the store once. */
    private data class MatchedIdentity(
        val identity: ServiceIdentity,
        val entity: TrustedEntity,
        val service: TrustedService?,
        val source: TrustSource?
    ) {
        fun hasEntityType(expected: TrustedEntityType?) = expected == null || entity.entityType == expected

        /** A listing without a service has no service type, so it never has the expected one. */
        fun hasServiceType(expected: String?) = expected == null || service?.serviceType == expected

        val isAdmitted: Boolean get() = source?.assurance?.accepted == true
    }

    /**
     * Ambiguity is counted among the admitted listings in the requested role: a certificate listed for several
     * entities resolves when exactly one of them has the expected entity and service type in an accepted source.
     * With no expected type, every match is in the role. A source that is not accepted never decides trust, so its
     * listings neither resolve the certificate nor make it ambiguous.
     */
    private suspend fun buildDecisionFromIdentities(
        identities: List<ServiceIdentity>,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?,
        matchEvidenceType: String = "CERTIFICATE_MATCH",
        caPaths: Map<ServiceIdentity, Int> = emptyMap(),
        singleCertificate: Boolean = false,
    ): TrustDecision {
        val matches = identities.mapNotNull { identity ->
            val entity = store.getEntity(identity.entityId) ?: return@mapNotNull null
            if (entity.sourceId != identity.sourceId) return@mapNotNull null
            val service = identity.serviceId?.let { store.getService(it) }
            if (service != null && (service.sourceId != identity.sourceId || service.entityId != entity.entityId)) {
                return@mapNotNull null
            }
            MatchedIdentity(identity, entity, service, store.getSource(identity.sourceId))
        }
        val inRole = matches.filter { it.hasEntityType(expectedEntityType) && it.hasServiceType(expectedServiceType) }
        val admitted = inRole.filter { it.isAdmitted }

        val uniqueEntities = admitted.map { it.entity.entityId }.distinct()
        if (uniqueEntities.size > 1) {
            val role = listOfNotNull(
                expectedEntityType?.let { "entity type $it" },
                expectedServiceType?.let { "service type $it" }
            ).takeIf { it.isNotEmpty() }?.joinToString(" and ", prefix = " with ").orEmpty()
            return TrustDecision(
                decision = TrustDecisionCode.MULTIPLE_MATCHES,
                evidence = listOf(
                    TrustEvidence(
                        "MULTIPLE_ENTITIES",
                        "Found ${uniqueEntities.size} different entities in accepted sources$role matching certificate"
                    )
                ),
                warnings = uniqueEntities.map { "Matched entity: $it" }
            )
        }

        // Evaluate the admitted listings in the role. Without one, the denial names the closest miss: a listing in the
        // role whose source is not accepted, else a listing of another entity or service type.
        // Priority: TRUSTED > STALE_SOURCE > NOT_TRUSTED
        val candidates = admitted.ifEmpty { inRole }.ifEmpty { matches }.map { match ->
            evaluateIdentity(
                match, instant, expectedEntityType, expectedServiceType, matchEvidenceType,
                caPaths[match.identity], singleCertificate,
            )
        }

        // A shared CA cannot identify which of several wallet solutions signed a token.
        val walletSolutions = candidates.filter { it.decision == TrustDecisionCode.TRUSTED }
            .flatMap { it.evidence }.filter { it.type == TrustEvidence.WALLET_PROVIDER_ENTRY }
            .map { it.metadata[TrustEvidence.WALLET_SOLUTION] }.distinct()
        if (walletSolutions.size > 1) return TrustDecision(
            decision = TrustDecisionCode.MULTIPLE_MATCHES,
            evidence = listOf(TrustEvidence("MULTIPLE_WALLET_SOLUTIONS", "Ambiguous wallet solution")),
        )

        // A provider may list one CA for both services. Prefer issuance for unfiltered lookups.
        return candidates.minWithOrNull(compareBy<TrustDecision> { decisionPriority(it.decision) }
            .thenByDescending {
                it.decision == TrustDecisionCode.TRUSTED && when (it.matchedEntity?.entityType) {
                    TrustedEntityType.PID_PROVIDER ->
                        it.matchedService?.serviceType == "http://uri.etsi.org/19602/SvcType/PID/Issuance"
                    TrustedEntityType.WALLET_PROVIDER -> it.matchedService?.serviceType == TrustEvidence.WALLET_ISSUANCE
                    else -> false
                }
            })
            // No identity's entity could be read
            ?: TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                evidence = listOf(
                    TrustEvidence("NO_VALID_IDENTITY", "No valid identity could be resolved")
                )
            )
    }

    private fun decisionPriority(decision: TrustDecisionCode): Int = when (decision) {
        TrustDecisionCode.TRUSTED -> 0
        TrustDecisionCode.STALE_SOURCE -> 1
        TrustDecisionCode.NOT_TRUSTED -> 2
        TrustDecisionCode.MULTIPLE_MATCHES -> 3
        else -> 4
    }

    /** Checks the role before the source, so a listing of another type is a type mismatch wherever it is listed. */
    private fun evaluateIdentity(
        match: MatchedIdentity,
        instant: Instant,
        expectedEntityType: TrustedEntityType?,
        expectedServiceType: String?,
        matchEvidenceType: String,
        caPathLength: Int?,
        singleCertificate: Boolean,
    ): TrustDecision {
        val (identity, entity, service, source) = match

        if (!match.hasEntityType(expectedEntityType)) {
            return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                matchedEntity = entity,
                evidence = listOf(
                    TrustEvidence("TYPE_MISMATCH", "Expected $expectedEntityType but found ${entity.entityType}")
                )
            )
        }

        if (!match.hasServiceType(expectedServiceType)) {
            return TrustDecision(
                decision = TrustDecisionCode.NOT_TRUSTED,
                matchedEntity = entity,
                matchedService = service,
                evidence = listOf(
                    TrustEvidence(
                        "SERVICE_TYPE_MISMATCH",
                        "Expected $expectedServiceType but found ${service?.serviceType ?: "no service"}"
                    )
                )
            )
        }

        if (source?.assurance?.accepted != true) {
            return sourceNotAcceptedDecision(source, entity, service)
        }

        val freshness = evaluateFreshness(source, instant)
        val isTrusted = service?.status in TRUSTED_STATUSES

        // Don't return STALE_SOURCE for untrusted services - they're simply NOT_TRUSTED
        // STALE_SOURCE should only be returned when the service *would be* trusted but the source is expired
        return TrustDecision(
            decision = when {
                !isTrusted -> TrustDecisionCode.NOT_TRUSTED
                freshness == FreshnessState.EXPIRED -> TrustDecisionCode.STALE_SOURCE
                else -> TrustDecisionCode.TRUSTED
            },
            sourceFreshness = freshness,
            sourceAssurance = source.assurance,
            matchedSource = source,
            matchedEntity = entity,
            matchedService = service,
            evidence = buildList {
                add(TrustEvidence(matchEvidenceType, "Identity: ${identity.identityId}"))
                if (isTrusted && singleCertificate && caPathLength == 1) {
                    add(TrustEvidence("DIRECT_ISSUING_CA", requireNotNull(identity.certificateDerBase64)))
                }
                if (isTrusted && caPathLength != null) {
                    identity.metadata[LoteJsonParser.PID_PROVIDER_ENTRY]?.let {
                        add(TrustEvidence(LoteJsonParser.PID_PROVIDER_ENTRY, it))
                        if (service?.serviceType == "http://uri.etsi.org/19602/SvcType/PID/Revocation") {
                            add(TrustEvidence("PID_REVOCATION_CA", requireNotNull(identity.certificateDerBase64)))
                        }
                    }
                }
                if (isTrusted) {
                    // Annex E may list a CA or the signing certificate itself; both name one provider entry.
                    identity.metadata[LoteJsonParser.WALLET_PROVIDER_ENTRY]?.let {
                        add(TrustEvidence(
                            LoteJsonParser.WALLET_PROVIDER_ENTRY, it,
                            identity.metadata.filterKeys { key -> key == TrustEvidence.WALLET_SOLUTION },
                        ))
                    }
                }
                service?.let { add(TrustEvidence("STATUS", "Service status: ${it.status}")) }
            },
            warnings = if (freshness == FreshnessState.STALE) listOf("Source is stale") else emptyList()
        )
    }

    private fun sourceNotAcceptedDecision(
        source: TrustSource?,
        entity: TrustedEntity? = null,
        service: TrustedService? = null
    ): TrustDecision = TrustDecision(
        decision = TrustDecisionCode.NOT_TRUSTED,
        sourceAssurance = source?.assurance ?: SourceAssurance(),
        matchedSource = source,
        matchedEntity = entity,
        matchedService = service,
        evidence = listOf(
            TrustEvidence(
                type = "SOURCE_NOT_ACCEPTED",
                value = source?.assurance?.details ?: "Trust source was not admitted"
            )
        )
    )

    private fun evaluateFreshness(source: TrustSource?, instant: Instant): FreshnessState {
        if (source == null) return FreshnessState.UNKNOWN
        val nextUpdate = source.nextUpdate ?: return FreshnessState.UNKNOWN

        return when {
            instant > nextUpdate -> FreshnessState.EXPIRED
            // Consider "stale" if within 24 hours of nextUpdate
            instant > nextUpdate.minus(kotlin.time.Duration.parse("24h")) -> FreshnessState.STALE
            else -> FreshnessState.FRESH
        }
    }

    private fun contentSha256(content: String): String = HashUtils.sha256Hex(content.encodeToByteArray())

    /**
     * SHA-256 (hex) of what admitted a list and shaped what was stored, besides its content: the [LOADER_VERSION], the
     * acceptance policy and the trusted signer certificates, each by its SHA-256 and in sorted order, so that listing
     * them differently is not a change.
     */
    private fun admissionSha256(options: SourceLoadOptions): String {
        val signers = options.trustedSignerCertificates
            .map { computeCertificateSha256(it) ?: contentSha256(it.trim()) }
            .sorted()
        return contentSha256(
            "loader=$LOADER_VERSION;policy=${options.acceptancePolicy.name};signers=${signers.joinToString(",")}"
        )
    }

    companion object {
        /** [TrustSource.metadata] key for the SHA-256 (hex) of the content the source was loaded from. */
        const val CONTENT_SHA256_METADATA_KEY = "contentSha256"

        /**
         * [TrustSource.metadata] key for the SHA-256 (hex) of the acceptance policy and trusted signer certificates
         * the source was admitted under. An unchanged refresh reuses a load only when this matches too.
         */
        const val ADMISSION_SHA256_METADATA_KEY = "admissionSha256"

        /**
         * Raise it whenever parsing or admission changes what a load stores, for example a parser fix or a stricter
         * check: [ADMISSION_SHA256_METADATA_KEY] includes it, so every stored list is stored again at its next
         * refresh, even when its content did not change.
         */
        const val LOADER_VERSION = 2

        /**
         * Whether [stored] is still the load [expected] was read from: the same URL, content, admission settings and
         * list version. A load from another URL, with other trusted signers or of another list differs.
         */
        internal fun isSameRevision(stored: TrustSource, expected: TrustSource): Boolean =
            stored.sourceUrl == expected.sourceUrl &&
                stored.metadata[CONTENT_SHA256_METADATA_KEY] == expected.metadata[CONTENT_SHA256_METADATA_KEY] &&
                stored.metadata[ADMISSION_SHA256_METADATA_KEY] == expected.metadata[ADMISSION_SHA256_METADATA_KEY] &&
                stored.sequenceNumber == expected.sequenceNumber &&
                stored.issueDate == expected.issueDate

        private fun sourceChanged(sourceId: String, assurance: SourceAssurance? = null) = RefreshResult(
            sourceId = sourceId,
            success = false,
            error = "The stored source changed while this refresh ran; nothing was stored",
            errorCode = SourceLoadErrorCode.SOURCE_CHANGED,
            assurance = assurance
        )

        /**
         * Whether [candidate] is an older issue of the list than [stored]: a lower sequence number when both have a
         * numeric one, otherwise an earlier issue date when both have one. Lists that cannot be ordered are not older.
         */
        internal fun isOlder(candidate: TrustSource, stored: TrustSource): Boolean {
            val candidateSequence = candidate.sequenceNumber?.trim()?.toBigIntegerOrNull()
            val storedSequence = stored.sequenceNumber?.trim()?.toBigIntegerOrNull()
            if (candidateSequence != null && storedSequence != null) return candidateSequence < storedSequence
            val candidateIssued = candidate.issueDate ?: return false
            val storedIssued = stored.issueDate ?: return false
            return candidateIssued < storedIssued
        }

        private val WHITESPACE = "\\s".toRegex()

        private val TRUSTED_STATUSES = setOf(
            TrustStatus.GRANTED,
            TrustStatus.RECOGNIZED,
            TrustStatus.ACCREDITED,
            TrustStatus.SUPERVISED
        )

        private fun now(): Instant = Clock.System.now()
    }

    private fun parseCertificate(
        pemOrDer: String,
        certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509"),
    ): X509Certificate {
        val encoded = if (pemOrDer.contains("BEGIN CERTIFICATE")) {
            pemOrDer
                .replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replace(WHITESPACE, "")
        } else {
            pemOrDer.replace(WHITESPACE, "")
        }
        val der = Base64.decode(encoded)
        return certificateFactory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    private fun validatedCertificatePath(
        presentedCertificates: List<X509Certificate>,
        anchor: X509Certificate,
        instant: Instant
    ): List<Certificate>? = runCatching {
        val leaf = presentedCertificates.first()

        // An exact certificate pin is a valid terminal trust decision. Check its
        // validity explicitly because an empty PKIX path does not always do so.
        if (leaf.encoded.contentEquals(anchor.encoded)) {
            leaf.checkValidity(Date(instant.toEpochMilliseconds()))
            return@runCatching emptyList()
        }

        val intermediates = presentedCertificates.drop(1)
            .filterNot { it.encoded.contentEquals(anchor.encoded) }
        val selector = X509CertSelector().apply { certificate = leaf }
        val certStore = CertStore.getInstance(
            "Collection",
            CollectionCertStoreParameters(intermediates)
        )
        val parameters = PKIXBuilderParameters(setOf(TrustAnchor(anchor, null)), selector).apply {
            addCertStore(certStore)
            date = Date(instant.toEpochMilliseconds())
            isRevocationEnabled = false
        }
        val result = CertPathBuilder.getInstance("PKIX").build(parameters) as PKIXCertPathBuilderResult
        CertPathValidator.getInstance("PKIX").validate(result.certPath, parameters)
        result.certPath.certificates
    }.getOrElse { error ->
        log.debug { "Certificate path did not validate against candidate anchor: ${error.message}" }
        null
    }
}
