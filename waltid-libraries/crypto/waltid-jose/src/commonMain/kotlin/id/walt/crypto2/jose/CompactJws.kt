package id.walt.crypto2.jose

import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.JWK_ALGORITHM_METADATA_KEY
import id.walt.crypto2.keys.StorableKey
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.text.CharacterCodingException
import kotlin.io.encoding.Base64

data class VerifiedJws(
    val protectedHeader: JsonObject,
    val payload: ByteArray,
    val algorithm: JwsAlgorithm,
)

data class UnverifiedJws(
    val protectedHeader: JsonObject,
    val payload: ByteArray,
    val algorithm: JwsAlgorithm,
)

class InvalidJwsSignatureException : IllegalArgumentException("Invalid JWS signature")

object CompactJws {
    private val json = Json {
        explicitNulls = true
        ignoreUnknownKeys = false
    }
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    suspend fun sign(
        payload: ByteArray,
        key: Key,
        algorithm: JwsAlgorithm,
        protectedHeader: JsonObject = JsonObject(emptyMap()),
    ): String {
        validateCallerHeader(protectedHeader, algorithm)
        validateKeySpec(key, algorithm)
        val signer = requireNotNull(key.capabilities.signer) { "Key does not support signing" }
        val header = JsonObject(
            buildMap {
                put("alg", JsonPrimitive(algorithm.identifier))
                protectedHeader.forEach { (name, value) ->
                    if (name != "alg") put(name, value)
                }
            },
        )
        validateSupportedHeaderSemantics(header)
        val encodedHeader = base64Url.encode(json.encodeToString(header).encodeToByteArray())
        val encodedPayload = base64Url.encode(payload)
        val signingInput = "$encodedHeader.$encodedPayload"
        val signature = signer.sign(signingInput.encodeToByteArray(), algorithm.toSignatureAlgorithm())
        validateSignatureLength(algorithm, signature)
        return "$signingInput.${base64Url.encode(signature)}"
    }

    suspend fun verify(
        compactJws: String,
        key: Key,
        allowedAlgorithms: Set<JwsAlgorithm>,
    ): VerifiedJws {
        val parsed = parse(compactJws)
        val algorithm = parsed.decoded.algorithm
        require(algorithm in allowedAlgorithms) { "JWS algorithm is not allowed" }
        validateKeySpec(key, algorithm)
        val verifier = requireNotNull(key.capabilities.verifier) { "Key does not support verification" }
        // Signature bytes are untrusted input, so a malformed signature (wrong length, ECDSA s outside
        // the group order, ...) must surface as an invalid signature rather than a provider error.
        val verified = try {
            verifier.verify(parsed.signingInput, parsed.signature, algorithm.toSignatureAlgorithm())
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Throwable) {
            false
        }
        if (!verified) {
            throw InvalidJwsSignatureException()
        }
        return VerifiedJws(
            protectedHeader = parsed.decoded.protectedHeader,
            payload = parsed.decoded.payload,
            algorithm = algorithm,
        )
    }

    fun decodeUnverified(compactJws: String): UnverifiedJws = parse(compactJws).decoded

    /**
     * Decodes JSON claims without authenticating them or interpreting the signing algorithm.
     * This also handles unsecured JWTs from an upstream identity provider. Callers must establish
     * token authenticity separately; signature verification still rejects unsupported algorithms.
     */
    fun decodeUnverifiedClaims(compactJws: String): JsonObject {
        decodeUnverifiedHeader(compactJws)
        return decodeUnverifiedJsonSegment(compactJws, 1)
    }

    /** Reads the protected JSON header without authenticating the token or decoding its signature. */
    fun decodeUnverifiedHeader(compactJws: String): JsonObject = decodeUnverifiedJsonSegment(compactJws, 0)

