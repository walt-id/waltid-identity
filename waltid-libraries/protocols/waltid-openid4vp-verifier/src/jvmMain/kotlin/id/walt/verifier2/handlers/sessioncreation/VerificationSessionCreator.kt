package id.walt.verifier2.handlers.sessioncreation

import id.walt.cose.*
import id.walt.crypto.keys.DirectSerializedKey
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto.utils.JsonUtils.toJsonElement
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto2.serialization.StoredKeyCodec
import id.walt.dcql.models.CredentialFormat
import id.walt.iso18013.annexc.AnnexC
import id.walt.iso18013.annexc.AnnexCTranscriptBuilder
import id.walt.iso18013.annexc.protocol.AnnexCRequestResponse
import id.walt.mdoc.encoding.ByteStringWrapper
import id.walt.mdoc.objects.dcapi.DCAPIEncryptionInfo
import id.walt.mdoc.objects.deviceretrieval.DeviceRequest
import id.walt.mdoc.objects.deviceretrieval.DeviceRequestInfo
import id.walt.mdoc.objects.deviceretrieval.ReaderAuthenticationPayloads
import id.walt.mdoc.objects.deviceretrieval.UseCase
import id.walt.openid4vp.clientidprefix.ClientIdPrefix
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.CredentialSignaturePolicy
import id.walt.policies2.vp.policies.*
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.authorization.RequestUriHttpMethod
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.models.openid.OpenID4VPResponseType
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.verifier.openid.transactiondata.validateRequestTransactionData
import id.walt.verifier.openid.transactiondata.validateRequestTransactionDataStructure
import id.walt.verifier2.data.*
import id.walt.verifier2.handlers.authrequest.Verifier2RequestObjectKid
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.uuid.Uuid
import id.walt.crypto2.keys.Key as Crypto2Key

@OptIn(ExperimentalSerializationApi::class)
/**
 * The OpenID4VP `redirect_uri` Client Identifier Prefix.
 *
 * Taken from the shared [ClientIdPrefix] vocabulary rather than restated. This module used to keep
 * its own copy on the grounds that `waltid-openid4vp-clientidprefix` was wallet-only and a module
 * dependency was too high a price for one string literal. That module also owns the canonical
 * `x509_hash` derivation ([X509Hash.hashOfCertificate]), which the verifier needs in order to
 * produce and validate its own `client_id`, so the dependency now carries real weight and the
 * duplicate literal has no justification left.
 */
private val REDIRECT_URI_CLIENT_ID_PREFIX = ClientIdPrefix.REDIRECT_URI.value

class AuthorizationRequestSigningException(cause: Exception) :
    IllegalStateException("Failed to sign authorization request", cause)

object VerificationSessionCreator {

    private val log = KotlinLogging.logger { }
    private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    /** Fully specified COSE algorithm identifier for Ed25519 (IANA COSE Algorithms). */
    private const val FULLY_SPECIFIED_ED25519 = -50

    private fun defaultVpPolicies() = VPPolicyList(
        jwtVcJson = VPVerificationPolicyManager.defaultJwtVcJsonPolicies,
        dcSdJwt = VPVerificationPolicyManager.defaultDcSdJwtPolicies,
        msoMdoc = VPVerificationPolicyManager.defaultMsoMdocPolicies
    )

    @Suppress("DEPRECATION")
    private fun VPPolicyList.withMandatoryTransactionDataPolicies(formats: Set<CredentialFormat>): VPPolicyList = copy(
        dcSdJwt = dcSdJwt.withPolicyIfMissing(
            shouldInclude = CredentialFormat.DC_SD_JWT in formats,
            policy = TransactionDataHashCheckSdJwtVPPolicy(),
            equivalentPolicyIds = setOf(TransactionDataHashesVPPolicy.ID),
        ),
        msoMdoc = msoMdoc.withPolicyIfMissing(
            shouldInclude = CredentialFormat.MSO_MDOC in formats,
            policy = TransactionDataMdocVpPolicy(),
        ),
    )

    private fun <Policy : VPPolicy2> List<Policy>.withPolicyIfMissing(
        shouldInclude: Boolean,
        policy: Policy,
        equivalentPolicyIds: Set<String> = emptySet(),
    ): List<Policy> =
        if (!shouldInclude || any { it.id == policy.id || it.id in equivalentPolicyIds }) this else this + policy

    private suspend fun getKid(clientId: String?, key: VerifierSigningKey): String = when (key) {
        is VerifierSigningKey.Legacy -> Verifier2RequestObjectKid.forClient(clientId, key.key)
        is VerifierSigningKey.Crypto2 -> Verifier2RequestObjectKid.forClient(clientId, key.key)
    }

