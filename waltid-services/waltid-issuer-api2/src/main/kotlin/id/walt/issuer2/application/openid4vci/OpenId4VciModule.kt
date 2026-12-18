package id.walt.issuer2.application.openid4vci

import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.attestation.*
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.RequestEngineConfiguration
import id.walt.openid4vci.proofs.attestation.*
import id.walt.crypto.keys.KeyManager
import id.walt.crypto.keys.tse.TSEKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.supportsJwsAlgorithm
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.migration.v1.V1KeyMigration
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.issuer2.config.CredentialEncryptionKeyConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.config.issuer2MdocValidityPolicy
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.handlers.credential.MdocCredentialHandler
import id.walt.openid4vci.handlers.credential.SdJwtVcCredentialHandler
import id.walt.openid4vci.handlers.credential.SdJwtVcMetadataResolver
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.openid4vci.clientauth.attestation.challenge.JwtAttestationChallengeService
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceConfig
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationMethod
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.core.OAuth2ProviderConfig
import id.walt.openid4vci.core.PushedAuthorizationConfig
import id.walt.openid4vci.resolvers.RegisteredRedirectUri
import id.walt.openid4vci.core.buildOAuth2Provider
import id.walt.openid4vci.dpop.DefaultDPoPProofVerifier
import id.walt.openid4vci.handlers.endpoints.authorization.AuthorizationEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandlers
import id.walt.openid4vci.preauthorized.DefaultPreAuthorizedCodeIssuer
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssuer
import id.walt.openid4vci.proofs.CredentialNonceService
import id.walt.openid4vci.proofs.CredentialProofVerifier
import id.walt.openid4vci.proofs.DefaultCredentialProofVerifier
import id.walt.openid4vci.proofs.JwtCredentialNonceService
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.tokens.jwt.*
import id.walt.openid4vci.tokens.jwt.access.JwtAccessTokenIssuer
import id.walt.openid4vci.tokens.jwt.access.JwtAccessTokenVerifier
import id.walt.openid4vci.tokens.jwt.refresh.JwtRefreshTokenIssuer
import id.walt.openid4vci.tokens.jwt.refresh.JwtRefreshTokenVerifier
import id.walt.openid4vci.validation.DefaultAccessTokenRequestValidator
import id.walt.openid4vci.validation.DefaultAuthorizationRequestValidator
import id.walt.openid4vci.validation.DefaultCredentialRequestValidator
import id.walt.openid4vci.pkce.PkceServiceConfig
import id.walt.trust.decision.HttpTrustDecisionEvaluator
import id.walt.trust.decision.TrustDecisionEvaluator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds

data class OpenId4VciModule(
    val oauth2Provider: OAuth2Provider,
    val preAuthorizedCodeIssuer: PreAuthorizedCodeIssuer,
    val credentialNonceService: CredentialNonceService,
    /** Crypto2 token signing key, or `null` when the configured token key is not crypto2-capable. */
    val crypto2TokenSigningKey: Crypto2JwtSigningKey?,
    val keyAttestation: KeyAttestationVerificationOptions? = null,
    val attestationChallengeService: AttestationChallengeService? = null,
    val pkceServiceConfig: PkceServiceConfig = PkceServiceConfig(),
) {

    companion object {
        private val statusResolver = HttpAttestationStatusResolver(
            WebDataFetcher(
                WebDataFetcherId.OPENID4VCI_ATTESTATION_STATUS,
                WebDataFetchingConfiguration(
                    maxResponseBytes = HttpAttestationStatusResolver.MAXIMUM_RESPONSE_BYTES,
                    engine = RequestEngineConfiguration(followRedirects = false),
                ),
            ),
        )
        fun create(
            config: Issuer2ServiceConfig,
            authorizationCodeRepository: AuthorizationCodeRepository,
            preAuthorizedCodeRepository: PreAuthorizedCodeRepository,
            parRepository: PARRepository,
            refreshTokenRepository: RefreshTokenRepository,
            metadataResolver: SdJwtVcMetadataResolver,
            keyAttestationKeyResolver: KeyAttestationKeyReferenceResolver? = null,
        ): OpenId4VciModule = create(
            config, authorizationCodeRepository, preAuthorizedCodeRepository, parRepository,
            refreshTokenRepository, metadataResolver, keyAttestationKeyResolver, InMemoryProofReplayRepository(),
        )

        fun create(
            config: Issuer2ServiceConfig,
            authorizationCodeRepository: AuthorizationCodeRepository,
            preAuthorizedCodeRepository: PreAuthorizedCodeRepository,
            parRepository: PARRepository,
            refreshTokenRepository: RefreshTokenRepository,
            metadataResolver: SdJwtVcMetadataResolver,
            keyAttestationKeyResolver: KeyAttestationKeyReferenceResolver? = null,
            proofReplayRepository: ProofReplayRepository,
        ): OpenId4VciModule = create(
            config = config,
            authorizationCodeRepository = authorizationCodeRepository,
            preAuthorizedCodeRepository = preAuthorizedCodeRepository,
            parRepository = parRepository,
            refreshTokenRepository = refreshTokenRepository,
            keyAttestationKeyResolver = keyAttestationKeyResolver,
            credentialProofVerifier = DefaultCredentialProofVerifier(),
            proofReplayRepository = proofReplayRepository,
            metadataResolver = metadataResolver,
        )

        internal fun create(
            config: Issuer2ServiceConfig,
            authorizationCodeRepository: AuthorizationCodeRepository,
            preAuthorizedCodeRepository: PreAuthorizedCodeRepository,
            parRepository: PARRepository,
            refreshTokenRepository: RefreshTokenRepository,
            keyAttestationKeyResolver: KeyAttestationKeyReferenceResolver?,
            credentialProofVerifier: CredentialProofVerifier,
            metadataResolver: SdJwtVcMetadataResolver,
            proofReplayRepository: ProofReplayRepository = InMemoryProofReplayRepository(),
        ): OpenId4VciModule {
            val crypto2TokenKey = resolveCrypto2TokenKey(config)
            // Built once: for a Vault-backed key it verifies in process, from the record's public key.
            val crypto2TokenVerificationKey = crypto2TokenKey?.let { runBlocking { VaultTransitTokenKey.verificationKey(it) } }
            val signingKeyResolver = JwtSigningKeyResolver {
                KeyManager.resolveSerializedKey(config.ciTokenKey)
            }
            val verificationKeyResolver = JwtVerificationKeyResolver {
                KeyManager.resolveSerializedKey(config.ciTokenKey)
            }
            val preAuthorizedCodeIssuer = DefaultPreAuthorizedCodeIssuer(
                repository = preAuthorizedCodeRepository,
                anonymousAccessSupported = config.supportsPreAuthAnonymous(),
            )
            val credentialNonceService = crypto2TokenKey?.let { signingKey ->
                JwtCredentialNonceService.crypto2(
                    signingKeyResolver = Crypto2JwtSigningKeyResolver { signingKey },
                    verificationKeyResolver = Crypto2JwtVerificationKeyResolver { checkNotNull(crypto2TokenVerificationKey) },
                )
            } ?: JwtCredentialNonceService(
                signingKeyResolver = signingKeyResolver,
                verificationKeyResolver = verificationKeyResolver,
            )

            val attestationChallengeService = config.attestationChallengeConfig()?.let { challenge ->
                crypto2TokenKey?.let { signingKey ->
                    JwtAttestationChallengeService.crypto2(
                        signingKeyResolver = Crypto2JwtSigningKeyResolver { signingKey },
                        verificationKeyResolver = Crypto2JwtVerificationKeyResolver { checkNotNull(crypto2TokenVerificationKey) },
                        challengeLifetime = challenge.lifetimeSeconds.seconds,
                    )
                } ?: JwtAttestationChallengeService(
                    signingKeyResolver = signingKeyResolver,
                    verificationKeyResolver = verificationKeyResolver,
                    challengeLifetime = challenge.lifetimeSeconds.seconds,
                )
            }

            val accessTokenIssuer = crypto2TokenKey?.let { signingKey ->
                JwtAccessTokenIssuer.crypto2(Crypto2JwtSigningKeyResolver { signingKey })
            } ?: JwtAccessTokenIssuer(signingKeyResolver)
            val accessTokenVerifier = crypto2TokenVerificationKey?.let { verificationKey ->
                JwtAccessTokenVerifier.crypto2(Crypto2JwtVerificationKeyResolver { verificationKey })
            } ?: JwtAccessTokenVerifier(verificationKeyResolver)
            val refreshTokenIssuer = crypto2TokenKey?.let { signingKey ->
                JwtRefreshTokenIssuer.crypto2(Crypto2JwtSigningKeyResolver { signingKey })
            } ?: JwtRefreshTokenIssuer(signingKeyResolver)
            val refreshTokenVerifier = crypto2TokenVerificationKey?.let { verificationKey ->
                JwtRefreshTokenVerifier.crypto2(Crypto2JwtVerificationKeyResolver { verificationKey })
            } ?: JwtRefreshTokenVerifier(verificationKeyResolver)
            val attestationTrustEvaluator = createAttestationTrustEvaluator(config)
            val pkceServiceConfig = PkceServiceConfig(requirePkce = { config.requirePkce })
            val validatedCallbacks = config.registeredParErrorCallbacks.toMap()
            val provider = buildOAuth2Provider(
                OAuth2ProviderConfig(

                    attestationStatusResolver = statusResolver,
                    authorizationServerIssuer = config.openId4VciBaseUrl(),
                    pkceServiceConfig = pkceServiceConfig,
                    authorizationCodeConfig = AuthorizationCodeConfig { config.authorizationCodeLifetimeSeconds },
                    authorizationRequestValidator = DefaultAuthorizationRequestValidator(),
                    authorizationEndpointHandlers = AuthorizationEndpointHandlers(),
                    tokenEndpointHandlers = TokenEndpointHandlers(),
                    credentialEndpointHandlers = CredentialEndpointHandlers().apply {
                        register(
                            CredentialFormat.MSO_MDOC,
                            MdocCredentialHandler(roundValidityToTwelveHours = issuer2MdocValidityPolicy.roundTimestampFunctions),
                        )
                        register(CredentialFormat.SD_JWT_VC, SdJwtVcCredentialHandler(roundGeneratedTimeClaims = true, metadataResolver = metadataResolver))
                    },

                    accessTokenRequestValidator = DefaultAccessTokenRequestValidator(),
                    credentialRequestValidator = DefaultCredentialRequestValidator(),
                    credentialProofVerifier = credentialProofVerifier,

                    authorizationCodeRepository = authorizationCodeRepository,
                    preAuthorizedCodeRepository = preAuthorizedCodeRepository,
                    refreshTokenRepository = refreshTokenRepository,

                    pushedAuthorizationConfig = PushedAuthorizationConfig(
                        repository = parRepository,
                        registeredRedirectUriResolver = { clientId ->
                            // A revoked registration must stop working even during an existing error login.
                            validatedCallbacks[clientId]
                                ?.takeIf { it == config.registeredParErrorCallbacks[clientId] }
                                ?.let { RegisteredRedirectUri(it, config.openId4VciBaseUrl()) }
                        },
                        enforcePushedAuthorizationRequests = { config.enforcePushedAuthorizationRequests },
                    ),
                    clientAuthenticationServiceConfig = createClientAuthenticationServiceConfig(
                        config, attestationChallengeService, attestationTrustEvaluator, proofReplayRepository,
                    ),
                    credentialRequestDecryptor = config.credentialEncryptionKey
                        ?.let(CredentialEncryptionKeyConfig::requestDecryptor),


                    accessTokenIssuer = accessTokenIssuer,
                    accessTokenVerifier = accessTokenVerifier,
                    dpopProofVerifier = DefaultDPoPProofVerifier(proofReplayRepository),
                    requireDpop = { config.requireDpop },

                    refreshTokenIssuer = refreshTokenIssuer,
                    refreshTokenVerifier = refreshTokenVerifier,

                    preAuthorizedCodeIssuer = preAuthorizedCodeIssuer,
                )
            )

            return OpenId4VciModule(
                oauth2Provider = provider,
                pkceServiceConfig = pkceServiceConfig,
                preAuthorizedCodeIssuer = preAuthorizedCodeIssuer,
                credentialNonceService = credentialNonceService,
                crypto2TokenSigningKey = crypto2TokenKey,
                attestationChallengeService = attestationChallengeService,
                keyAttestation = runBlocking {
                    config.keyAttestationConfig?.toVerificationOptions(
                        keyAttestationKeyResolver, statusResolver, attestationTrustEvaluator,
                    ).also {
                        (config.keyAttestationConfig?.verificationMethod as? KeyAttestationVerificationMethod.KeyReference)?.let { method ->
                            require(requireNotNull(keyAttestationKeyResolver).resolve(method.reference).isNotEmpty()) {
                                "Configured key attestation verification key is unavailable"
                            }
                        }
                    }
                },
            )
        }

        private fun createClientAuthenticationServiceConfig(
            config: Issuer2ServiceConfig,
            challengeService: AttestationChallengeService?,
            trustEvaluator: TrustDecisionEvaluator?,
            proofReplayRepository: ProofReplayRepository,
        ): ClientAuthenticationServiceConfig {
            val clientAuthenticationConfig = config.clientAuthenticationConfig
                ?: return ClientAuthenticationServiceConfig()
            return runBlocking {
                clientAuthenticationConfig.toClientAuthenticationServiceConfig(
                    proofReplayRepository = proofReplayRepository,
                    challengeService = challengeService,
                    statusResolver = statusResolver,
                    trustEvaluator = trustEvaluator,
                )
            }
        }

        /**
         * The evaluator for the `x509-trust-registry` attestation methods, from `attestationTrustResolver`.
         * Fails startup when such a method is configured without a resolver.
         */
        internal fun createAttestationTrustEvaluator(config: Issuer2ServiceConfig): TrustDecisionEvaluator? {
            val resolver = config.attestationTrustResolver
            val registryMethods = listOfNotNull(
                "client attestation".takeIf {
                    config.clientAttestationConfig()?.verificationMethod is ClientAttestationVerificationMethod.X509TrustRegistry
                },
                "key attestation".takeIf {
                    config.keyAttestationConfig?.verificationMethod is KeyAttestationVerificationMethod.X509TrustRegistry
                },
            )
            require(resolver != null || registryMethods.isEmpty()) {
                "${registryMethods.joinToString(" and ")} uses x509-trust-registry, which requires attestationTrustResolver"
            }
            return resolver?.let { HttpTrustDecisionEvaluator(it.resolveCertificateChainUrl) { it.headers } }
        }

        internal fun resolveCrypto2TokenKey(config: Issuer2ServiceConfig): Crypto2JwtSigningKey? = runBlocking {
            val serializedObject = Json.parseToJsonElement(config.ciTokenKey).jsonObject
            val vaultTransit = VaultTransitTokenKey.applies(serializedObject)
            if (config.ciTokenStoredKey == null && serializedObject["type"]?.jsonPrimitive?.content != "jwk" && !vaultTransit) {
                return@runBlocking null
            }
            val legacyKey = KeyManager.resolveSerializedKey(serializedObject)
            // A pinned `tse` token key becomes a Vault-backed crypto2 key; see VaultTransitTokenKey.
            val vaultTokenKey = (legacyKey as? TSEKey)?.takeIf { vaultTransit }
                ?.let { VaultTransitTokenKey.from(it, serializedObject) }
            val runtime = CryptoRuntime(defaultSoftwareKeyProviders(), listOfNotNull(vaultTokenKey?.provider))
            val stored = config.ciTokenStoredKey?.let(StoredKeyCodec::decodeFromString)
                ?: vaultTokenKey?.storedKey(legacyKey as TSEKey, tokenKeyUsages)
                ?: V1KeyMigration().migrate(
                    recordId = KeyId(legacyKey.getKeyId()),
                    serialized = serializedObject,
                    usages = tokenKeyUsages,
                )
            require(stored.usages == tokenKeyUsages) {
                "Configured crypto2 token key usages must be exactly $tokenKeyUsages"
            }
            val key = runtime.restore(stored)
            val algorithm = JwsAlgorithm.parse(legacyKey.keyType.jwsAlg)
            require(key.usages == tokenKeyUsages) {
                "Configured crypto2 token key usages must be exactly $tokenKeyUsages"
            }
            require(key.capabilities.signer != null && key.capabilities.verifier != null) {
                "Configured crypto2 token key must support signing and verification"
            }
            require(key.id.value == legacyKey.getKeyId()) { "Configured crypto2 token key ID does not match legacy token key" }
            require(key.spec.supportsJwsAlgorithm(algorithm)) { "Configured crypto2 token key algorithm does not match legacy token key" }
            val legacyPublicJwk = EncodedKey.Jwk(
                BinaryData(Json.encodeToString(legacyKey.getPublicKey().exportJWKObject()).encodeToByteArray()),
                privateMaterial = false,
            )
            val crypto2PublicJwk = requireNotNull(key.capabilities.publicKeyExporter) {
                "Configured crypto2 token key does not export public material"
            }.exportPublicKey().toPublicJwk(key.spec)
            require(Jwk.sha256Thumbprint(legacyPublicJwk) == Jwk.sha256Thumbprint(crypto2PublicJwk)) {
                "Configured crypto2 token key does not match legacy token key"
            }
            Crypto2JwtSigningKey(key, algorithm, legacyKey.getKeyId())
        }

        private val tokenKeyUsages = setOf(KeyUsage.SIGN, KeyUsage.VERIFY)
    }
}