    private fun decodeUnverifiedJsonSegment(compactJws: String, index: Int): JsonObject {
        val parts = compactJws.split('.')
        require(parts.size == 3) { "Expected three compact JWT segments" }
        val decoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
        val text = try {
            decoder.decode(parts[index]).decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            throw IllegalArgumentException("Invalid UTF-8 in compact JWT JSON segment", failure)
        }
        return json.parseToJsonElement(text).jsonObject
    }

    suspend fun verify(
        compactJws: String,
        key: Key,
        expectedAlgorithm: JwsAlgorithm,
    ): VerifiedJws = verify(compactJws, key, setOf(expectedAlgorithm))

    private fun validateCallerHeader(header: JsonObject, algorithm: JwsAlgorithm) {
        header["alg"]?.let {
            require(it is JsonPrimitive && it.content == algorithm.identifier) {
                "Protected alg header conflicts with requested JWS algorithm"
            }
        }
    }

    private fun validateSupportedHeaderSemantics(header: JsonObject) {
        require("b64" !in header) { "The b64 protected header is not supported" }
        require("crit" !in header) { "Critical JWS headers are not supported" }
    }

    private fun validateKeySpec(key: Key, algorithm: JwsAlgorithm) {
        (key as? StorableKey)?.storedKey?.metadata?.get(JWK_ALGORITHM_METADATA_KEY)?.let { declared ->
            require(declared == algorithm.identifier) {
                "JWK algorithm $declared does not permit ${algorithm.identifier}"
            }
        }
        require(key.capabilities.supportsSignatureAlgorithm(algorithm.toSignatureAlgorithm())) {
            "Key does not support ${algorithm.identifier}"
        }
        require(key.spec.supportsJwsAlgorithm(algorithm)) {
            "Key specification ${key.spec} is incompatible with ${algorithm.identifier}"
        }
    }

    private fun validateSignatureLength(algorithm: JwsAlgorithm, signature: ByteArray) {
        val expectedLength = when (algorithm) {
            JwsAlgorithm.ES256, JwsAlgorithm.ES256K -> 64
            JwsAlgorithm.ES384 -> 96
            JwsAlgorithm.ES512 -> 132
            else -> return
        }
        require(signature.size == expectedLength) {
            "${algorithm.identifier} signature must be $expectedLength bytes"
        }
    }

    private fun parse(compactJws: String): ParsedJws {
        val parts = compactJws.split('.')
        require(parts.size == 3) { "Compact JWS must have exactly three parts" }
        require(parts[0].isNotEmpty()) { "JWS protected header cannot be empty" }
        require(parts[2].isNotEmpty()) { "JWS signature cannot be empty" }
        require(parts.none { '=' in it }) { "Compact JWS must use unpadded base64url" }
        val header = json.parseToJsonElement(
            base64Url.decode(parts[0]).decodeToString(throwOnInvalidSequence = true),
        ) as? JsonObject ?: throw IllegalArgumentException("JWS protected header must be a JSON object")
        validateSupportedHeaderSemantics(header)
        val algorithmHeader = header["alg"] as? JsonPrimitive
            ?: throw IllegalArgumentException("JWS alg header is missing or invalid")
        require(algorithmHeader.isString) { "JWS alg header must be a string" }
        val algorithm = JwsAlgorithm.parse(algorithmHeader.content)
        // kotlin.io.encoding.Base64 rejects non-zero pad bits ("The pad bits must be zeros"), so a signature has
        // exactly one base64url spelling and the compact token is not malleable. No extra canonicality check is
        // needed here; CompactJwsTest pins this so a laxer decoder would fail the build rather than reintroduce
        // malleable tokens (which would break every replay defence keyed on the serialized JWS).
        val signature = base64Url.decode(parts[2])
        validateSignatureLength(algorithm, signature)
        return ParsedJws(
            decoded = UnverifiedJws(
                protectedHeader = header,
                payload = base64Url.decode(parts[1]),
                algorithm = algorithm,
            ),
            signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray(),
            signature = signature,
        )
    }

    private data class ParsedJws(
        val decoded: UnverifiedJws,
        val signingInput: ByteArray,
        val signature: ByteArray,
    )
}