    @Deprecated("Use the crypto2 Key overload with explicit JWS and COSE algorithms for signed sessions")
    suspend fun createVerificationSession(
        setup: VerificationSessionSetup,
        clientId: String?,
        clientMetadata: ClientMetadata? = null,
        urlPrefix: String?,
        urlHost: String,
        key: Key? = null,
        x5c: List<String>? = null,
        typeRegistry: TransactionDataTypeRegistry? = null,
        retention: Duration? = null,
    ): Verification2Session = createVerificationSessionInternal(
        setup = setup,
        clientId = clientId,
        clientMetadata = clientMetadata,
        urlPrefix = urlPrefix,
        urlHost = urlHost,
        key = key,
        x5c = x5c,
        retention = retention,
        crypto2Key = null,
        crypto2JwsAlgorithm = null,
        crypto2CoseAlgorithm = null,
        signingKeyReference = null,
        typeRegistry = typeRegistry,
    )

    suspend fun createVerificationSession(
        setup: VerificationSessionSetup,
        clientId: String?,
        clientMetadata: ClientMetadata? = null,
        urlPrefix: String?,
        urlHost: String,
        key: Crypto2Key,
        x5c: List<String>? = null,
        jwsAlgorithm: JwsAlgorithm,
        coseAlgorithm: Int,
        signingKeyReference: String? = null,
        typeRegistry: TransactionDataTypeRegistry? = null,
        retention: Duration? = null,
    ): Verification2Session = createVerificationSessionInternal(
        setup = setup,
        clientId = clientId,
        clientMetadata = clientMetadata,
        urlPrefix = urlPrefix,
        urlHost = urlHost,
        key = null,
        x5c = x5c,
        crypto2Key = key,
        crypto2JwsAlgorithm = jwsAlgorithm,
        crypto2CoseAlgorithm = coseAlgorithm,
        signingKeyReference = signingKeyReference,
        typeRegistry = typeRegistry,
        retention = retention,
    )

