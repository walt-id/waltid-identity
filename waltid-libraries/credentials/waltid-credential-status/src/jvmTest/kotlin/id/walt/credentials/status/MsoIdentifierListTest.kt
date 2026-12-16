@file:OptIn(ExperimentalSerializationApi::class, ExperimentalUnsignedTypes::class)

package id.walt.credentials.status

import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.model.IETFStatusPolicyAttribute
import id.walt.policies2.vc.policies.status.validator.MsoIdentifierListValidator
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.CborInteger
import kotlinx.serialization.cbor.CborByteString
import kotlinx.serialization.cbor.CborFloat
import kotlinx.serialization.cbor.CborMap
import kotlinx.serialization.cbor.CborString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.time.Instant
import kotlin.time.Clock
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MsoIdentifierListTest {
    @Test
    fun freshlyServedIdentifierListsUseTheTimeAfterRetrieval() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val uri = "https://status.example/fresh-identifiers"
        val credential = issuer.credential(Status(identifierList = Status.IdentifierListInfo(byteArrayOf(1), UniformResourceIdentifier(uri))))
        val reference = requireNotNull(MDocEntryExtractor().extractIdentifierList(credential))
        HttpClient(MockEngine {
            val now = Clock.System.now()
            val notBefore = now.epochSeconds.toDouble() + now.nanosecondsOfSecond / 1_000_000_000.0
            val body = issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(5) to CborFloat(notBefore))) })
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/identifierlist+cwt"))
        }).use { client ->
            CredentialFetcher(client).use { fetcher ->
                val result = MsoIdentifierListValidator(fetcher).validate(reference, IETFStatusPolicyAttribute(value = 0u), credential)
                assertTrue(result.isSuccess, result.exceptionOrNull()?.message)
            }
        }
    }

    @Test
    fun missingOutOfBandIacaIsRejectedWhileAnExplicitMsoTrustPointWorks() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val uri = "https://status.example/identifier-trust"
        val reference = Status.IdentifierListInfo(byteArrayOf(1), UniformResourceIdentifier(uri))
        val body = issuer.identifierList(uri, emptyList())
        HttpClient(MockEngine { respond(body, headers = headersOf(HttpHeaders.ContentType, "application/identifierlist+cwt")) }).use { client ->
            CredentialFetcher(client).use { fetcher ->
                val validator = MsoIdentifierListValidator(fetcher)
                val missing = issuer.credential(Status(identifierList = reference), includeCa = false)
                val rejected = validator.evaluate(requireNotNull(MDocEntryExtractor().extractIdentifierList(missing)), missing)
                assertEquals(CheckFailure.Reason.UNAUTHORIZED_SIGNER,
                    assertIs<CredentialStatusException>(rejected.exceptionOrNull()).reason)
                assertTrue(rejected.exceptionOrNull()?.cause?.message.orEmpty().contains("authority is unavailable"))
                val explicit = issuer.credential(Status(identifierList = reference.copy(certificate = issuer.ca.encodedDer.toByteArray())), includeCa = false)
                assertEquals(0u, validator.evaluate(requireNotNull(MDocEntryExtractor().extractIdentifierList(explicit)), explicit).getOrThrow().value)
            }
        }
    }

    @Test
    fun storedMsoMechanismsCannotBeConfusedOrRebound() {
        val identifier = CredentialStatusEntry.Mso("reference", Check.NotChecked, StatusProtocol.ISO_MSO_IDENTIFIER_LIST)
        val bits = CredentialStatusEntry.Mso("reference", Check.NotChecked)
        assertFalse(identifier.matches(bits))
        assertFalse(identifier == bits)
        assertEquals(2, setOf(identifier, bits).size)
        assertEquals(identifier, Json.decodeFromString<CredentialStatusEntry>(Json.encodeToString<CredentialStatusEntry>(identifier)))
        assertFails { Json.decodeFromString<CredentialStatusEntry>(
            """{"type":"mso","referenceId":"reference","protocol":"TOKEN_STATUS_LIST","check":{"type":"not_checked"}}"""
        ) }
        assertEquals(StatusProtocol.ISO_MSO_IDENTIFIER_LIST,
            identifier.withFailure(CheckFailure.Reason.TRANSPORT, Instant.fromEpochSeconds(0)).protocol)
    }

    @Test
    fun walletAndExplicitValidatorEvaluateIdentifierMembershipWithAuthenticatedMdocs() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val uri = "https://status.example/identifier-list"
        val identifier = byteArrayOf(0, 1, 2, -1)
        val credential = issuer.credential(Status(identifierList = Status.IdentifierListInfo(identifier, UniformResourceIdentifier(uri))))
        val reference = requireNotNull(MDocEntryExtractor().extractIdentifierList(credential))
        var body = issuer.identifierList(uri, listOf(identifier))
        var requests = 0
        HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                assertEquals("application/identifierlist+cwt", request.headers[HttpHeaders.Accept])
                requests++
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/identifierlist+cwt"))
            }
        })).use { client ->
            CredentialFetcher(client).use { fetcher ->
                val validator = MsoIdentifierListValidator(fetcher)
                val resolver = CredentialStatusResolver(client, backgroundScope, { issuer.at })
                try {
                    assertIs<Check.NotChecked>(assertIs<CredentialStatusEntry.Mso>(resolver.discover(credential).entries.single()).check)
                    assertEquals(0, requests)
                    assertEquals(1u, validator.evaluate(reference, credential, at = issuer.at).getOrThrow().value)
                    val revoked = resolver.resolve(credential).metadata
                    assertEquals(StatusMeaning.REVOKED, revoked.entries.single().meaning)
                    assertEquals(StatusProtocol.ISO_MSO_IDENTIFIER_LIST, revoked.entries.single().protocol)
                    val failed = validator.validate(reference, IETFStatusPolicyAttribute(value = 0u), credential)
                    assertTrue(failed.exceptionOrNull()?.message.orEmpty().contains("got 1"))
                    val restored = Json.decodeFromString<CredentialStatus>(Json.encodeToString(revoked))
                    assertEquals(StatusMeaning.REVOKED, restored.entries.single().meaning)
                    assertEquals(StatusProtocol.ISO_MSO_IDENTIFIER_LIST, restored.entries.single().protocol)
                    assertEquals(StatusMeaning.REVOKED, restored.entries.single().historical(issuer.at).meaning)
                    body = issuer.identifierList(uri, listOf(byteArrayOf(3), byteArrayOf(4), byteArrayOf(5)))
                    assertEquals(StatusMeaning.CLEAR, resolver.resolve(credential, force = true).metadata.entries.single().meaning)
                    assertTrue(validator.validate(reference, IETFStatusPolicyAttribute(value = 0u), credential).isSuccess)

                    val malformed = listOf(
                        issuer.identifierList(uri, emptyList(), expiry = issuer.at.epochSeconds - 1),
                        issuer.identifierList(uri, emptyList(), expiry = null),
                        issuer.identifierList(uri, emptyList(), protectedChain = false),
                        issuer.identifierList(uri, emptyList(), type = "application/statuslist+cwt"),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(2) to CborString("https://status.example/other"))) }),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(5) to CborInteger(issuer.at.epochSeconds + 3600))) }),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(65533) to CborMap(emptyMap()))) }),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it - CborInteger(65530)) }),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(65530) to CborString("malformed"))) }),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(65530) to CborMap(mapOf(
                            CborString("identifiers") to CborMap(mapOf(CborString("not bytes") to CborMap(emptyMap()))))))) }),
                        issuer.identifierList(uri, emptyList()).drop(1).toByteArray(),
                        issuer.identifierList(uri, emptyList(), editClaims = { CborMap(it + (CborInteger(65530) to CborMap(mapOf(
                            CborString("identifiers") to CborMap(mapOf(CborByteString(identifier) to CborString("not a map"))))))) }),
                        issuer.identifierList(uri, emptyList()).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() },
                    )
                    for (candidate in malformed) {
                        body = candidate
                        assertTrue(validator.validate(reference, IETFStatusPolicyAttribute(value = 0u), credential).isFailure)
                        assertTrue(resolver.resolve(credential, force = true).metadata.hasCheckError)
                    }
                    body = issuer.identifierList(uri, emptyList(), certificate = issuer.unrelatedCertificate())
                    assertTrue(validator.validate(reference, IETFStatusPolicyAttribute(value = 0u), credential).isFailure)
                    assertEquals(CheckFailure.Reason.UNAUTHORIZED_SIGNER,
                        resolver.resolve(credential, force = true).metadata.entries.single().failure)
                } finally { resolver.close() }
            }
        }
    }
}
