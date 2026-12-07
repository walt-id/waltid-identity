package id.walt.commons.testing

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.dpop.DPoPProofVerificationRequest
import id.walt.openid4vci.dpop.DefaultDPoPProofVerifier
import id.walt.openid4vci.repository.replay.ProofReplayNamespace
import id.walt.openid4vci.repository.replay.ProofReplayRepository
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

/** Concurrent requests can claim the same identifier once per proof type across both replicas. */
suspend fun checkProofReplayNamespaces(first: ProofReplayRepository, second: ProofReplayRepository) = coroutineScope {
    val id = Uuid.random().toString()
    val now = Clock.System.now()
    val start = CompletableDeferred<Unit>()
    val claims = ProofReplayNamespace.entries.associateWith { namespace ->
        List(8) { index ->
            val repository = if (index % 2 == 0) first else second
            async(Dispatchers.Default) {
                start.await()
                repository.recordIfUnused(namespace, id, now, now + 60.seconds)
            }
        }
    }
    start.complete(Unit)
    for ((namespace, attempts) in claims) {
        assertEquals(1, attempts.awaitAll().count { it }, namespace.name)
    }
}

/** Exercise independent verifiers against the same physical replay store. */
suspend fun checkProofReplayAcrossReplicas(
    first: ProofReplayRepository,
    second: ProofReplayRepository,
    newRepository: () -> ProofReplayRepository,
) {
    checkProofReplayNamespaces(first, second)
    val key = JWKKey.generate(KeyType.secp256r1)
    val publicKey = key.getPublicKey()
    val jwk = publicKey.exportJWKObject()
    val thumbprint = publicKey.getThumbprint()
    val jti = Uuid.random().toString()
    val target = "https://issuer.example/credential"
    val token = "test-access-token"
    suspend fun proof(time: Instant): DPoPProofVerificationRequest {
        val claims = buildJsonObject {
            put("jti", jti)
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
    val newVerifier = DefaultDPoPProofVerifier(newRepository())
    assertEquals("DPoP proof has already been used", assertFailsWith<IllegalArgumentException> {
        newVerifier.verify(proof(issued + 1.seconds))
    }.message)

    // Redis expires keys on its server clock. Cross a real deadline on every backend.
    val boundaryReplayKey = Uuid.random().toString()
    val now = Clock.System.now()
    val retainUntil = Instant.fromEpochSeconds(now.epochSeconds + 2)
    assertEquals(true, first.recordIfUnused(ProofReplayNamespace.DPOP, boundaryReplayKey, now, retainUntil))
    assertEquals(false, second.recordIfUnused(ProofReplayNamespace.DPOP, boundaryReplayKey, retainUntil - 1.nanoseconds, retainUntil + 1.seconds))
    delay(retainUntil - Clock.System.now() + 50.milliseconds)
    assertEquals(true, second.recordIfUnused(ProofReplayNamespace.DPOP, boundaryReplayKey, Clock.System.now(), retainUntil + 10.seconds))
}