    private suspend fun createVerificationSessionInternal(
        setup: VerificationSessionSetup,

        clientId: String?,
        clientMetadata: ClientMetadata?,

        /** Is used to build request URL and response URL */
        urlPrefix: String?,

        /**
         * Is used to build bootstrap- & authorizationRequestUrl
         * for DC API: origin
         * */
        urlHost: String,

        // Both are required for signed requests:
        key: Key?,
        x5c: List<String>?,
        crypto2Key: Crypto2Key?,
        crypto2JwsAlgorithm: JwsAlgorithm?,
        crypto2CoseAlgorithm: Int?,
        signingKeyReference: String?,
        typeRegistry: TransactionDataTypeRegistry?,
        /** Verifier-level retention, overridden by the request and ignored when it is not finite. */
        retention: Duration? = null,
    ): Verification2Session {
        require(setup !is ExternalReaderFlowSetup) { "Use proximity/device-response for external-reader submissions" }
        require(key == null || crypto2Key == null) { "Provide either a v1 or crypto2 verifier signing key" }
        val signingKey = crypto2Key?.let {
            VerifierSigningKey.Crypto2(
                key = it,
                jwsAlgorithm = requireNotNull(crypto2JwsAlgorithm) { "crypto2JwsAlgorithm is required" },
                coseAlgorithm = requireNotNull(crypto2CoseAlgorithm) { "crypto2CoseAlgorithm is required" },
            )
        } ?: key?.let(VerifierSigningKey::Legacy)
        val sessionId = setup.core.sessionId ?: Uuid.random().toString()

        val isAnnexC = setup is DcApiAnnexCFlowSetup
        val isSignedRequest = setup.core.signedRequest || setup.core.encryptedRequest
        val isEncryptedResponse = setup.core.encryptedResponse || isAnnexC
        val isDirectPost = setup is UrlBearingDeviceFlowSetup
        val isDcApi = setup is DcApiAnnexDFlowSetup || isAnnexC
        require(!setup.core.encryptedRequest || !isDcApi) {
            "encrypted_request requires request_uri_method=post and is not supported for DC API"
        }
        val isDcApiHaip = isDcApi && (setup is DcApiAnnexDFlowSetup && setup.haip)
        val openIdConfig = (setup as? OpenID4VP1FlowSetup)?.openid
        val responseType = openIdConfig?.responseType ?: OpenID4VPResponseType.VP_TOKEN
        val isSiop = responseType == OpenID4VPResponseType.VP_TOKEN_ID_TOKEN
        require(!isSiop || isDirectPost) { "SIOPv2 combined responses require an OpenID4VP same-device or cross-device flow" }
        val origins =
            if (setup is DcApiAnnexDFlowSetup) setup.expectedOrigins else if (setup is DcApiAnnexCFlowSetup) setup.expectedOrigins else null

        var ephemeralKey: JWKKey? = null
        var crypto2EphemeralKey: SoftwareKey? = null
        var crypto2EphemeralPublicJwk: EncodedKey.Jwk? = null

        if (isDcApi) {
            require(urlPrefix == null) { "URL prefix is not used for DC API" }
            require(!urlHost.startsWith("openid4vp://authorize")) { "URL Host has to be set to the DC API origin" }
        }

        require(isDirectPost || isDcApi || isAnnexC) { "No flow is selected" }
        val responseUri = when {
            isDcApi || isAnnexC -> null
            isDirectPost -> {
                requireNotNull(urlPrefix) { "urlPrefix is required for same-device and cross-device flows" }
                "$urlPrefix/$sessionId/response"
            }
            else -> throw IllegalStateException("No flow is selected")
        }
        val effectiveClientId = resolveEffectiveClientId(
            clientId = clientId,
            isSignedRequest = isSignedRequest,
            isDcApi = isDcApi,
            isAnnexC = isAnnexC,
            responseUri = responseUri,
        )
        requireConsistentX509HashClientId(effectiveClientId, x5c)
        val attestedClient = effectiveClientId?.startsWith("verifier_attestation:") == true
        require(!attestedClient || (isSignedRequest && setup.core.verifierAttestation != null)) {
            "verifier_attestation client_id requires a signed request and verifier_attestation JWT"
        }
        setup.core.verifierAttestation?.let { attestation ->
            require(attestedClient) { "verifier_attestation JWT requires the verifier_attestation client_id prefix" }
            CompactJws.decodeUnverified(attestation)
        }

        // Preserve OpenID4VP 1.0 algorithms while also advertising fully specified identifiers.
        val supportedJwsAlgorithms = JsonArray(
            JwsAlgorithm.entries
                .filterNot { it == JwsAlgorithm.ED448 }
                .map { JsonPrimitive(it.identifier) }
        )
        val defaultVpFormatsSupported = mapOf(
            "jwt_vc_json" to buildJsonObject {
                put("alg_values", supportedJwsAlgorithms)
            },
            "dc+sd-jwt" to buildJsonObject {
                put("sd-jwt_alg_values", supportedJwsAlgorithms)
                put("kb-jwt_alg_values", supportedJwsAlgorithms)
            },
            "mso_mdoc" to buildJsonObject {
                // Advertise both the legacy and the fully specified COSE identifiers, plus EdDSA
                // device authentication (-19 is not used; -50 is fully specified Ed25519).
                put(
                    "issuerauth_alg_values",
                    JsonArray(
                        listOf(Cose.Algorithm.ES256, Cose.Algorithm.ESP256, FULLY_SPECIFIED_ED25519)
                            .map { it.toJsonElement() },
                    ),
                )
                put(
                    "deviceauth_alg_values",
                    JsonArray(
                        listOf(
                            Cose.Algorithm.ES256,
                            Cose.Algorithm.ESP256,
                            Cose.Algorithm.EdDSA,
                            FULLY_SPECIFIED_ED25519,
                        ).map { it.toJsonElement() },
                    ),
                )
            },
        )

        val registeredEncryptionJwk = clientMetadata.takePrivateEncJwk()
            .takeIf { isPreRegisteredVerifierClientId(effectiveClientId) }

        val effectiveClientMetadata = (if (isEncryptedResponse) {
            val keyType = KeyType.secp256r1

            if (isDcApiHaip) {
                // HAIP mandates P-256 (secp256r1)
                require(keyType == KeyType.secp256r1) { "HAIP profile requires P-256 keys" }
            }

            val encryptionJwks = if (registeredEncryptionJwk != null) {
                importRegisteredEncryptionKey(registeredEncryptionJwk, sessionId).also { imported ->
                    ephemeralKey = imported.legacyKey
                    crypto2EphemeralKey = imported.crypto2Key
                    crypto2EphemeralPublicJwk = imported.publicJwk
                }.jwks
            } else {
                crypto2EphemeralKey = crypto2Runtime.generateSoftwareKey(
                    GenerateSoftwareKeyRequest(
                        id = KeyId("response-encryption-$sessionId"),
                        spec = KeySpec.Ec(EcCurve.P256),
                        usages = setOf(KeyUsage.KEY_AGREEMENT),
                    )
                )
                crypto2EphemeralPublicJwk = crypto2EphemeralKey.capabilities.publicKeyExporter
                    ?.exportPublicKey() as? EncodedKey.Jwk
                    ?: error("Ephemeral response key does not export a public JWK")
                // Temporary dual-write for rolling compatibility with replicas that only understand v1 sessions.
                val privateJwk = crypto2EphemeralKey.capabilities.privateKeyExporter
                    ?.exportPrivateKey() as? EncodedKey.Jwk
                    ?: error("Ephemeral response key does not export its private JWK")
                val legacyJwk = JsonObject(
                    Jwk.parse(privateJwk) + mapOf(
                        "kid" to JsonPrimitive(crypto2EphemeralKey.id.value),
                        "alg" to JsonPrimitive("ECDH-ES"),
                        "use" to JsonPrimitive("enc"),
                    )
                )
                ephemeralKey = JWKKey.importJWK(legacyJwk.toString()).getOrThrow()

                val publicJwk = Jwk.parse(crypto2EphemeralPublicJwk)
                val encryptionKeyId = crypto2EphemeralKey.id.value
                ClientMetadata.Jwks(
                    listOf(
                        JsonObject(
                            publicJwk
                                .toMutableMap().apply {
                                    set("alg", JsonPrimitive("ECDH-ES"))
                                    set("use", JsonPrimitive("enc"))
                                    set("kid", JsonPrimitive(encryptionKeyId))
                                }
                        )
                    )
                )
            }

            val baseMetadata = clientMetadata ?: ClientMetadata()
            baseMetadata.copy(
                jwks = encryptionJwks,
                vpFormatsSupported = baseMetadata.vpFormatsSupported ?: defaultVpFormatsSupported,
                encryptedResponseEncValuesSupported = baseMetadata.encryptedResponseEncValuesSupported
                    ?: listOf("A128GCM", "A256GCM")
            )
        } else {
            val baseMetadata = clientMetadata ?: ClientMetadata()
            baseMetadata.copy(
                vpFormatsSupported = baseMetadata.vpFormatsSupported ?: defaultVpFormatsSupported
            )
        }).let { metadata ->
            if (isSiop) {
                metadata.copy(
                    subjectSyntaxTypesSupported = metadata.subjectSyntaxTypesSupported
                        ?: listOf("did", "urn:ietf:params:oauth:jwk-thumbprint"),
                    // The per-flow openid block wins over service-wide client metadata, both over the SIOPv2 default.
                    idTokenSignedResponseAlg = openIdConfig?.idTokenSignedResponseAlg
                        ?: metadata.idTokenSignedResponseAlg
                        ?: ClientMetadata.DEFAULT_ID_TOKEN_SIGNED_RESPONSE_ALG,
                )
            } else metadata
        }


        // TODO: Annex C is actually a kind of DC API...
        val nonce = Uuid.random().toString()
        val state = if (!isDcApi) Uuid.random().toString() else null

//        ClientMetadata(
//            clientName = "Badge Verifier",
//            logoUri = "https://xyz.example/logo.png",
//            vpFormatsSupported = mapOf(
//                "jwt_vc_json" to JsonObject(
//                    mapOf("alg_values" to JsonArray(listOf("RSA", "ES256", "ES256K", "EdDSA").map { JsonPrimitive(it) }))
//                )
//            )
//        )


        // TODO: Build AuthorizationRequest based on preset

        val bootstrapAuthorizationRequest = if (isDcApi) null
        else AuthorizationRequest(
            // TODO: url building (handle host alias)
            requestUri = "$urlPrefix/$sessionId/request",

            // Per OID4VP 1.0 §5.1: when the verifier uses signed requests, advertise
            // request_uri_method=post so wallets can send wallet_nonce to prevent replay.
            requestUriMethod = if (isSignedRequest) RequestUriHttpMethod.POST else null,

            clientId = effectiveClientId,

            nonce = null, // not required in the initial request yet
            responseType = null
        )
        val transactionDataJsonObjects = openIdConfig?.transactionData
        val transactionData = transactionDataJsonObjects?.map { jsonObj ->
            jsonObj.toString().encodeToByteArray().encodeToBase64Url()
        }
        val credentialQueriesById = transactionData?.let {
            requireNotNull(setup.sessionDcqlQuery) { "transaction_data requires a dcql_query" }
                .credentials
                .associateBy { credentialQuery -> credentialQuery.id }
        }
        val decodedTransactionData = if (typeRegistry != null) {
            validateRequestTransactionData(
                transactionData = transactionData,
                typeRegistry = typeRegistry,
                credentialQueriesById = credentialQueriesById,
            )
        } else {
            validateRequestTransactionDataStructure(
                transactionData = transactionData,
                credentialQueriesById = credentialQueriesById,
            )
        }
        val transactionDataFormats = decodedTransactionData
            .flatMap { decodedItem -> decodedItem.transactionData.credentialIds }
            .mapNotNull { credentialId -> credentialQueriesById?.get(credentialId)?.format }
            .toSet()

        val authorizationRequest = AuthorizationRequest(
            responseType = if (!isAnnexC) responseType else null,

            // For Unsigned DC API, client_id MUST be omitted.
            // For Signed DC API, it MUST be present.
            clientId = effectiveClientId,
            issuer = effectiveClientId.takeIf { isSignedRequest },
            redirectUri = null, // Both device flows return redirects in the direct_post response, not in the request.
            // TODO: url building (handle host alias)
            responseUri = responseUri,
            scope = openIdConfig?.scope,//OPTIONAL. OAuth 2.0 Scope value. Can be used for pre-defined DCQL queries or OpenID Connect scopes (e.g., "openid").
            state = state, // Opaque value used by the Verifier to maintain state between the request and callback.
            nonce = nonce, // String value used to mitigate replay attacks. Also used to establish holder binding.
            responseMode = when {
                isDcApi && isEncryptedResponse -> OpenID4VPResponseMode.DC_API_JWT // HAIP requires dc_api.jwt (encrypted)
                isDcApi -> OpenID4VPResponseMode.DC_API
                isDirectPost && isEncryptedResponse -> OpenID4VPResponseMode.DIRECT_POST_JWT
                isDirectPost -> OpenID4VPResponseMode.DIRECT_POST

                isAnnexC -> null // not OpenID4VP

                else -> throw IllegalStateException("No flow is selected")
            },
            // JAR (RFC 9101) Parameters (Section 5)
            /*
             * OPTIONAL. The Authorization Request parameters are represented as a JWT [RFC7519].
             * If present, this JWT contains all other Authorization Request parameters as claims.
             */
            request = null, // This would be the compact JWT string

            // OpenID4VP New Parameters (Section 5.1)
            dcqlQuery = setup.sessionDcqlQuery, // REQUIRED (unless 'scope' parameter represents a DCQL Query).
            clientMetadata = effectiveClientMetadata,


            /*
             * OPTIONAL. Array of strings, where each string is a base64url encoded JSON object
             * containing details about the transaction the Verifier is requesting the End-User to authorize.
             * The decoded JSON object structure is represented by [TransactionDataItem].
             */
            transactionData = transactionData, // List of base64url encoded JSON strings

            /*
             * OPTIONAL. An array of attestations about the Verifier relevant to the Credential Request.
             * Each object structure is represented by [VerifierInfoItem].
             */
            verifierInfo = setup.core.verifierInfo,

            // SIOPv2 specific parameters (if scope includes "openid") - common but technically from SIOPv2
            /*
             * OPTIONAL (but common with SIOPv2). Specifies the type of ID Token the RP wants.
             * E.g., "subject_signed", "attester_signed".
             */
            idTokenType = openIdConfig?.idTokenType,

            // DC API specific parameter (Appendix A.2 of draft 28)
            /*
             * REQUIRED when signed requests (Appendix A.3.2) are used with the Digital Credentials API (DC API).
             * An array of strings, each string representing an Origin of the Verifier that is making the request.
             * Not for use in unsigned requests.
             */
            expectedOrigins = if (isDcApi) origins else null,
        )
        log.trace { "Constructed AuthorizationRequest: $authorizationRequest" }

        val now = Clock.System.now()
        val expiration = setup.core.expirationDate
        // see effectiveRetentionDate() for shared retention precedence.
        val retentionDate = setup.core.effectiveRetentionDate(retention, now)

        val signedAuthorizationRequest = if (isSignedRequest) {
            val requestSigningKey = requireNotNull(signingKey)

            // OID4VP 1.0 Final §5.8: when static discovery metadata is used (no dynamic discovery),
            // aud MUST be "https://self-issued.me/v2"
            val payloadWithAud = Json.encodeToJsonElement(
                authorizationRequest.withoutPreRegisteredInBandMetadata(),
            ).jsonObject
                .toMutableMap()
                .apply {
                    put("aud", JsonPrimitive("https://self-issued.me/v2"))
                    put("iat", JsonPrimitive(now.epochSeconds))
                    expiration?.let { put("exp", JsonPrimitive(it.epochSeconds)) }
                }
                .let { JsonObject(it) }

            val payload = Json.encodeToString(payloadWithAud).encodeToByteArray()
            // The kid is derived from the signing key, which can be backed by a KMS: deriving it belongs to
            // signing, so its failure is reported like one rather than with the key backend's message.
            signRequest {
                val headers = hashMapOf<String, JsonElement>(
                    "typ" to JsonPrimitive("oauth-authz-req+jwt"),
                    "kid" to JsonPrimitive(getKid(effectiveClientId, requestSigningKey))
                )
                if (x5c != null) headers["x5c"] = JsonArray(x5c.map { JsonPrimitive(it) })
                setup.core.verifierAttestation?.let { headers["jwt"] = JsonPrimitive(it) }
                requestSigningKey.signJws(payload, headers)
            }
        } else null

        if (isSignedRequest) {
            requireNotNull(signedAuthorizationRequest) {
                "Signed authorization request could not be created although signedRequest=true"
            }
        }

        // A signed same-device or cross-device session exposes a self-contained full URL. The bootstrap URL
        // remains the request_uri entry point for wallets that need nonce-bound POST retrieval.
        // DC API keeps request_uri-based authorizationRequestUrl construction.
        // Encrypted requests must use POST key delivery, including the full URL returned by the API.
        val walletFacingAuthorizationRequest = authorizationRequest.withoutPreRegisteredInBandMetadata()
        val authorizationRequestUrl = if (setup.core.encryptedRequest) {
            requireNotNull(bootstrapAuthorizationRequest).toHttpUrl(URLBuilder(urlHost))
        } else if (signedAuthorizationRequest != null && isDirectPost) {
            walletFacingAuthorizationRequest.copy(
                request = signedAuthorizationRequest,
                requestUri = null,
                requestUriMethod = null,
            ).toHttpUrl(URLBuilder(urlHost))
        } else {
            walletFacingAuthorizationRequest.toHttpUrl(URLBuilder(urlHost))
        }
        val bootstrapAuthorizationRequestUrl = bootstrapAuthorizationRequest?.toHttpUrl(URLBuilder(urlHost))

        val effectiveVpPolicies = (setup.core.policies.vp_policies ?: defaultVpPolicies())
            .withMandatoryTransactionDataPolicies(transactionDataFormats)
        val effectivePolicies = Verification2Session.DefinedVerificationPolicies(
            vp_policies = effectiveVpPolicies,
            vc_policies = setup.core.policies.vc_policies ?: VCPolicyList(
                policies = listOf(CredentialSignaturePolicy())
            ),
            specific_vc_policies = setup.core.policies.specific_vc_policies
        )

        val customData = when {
            isAnnexC -> {
                val annexCSetup = setup
                val annexCRequestedElements = requireNotNull(annexCSetup.coreFlow.requestedElements) {
                    "core_flow.requestedElements is required for ISO 18013-7 DC API"
                }

                val encryptionInfoObj = DCAPIEncryptionInfo(
                    nonce = nonce.toByteArray(),
                    recipientPublicKey = requireNotNull(crypto2EphemeralPublicJwk) {
                        "Missing ephemeral public key for Annex C verification"
                    }.toCoseKey()
                )
                val encryptionInfoB64 = encryptionInfoObj.encodeToBase64Url()


                val deviceRequest = if (isSignedRequest) {
                    // --- Reader authentication

                    val annexSigningKey = requireNotNull(signingKey) {
                        "Signing key is required for signed Annex C requests"
                    }
                    require(!x5c.isNullOrEmpty()) { "x5c is required for signed Annex C requests" }

                    // Build the DC API Session Transcript
                    val sessionTranscript = AnnexCTranscriptBuilder.buildSessionTranscript(
                        encryptionInfoB64 = encryptionInfoB64,
                        origin = annexCSetup.origin
                    )

                    // Prepare the base request without signatures
                    val initialDeviceRequest = DeviceRequest(annexCRequestedElements)

                    // Create the DeviceRequestInfo (Use Cases)
                    // By grouping all indices into a single documentSet, we make ALL requested documents mandatory.
                    val deviceRequestInfo = ByteStringWrapper(
                        DeviceRequestInfo(
                            useCases = listOf(
                                UseCase(
                                    mandatory = true,
                                    documentSets = listOf(initialDeviceRequest.docRequests.indices.map { it.toUInt() })
                                )
                            )
                        )
                    )

                    // cryptography setup for both signature types
                    // Preparing the signer reads the key, like signing itself, so it shares the signing boundary.
                    val coseSigner = signRequest { annexSigningKey.toCoseSigner() }
                    val x5cByteArrays = x5c.map { Base64.decode(it) }
                    val protectedHeaders = CoseHeaders(algorithm = signRequest { annexSigningKey.coseAlgorithm })
                    val unprotectedHeaders = CoseHeaders(x5chain = x5cByteArrays.map { CoseCertificate(it) })

                    // Generate readerAuth for EACH document requested (Per-Document Signature)
                    val signedDocRequests = initialDeviceRequest.docRequests.map { docReq ->
                        val payload = ReaderAuthenticationPayloads.forDocument(
                            sessionTranscript,
                            docReq.itemsRequest,
                        )
                        val readerAuthSignature = signRequest {
                            CoseSign1.createAndSignDetached(
                                protectedHeaders = protectedHeaders,
                                unprotectedHeaders = unprotectedHeaders,
                                detachedPayload = payload,
                                signer = coseSigner
                            )
                        }

                        // Attach the signature to this specific document request
                        docReq.copy(readerAuth = readerAuthSignature)
                    }

                    // Generate readerAuthAll for the entire set (Global Signature)
                    val payload = ReaderAuthenticationPayloads.forAllDocuments(
                        sessionTranscript = sessionTranscript,
                        itemsRequests = initialDeviceRequest.docRequests.map { it.itemsRequest },
                        deviceRequestInfo = deviceRequestInfo,
                    )
                    val readerAuthAllSignature = signRequest {
                        CoseSign1.createAndSignDetached(
                            protectedHeaders = protectedHeaders,
                            unprotectedHeaders = unprotectedHeaders,
                            detachedPayload = payload,
                            signer = coseSigner
                        )
                    }

                    // Assemble final request
                    DeviceRequest(
                        version = DeviceRequest.VERSION_WITH_SIGNING,
                        docRequests = signedDocRequests,
                        deviceRequestInfo = deviceRequestInfo,
                        readerAuthAll = listOf(readerAuthAllSignature)
                    )
                } else {
                    DeviceRequest(annexCRequestedElements).copy(version = DeviceRequest.VERSION)
                }

                AnnexCRequestResponse(
                    protocol = AnnexC.PROTOCOL,
                    data = AnnexCRequestResponse.Data(
                        deviceRequest = deviceRequest.encodeToBase64Url(),
                        encryptionInfo = encryptionInfoB64
                    )
                )
            }

            else -> null
        }

        val setupForSession =
            if (isSignedRequest && key != null) setup.withCoreKeyIfMissing(key) else setup

        @Suppress("SENSELESS_COMPARISON") // TODO
        val newSession = Verification2Session(
            id = sessionId,
            setup = setupForSession,
            data = customData?.let { Json.encodeToJsonElement(it) },

            creationDate = now,
            expirationDate = expiration,
            retentionDate = retentionDate,

            //status = if (expiration != null) Verification2Session.VerificationSessionStatus.UNUSED else Verification2Session.VerificationSessionStatus.ACTIVE,
            status = Verification2Session.VerificationSessionStatus.UNUSED,

            bootstrapAuthorizationRequest = if (!isAnnexC) bootstrapAuthorizationRequest else null,
            bootstrapAuthorizationRequestUrl = if (!isAnnexC) bootstrapAuthorizationRequestUrl else null,

            authorizationRequest = authorizationRequest,
            authorizationRequestUrl = if (!isAnnexC) authorizationRequestUrl else null,
            signedAuthorizationRequestJwt = signedAuthorizationRequest,
            requestSigningKeyReference = signingKeyReference,
            ephemeralDecryptionKey = ephemeralKey?.let { DirectSerializedKey(it) },
            crypto2EphemeralDecryptionKey = crypto2EphemeralKey?.storedKey?.let(StoredKeyCodec::encodeToString),
            jwkThumbprint = crypto2EphemeralPublicJwk?.let { Jwk.sha256Thumbprint(it) }
                ?: ephemeralKey?.getPublicKey()?.getThumbprint(),

            requestMode = if (isSignedRequest) Verification2Session.RequestMode.REQUEST_URI_SIGNED else Verification2Session.RequestMode.REQUEST_URI,

            policies = effectivePolicies,
            notifications = setup.core.notifications,
            reattemptable = setup.core.reattemptable,
            redirects = when (setup) {
                is SameDeviceFlowSetup -> setup.redirects
                is CrossDeviceFlowSetup -> setup.redirects
                else -> null
            }
        )
        log.trace { "Created verification session ${newSession.id} in mode ${newSession.requestMode}" }

        return newSession
    }

