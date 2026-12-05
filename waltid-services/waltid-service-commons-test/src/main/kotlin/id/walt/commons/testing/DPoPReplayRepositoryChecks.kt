package id.walt.commons.testing

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.dpop.DPoPProofReplayRepository
import id.walt.openid4vci.dpop.DPoPProofVerificationRequest
import id.walt.openid4vci.dpop.DefaultDPoPProofVerifier
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Exercise independent verifiers against the same physical replay store. */
suspend fun checkDPoPReplayAcrossReplicas(
    first: DPoPProofReplayRepository,
    second: DPoPProofReplayRepository,
    afterRestart: () -> DPoPProofReplayRepository,
) {
    val key = JWKKey.generate(KeyType.secp256r1)
    val publicKey = key.getPublicKey()
    val jwk = publicKey.exportJWKObject()
    val thumbprint = publicKey.getThumbprint()
    val id = Uuid.random().toString()
    val target = "https://issuer.example/credential"
    val token = "test-access-token"
    suspend fun proof(time: Instant): DPoPProofVerificationRequest {
        val claims = buildJsonObject {
            put("jti", id)
            put("iat", time.epochSeconds)
            put("htm", "POST")
            put("htu", target)
            put("ath", ShaUtils.calculateSha256Base64Url(token))
        }
        val headers = mapOf("typ" to JsonPrimitive("dpop+jwt"), "jwk" to jwk)
        return DPoPProofVerificationRequest(
            proofJwt = key.signJws(claims.toString().encodeToByteArray(), headers),
            method = "POST",
            targetUri = target,
            accessToken = token,
            expectedJwkThumbprint = thumbprint,
        )
    }

    val verifiers = listOf(first, second).map { DefaultDPoPProofVerifier(it) }
    val issued = Clock.System.now()
    val request = proof(issued)
    assertFailsWith<IllegalArgumentException> { verifiers.first().verify(request.copy(accessToken = "wrong-token")) }
    val results = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val jobs = verifiers.map { verifier ->
            async(Dispatchers.Default) {
                start.await()
                runCatching { verifier.verify(request).jwkThumbprint }
            }
        }
        start.complete(Unit)
        jobs.awaitAll()
    }
    assertEquals(thumbprint, results.single { it.isSuccess }.getOrThrow())
    assertEquals("DPoP proof has already been used", results.single { it.isFailure }.exceptionOrNull()?.message)
    val restarted = DefaultDPoPProofVerifier(afterRestart())
    assertEquals("DPoP proof has already been used", assertFailsWith<IllegalArgumentException> {
        restarted.verify(proof(issued + 1.seconds))
    }.message)

    // Redis expires keys on its server clock. Cross a real deadline on every backend.
    val boundaryId = Uuid.random().toString()
    val now = Clock.System.now()
    val expiresAt = Instant.fromEpochSeconds(now.epochSeconds + 2)
    assertEquals(true, first.recordIfUnused(boundaryId, now, expiresAt))
    assertEquals(false, second.recordIfUnused(boundaryId, expiresAt - 1.nanoseconds, expiresAt + 1.seconds))
    delay(expiresAt - Clock.System.now() + 50.milliseconds)
    assertEquals(true, second.recordIfUnused(boundaryId, Clock.System.now(), expiresAt + 10.seconds))
}
