package id.walt.credentials.status

import id.walt.credentials.CredentialParser
import id.walt.credentials.utils.JwtUtils
import id.walt.policies2.vc.policies.status.entry.IETFEntryExtractor
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.entry.W3CEntryExtractor
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class WrappedJwtStatusTest {
    @Test
    fun outerSignedReferenceControlsClearAndRevokedStatusWhileAbsenceDoesNotFetch() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.credential()
        issuer.key.verifyJws(requireNotNull(credential.signed)).getOrThrow()
        assertNotNull(IETFEntryExtractor(MDocEntryExtractor()).extract(credential))
        var value = 0u
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(issuer.list(value), headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
            }
        }))
        val resolver = CredentialStatusResolver(client, backgroundScope, { Instant.fromEpochSeconds(1_800_000_000) })
        try {
            assertEquals(StatusMeaning.CLEAR, resolver.resolve(credential).metadata.entries.single().meaning)
            value = 1u
            assertEquals(StatusMeaning.INVALID, resolver.resolve(credential, force = true).metadata.entries.single().meaning)
            val claims = JwtUtils.parseJwt(requireNotNull(credential.signed)).second
            val absent = CredentialParser.detectAndParse(issuer.sign(JsonObject(claims - "status"))).second
            issuer.key.verifyJws(requireNotNull(absent.signed)).getOrThrow()
            assertNull(IETFEntryExtractor(MDocEntryExtractor()).extract(absent))
            assertTrue(resolver.resolve(absent).metadata.entries.isEmpty())
            assertEquals(2, requests)
        } finally {
            resolver.close()
            client.close()
        }
    }

    @Test
    fun legacyAliasesRemainReadableButConflictingSignedReferencesFail() = runTest {
        val issuer = StatusTestIssuer.create()
        val claims = JwtUtils.parseJwt(requireNotNull(issuer.w3cCredential().signed)).second
        val vc = claims.getValue("vc").jsonObject
        val original = JsonObject(mapOf(
            "type" to JsonPrimitive("RevocationList2020Status"),
            "revocationListIndex" to JsonPrimitive("0"),
            "revocationListCredential" to JsonPrimitive(issuer.uri),
        ))
        suspend fun credential(reference: JsonObject) = CredentialParser.detectAndParse(issuer.sign(
            JsonObject(claims + ("vc" to JsonObject(vc + ("credentialStatus" to reference)))),
        )).second
        val legacy = credential(original)
        val aliases = credential(JsonObject(mapOf(
            "type" to JsonPrimitive("RevocationList2020Status"),
            "statusListIndex" to JsonPrimitive("0"),
            "statusListCredential" to JsonPrimitive(issuer.uri),
        )))
        issuer.key.verifyJws(requireNotNull(aliases.signed)).getOrThrow()
        assertEquals(W3CEntryExtractor().extract(legacy), W3CEntryExtractor().extract(aliases))
        for ((name, value) in listOf("statusListIndex" to "1", "statusListCredential" to "https://status.example/other")) {
            val conflict = credential(JsonObject(original + (name to JsonPrimitive(value))))
            assertFailsWith<IllegalArgumentException> { W3CEntryExtractor().extract(conflict) }
        }
    }

    @Test
    fun w3cReferenceComesFromTheNestedSignedVc() = runTest {
        val issuer = StatusTestIssuer.create()
        val credential = issuer.w3cCredential()
        val claims = JwtUtils.parseJwt(requireNotNull(credential.signed)).second
        val vc = claims.getValue("vc").jsonObject
        val reference = vc.getValue("credentialStatus").jsonArray.single()
        val signed = issuer.sign(JsonObject(claims + ("vc" to JsonObject(vc + ("credentialStatus" to reference)))))
        issuer.key.verifyJws(signed).getOrThrow()
        val parsed = CredentialParser.detectAndParse(signed).second
        assertEquals(reference, W3CEntryExtractor().extract(parsed))
        assertNull(IETFEntryExtractor(MDocEntryExtractor()).extract(parsed))
    }
}