    private inline fun <T> signRequest(sign: () -> T): T = try {
        sign()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        throw AuthorizationRequestSigningException(cause)
    }

    private suspend fun VerifierSigningKey.signJws(
        payload: ByteArray,
        headers: Map<String, JsonElement>,
    ): String = when (this) {
        is VerifierSigningKey.Legacy -> key.signJws(payload, headers)
        is VerifierSigningKey.Crypto2 -> CompactJws.sign(payload, key, jwsAlgorithm, JsonObject(headers))
    }

    private fun VerifierSigningKey.toCoseSigner(): CoseSigner = when (this) {
        is VerifierSigningKey.Legacy -> key.toCoseSigner()
        is VerifierSigningKey.Crypto2 -> key.toCoseSigner(coseAlgorithm)
    }

    private val VerifierSigningKey.coseAlgorithm: Int
        get() = when (this) {
            is VerifierSigningKey.Legacy -> requireNotNull(key.keyType.toCoseAlgorithm()) {
                "Verifier signing key type has no COSE algorithm: ${key.keyType}"
            }

            is VerifierSigningKey.Crypto2 -> coseAlgorithm
        }

    /**
     * A provided client_id (per-session or already resolved from service config) is kept.
     * When it is omitted, unsigned same-device and cross-device sessions use `redirect_uri:<response destination>`.
     * That prefix cannot be signed.
     */
    private fun resolveEffectiveClientId(
        clientId: String?,
        isSignedRequest: Boolean,
        isDcApi: Boolean,
        isAnnexC: Boolean,
        responseUri: String?,
    ): String? {
        if ((isDcApi && !isSignedRequest) || isAnnexC) return null
        // The bare prefix counts as "not provided": OID4VP 1.0 Section 5.9.3-3.1.1 makes a
        // redirect_uri client identifier the Response URI itself, which only exists once the session
        // id has been generated, so callers that want it pass the prefix alone and it is completed
        // here. A bare prefix carries no URI and is not a usable client identifier on its own, so
        // this is unambiguous.
        val provided = clientId?.takeIf { it.isNotBlank() && it != REDIRECT_URI_CLIENT_ID_PREFIX }
        if (provided != null) {
            require(!isSignedRequest || !provided.startsWith("$REDIRECT_URI_CLIENT_ID_PREFIX:")) {
                "Signed requests cannot use the redirect_uri client_id prefix"
            }
            return provided
        }
        require(!isSignedRequest) {
            "Signed requests require a client_id; omitting client_id only auto-generates the unsigned redirect_uri scheme"
        }
        val destination = requireNotNull(responseUri) {
            "A redirect_uri client identifier is the Response URI, so it is only available for " +
                "same-device and cross-device flows"
        }
        return "$REDIRECT_URI_CLIENT_ID_PREFIX:$destination"
    }

