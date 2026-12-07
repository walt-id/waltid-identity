package id.walt.openid4vci.dpop

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.replay.ProofReplayNamespace
import id.walt.openid4vci.replay.ProofReplayRepository
import id.walt.openid4vci.tokens.jwt.JwtHeaderParams
import id.walt.openid4vci.tokens.jwt.JwtPayloadClaims
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class DefaultDPoPProofVerifierTest {

    @Test
    fun `released JVM callers can construct the verifier without arguments`() {
        DefaultDPoPProofVerifier::class.java.getConstructor().newInstance()
    }

    @Test
    fun `released JVM default argument bridges construct and copy requests without losing the key binding`() {
        val type = DPoPProofVerificationRequest::class.java
        val string = String::class.java
        val mask = Integer.TYPE
        val constructor = type.getConstructor(
            string, string, string, string, mask, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"),
        )
        val request = constructor.newInstance("proof", "POST", TOKEN_ENDPOINT_URI, null, 0b1000, null)
        assertEquals(DPoPProofVerificationRequest("proof", "POST", TOKEN_ENDPOINT_URI), request)

        val bound = request.copy(expectedJwkThumbprint = "bound-key")
        val copy = type.getMethod("copy\$default", type, string, string, string, string, mask, Any::class.java)
        val copied = copy.invoke(null, bound, null, "GET", null, null, 0b1101, null)
        assertEquals(bound.copy(method = "GET", expectedJwkThumbprint = "bound-key"), copied)
    }

    @Test
    fun `verifies a token endpoint proof and returns its JWK thumbprint`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(key = key, targetUri = TOKEN_ENDPOINT_URI)

        val verified = verifier.verify(
            DPoPProofVerificationRequest(
                proofJwt = proof,
                method = "POST",
                targetUri = TOKEN_ENDPOINT_URI,
            ),
        )

        assertEquals(key.getPublicKey().getThumbprint(), verified.jwkThumbprint)
    }

    @Test
    fun `verifies ath when an access token is presented`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(
            key = key,
            targetUri = CREDENTIAL_ENDPOINT_URI,
            accessToken = ACCESS_TOKEN,
        )

        verifier.verify(
            DPoPProofVerificationRequest(
                proofJwt = proof,
                method = "POST",
                targetUri = CREDENTIAL_ENDPOINT_URI,
                accessToken = ACCESS_TOKEN,
            ),
        )
    }

    @Test
    fun `rejects a proof created for another access token`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(
            key = key,
            targetUri = CREDENTIAL_ENDPOINT_URI,
            accessToken = "another-access-token",
        )

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = proof,
                    method = "POST",
                    targetUri = CREDENTIAL_ENDPOINT_URI,
                    accessToken = ACCESS_TOKEN,
                ),
            )
        }
    }

    @Test
    fun `a faster store retains the bound proof through its last valid second`() = runTest {
        var time = NOW
        val inMemoryRepository = InMemoryProofReplayRepository()
        val store = ProofReplayRepository { namespace, replayKey, _, retainUntil ->
            inMemoryRepository.recordIfUnused(namespace, replayKey, time + 15.seconds, retainUntil)
        }
        fun replica() = DefaultDPoPProofVerifier(store, now = { time })
        val key = JWKKey.generate(KeyType.secp256r1)
        val thumbprint = key.getPublicKey().getThumbprint()
        suspend fun request(iat: Instant = NOW) = DPoPProofVerificationRequest(
            createProof(key, CREDENTIAL_ENDPOINT_URI, ACCESS_TOKEN, issuedAt = iat),
            "POST", CREDENTIAL_ENDPOINT_URI, ACCESS_TOKEN, thumbprint,
        )
        val original = request()
        assertFailsWith<DPoPKeyBindingException> { replica().verify(original.copy(expectedJwkThumbprint = "another-key")) }
        assertFailsWith<IllegalArgumentException> { replica().verify(original.copy(accessToken = "another-token")) }
        assertEquals(thumbprint, replica().verify(original).jwkThumbprint)
        val signedAgain = request(NOW + 1.seconds)
        assertNotEquals(original.proofJwt, signedAgain.proofJwt)
        time = NOW + 76.seconds - 1.nanoseconds
        assertEquals("DPoP proof has already been used",
            assertFailsWith<IllegalArgumentException> { replica().verify(signedAgain) }.message)
        time = NOW + 76.seconds
        assertEquals("DPoP proof is outside the accepted age window",
            assertFailsWith<IllegalArgumentException> { replica().verify(original) }.message)
        assertEquals(thumbprint, replica().verify(request(time)).jwkThumbprint)
    }

    @Test
    fun `rejects a proof created for another endpoint`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(key = key, targetUri = TOKEN_ENDPOINT_URI)

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = proof,
                    method = "POST",
                    targetUri = CREDENTIAL_ENDPOINT_URI,
                ),
            )
        }
    }

    @Test
    fun `rejects non-string DPoP claims`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(
            key = key,
            targetUri = TOKEN_ENDPOINT_URI,
            method = JsonPrimitive(123),
        )

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = proof,
                    method = "POST",
                    targetUri = TOKEN_ENDPOINT_URI,
                ),
            )
        }
    }

    @Test
    fun `rejects non-string optional JWK members`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val malformedJwk = buildJsonObject {
            key.getPublicKey().exportJWKObject().forEach { (name, value) -> put(name, value) }
            put(JwtHeaderParams.ALGORITHM, 123)
        }
        val proof = createProofWithJwkHeader(key, malformedJwk)

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = proof,
                    method = "POST",
                    targetUri = TOKEN_ENDPOINT_URI,
                ),
            )
        }
    }

    @Test
    fun `rejects non-array JWK key operations`() = runTest {
        val key = JWKKey.generate(KeyType.secp256r1)
        val malformedJwk = buildJsonObject {
            key.getPublicKey().exportJWKObject().forEach { (name, value) -> put(name, value) }
            put(JWK_KEY_OPERATIONS, "verify")
        }
        val proof = createProofWithJwkHeader(key, malformedJwk)

        assertFailsWith<IllegalArgumentException> {
            verifier.verify(
                DPoPProofVerificationRequest(
                    proofJwt = proof,
                    method = "POST",
                    targetUri = TOKEN_ENDPOINT_URI,
                ),
            )
        }
    }

    @Test
    fun `a proof expiring during storage cannot be accepted`() = runTest {
        var time = NOW
        val proofExpiresAt = NOW + 61.seconds
        val verifier = DefaultDPoPProofVerifier(
            replayRepository = ProofReplayRepository { _, _, _, retainUntil ->
                assertEquals(proofExpiresAt + 15.seconds, retainUntil)
                time = proofExpiresAt
                true
            },
            clockSkewSeconds = 0,
            now = { time },
        )
        val key = JWKKey.generate(KeyType.secp256r1)
        val proof = createProof(key, CREDENTIAL_ENDPOINT_URI, ACCESS_TOKEN)
        assertFailsWith<IllegalArgumentException> {
            verifier.verify(DPoPProofVerificationRequest(proof, "POST", CREDENTIAL_ENDPOINT_URI, ACCESS_TOKEN))
        }
    }

    private suspend fun createProof(
        key: JWKKey,
        targetUri: String,
        accessToken: String? = null,
        method: JsonPrimitive = JsonPrimitive("POST"),
        issuedAt: Instant = NOW,
    ): String = key.signJws(
        buildJsonObject {
            put(JwtPayloadClaims.JWT_ID, "proof-id")
            put(DPoPConstants.HTTP_METHOD_CLAIM, method)
            put(DPoPConstants.HTTP_URI_CLAIM, targetUri)
            put(JwtPayloadClaims.ISSUED_AT, issuedAt.epochSeconds)
            accessToken?.let {
                put(DPoPConstants.ACCESS_TOKEN_HASH_CLAIM, ShaUtils.calculateSha256Base64Url(it))
            }
        }.toString().encodeToByteArray(),
        headers = mapOf(
            JwtHeaderParams.TYPE to JsonPrimitive(DPoPConstants.JWT_TYPE),
            JwtHeaderParams.JSON_WEB_KEY to key.getPublicKey().exportJWKObject(),
        ),
    )

    private suspend fun createProofWithJwkHeader(key: JWKKey, jwk: JsonObject): String {
        val validProof = createProof(key, TOKEN_ENDPOINT_URI)
        val parts = validProof.split('.')
        check(parts.size == 3) { "Expected a compact JWS" }
        val header = buildJsonObject {
            put(JwtHeaderParams.ALGORITHM, DPoPConstants.ES256)
            put(JwtHeaderParams.TYPE, DPoPConstants.JWT_TYPE)
            put(JwtHeaderParams.JSON_WEB_KEY, jwk)
        }.toString().encodeToByteArray().encodeToBase64Url()
        return "$header.${parts[1]}.${parts[2]}"
    }

    private companion object {
        val NOW = Instant.fromEpochSeconds(1_800_000_000)
        val verifier = DefaultDPoPProofVerifier(now = { NOW })
        const val TOKEN_ENDPOINT_URI = "https://issuer.example/token"
        const val CREDENTIAL_ENDPOINT_URI = "https://issuer.example/credential"
        const val ACCESS_TOKEN = "client-two-access-token"
        const val JWK_KEY_OPERATIONS = "key_ops"
    }
}
