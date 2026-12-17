package id.walt.policies2.vc.policies

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustedEntityType
import id.walt.trust.service.DefaultTrustRegistryService
import id.walt.trust.store.InMemoryTrustStore
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import id.walt.certificate.x509.truststore.InMemoryTrustStore as X509TrustStore

private val log = KotlinLogging.logger { }

/**
 * JVM implementation of inline trust list resolution using waltid-trust-registry library.
 */
actual object ETSITrustListInlineResolver {
    
    actual suspend fun resolve(
        certificateChain: List<String>,
        trustLists: List<String>,
        expectedEntityType: String?,
        expectedServiceType: String?,
        allowStaleSource: Boolean,
        requireAuthenticated: Boolean,
        validateSignatures: Boolean,
        trustedSourceSignerCertificates: List<String>,
        publicKeyJwk: String?
    ): Result<JsonElement> {
        val policy = ETSITrustListPolicy(
            trustLists = trustLists,
            expectedEntityType = expectedEntityType,
            expectedServiceType = expectedServiceType,
            allowStaleSource = allowStaleSource,
            requireAuthenticated = requireAuthenticated,
            validateSignatures = validateSignatures,
            trustedSourceSignerCertificates = trustedSourceSignerCertificates,
        )
        return resolveWithStatusSignerTrust(policy, certificateChain, publicKeyJwk) {}
    }

    internal actual suspend fun resolveWithStatusSignerTrust(
        policy: ETSITrustListPolicy,
        certificateChain: List<String>,
        publicKeyJwk: String?,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement> {
        // Create an ephemeral trust registry for this verification request
        val trustStore = InMemoryTrustStore()
        val trustService = DefaultTrustRegistryService(trustStore)
        val loadOptions = SourceLoadOptions(
            acceptancePolicy = when {
                !policy.validateSignatures -> SourceAcceptancePolicy.ALLOW_UNVERIFIED
                policy.trustedSourceSignerCertificates.isNotEmpty() -> SourceAcceptancePolicy.REQUIRE_AUTHENTICATED
                else -> SourceAcceptancePolicy.ALLOW_UNSIGNED
            },
            trustedSignerCertificates = policy.trustedSourceSignerCertificates
        )
        
        // Load all trust lists, counting how many succeed
        var loadedCount = 0
        for ((index, source) in policy.trustLists.orEmpty().withIndex()) {
            val sourceId = "inline-source-$index"

            try {
                val result = if (isUrl(source)) {
                    log.debug { "Loading remote trust list $sourceId" }
                    trustService.loadSourceFromUrl(
                        sourceId = sourceId,
                        url = source,
                        options = loadOptions
                    )
                } else {
                    log.debug { "Loading trust list from inline content (${source.length} chars)" }
                    trustService.loadSourceFromContent(
                        sourceId = sourceId,
                        content = source,
                        sourceUrl = null,
                        options = loadOptions
                    )
                }

                if (!result.success) {
                    log.warn { "Failed to load trust list source $sourceId" }
                } else {
                    loadedCount++
                    log.debug { "Loaded source $sourceId: ${result.entitiesLoaded} entities, ${result.servicesLoaded} services" }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn { "Error loading trust list source $sourceId (${e::class.simpleName})" }
            }
        }

        // Fail with a distinct error if no sources could be loaded at all — this is a
        // configuration/network problem, not a negative trust decision.
        if (loadedCount == 0) {
            return Result.failure(ETSITrustListPolicyException(
                "No trust list sources could be loaded (${policy.trustLists.orEmpty().size} attempted, 0 succeeded). " +
                "Check trust list URLs and network connectivity."
            ))
        }
        
        // Parse expected entity type
        val entityType = policy.expectedEntityType?.let {
            runCatching { TrustedEntityType.valueOf(it) }.getOrNull()
        }
        
        val decision = if (publicKeyJwk != null) {
            trustService.resolveByPublicKey(
                jwk = publicKeyJwk,
                instant = Clock.System.now(),
                expectedEntityType = entityType,
                expectedServiceType = policy.expectedServiceType
            )
        } else {
            trustService.resolveCertificateChain(
                certificateChainPemOrDer = certificateChain,
                instant = Clock.System.now(),
                expectedEntityType = entityType,
                expectedServiceType = policy.expectedServiceType
            )
        }
        val issuerChain = if (publicKeyJwk == null) certificateChain else emptyList()
        return policy.evaluateCertificateDecision(decision.toPolicyDecision(), issuerChain, onVerifiedTrust) { chain ->
            trustService.resolveCertificateChain(
                chain, Clock.System.now(), TrustedEntityType.PID_PROVIDER, ETSITrustListPolicy.PID_REVOCATION,
            ).toPolicyDecision()
        }
    }

    private fun isUrl(source: String): Boolean {
        val trimmed = source.trim()
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }
    
    private fun TrustDecision.toPolicyDecision() = ETSITrustListPolicy.TrustDecisionResponse(
        decision = decision.name,
        sourceFreshness = sourceFreshness.name,
        authenticity = authenticity.name,
        matchedSource = matchedSource?.let {
            ETSITrustListPolicy.MatchedSourceDto(it.sourceId, it.sourceFamily.name, it.displayName, territory = it.territory)
        },
        matchedEntity = matchedEntity?.let {
            ETSITrustListPolicy.MatchedEntityDto(it.entityId, it.sourceId, it.entityType.name, it.legalName, it.tradeName, it.country)
        },
        matchedService = matchedService?.let {
            ETSITrustListPolicy.MatchedServiceDto(it.serviceId, it.sourceId, it.entityId, it.serviceType, it.status.name)
        },
        evidence = evidence.map { ETSITrustListPolicy.TrustEvidenceDto(it.type, it.value) },
        warnings = warnings,
    )
}

/**
 * JVM implementation of certificate chain validation using waltid-x509 library.
 * Uses PKIX path building and validation for proper certificate chain verification.
 * @param certificateChain List of PEM-encoded certificates
 * @param trustedIndex Index of the first trusted certificate in the chain 0 -> leaf, 1 -> intermediate, etc. last -> root.
 */
actual fun validateCertificateChainToIndex(
    certificateChain: List<String>,
    trustedIndex: Int
): Pair<Boolean, String?> {
    if (trustedIndex == 0) {
        // The leaf certificate itself is trusted, no chain to validate
        return true to null
    }

    if (trustedIndex >= certificateChain.size) {
        return false to "Trusted index $trustedIndex is out of bounds (chain size: ${certificateChain.size})"
    }

    // Convert PEM strings to CertificateDer
    val certs = certificateChain.map {
        X509CertificateUtil.parseCertificatePem(it)
    }

    val trustStore = X509TrustStore(certs.subList(trustedIndex, certs.size))
    val validationResult = runBlocking {
        X509CertificateUtil.validateCertificateChain(certs, trustStore)
    }
    val validationMessage = validationResult.log.map {
        "${it.severity} ${it.subjectDn} (${it.validatorId}):  ${it.message}"
    }.reduce { acc, line -> "$acc\n$line" }
    return validationResult.valid to validationMessage
}
