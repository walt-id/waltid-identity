package id.waltid.openid4vp.wallet.request

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.Key
import id.walt.openid4vp.clientidprefix.RegistrationCertificateTrust
import id.walt.registration.RegistrationCertificate
import id.walt.registration.registrationFixture
import id.walt.statuslist.codec.TokenStatusListCodec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.days

class RegistrationStatusSignerTest {
    @Test
    fun `the last lookup cannot return already stale combined evidence`() = runTest {
        val fixture = registrationFixture()
        val registration = RegistrationCertificate.parse(RegistrationCertificate.generate(
            fixture.claims, fixture.key, listOf(fixture.leaf.encodedDer.toByteArray().encodeToBase64()),
        ))
        val deadline = Instant.fromEpochSeconds(1_800_000_000)
        var now = deadline - 1.seconds
        val clock = object : Clock { override fun now(): Instant = now }
        var checks = 0
        assertFailsWith<RegistrationStatusUnavailableException> {
            checkRegistrationStatuses(listOf(registration, registration), {
                checks++
                if (checks == 1) deadline else (deadline + 60.seconds).also { now = deadline }
            }, clock)
        }
        assertEquals(2, checks)
        // Custom decisions intentionally have no reusable evidence deadline.
        assertEquals(null, checkRegistrationStatuses(listOf(registration, registration), { null }, clock))
        assertEquals(deadline + 60.seconds,
            checkRegistrationStatuses(listOf(registration, registration), { deadline + 60.seconds }, clock))
        var mixed = 0
        assertEquals(null, checkRegistrationStatuses(listOf(registration, registration), {
            if (++mixed == 1) deadline + 60.seconds else null
        }, clock))
    }

    @Test
    fun `explicit status signers are scoped to one URL and require current clear signed evidence`() = runTest {
        val uri = "https://registrar.example/status"
        val registrar = registrationFixture()
        val delegate = registrationFixture()
        val expired = registrationFixture {
            validity = X509Certificate.Validity(Clock.System.now() - 2.days, Clock.System.now() - 1.days)
        }
        val nonSigning = registrationFixture { extensionKeyUsage { critical = true; addKeyUsage(KeyUsage.keyAgreement) } }
        val registration = RegistrationCertificate.parse(RegistrationCertificate.generate(
            JsonObject(registrar.claims + ("status" to buildJsonObject {
                put("status_list", buildJsonObject { put("uri", uri); put("idx", 0) })
            })), registrar.key, listOf(registrar.leaf.encodedDer.toByteArray().encodeToBase64()),
        ))
        val trust = RegistrationCertificateTrust(InMemoryTrustStore(listOf(registrar.root)))
        suspend fun token(value: Byte = 0, subject: String = uri, expiredToken: Boolean = false, signer: Key = delegate.key) = CompactJws.sign(
            buildJsonObject {
                val now = Clock.System.now().epochSeconds
                put("sub", subject); put("iat", now - 60); put("exp", if (expiredToken) now - 1 else now + 60)
                put("status_list", buildJsonObject { put("bits", 1); put("lst", TokenStatusListCodec.encode(byteArrayOf(value))) })
            }.toString().encodeToByteArray(), signer, JwsAlgorithm.ES256,
            buildJsonObject { put("typ", "statuslist+jwt") },
        )
        var body = token()
        var requests = 0
        val client = HttpClient(MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler {
                requests++
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"))
            }
        }))
        try {
            assertFailsWith<IllegalArgumentException> { checkRegistrationStatus(registration, trust, client) }
            val pinned = trust.copy(statusSignerCertificates = mapOf(uri to delegate.leaf))
            checkRegistrationStatus(registration, pinned, client)
            assertFailsWith<IllegalArgumentException> {
                checkRegistrationStatus(registration, trust.copy(statusSignerCertificates = mapOf("$uri/other" to delegate.leaf)), client)
            }
            for (invalid in listOf(token(value = 1), token(subject = "$uri/other"), token(expiredToken = true), "invalid")) {
                body = invalid
                assertFailsWith<IllegalArgumentException> { checkRegistrationStatus(registration, pinned, client) }
            }
            body = token()
            val before = requests
            for (invalidSigner in listOf(expired.leaf, nonSigning.leaf)) {
                assertFailsWith<IllegalArgumentException> {
                    checkRegistrationStatus(registration, trust.copy(statusSignerCertificates = mapOf(uri to invalidSigner)), client)
                }
            }
            assertEquals(before, requests, "Reject an expired or unsuitable signer before fetching status")
            body = token(signer = registrar.key)
            checkRegistrationStatus(registration, trust, client)
        } finally { client.close() }
    }
}