    /**
     * OpenID4VP 1.0 §5.9.3: an `x509_hash` client identifier *is* the base64url-encoded SHA-256 hash
     * of the DER encoding of the leaf certificate in `x5c`. The two are therefore not independent
     * settings, and nothing downstream of session creation can catch them disagreeing: the request
     * is signed and handed out happily, and the mismatch only surfaces inside the wallet as
     * `X509HashMismatch`, with no trace on the verifier side. Rejecting it here turns a silent
     * interop failure into a configuration error at the point the operator can act on it.
     */
    private fun requireConsistentX509HashClientId(clientId: String?, x5c: List<String>?) {
        val prefix = "${ClientIdPrefix.X509_HASH.value}:"
        val configuredHash = clientId?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix) ?: return
        val leafCertificate = requireNotNull(x5c?.firstOrNull()) {
            "An $prefix client_id is derived from the leaf certificate, so x5c must be configured"
        }
        val leafDer = runCatching { Base64.decode(leafCertificate) }.getOrElse {
            throw IllegalArgumentException("The x5c leaf certificate is not valid base64: ${it.message}", it)
        }
        val expectedHash = X509Hash.hashOfCertificate(leafDer)
        require(configuredHash == expectedHash) {
            "client_id '$clientId' does not match the configured certificate chain. " +
                "The expected client_id for this x5c leaf is '$prefix$expectedHash'."
        }
    }

    private data class ImportedEncryptionKey(
        val legacyKey: JWKKey,
        val crypto2Key: SoftwareKey,
        val publicJwk: EncodedKey.Jwk,
        val jwks: ClientMetadata.Jwks,
    )

    private suspend fun importRegisteredEncryptionKey(
        privateJwk: JsonObject,
        sessionId: String,
    ): ImportedEncryptionKey {
        val encryptionKeyId = privateJwk["kid"]?.jsonPrimitive?.contentOrNull
            ?: "response-encryption-$sessionId"
        val normalizedPrivate = JsonObject(
            privateJwk.toMutableMap().apply {
                set("alg", JsonPrimitive("ECDH-ES"))
                set("use", JsonPrimitive("enc"))
                set("kid", JsonPrimitive(encryptionKeyId))
            }
        )
        val stored = EncodedKey.Jwk(
            data = BinaryData(Json.encodeToString(normalizedPrivate).encodeToByteArray()),
            privateMaterial = true,
        ).toStoredSoftwareKey(
            id = KeyId(encryptionKeyId),
            usages = setOf(KeyUsage.KEY_AGREEMENT),
        )
        val crypto2Key = crypto2Runtime.restore(stored) as SoftwareKey
        val publicJwk = crypto2Key.capabilities.publicKeyExporter
            ?.exportPublicKey() as? EncodedKey.Jwk
            ?: error("Registered response key does not export a public JWK")
        val publicMembers = JsonObject(
            Jwk.parse(publicJwk).toMutableMap().apply {
                set("alg", JsonPrimitive("ECDH-ES"))
                set("use", JsonPrimitive("enc"))
                set("kid", JsonPrimitive(encryptionKeyId))
            }
        )
        return ImportedEncryptionKey(
            legacyKey = JWKKey.importJWK(normalizedPrivate.toString()).getOrThrow(),
            crypto2Key = crypto2Key,
            publicJwk = publicJwk,
            jwks = ClientMetadata.Jwks(listOf(publicMembers)),
        )
    }

    private sealed interface VerifierSigningKey {
        data class Legacy(val key: Key) : VerifierSigningKey
        data class Crypto2(
            val key: Crypto2Key,
            val jwsAlgorithm: JwsAlgorithm,
            val coseAlgorithm: Int,
        ) : VerifierSigningKey
    }

}

private fun ClientMetadata?.takePrivateEncJwk(): JsonObject? =
    this?.jwks?.keys.orEmpty().firstOrNull { jwk ->
        jwk["d"] != null &&
            (jwk["use"]?.jsonPrimitive?.contentOrNull == "enc" ||
                jwk["alg"]?.jsonPrimitive?.contentOrNull == "ECDH-ES")
    }
