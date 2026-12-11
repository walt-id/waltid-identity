package id.walt.openid4vci.dpop

import id.walt.crypto.utils.JwsUtils.decodeJws
import id.walt.crypto.utils.ShaUtils
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.crypto2.serialization.BinaryData
import id.walt.errors.ClientRequestException
import id.walt.openid4vci.errors.ensureClientInput
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayCapacityExceededException
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.tokens.jwt.JwtHeaderParams
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Default RFC 9449 DPoP proof verifier supporting ES256 with P-256 keys. */
class DefaultDPoPProofVerifier(
    private val proofReplayRepository: ProofReplayRepository,
    private val proofMaxAgeSeconds: Long = DEFAULT_PROOF_MAX_AGE_SECONDS,
    private val clockSkewSeconds: Long = DEFAULT_CLOCK_SKEW_SECONDS,
    private val now: () -> Instant = { Clock.System.now() },
) : DPoPProofVerifier {

    constructor(
        proofMaxAgeSeconds: Long = DEFAULT_PROOF_MAX_AGE_SECONDS,
        clockSkewSeconds: Long = DEFAULT_CLOCK_SKEW_SECONDS,
        now: () -> Instant = { Clock.System.now() },
    ) : this(InMemoryProofReplayRepository(), proofMaxAgeSeconds, clockSkewSeconds, now)

    // Preserve the published no-argument JVM constructor.
    constructor() : this(InMemoryProofReplayRepository())

    private val crypto2Runtime = CryptoRuntime(defaultSoftwareKeyProviders())

    init {
        require(proofMaxAgeSeconds > 0) { "DPoP proof maximum age must be positive" }
        require(clockSkewSeconds >= 0) { "DPoP clock skew must not be negative" }
    }

    override suspend fun verify(request: DPoPProofVerificationRequest): VerifiedDPoPProof {
        ensureClientInput(request.proofJwt.isNotBlank()) { "DPoP proof must not be blank" }
        require(request.method.isNotBlank()) { "DPoP request method must not be blank" }
        require(request.targetUri.isNotBlank()) { "DPoP target URI must not be blank" }

        val decoded = runCatching { request.proofJwt.decodeJws() }
            .getOrElse { throw ClientRequestException("Invalid DPoP proof JWT", it) }
        val algorithm = decoded.header.stringValue(JwtHeaderParams.ALGORITHM)
            ?: throw ClientRequestException("DPoP proof is missing ${JwtHeaderParams.ALGORITHM} header")

        ensureClientInput(decoded.header.stringValue(JwtHeaderParams.TYPE) == DPoPConstants.JWT_TYPE) {
            "DPoP proof ${JwtHeaderParams.TYPE} header must be ${DPoPConstants.JWT_TYPE}"
        }
        ensureClientInput(algorithm == DPoPConstants.ES256) {
            "Unsupported DPoP signing algorithm: $algorithm"
        }

        val jwk = decoded.header[JwtHeaderParams.JSON_WEB_KEY] as? JsonObject
            ?: throw ClientRequestException("DPoP proof is missing ${JwtHeaderParams.JSON_WEB_KEY} header")
        jwk.stringValue(JwtHeaderParams.ALGORITHM)?.let { jwkAlgorithm ->
            ensureClientInput(jwkAlgorithm == algorithm) { "DPoP JWK algorithm does not match the proof algorithm" }
        }
        jwk.stringValue(JWK_USE)?.let { use ->
            ensureClientInput(use == JWK_SIGNATURE_USE) { "DPoP JWK use must be $JWK_SIGNATURE_USE" }
        }
        jwk[JWK_KEY_OPERATIONS]?.let { value ->
            val operations = value as? JsonArray
                ?: throw ClientRequestException("DPoP JWK $JWK_KEY_OPERATIONS must be an array")
            val operationNames = operations.map { operation ->
                (operation as? JsonPrimitive)
                    ?.takeIf { it.isString && it.content.isNotBlank() }
                    ?.content
                    ?: throw ClientRequestException(
                        "DPoP JWK $JWK_KEY_OPERATIONS entries must be non-empty strings",
                    )
            }
            ensureClientInput(JWK_VERIFY_OPERATION in operationNames) {
                "DPoP JWK key_ops must allow verification"
            }
        }

        ensureClientInput(!Jwk.containsPrivateMaterial(jwk)) { "DPoP proof JWK must not contain private key material" }
        val encodedKey = EncodedKey.Jwk(
            data = BinaryData(Json.encodeToString(JsonObject.serializer(), jwk).encodeToByteArray()),
            privateMaterial = false,
        )
        val thumbprint = Jwk.sha256Thumbprint(encodedKey)
        val verificationKey = try {
            crypto2Runtime.restore(
                encodedKey.toStoredSoftwareKey(KeyId(thumbprint), setOf(KeyUsage.VERIFY)),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ClientRequestException("DPoP proof contains an invalid JWK", e)
        }
        ensureClientInput(verificationKey.spec == KeySpec.Ec(EcCurve.P256)) {
            "DPoP proof key does not match algorithm $algorithm"
        }

        val verifiedPayload = try {
            CompactJws.verify(request.proofJwt, verificationKey, setOf(JwsAlgorithm.ES256))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ClientRequestException("Invalid DPoP proof signature", e)
        }
        val payloadObject = verifiedPayload.payload.decodeToString().let { payload ->
            runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
                ?: throw ClientRequestException("DPoP proof payload must be a JSON object")
        }

        val jti = payloadObject.stringValue(JwtPayloadClaims.JWT_ID)
            ?: throw ClientRequestException("DPoP proof is missing ${JwtPayloadClaims.JWT_ID} claim")
        ensureClientInput(jti.length <= MAX_JTI_LENGTH) { "DPoP proof ${JwtPayloadClaims.JWT_ID} claim is too long" }

        val proofMethod = payloadObject.stringValue(DPoPConstants.HTTP_METHOD_CLAIM)
            ?: throw ClientRequestException("DPoP proof is missing ${DPoPConstants.HTTP_METHOD_CLAIM} claim")
        ensureClientInput(proofMethod == request.method) { "DPoP proof HTTP method does not match the request" }

        val proofUri = payloadObject.stringValue(DPoPConstants.HTTP_URI_CLAIM)
            ?: throw ClientRequestException("DPoP proof is missing ${DPoPConstants.HTTP_URI_CLAIM} claim")
        val proofTarget = try {
            normalizeTargetUri(proofUri)
        } catch (cause: IllegalArgumentException) {
            throw ClientRequestException("DPoP proof ${DPoPConstants.HTTP_URI_CLAIM} claim is not a valid absolute URI", cause)
        }
        // The request target comes from issuer configuration, so a failure to parse it is not the client's.
        ensureClientInput(proofTarget == normalizeTargetUri(request.targetUri)) {
            "DPoP proof target URI does not match the request"
        }

        val issuedAt = payloadObject.longValue(JwtPayloadClaims.ISSUED_AT)
            ?: throw ClientRequestException("DPoP proof is missing ${JwtPayloadClaims.ISSUED_AT} claim")
        val currentTime = now()
        val earliest = currentTime.epochSeconds - proofMaxAgeSeconds - clockSkewSeconds
        val latest = currentTime.epochSeconds + clockSkewSeconds
        ensureClientInput(issuedAt in earliest..latest) { "DPoP proof is outside the accepted age window" }

        request.accessToken?.let { accessToken ->
            val accessTokenHash = payloadObject.stringValue(DPoPConstants.ACCESS_TOKEN_HASH_CLAIM)
                ?: throw ClientRequestException(
                    "DPoP proof is missing ${DPoPConstants.ACCESS_TOKEN_HASH_CLAIM} claim",
                )
            ensureClientInput(accessTokenHash == ShaUtils.calculateSha256Base64Url(accessToken)) {
                "DPoP proof access token hash does not match the presented access token"
            }
        }

        if (request.expectedJwkThumbprint != null && request.expectedJwkThumbprint != thumbprint) {
            throw DPoPKeyBindingException()
        }

        recordVerifiedProof(thumbprint, jti, issuedAt, currentTime)
        return VerifiedDPoPProof(thumbprint)
    }

    private suspend fun recordVerifiedProof(thumbprint: String, jti: String, issuedAt: Long, currentTime: Instant) {
        // The SHA-256 JWK thumbprint has fixed length. The jti may contain arbitrary text.
        val replayKey = ShaUtils.calculateSha256Base64Url("$thumbprint:$jti")
        val proofExpiresAt = Instant.fromEpochSeconds(issuedAt + proofMaxAgeSeconds + clockSkewSeconds + 1)
        // A faster replica or database clock can expire a claim while a slower verifier still accepts the proof.
        val retainUntil = proofExpiresAt + REPLAY_RETENTION_MARGIN
        val recorded = try {
            proofReplayRepository.recordIfUnused(ProofReplayNamespace.DPOP, replayKey, currentTime, retainUntil)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProofReplayCapacityExceededException) {
            throw DPoPReplayUnavailableException("DPoP proof replay cache is full", e)
        } catch (e: Exception) {
            throw DPoPReplayUnavailableException(cause = e)
        }
        ensureClientInput(recorded) { "DPoP proof has already been used" }
        // A shared store can finish the write after the proof itself has expired.
        require(now() < proofExpiresAt) { "DPoP proof is outside the accepted age window" }
    }

    private fun normalizeTargetUri(value: String): NormalizedTargetUri {
        val url = runCatching { Url(value) }
            .getOrElse { throw IllegalArgumentException("Invalid DPoP target URI", it) }
        require(url.host.isNotBlank()) { "DPoP target URI must be absolute" }
        require(url.user == null && url.password == null) {
            "DPoP target URI must not contain user information"
        }
        return NormalizedTargetUri(
            scheme = url.protocol.name.lowercase(),
            host = url.host.lowercase(),
            port = url.port,
            path = normalizePercentEncoding(url.encodedPath.ifBlank { "/" }),
        )
    }

    private fun normalizePercentEncoding(value: String): String = buildString(value.length) {
        var index = 0
        while (index < value.length) {
            if (value[index] == '%' && index + 2 < value.length) {
                val encoded = value.substring(index + 1, index + 3)
                val decoded = encoded.toIntOrNull(16)?.toChar()
                if (decoded != null && decoded.isUnreservedUriCharacter()) {
                    append(decoded)
                } else {
                    append('%').append(encoded.uppercase())
                }
                index += 3
            } else {
                append(value[index])
                index++
            }
        }
    }

    private fun Char.isUnreservedUriCharacter(): Boolean =
        isLetterOrDigit() || this == '-' || this == '.' || this == '_' || this == '~'

    private fun JsonObject.stringValue(name: String): String? {
        val value = this[name] ?: return null
        return (value as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() }
            ?.content
            ?: throw ClientRequestException("DPoP value $name must be a non-empty string")
    }

    private fun JsonObject.longValue(name: String): Long? {
        val value = this[name] ?: return null
        return (value as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.longOrNull
            ?: throw ClientRequestException("DPoP value $name must be an integer")
    }

    private data class NormalizedTargetUri(
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
    )

    private companion object {
        const val DEFAULT_PROOF_MAX_AGE_SECONDS = 60L
        const val DEFAULT_CLOCK_SKEW_SECONDS = 15L
        val REPLAY_RETENTION_MARGIN = 15.seconds
        const val MAX_JTI_LENGTH = 256
        const val JWK_USE = "use"
        const val JWK_SIGNATURE_USE = "sig"
        const val JWK_KEY_OPERATIONS = "key_ops"
        const val JWK_VERIFY_OPERATION = "verify"
    }
}

internal class DPoPReplayUnavailableException(
    message: String = "DPoP proof replay store is unavailable",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
