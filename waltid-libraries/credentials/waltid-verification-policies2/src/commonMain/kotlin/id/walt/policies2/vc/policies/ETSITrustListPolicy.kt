package id.walt.policies2.vc.policies

import id.walt.credentials.formats.DigitalCredential
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.trust.IssuerTrustMaterial
import id.walt.credentials.trust.IssuerTrustMaterialException
import id.walt.credentials.trust.verifiedIssuerTrustMaterial
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

private val log = KotlinLogging.logger { }

/**
 * A verification policy that validates credential issuer certificates against an
 * ETSI Trust List (TSL/LoTE).
 *
 * This policy resolves trust for the key that signed the credential: its x5c
 * certificate chain, or, for a JWT issuer identified by a DID or HTTPS issuer
 * metadata without a matching x5c chain, the issuer's public key. The material comes
 * from [verifiedIssuerTrustMaterial], which verifies the credential signature with that
 * key first (the mdoc IssuerAuth signature with its x5chain leaf, the JWS with the
 * resolved issuer key), so trust is never decided for a key that did not sign.
 *
 * ## Trust Resolution Modes
 *
 * The policy supports multiple modes of operation (in order of precedence):
 *
 * 1. **Remote Service Mode** (`trustRegistryUrl`): Query a hosted trust-registry service
 * 2. **Inline Trust Lists Mode** (`trustLists`): Load and resolve within the request
 * 3. **Injected Resolver Mode**: When neither is provided, the policy looks up a
 *    [TrustRegistryServiceResolver] in the [PolicyExecutionContext] passed to
 *    [verify] under the [PolicyServiceKey.TRUST_REGISTRY_RESOLVER] key. The enterprise
 *    verifier supplies such a resolver per request.
 *
 * ## Configuration
 *
 * @property trustRegistryUrl Optional base URL of the waltid-trust-registry-service
 *   (e.g., `http://localhost:8080` or `https://trust.example.com`).
 *   The policy will call `POST {trustRegistryUrl}/trust-registry/resolve/certificate-chain`.
 *
 * @property trustLists Optional list of trust list sources to load inline.
 *   Each entry can be either:
 *   - A URL (starting with `http://` or `https://`) to fetch the trust list. On the JVM, a URL that resolves
 *     to a loopback or private-network address is refused unless the deployment's `network-fetch-guard.conf`
 *     allows it; link-local and cloud metadata addresses are always refused.
 *   - Raw content (XML or JSON) of a trust list
 *   Auto-detects format: TSL XML, LoTE JSON, LoTE XML.
 *
 * @property expectedEntityType Optional filter to require a specific entity type
 *   (e.g., `PID_PROVIDER`, `WALLET_PROVIDER`, `ATTESTATION_PROVIDER`).
 *
 * @property expectedServiceType Optional filter to require a specific service type.
 *
 * @property allowStaleSource If `true`, credentials from stale trust sources
 *   will still be considered trusted with a warning. Default: `false`.
 *
 * @property requireAuthenticated If `true`, the trust source must have
 *   `authenticityState = AUTHENTICATED`. Default: `false`.
 *
 * @property validateSignatures If `true`, XMLDSig or supported signed-source envelopes
 *   are validated when loading trust lists in inline mode. Default: `true`.
 * @property trustedSourceSignerCertificates PEM or Base64-DER certificates trusted to
 *   sign compact-JWS LoTE sources in inline mode.
 *
 * ## Usage Examples
 *
 * ### Remote Service (OSS or Enterprise)
 * ```json
 * {
 *   "policy": "etsi-trust-list",
 *   "trustRegistryUrl": "http://localhost:7000",
 *   "expectedEntityType": "PID_PROVIDER"
 * }
 * ```
 *
 * ### Inline Trust Lists (OSS - no service needed)
 * ```json
 * {
 *   "policy": "etsi-trust-list",
 *   "trustLists": [
 *     "https://www.signatur.rtr.at/vertrauensliste.xml",
 *     "https://ewc-consortium.github.io/ewc-trust-list/EWC-TL"
 *   ],
 *   "expectedEntityType": "WALLET_PROVIDER"
 * }
 * ```
 *
 * ### Enterprise (linked service - no params needed)
 * ```json
 * {
 *   "policy": "etsi-trust-list",
 *   "expectedEntityType": "PID_PROVIDER"
 * }
 * ```
 *
 * @see <a href="https://www.etsi.org/deliver/etsi_ts/119600_119699/119612/">ETSI TS 119 612</a>
 * @see <a href="https://www.etsi.org/deliver/etsi_ts/119600_119699/119602/">ETSI TS 119 602</a>
 */
