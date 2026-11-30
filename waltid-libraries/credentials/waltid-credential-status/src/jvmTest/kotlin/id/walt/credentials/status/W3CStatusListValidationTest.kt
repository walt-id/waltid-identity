package id.walt.credentials.status

import id.walt.credentials.utils.JwtUtils
import id.walt.credentials.CredentialParser
import id.walt.statuslist.codec.RevocationList2020Codec
import id.walt.statuslist.model.IndexedStatus
import id.walt.policies2.vc.policies.status.Base64UrlHandler
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.content.JwtParser
import id.walt.policies2.vc.policies.status.entry.W3CEntryExtractor
import id.walt.policies2.vc.policies.status.bit.BitValueReaderFactory
import id.walt.policies2.vc.policies.status.expansion.W3cStatusListExpansionAlgorithmFactory
import id.walt.policies2.vc.policies.status.model.W3CEntry
import id.walt.policies2.vc.policies.status.model.W3CStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.reader.W3CStatusValueReader
import id.walt.policies2.vc.policies.status.reader.format.JwtFormatMatcher
import id.walt.policies2.vc.policies.status.signature.StatusListSignatureVerifier
import id.walt.policies2.vc.policies.status.validator.W3CStatusValidator
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class W3CStatusListValidationTest {
    private fun validator(client: HttpClient, now: () -> Instant) = W3CStatusValidator(
        CredentialFetcher(client, now), W3CStatusValueReader(JwtFormatMatcher(), JwtParser()),
        BitValueReaderFactory(), W3cStatusListExpansionAlgorithmFactory(Base64UrlHandler()),
        signatureVerifier = StatusListSignatureVerifier(),
    )

    @Test
    fun freshlyServedListsAreCheckedAfterRetrievalWithFullTimePrecision() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.w3cCredential()
        val entry = Json.decodeFromJsonElement<W3CEntry>(W3CEntryExtractor().extract(credential)!!.jsonArray.single())
        HttpClient(MockEngine {
            val now = Clock.System.now()
            val claims = JwtUtils.parseJwt(issuer.w3cList()).second
            val vc = claims.getValue("vc").jsonObject
            respond(issuer.sign(JsonObject(claims + ("vc" to JsonObject(vc + mapOf(
                "validFrom" to JsonPrimitive(now.toString()), "validUntil" to JsonPrimitive((now + 1.hours).toString()),
            )))), "vc+jwt"))
        }).use { client ->
            val validator = validator(client) { Clock.System.now() }
            val attribute = W3CStatusPolicyAttribute(value = 0u, purpose = entry.purpose, type = "BitstringStatusList")
            val result = validator.validate(entry, attribute, credential, null)
            assertTrue(result.isSuccess, result.exceptionOrNull()?.message)
            assertEquals(0u, validator.evaluate(entry, attribute, credential, null).getOrThrow().value)
        }
    }

    @Test
    fun expiredSignedListFailsForCachedAndFreshBodiesWhileCredentialRemainsCurrent() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.w3cCredential()
        issuer.key.verifyJws(requireNotNull(credential.signed)).getOrThrow()
        val entry = Json.decodeFromJsonElement<W3CEntry>(W3CEntryExtractor().extract(credential)!!.jsonArray.single())
        val initial = Instant.fromEpochSeconds(1_800_000_000)
        for (cache in listOf(false, true)) {
            var now = initial
            var requests = 0
            val body = issuer.w3cList(validUntil = (initial + 10.seconds).toString())
            val client = HttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler {
                    requests++
                    respond(body, headers = Headers.build {
                        append(HttpHeaders.ContentType, "application/vc+jwt")
                        if (cache) append(HttpHeaders.CacheControl, "max-age=3600")
                    })
                }
            }))
            try {
                val check = validator(client) { now }
                val valid = check.evaluate(entry, W3CStatusPolicyAttribute(value = 0u, purpose = entry.purpose,
                    type = "BitstringStatusList"), credential, null, nowEpochSeconds = now.epochSeconds)
                assertEquals(0u, valid.getOrThrow().value)
                now += 11.seconds
                val expired = check.evaluate(entry, W3CStatusPolicyAttribute(value = 0u, purpose = entry.purpose,
                    type = "BitstringStatusList"), credential, null, nowEpochSeconds = now.epochSeconds)
                assertTrue(expired.isFailure)
                assertEquals(CheckFailure.Reason.INVALID_VALIDITY, (expired.exceptionOrNull() as CredentialStatusException).reason)
                assertEquals(if (cache) 1 else 2, requests)
            } finally { client.close() }
        }
    }

    @Test
    fun signedJwtAndVcValidityAndIdentityAreCheckedBeforeTheStatusValue() = runTest {
        val issuer = StatusTestIssuer.create()
        val at = Instant.fromEpochSeconds(1_800_000_000)
        val credential = issuer.w3cCredential()
        val entry = Json.decodeFromJsonElement<W3CEntry>(W3CEntryExtractor().extract(credential)!!.jsonArray.single())
        val original = JwtUtils.parseJwt(issuer.w3cList()).second
        val vc = original.getValue("vc").jsonObject
        val candidates = listOf(
            JsonObject(original + ("nbf" to JsonPrimitive(at.epochSeconds + 1))),
            JsonObject(original + ("exp" to JsonPrimitive(at.epochSeconds))),
            JsonObject(original + ("jti" to JsonPrimitive("https://status.example/other"))),
        ) + listOf(
            "validFrom" to JsonPrimitive((at + 1.seconds).toString()),
            "issuanceDate" to JsonPrimitive((at + 1.seconds).toString()),
            "validUntil" to JsonPrimitive(at.toString()),
            "expirationDate" to JsonPrimitive(at.toString()),
            "id" to JsonPrimitive("https://status.example/other"),
            "validUntil" to JsonPrimitive("not-a-date"),
        ).map { (name, value) -> JsonObject(original + ("vc" to JsonObject(vc + (name to value)))) }
        for (candidate in candidates) {
            val body = issuer.sign(candidate, "vc+jwt")
            val client = HttpClient(MockEngine { respond(body) })
            try {
                val result = validator(client) { at }.evaluate(entry,
                    W3CStatusPolicyAttribute(value = 0u, purpose = entry.purpose, type = "BitstringStatusList"),
                    credential, null, nowEpochSeconds = at.epochSeconds)
                assertTrue(result.isFailure, "Invalid signed list claims must not be accepted: ${candidate.keys}")
            } finally { client.close() }
        }
    }

    @Test
    fun legacyRevocationList2020UsesOriginalFieldsAndImplicitPurpose() = runTest {
        val issuer = StatusTestIssuer.create()
        val original = JwtUtils.parseJwt(requireNotNull(issuer.w3cCredential().signed)).second
        val vc = original.getValue("vc").jsonObject
        val reference = vc.getValue("credentialStatus").jsonArray.single().jsonObject
        val legacyReference = JsonObject(mapOf(
            "type" to JsonPrimitive("RevocationList2020Status"),
            "revocationListIndex" to JsonPrimitive("0"),
            "revocationListCredential" to reference.getValue("statusListCredential"),
        ))
        val credential = CredentialParser.detectAndParse(issuer.sign(JsonObject(original +
            ("vc" to JsonObject(vc + ("credentialStatus" to legacyReference)))))).second
        issuer.key.verifyJws(requireNotNull(credential.signed)).getOrThrow()
        val entry = Json.decodeFromJsonElement<W3CEntry>(W3CEntryExtractor().extract(credential)!!)
        assertEquals("revocation", entry.purpose)
        val listClaims = JwtUtils.parseJwt(issuer.w3cList()).second
        val listVc = listClaims.getValue("vc").jsonObject
        for (value in listOf(0u, 1u)) {
            val subject = JsonObject(mapOf(
                "type" to JsonPrimitive("RevocationList2020"),
                "encodedList" to JsonPrimitive(RevocationList2020Codec.encode(listOf(IndexedStatus(0, value)), 1, 16384)),
            ))
            val body = issuer.sign(JsonObject(listClaims + ("vc" to JsonObject(listVc + mapOf(
                "type" to JsonPrimitive("RevocationList2020Credential"), "credentialSubject" to subject,
            )))), "vc+jwt")
            HttpClient(MockEngine { respond(body) }).use { client ->
                val result = validator(client) { Instant.fromEpochSeconds(1_800_000_000) }.validate(entry,
                    W3CStatusPolicyAttribute(value = 0u, purpose = "revocation", type = "RevocationList2020"), credential, null)
                assertEquals(value == 0u, result.isSuccess, result.exceptionOrNull()?.message)
            }
        }
    }

    @Test
    fun stringAndArrayPurposesAcceptOnlyTheReferencedPurpose() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.w3cCredential()
        val entry = Json.decodeFromJsonElement<W3CEntry>(W3CEntryExtractor().extract(credential)!!.jsonArray.single())
        val at = Instant.fromEpochSeconds(1_800_000_000)
        for (purposes in listOf(listOf("revocation"), listOf("suspension", "revocation"), listOf("suspension"))) {
            val body = issuer.w3cList(purposes = purposes)
            val client = HttpClient(MockEngine { respond(body) })
            try {
                val result = validator(client) { at }.evaluate(entry,
                    W3CStatusPolicyAttribute(value = 0u, purpose = entry.purpose, type = "BitstringStatusList"),
                    credential, null, nowEpochSeconds = at.epochSeconds)
                assertEquals("revocation" in purposes, result.isSuccess, result.exceptionOrNull()?.message)
            } finally { client.close() }
        }
    }
}
