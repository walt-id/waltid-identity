package id.walt.openid4vci.clientauth.attestation

import id.walt.openid4vci.errors.clientErrorDescription
import id.walt.openid4vci.attestation.VerifiedAttestationLifetime
import id.walt.openid4vci.attestation.*
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.credentials.keyresolver.Crypto2JwtKeyResolver
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.openid4vci.clientauth.AuthenticatedClient
import id.walt.openid4vci.clientauth.ClientAuthenticationContext
import id.walt.openid4vci.clientauth.ClientAuthenticationEndpoint
import id.walt.openid4vci.clientauth.ClientAuthenticationMethod
import id.walt.openid4vci.clientauth.ClientAuthenticationMethods
import id.walt.openid4vci.clientauth.ClientAuthenticationResult
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationServiceException
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationResult
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifier
import id.walt.openid4vci.clientauth.attestation.verifier.KeyBasedClientAttestationVerifier
import id.walt.openid4vci.clientauth.oauthHeaderValues
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.tokens.jwt.JwtConfirmationClaims
import id.walt.openid4vci.tokens.jwt.JwtHeaderParams
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import id.walt.trust.decision.TrustDecisionEvaluator
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class AttestationBasedClientAuthenticationMethod(
    private val attestationVerifier: ClientAttestationVerifier,
    internal val proofReplayRepository: ProofReplayRepository,
    private val acceptedAttestationSigningAlgorithms: Set<String> =
        ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
    private val acceptedPopSigningAlgorithms: Set<String> =
        ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
    private val clock: () -> Instant = { Clock.System.now() },
    private val clockSkewSeconds: Long = 60,
    private val popMaxAgeSeconds: Long = 300,
    private val challengeService: AttestationChallengeService? = null,
    val statusPolicy: AttestationStatusPolicy = AttestationStatusPolicy(),
    private val statusResolver: AttestationStatusResolver? = null,
    private val statusTrustEvaluator: TrustDecisionEvaluator? = null,
) : ClientAuthenticationMethod {
    private val inlineJwkResolver = Crypto2JwtKeyResolver(allowInlineJwk = true)

    constructor(
        trustedAttesterKeys: suspend (
            header: JsonObject,
            payload: JsonObject,
        ) -> List<Key>,
        proofReplayRepository: ProofReplayRepository,
        acceptedAttestationSigningAlgorithms: Set<String> =
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
        acceptedPopSigningAlgorithms: Set<String> =
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
        clock: () -> Instant = { Clock.System.now() },
        clockSkewSeconds: Long = 60,
        popMaxAgeSeconds: Long = 300,
    ) : this(
        attestationVerifier = KeyBasedClientAttestationVerifier(trustedAttesterKeys),
        proofReplayRepository = proofReplayRepository,
        acceptedAttestationSigningAlgorithms = acceptedAttestationSigningAlgorithms,
        acceptedPopSigningAlgorithms = acceptedPopSigningAlgorithms,
        clock = clock,
        clockSkewSeconds = clockSkewSeconds,
        popMaxAgeSeconds = popMaxAgeSeconds,
    )

    init {
        require(acceptedAttestationSigningAlgorithms.isNotEmpty()) {
            "acceptedAttestationSigningAlgorithms must not be empty"
        }
        require(acceptedPopSigningAlgorithms.isNotEmpty()) {
            "acceptedPopSigningAlgorithms must not be empty"
        }
        require(clockSkewSeconds >= 0) { "clockSkewSeconds must not be negative" }
        require(popMaxAgeSeconds > 0) { "popMaxAgeSeconds must be positive" }
    }

    override val name: String = ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH

    /** Wrap the attestation verifier while retaining the authentication policy and replay store. */
    fun withAttestationVerifier(
        transform: (ClientAttestationVerifier) -> ClientAttestationVerifier,
    ): AttestationBasedClientAuthenticationMethod = AttestationBasedClientAuthenticationMethod(
        attestationVerifier = transform(attestationVerifier),
        proofReplayRepository = proofReplayRepository,
        acceptedAttestationSigningAlgorithms = acceptedAttestationSigningAlgorithms,
        acceptedPopSigningAlgorithms = acceptedPopSigningAlgorithms,
        clock = clock,
        clockSkewSeconds = clockSkewSeconds,
        popMaxAgeSeconds = popMaxAgeSeconds,
        challengeService = challengeService,
        statusPolicy = statusPolicy,
        statusResolver = statusResolver,
        statusTrustEvaluator = statusTrustEvaluator,
    )

    @Suppress("UNUSED_PARAMETER")
    override suspend fun authenticate(
        endpoint: ClientAuthenticationEndpoint,
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
        context: ClientAuthenticationContext,
    ): ClientAuthenticationResult {
        val attestationJwt = singleHeader(headers, ClientAttestationHeaders.CLIENT_ATTESTATION)
            ?: return failure("Exactly one ${ClientAttestationHeaders.CLIENT_ATTESTATION} header is required")
        val popJwt = singleHeader(headers, ClientAttestationHeaders.CLIENT_ATTESTATION_POP)
            ?: return failure("Exactly one ${ClientAttestationHeaders.CLIENT_ATTESTATION_POP} header is required")

        val now = clock()
        val expectedAudience = context.authorizationServerIssuer?.takeIf { it.isNotBlank() }
            ?: return if (challengeService != null) challengeServerError()
            else failure("Authorization server issuer is required for client attestation authentication")

        val attestation = decodeJwt(attestationJwt) ?: return invalidJwt("client attestation")
        val attestationError = validateAttestation(attestation, now)
        if (attestationError != null) return failure(attestationError)

        val clientId = attestation.payload.stringClaim(JwtPayloadClaims.SUBJECT)
            ?: return failure("Client attestation ${JwtPayloadClaims.SUBJECT} claim is required")

        val requestedClientIds = parameters["client_id"].orEmpty()
        if (requestedClientIds.size > 1) {
            return failure("Exactly one client_id parameter is allowed for client attestation authentication")
        }
        val requestedClientId = requestedClientIds.singleOrNull()
        if (requestedClientId != null && requestedClientId != clientId) {
            return failure("client_id does not match client attestation subject")
        }

        val verification = try {
            attestationVerifier.verifyAttestationJwt(
                jwt = attestationJwt,
                header = attestation.header,
                payload = attestation.payload,
            )
        } catch (e: ClientAttestationServiceException) {
            return ClientAuthenticationResult.Failure(OAuthError(OAuthErrorCodes.SERVER_ERROR, e.message))
        }
        val verifiedSigner = when (verification) {
            ClientAttestationVerificationResult.Verified -> null
            is ClientAttestationVerificationResult.VerifiedWithSigner -> verification
            is ClientAttestationVerificationResult.Rejected ->
                return failure(verification.reason ?: "Client attestation is not trusted")
        }
        val verifiedSignerPublicJwk = verifiedSigner?.publicJwk

        val confirmationJwk = (attestation.payload[JwtPayloadClaims.CONFIRMATION] as? JsonObject)
            ?.get(JwtConfirmationClaims.JWK) as? JsonObject
            ?: return failure(
                "Client attestation ${JwtPayloadClaims.CONFIRMATION}.${JwtConfirmationClaims.JWK} claim is required",
            )

        if (runCatching { Jwk.containsPrivateMaterial(confirmationJwk) }.getOrDefault(true)) {
            return failure(
                "Client attestation ${JwtPayloadClaims.CONFIRMATION}.${JwtConfirmationClaims.JWK} must not contain " +
                    "a private key",
            )
        }
        val crypto2ClientInstanceKey = inlineJwkResolver.resolveFromJwt(
            jwtHeader = buildJsonObject { put("jwk", confirmationJwk) },
            jwtPayload = JsonObject(emptyMap()),
        )?.key
        // Keep v1 only for accepted optional algorithms not implemented by the portable crypto2 provider.
        val legacyClientInstanceKey = if (
            crypto2ClientInstanceKey == null &&
            confirmationJwk.stringClaim("kty") == "EC" &&
            confirmationJwk.stringClaim("crv") == "secp256k1"
        ) {
            runCatching { JWKKey.importJWK(confirmationJwk.toString()).getOrThrow() }.getOrNull()
        } else null
        if (crypto2ClientInstanceKey == null && legacyClientInstanceKey == null) {
            return failure(
                "Client attestation ${JwtPayloadClaims.CONFIRMATION}.${JwtConfirmationClaims.JWK} is invalid",
            )
        }

        val pop = decodeJwt(popJwt) ?: return invalidJwt("client attestation PoP")
        val popError = validatePop(
            jwt = pop,
            expectedAudience = expectedAudience,
            expectedChallenge = context.challenge,
            now = now,
        )
        if (popError != null) return failure(popError)

        val popAlgorithm = runCatching {
            JwsAlgorithm.parse(requireNotNull(pop.header.stringClaim(JwtHeaderParams.ALGORITHM)))
        }.getOrElse {
            return failure("Client attestation PoP algorithm is invalid")
        }
        confirmationJwk["alg"]?.let { confirmationAlgorithm ->
            if ((confirmationAlgorithm as? JsonPrimitive)?.contentOrNull != popAlgorithm.identifier) {
                return failure("Client attestation PoP algorithm does not match confirmation JWK alg")
            }
        }
        val popSignatureValid = if (crypto2ClientInstanceKey != null) {
            try {
                CompactJws.verify(popJwt, crypto2ClientInstanceKey, popAlgorithm)
                true
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Throwable) {
                false
            }
        } else {
            popAlgorithm == JwsAlgorithm.ES256K && legacyClientInstanceKey?.verifyJws(popJwt)?.isSuccess == true
        }
        if (!popSignatureValid) {
            return failure("Client attestation PoP signature is invalid")
        }

        if (challengeService != null) {
            val service = challengeService
            try {
                val challenge = (pop.payload[JwtPayloadClaims.CHALLENGE] as? JsonPrimitive)
                    ?.takeIf { it.isString }?.contentOrNull
                if (challenge.isNullOrBlank() || !service.validate(challenge, expectedAudience)) {
                    return ClientAuthenticationResult.Failure(
                        OAuthError(
                            OAuthErrorCodes.USE_ATTESTATION_CHALLENGE,
                            "A valid client attestation challenge is required",
                            mapOf(ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE to service.issue(expectedAudience)),
                        ),
                    )
                }
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                return challengeServerError()
            }
        }

        val status = try {
            captureAttestationStatus(
                attestation.payload, verifiedSignerPublicJwk,
                statusPolicy, clock(), AttestationStatusClaim.CLIENT_ATTESTATION, trust = verifiedSigner?.trust,
            )
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (cause: Exception) {
            return failure(clientErrorDescription(cause, "Invalid client attestation status reference"))
        }
        val statusResult = AttestationStatusValidator(statusResolver, clock, statusTrustEvaluator).validate(listOf(status))
        statusResult.error()?.let { error ->
            return if (statusResult.permanentlyDenied) failure(error.description.orEmpty())
            else ClientAuthenticationResult.Failure(OAuthError(OAuthErrorCodes.TEMPORARILY_UNAVAILABLE, error.description))
        }
        validateAttestation(attestation, clock())?.let { return failure(it) }
        val verifiedAttestation = VerifiedClientAttestation(
            subject = clientId,
            confirmationJwk = confirmationJwk,
            lifetime = VerifiedAttestationLifetime(
                issuedAt = attestation.payload.longClaim(JwtPayloadClaims.ISSUED_AT),
                expiresAt = attestation.payload.longClaim(JwtPayloadClaims.EXPIRATION),
                clockSkewSeconds = clockSkewSeconds,
            ),
            status = status,
            trust = verifiedSigner?.trust,
        )
        checkProofReplay(pop.payload, expectedAudience, verifiedAttestation)?.let { return it }

        return ClientAuthenticationResult.Authenticated(
            AuthenticatedClient(
                id = clientId,
                authenticationMethod = name,
                registered = false,
                confirmationJwk = confirmationJwk,
                claims = attestation.payload,
                attestation = verifiedAttestation,
            ),
        )
    }

    private suspend fun checkProofReplay(
        proof: JsonObject,
        authorizationServerIssuer: String,
        attestation: VerifiedClientAttestation,
    ): ClientAuthenticationResult.Failure? {
        val issuedAt = requireNotNull(proof.longClaim(JwtPayloadClaims.ISSUED_AT))
        // The last accepted epoch second is inclusive.
        val proofExpiresAt = Instant.fromEpochSeconds(issuedAt + popMaxAgeSeconds + clockSkewSeconds + 1)
        val now = clock()
        if (now >= proofExpiresAt) return failure("Client attestation PoP has expired")

        val keyThumbprint = try {
            attestation.confirmationKeyThumbprint()
        } catch (_: IllegalArgumentException) {
            return failure("Client attestation confirmation key is invalid")
        }
        val jwtId = requireNotNull(proof.stringClaim(JwtPayloadClaims.JWT_ID))
        val proofId = ShaUtils.calculateSha256Base64Url(
            Json.encodeToString(listOf(authorizationServerIssuer, keyThumbprint, jwtId)),
        )
        // A storage clock or the claiming issuer's clock can be ahead of another verifier's clock.
        val retainUntil = proofExpiresAt + clockSkewSeconds.seconds
        val firstUse = try {
            proofReplayRepository.recordIfUnused(ProofReplayNamespace.CLIENT_ATTESTATION_POP, proofId, now, retainUntil)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return ClientAuthenticationResult.Failure(
                OAuthError(OAuthErrorCodes.SERVER_ERROR, "Client attestation replay protection is unavailable"),
            )
        }
        val completedAt = clock()
        return when {
            !attestation.lifetime.clientAttestationValidAt(completedAt) -> failure("Client attestation is outside its validity window")
            completedAt >= proofExpiresAt -> failure("Client attestation PoP has expired")
            !firstUse -> failure("Client attestation PoP has already been used")
            else -> null
        }
    }

    private fun validateAttestation(jwt: DecodedJwt, now: Instant): String? {
        if (jwt.header.stringClaim(JwtHeaderParams.TYPE) != ClientAttestationJwtTypes.CLIENT_ATTESTATION) {
            return "Client attestation ${JwtHeaderParams.TYPE} header must be " +
                ClientAttestationJwtTypes.CLIENT_ATTESTATION
        }
        val alg = jwt.header.stringClaim(JwtHeaderParams.ALGORITHM)
            ?: return "Client attestation ${JwtHeaderParams.ALGORITHM} header is required"
        if (alg !in acceptedAttestationSigningAlgorithms) {
            return "Client attestation ${JwtHeaderParams.ALGORITHM} is not supported"
        }
        // RFC 7515 4.1.4: kid is a string. Rejecting other values here keeps a malformed header a client error
        // and away from any verifier or trust source.
        jwt.header[JwtHeaderParams.KEY_ID]?.let { kid ->
            if (kid !is JsonPrimitive || !kid.isString) {
                return "Client attestation ${JwtHeaderParams.KEY_ID} header must be a string"
            }
        }
        if (jwt.payload.stringClaim(JwtPayloadClaims.SUBJECT).isNullOrBlank()) {
            return "Client attestation ${JwtPayloadClaims.SUBJECT} claim is required"
        }
        val exp = jwt.payload.longClaim(JwtPayloadClaims.EXPIRATION)
            ?: return "Client attestation ${JwtPayloadClaims.EXPIRATION} claim is required"
        val lifetime = VerifiedAttestationLifetime(
            expiresAt = exp, clockSkewSeconds = clockSkewSeconds,
        )
        if (!lifetime.clientAttestationValidAt(now)) {
            return "Client attestation is expired"
        }
        val iat = jwt.payload.longClaim(JwtPayloadClaims.ISSUED_AT)
        if (!lifetime.copy(issuedAt = iat).clientAttestationValidAt(now)) {
            return "Client attestation ${JwtPayloadClaims.ISSUED_AT} claim is in the future"
        }
        if (
            (jwt.payload[JwtPayloadClaims.CONFIRMATION] as? JsonObject)
                ?.get(JwtConfirmationClaims.JWK) !is JsonObject
        ) {
            return "Client attestation ${JwtPayloadClaims.CONFIRMATION}.${JwtConfirmationClaims.JWK} claim is required"
        }
        return null
    }

    private fun validatePop(
        jwt: DecodedJwt,
        expectedAudience: String,
        expectedChallenge: String?,
        now: Instant,
    ): String? {
        if (jwt.header.stringClaim(JwtHeaderParams.TYPE) != ClientAttestationJwtTypes.CLIENT_ATTESTATION_POP) {
            return "Client attestation PoP ${JwtHeaderParams.TYPE} header must be " +
                ClientAttestationJwtTypes.CLIENT_ATTESTATION_POP
        }
        val alg = jwt.header.stringClaim(JwtHeaderParams.ALGORITHM)
            ?: return "Client attestation PoP ${JwtHeaderParams.ALGORITHM} header is required"
        if (alg !in acceptedPopSigningAlgorithms) {
            return "Client attestation PoP ${JwtHeaderParams.ALGORITHM} is not supported"
        }
        if (!jwt.payload.hasSingleAudience(expectedAudience)) {
            return "Client attestation PoP ${JwtPayloadClaims.AUDIENCE} claim must identify only " +
                "the authorization server issuer"
        }
        if (
            !expectedChallenge.isNullOrBlank() &&
            jwt.payload.stringClaim(JwtPayloadClaims.CHALLENGE) != expectedChallenge
        ) {
            return "Client attestation PoP ${JwtPayloadClaims.CHALLENGE} claim does not match the expected challenge"
        }
        if (jwt.payload.stringClaim(JwtPayloadClaims.JWT_ID).isNullOrBlank()) {
            return "Client attestation PoP ${JwtPayloadClaims.JWT_ID} claim is required"
        }
        val iat = jwt.payload.longClaim(JwtPayloadClaims.ISSUED_AT)
            ?: return "Client attestation PoP ${JwtPayloadClaims.ISSUED_AT} claim is required"
        val earliest = now.epochSeconds - popMaxAgeSeconds - clockSkewSeconds
        val latest = now.epochSeconds + clockSkewSeconds
        if (iat !in earliest..latest) {
            return "Client attestation PoP ${JwtPayloadClaims.ISSUED_AT} claim is outside the accepted age window"
        }
        return null
    }

    private fun singleHeader(headers: Map<String, List<String>>, name: String): String? {
        val values = headers.oauthHeaderValues(name)
        return when (values.size) {
            1 -> values.first()
            else -> null
        }
    }

    private fun decodeJwt(jwt: String): DecodedJwt? =
        runCatching {
            val decoded = CompactJws.decodeUnverified(jwt)
            DecodedJwt(
                header = decoded.protectedHeader,
                payload = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject,
            )
        }.getOrNull()

    private fun challengeServerError(): ClientAuthenticationResult.Failure =
        ClientAuthenticationResult.Failure(
            OAuthError(OAuthErrorCodes.SERVER_ERROR, "Client attestation challenge service is unavailable"),
        )

    private fun invalidJwt(label: String): ClientAuthenticationResult.Failure =
        failure("Invalid $label JWT")

    private fun failure(description: String): ClientAuthenticationResult.Failure =
        ClientAuthenticationResult.Failure(OAuthError(OAuthErrorCodes.INVALID_CLIENT, description))

    private fun JsonObject.stringClaim(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.longClaim(name: String): Long? =
        (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.hasSingleAudience(expectedAudience: String): Boolean {
        val aud = this[JwtPayloadClaims.AUDIENCE] ?: return false
        return when (aud) {
            is JsonArray -> aud.size == 1 && aud.firstOrNull()?.stringValue() == expectedAudience
            is JsonPrimitive -> aud.contentOrNull == expectedAudience
            else -> false
        }
    }

    private fun JsonElement.stringValue(): String? =
        (this as? JsonPrimitive)?.contentOrNull

    private data class DecodedJwt(
        val header: JsonObject,
        val payload: JsonObject,
    )
}