@Serializable
@SerialName("etsi-trust-list")
data class ETSITrustListPolicy(
    val trustRegistryUrl: String? = null,
    val trustLists: List<String>? = null,
    val expectedEntityType: String? = null,
    val expectedServiceType: String? = null,
    val allowStaleSource: Boolean = false,
    val requireAuthenticated: Boolean = false,
    val validateSignatures: Boolean = true,
    val trustedSourceSignerCertificates: List<String> = emptyList()
) : CredentialVerificationPolicy2(), StatusSignerTrustPolicy {

    override val id = "etsi-trust-list"

    init {
        // Validate trustRegistryUrl if provided
        if (trustRegistryUrl != null) {
            require(trustRegistryUrl.isNotBlank()) {
                "ETSITrustListPolicy: 'trustRegistryUrl' must not be blank if provided"
            }
            require(trustRegistryUrl.startsWith("http://") || trustRegistryUrl.startsWith("https://")) {
                "ETSITrustListPolicy: 'trustRegistryUrl' must be an http or https URL, got: $trustRegistryUrl"
            }
        }
    }

    override suspend fun verify(
        credential: DigitalCredential,
        context: PolicyExecutionContext
    ): Result<JsonElement> = verifyWithStatusSignerTrust(credential, context) {}

    /** Supplies status signer trust scoped to this credential and the registry that accepted it. */
    suspend fun verifyWithIssuingCa(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        onVerifiedCa: (String) -> Unit,
    ): Result<JsonElement> = verifyWithStatusSignerTrust(credential, context) { trust ->
        if (trust is VerifiedStatusSignerTrust.IssuingCa) onVerifiedCa(trust.certificate)
    }

    override suspend fun verifyWithStatusSignerTrust(
        credential: DigitalCredential,
        context: PolicyExecutionContext,
        checkTokenStatus: Boolean,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement> {
        log.debug { "Verifying credential with ETSI Trust List policy" }

        try {
            // Extract the trust material for the key that signed the credential, after verifying the
            // signature with it: its certificate chain (x5c) or, for JWT issuers without a matching x5c,
            // the resolved public key.
            val trustMaterial = try {
                credential.verifiedIssuerTrustMaterial()
            } catch (e: IssuerTrustMaterialException) {
                throw ETSITrustListPolicyException(e.message ?: "Issuer trust material could not be extracted", e)
            }

            if (checkTokenStatus && credential is MdocsCredential) {
                credential.requireMatchingDocumentType()
            }
            // When the verifier selects the PID provider profile, resolve the credential in its issuance role.
            val policy = when {
                !checkTokenStatus -> this
                expectedEntityType == PID_PROVIDER && expectedServiceType == null -> copy(expectedServiceType = PID_ISSUANCE)
                expectedServiceType == PID_ISSUANCE && expectedEntityType == null -> copy(expectedEntityType = PID_PROVIDER)
                else -> this
            }

            // Look up an injected TrustRegistryServiceResolver (e.g. provided by the enterprise verifier)
            val injectedResolver =
                context.getService<TrustRegistryServiceResolver>(PolicyServiceKey.TRUST_REGISTRY_RESOLVER)

            // Determine resolution mode (in order of precedence)
            return when {
                // 1. Remote service mode (explicit URL takes precedence)
                trustRegistryUrl != null -> {
                    log.debug { "Using remote trust registry" }
                    policy.resolveViaRemoteService(trustMaterial, onVerifiedTrust)
                }

                // 2. Inline trust lists mode
                !trustLists.isNullOrEmpty() -> {
                    log.debug { "Using inline trust lists (${trustLists.size} sources)" }
                    policy.resolveViaInlineTrustLists(trustMaterial, onVerifiedTrust)
                }

                // 3. Injected resolver mode (supplied via PolicyExecutionContext by e.g. the enterprise verifier)
                injectedResolver != null -> {
                    log.debug { "Using injected trust registry service resolver" }
                    policy.resolveViaInjectedResolver(trustMaterial, injectedResolver, onVerifiedTrust)
                }

                // 4. No trust source configured
                else -> {
                    Result.failure(ETSITrustListPolicyException(
                        "No trust source configured. Provide either 'trustRegistryUrl', 'trustLists', " +
                        "or pass a TrustRegistryServiceResolver via PolicyExecutionContext."
                    ))
                }
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: ETSITrustListPolicyException) {
            // Return as-is — preserve the original message rather than re-wrapping.
            return Result.failure(e)
        } catch (e: Exception) {
            log.error { "ETSI Trust List policy verification failed (${e::class.simpleName})" }
            return Result.failure(ETSITrustListPolicyException(
                message = "Trust list verification failed: ${e.message}",
                cause = e
            ))
        }
    }

    // ---------------------------------------------------------------------------
    // Resolution Mode: Remote Service
    // ---------------------------------------------------------------------------

    private suspend fun resolveViaRemoteService(
        trustMaterial: IssuerTrustMaterial,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement> {
        val decision = when (trustMaterial) {
            is IssuerTrustMaterial.CertificateChain -> queryTrustRegistry(trustMaterial.pemChain, trustRegistryUrl!!)
            is IssuerTrustMaterial.PublicKey -> queryTrustRegistryByPublicKey(trustMaterial.jwk, trustRegistryUrl!!)
        }
        val issuerChain = (trustMaterial as? IssuerTrustMaterial.CertificateChain)?.pemChain.orEmpty()
        return evaluateCertificateDecision(decision, issuerChain, onVerifiedTrust) { chain ->
            queryTrustRegistry(chain, requireNotNull(trustRegistryUrl), PID_PROVIDER, PID_REVOCATION)
        }
    }

    // ---------------------------------------------------------------------------
    // Resolution Mode: Inline Trust Lists (JVM only - uses waltid-trust-registry lib)
    // ---------------------------------------------------------------------------

    private suspend fun resolveViaInlineTrustLists(
        trustMaterial: IssuerTrustMaterial,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement> {
        // This uses expect/actual to delegate to JVM implementation
        return ETSITrustListInlineResolver.resolveWithStatusSignerTrust(
            policy = this,
            certificateChain = (trustMaterial as? IssuerTrustMaterial.CertificateChain)?.pemChain.orEmpty(),
            publicKeyJwk = (trustMaterial as? IssuerTrustMaterial.PublicKey)?.jwk,
            onVerifiedTrust = onVerifiedTrust,
        )
    }

    // ---------------------------------------------------------------------------
    // Resolution Mode: Injected Resolver (supplied via PolicyExecutionContext)
    // ---------------------------------------------------------------------------

    private suspend fun resolveViaInjectedResolver(
        trustMaterial: IssuerTrustMaterial,
        resolver: TrustRegistryServiceResolver,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement> {
        val decision = when (trustMaterial) {
            is IssuerTrustMaterial.CertificateChain -> resolver.resolveCertificateChain(
                certificateChainPem = trustMaterial.pemChain,
                expectedEntityType = expectedEntityType,
                expectedServiceType = expectedServiceType
            )
            is IssuerTrustMaterial.PublicKey -> resolver.resolveByPublicKey(
                publicKeyJwk = trustMaterial.jwk,
                expectedEntityType = expectedEntityType,
                expectedServiceType = expectedServiceType
            )
        }
        val issuerChain = (trustMaterial as? IssuerTrustMaterial.CertificateChain)?.pemChain.orEmpty()
        return evaluateCertificateDecision(decision, issuerChain, onVerifiedTrust) { chain ->
            resolver.resolveCertificateChain(chain, PID_PROVIDER, PID_REVOCATION)
        }
    }

    // ---------------------------------------------------------------------------
    // Remote Service Query
    // ---------------------------------------------------------------------------

    private suspend fun queryTrustRegistry(
        certificateChain: List<String>, baseUrl: String,
        entityType: String? = expectedEntityType, serviceType: String? = expectedServiceType,
    ): TrustDecisionResponse {
        val url = "${baseUrl.trimEnd('/')}/trust-registry/resolve/certificate-chain"

        val response = sharedHttpClient.post(url) {
            contentType(ContentType.Application.Json)
            setBody(TrustResolveChainRequest(
                certificateChainPemOrDer = certificateChain,
                expectedEntityType = entityType,
                expectedServiceType = serviceType
            ))
        }

        if (!response.status.isSuccess()) {
            throw ETSITrustListPolicyException(
                "Trust registry returned HTTP ${response.status.value}: ${response.status.description}"
            )
        }

        return response.body()
    }

    private suspend fun queryTrustRegistryByPublicKey(jwk: String, baseUrl: String): TrustDecisionResponse {
        val url = "${baseUrl.trimEnd('/')}/trust-registry/resolve/public-key"

        val response = sharedHttpClient.post(url) {
            contentType(ContentType.Application.Json)
            setBody(TrustResolvePublicKeyRequest(
                publicKeyJwk = jwk,
                expectedEntityType = expectedEntityType,
                expectedServiceType = expectedServiceType
            ))
        }

        if (!response.status.isSuccess()) {
            throw ETSITrustListPolicyException(
                "Trust registry returned HTTP ${response.status.value}: ${response.status.description}"
            )
        }

        return response.body()
    }

    // ---------------------------------------------------------------------------
    // Decision Evaluation
    // ---------------------------------------------------------------------------

    internal fun evaluateCertificateDecision(
        decision: TrustDecisionResponse,
        chain: List<String>,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
        resolveRevocation: suspend (List<String>) -> TrustDecisionResponse,
    ): Result<JsonElement> = evaluateDecision(decision).onSuccess {
        val requiresPidRevocation = when (decision.matchedService?.serviceType) {
            PID_ISSUANCE, PID_REVOCATION -> true
            null -> expectedEntityType == PID_PROVIDER || expectedServiceType == PID_ISSUANCE ||
                decision.matchedEntity?.entityType == PID_PROVIDER
            else -> expectedServiceType == PID_ISSUANCE
        }
        if (requiresPidRevocation) {
            val provider = if (chain.isNotEmpty()) decision.pidProviderEntry(PID_ISSUANCE) else null
            onVerifiedTrust(VerifiedStatusSignerTrust.PidProvider { statusChain, explicitAnchor ->
                // An incomplete PID decision still requires role authorization and cannot supply same-CA trust.
                if (provider == null) return@PidProvider false
                val status = resolveRevocation(statusChain)
                evaluateDecision(status).isSuccess && status.pidProviderEntry(PID_REVOCATION) == provider &&
                    (explicitAnchor == null || status.evidence.singleOrNull { it.type == "PID_REVOCATION_CA" }?.value == explicitAnchor)
            })
        } else if (chain.size == 1) {
            decision.evidence.singleOrNull { it.type == DIRECT_ISSUING_CA }?.value?.let {
                onVerifiedTrust(VerifiedStatusSignerTrust.IssuingCa(it))
            }
        }
    }

    private data class PidProviderEntry(val sourceId: String, val entityId: String, val entry: String)

    private fun TrustDecisionResponse.pidProviderEntry(role: String): PidProviderEntry? {
        // An Annex D entry authorizes a signer only while its list is current.
        if (sourceFreshness != "FRESH" && sourceFreshness != "STALE") return null
        val source = matchedSource ?: return null
        val entity = matchedEntity ?: return null
        val service = matchedService ?: return null
        if (source.sourceFamily != "LOTE" || entity.entityType != PID_PROVIDER || service.serviceType != role ||
            source.sourceId != entity.sourceId || source.sourceId != service.sourceId || entity.entityId != service.entityId
        ) return null
        val entry = evidence.singleOrNull { it.type == "PID_PROVIDER_ENTRY" }?.value?.takeIf { it.isNotBlank() } ?: return null
        return PidProviderEntry(source.sourceId, entity.entityId, entry)
    }

    internal fun evaluateDecision(decision: TrustDecisionResponse): Result<JsonElement> {
        val authenticity = decision.sourceAssurance?.authenticityState
            ?: decision.authenticity
            ?: "UNKNOWN"

        if (authenticity == "FAILED") {
            return Result.failure(ETSITrustListPolicyException("Trust source authenticity validation failed"))
        }
        if (requireAuthenticated && authenticity != "AUTHENTICATED") {
            return Result.failure(ETSITrustListPolicyException(
                "Trust source is not authenticated (got: $authenticity)"
            ))
        }
        
        return when (decision.decision) {
            "TRUSTED" -> {
                if (decision.sourceFreshness == "STALE" && !allowStaleSource) {
                    Result.failure(ETSITrustListPolicyException(
                        "Trust source is stale (set allowStaleSource=true to allow)"
                    ))
                } else if (decision.sourceFreshness == "EXPIRED") {
                    Result.failure(ETSITrustListPolicyException(
                        "Trust source has expired"
                    ))
                } else {
                    Result.success(buildSuccessResult(decision))
                }
            }
            
            "STALE_SOURCE" -> {
                if (allowStaleSource) {
                    Result.success(buildSuccessResult(decision, warning = "Trust source is stale"))
                } else {
                    Result.failure(ETSITrustListPolicyException(
                        "Trust source is stale or expired"
                    ))
                }
            }
            
            "NOT_TRUSTED" -> {
                val reason = decision.evidence.firstOrNull()?.value ?: "Certificate not found in trust list"
                Result.failure(ETSITrustListPolicyException(
                    "Certificate not trusted: $reason"
                ))
            }
            
            "MULTIPLE_MATCHES" -> {
                Result.failure(ETSITrustListPolicyException(
                    "Ambiguous trust: certificate matches multiple entities"
                ))
            }
            
            "UNSUPPORTED_SOURCE", "PROCESSING_ERROR", "UNKNOWN" -> {
                val reason = decision.evidence.firstOrNull()?.value ?: decision.decision
                Result.failure(ETSITrustListPolicyException(
                    "Trust registry error: $reason"
                ))
            }
            
            else -> {
                Result.failure(ETSITrustListPolicyException(
                    "Unknown trust decision: ${decision.decision}"
                ))
            }
        }
    }

    private fun buildSuccessResult(decision: TrustDecisionResponse, warning: String? = null): JsonElement {
        return buildJsonObject {
            put("trusted", JsonPrimitive(true))
            put("decision", JsonPrimitive(decision.decision))
            decision.matchedEntity?.let { entity ->
                put("matchedEntity", buildJsonObject {
                    put("entityId", JsonPrimitive(entity.entityId))
                    put("entityType", JsonPrimitive(entity.entityType))
                    put("legalName", JsonPrimitive(entity.legalName))
                    entity.country?.let { put("country", JsonPrimitive(it)) }
                })
            }
            decision.matchedService?.let { service ->
                put("matchedService", buildJsonObject {
                    put("serviceId", JsonPrimitive(service.serviceId))
                    put("serviceType", JsonPrimitive(service.serviceType))
                    put("status", JsonPrimitive(service.status))
                })
            }
            decision.matchedSource?.let { source ->
                put("matchedSource", buildJsonObject {
                    put("sourceId", JsonPrimitive(source.sourceId))
                    put("sourceFamily", JsonPrimitive(source.sourceFamily))
                    put("displayName", JsonPrimitive(source.displayName))
                })
            }
            put("sourceFreshness", JsonPrimitive(decision.sourceFreshness))
            put("authenticity", JsonPrimitive(
                decision.sourceAssurance?.authenticityState
                    ?: decision.authenticity
                    ?: "UNKNOWN"
            ))
            if (decision.warnings.isNotEmpty() || warning != null) {
                put("warnings", buildJsonArray {
                    warning?.let { add(JsonPrimitive(it)) }
                    decision.warnings.forEach { add(JsonPrimitive(it)) }
                })
            }
        }
    }

    // ---------------------------------------------------------------------------
    // DTOs (public for TrustRegistryServiceResolver interface)
    // ---------------------------------------------------------------------------

    @Serializable
    data class TrustResolveRequest(
        val certificatePemOrDer: String? = null,
        val certificateSha256Hex: String? = null,
        val instant: String? = null,
        val expectedEntityType: String? = null,
        val expectedServiceType: String? = null
    )

    @Serializable
    data class TrustResolveChainRequest(
        val certificateChainPemOrDer: List<String>,
        val instant: String? = null,
        val expectedEntityType: String? = null,
        val expectedServiceType: String? = null
    )

    @Serializable
    data class TrustResolvePublicKeyRequest(
        val publicKeyJwk: String,
        val instant: String? = null,
        val expectedEntityType: String? = null,
        val expectedServiceType: String? = null
    )

    @Serializable
    data class TrustDecisionResponse(
        val decision: String,
        val sourceFreshness: String = "UNKNOWN",
        /** Legacy flat field returned by older trust-registry services. */
        val authenticity: String? = null,
        val sourceAssurance: SourceAssuranceDto? = null,
        val matchedSource: MatchedSourceDto? = null,
        val matchedEntity: MatchedEntityDto? = null,
        val matchedService: MatchedServiceDto? = null,
        val evidence: List<TrustEvidenceDto> = emptyList(),
        val warnings: List<String> = emptyList()
    )

    @Serializable
    data class SourceAssuranceDto(
        val signatureStatus: String = "NOT_CHECKED",
        val signerTrust: String = "NOT_EVALUATED",
        val authenticityState: String = "UNKNOWN",
        val acceptancePolicy: String = "REQUIRE_AUTHENTICATED",
        val accepted: Boolean = false,
        val details: String? = null
    )

    @Serializable
    data class MatchedSourceDto(
        val sourceId: String,
        val sourceFamily: String,
        val displayName: String,
        val sourceUrl: String? = null,
        val territory: String? = null
    )

    @Serializable
    data class MatchedEntityDto(
        val entityId: String,
        val sourceId: String,
        val entityType: String,
        val legalName: String,
        val tradeName: String? = null,
        val country: String? = null
    )

    @Serializable
    data class MatchedServiceDto(
        val serviceId: String,
        val sourceId: String,
        val entityId: String,
        val serviceType: String,
        val status: String
    )

    @Serializable
    data class TrustEvidenceDto(
        val type: String,
        val value: String
    )

    companion object {
        internal const val PID_PROVIDER = "PID_PROVIDER"
        internal const val PID_ISSUANCE = "http://uri.etsi.org/19602/SvcType/PID/Issuance"
        internal const val PID_REVOCATION = "http://uri.etsi.org/19602/SvcType/PID/Revocation"
        internal const val DIRECT_ISSUING_CA = "DIRECT_ISSUING_CA"

        /**
         * Shared HTTP client for remote trust-registry queries.
         * Reused across calls to avoid repeated TLS setup overhead.
         * Timeout values are chosen to bound worst-case latency per certificate lookup.
         */
        private val sharedHttpClient: HttpClient by lazy {
            HttpClient {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true })
                }
                install(HttpTimeout) {
                    connectTimeoutMillis = 5_000
                    requestTimeoutMillis = 10_000
                    socketTimeoutMillis = 10_000
                }
            }
        }
    }
}

/**
 * Bridges [ETSITrustListPolicy] to an external (typically enterprise-backed) trust
 * registry service without requiring the policy to depend on enterprise code.
 *
 * Callers of the verification pipeline (e.g. an enterprise verifier) supply an
 * implementation per request through [PolicyExecutionContext] under the
 * [PolicyServiceKey.TRUST_REGISTRY_RESOLVER] key; [ETSITrustListPolicy] looks it up
 * and invokes [resolveCertificateChain] when neither `trustRegistryUrl` nor `trustLists`
 * is configured on the policy itself.
 */
interface TrustRegistryServiceResolver {
    suspend fun resolveCertificateChain(
        certificateChainPem: List<String>,
        expectedEntityType: String?,
        expectedServiceType: String?
    ): ETSITrustListPolicy.TrustDecisionResponse

    /**
     * Resolves trust for an issuer identified only by its public key JWK — no certificate
     * chain is available (e.g. a DID-based issuer registered in the trust list by public
     * key alone, per ETSI TS 119 602).
     */
    suspend fun resolveByPublicKey(
        publicKeyJwk: String,
        expectedEntityType: String?,
        expectedServiceType: String?
    ): ETSITrustListPolicy.TrustDecisionResponse
}

/**
 * Exception thrown when ETSI Trust List policy verification fails.
 */
class ETSITrustListPolicyException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Inline trust list resolution - uses expect/actual for platform-specific implementation.
 * JVM uses waltid-trust-registry library; other platforms throw UnsupportedOperationException.
 */
expect object ETSITrustListInlineResolver {
    suspend fun resolve(
        certificateChain: List<String>,
        trustLists: List<String>,
        expectedEntityType: String?,
        expectedServiceType: String?,
        allowStaleSource: Boolean,
        requireAuthenticated: Boolean,
        validateSignatures: Boolean,
        trustedSourceSignerCertificates: List<String>,
        publicKeyJwk: String? = null
    ): Result<JsonElement>

    internal suspend fun resolveWithStatusSignerTrust(
        policy: ETSITrustListPolicy,
        certificateChain: List<String>,
        publicKeyJwk: String?,
        onVerifiedTrust: (VerifiedStatusSignerTrust) -> Unit,
    ): Result<JsonElement>
}

/**
 * Certificate chain validation - uses waltid-x509 library for PKIX path validation.
 * Validates that the leaf certificate chains up to the trusted certificate.
 * 
 * @param certificateChain List of PEM-encoded certificates
 * @param trustedIndex Index of the trusted certificate in the chain
 * @return Pair of (isValid, errorMessage)
 */
@Deprecated("Why trust some parts in the Chain? Not tested, never used")
expect fun validateCertificateChainToIndex(
    certificateChain: List<String>,
    trustedIndex: Int
): Pair<Boolean, String?>
