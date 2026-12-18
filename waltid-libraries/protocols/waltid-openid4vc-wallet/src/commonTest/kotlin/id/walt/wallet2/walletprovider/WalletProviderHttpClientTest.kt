package id.walt.wallet2.walletprovider

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.openid4vci.metadata.issuer.KeyAttestationsRequired
import id.walt.wallet2.handlers.KeyAttestationRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletProviderHttpClientTest {
    @Test
    fun `a rejected session can be replaced or removed on the same connection`() = runTest {
        val headers = mutableListOf<String?>()
        var session: String? = "expired"
        var readable = false
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    headers += request.headers["Authorization"]
                    if (headers.size == 1) respond("private response detail", HttpStatusCode.Forbidden)
                    else respond("""{"unit_id":"assigned","wia":"issued"}""", HttpStatusCode.OK)
                }
            }
        }
        val provider = WalletProviderHttpClient(
            baseUrl = "https://provider.example",
            servicePath = "org.demo.wallet-provider",
            bearerToken = {
                check(readable) { "private storage detail" }
                session
            },
            httpClient = client,
            verificationKeyFromJwt = { softwareKey("provider") },
        )
        val holder = publicKey("holder")
        val unavailable = assertFailsWith<WalletProviderAuthenticationException> {
            provider.getAttestationJwt(holder, "wallet-client")
        }
        assertTrue("Refresh the provider session" in unavailable.message.orEmpty())
        assertFalse("private storage detail" in unavailable.message.orEmpty())
        assertTrue(headers.isEmpty())
        readable = true
        val error = assertFailsWith<WalletProviderAuthenticationException> {
            provider.getAttestationJwt(holder, "wallet-client")
        }
        assertTrue("private response detail" !in error.message.orEmpty())
        session = "replacement"
        assertEquals("issued", provider.getAttestationJwt(holder, "wallet-client"))
        session = null
        assertEquals("issued", provider.getAttestationJwt(holder, "wallet-client"))
        assertEquals(listOf("Bearer expired", "Bearer replacement", null), headers.toList())
    }

    @Test
    fun `activates once and signs only the proof key`() = runTest {
        val requests = mutableListOf<String>()
        val verificationKey = softwareKey("provider")
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val body = (request.body as TextContent).text
                    requests += request.url.encodedPath + " " + body
                    val json = when {
                        request.url.encodedPath.endsWith("/units") ->
                            """{"unit_id":"wu-1","state":"operational","wia":"wia-token"}"""
                        request.url.encodedPath.endsWith("/wua") ->
                            """{"unit_id":"wu-1","state":"operational","ka":"ka-one"}"""
                        request.url.encodedPath.endsWith("/refresh") ->
                            """{"unit_id":"wu-1","state":"operational","ka":"ka-two"}"""
                        else -> error(request.url.encodedPath)
                    }
                    respond(json, HttpStatusCode.OK)
                }
            }
        }
        val provider = provider(client, verificationKey)
        val first = publicKey("holder-1")
        val second = publicKey("holder-2")

        assertEquals("wia-token", provider.getAttestationJwt(first, "wallet-client"))
        assertEquals("ka-one", provider.attest(request(first, "n-1")))
        assertEquals("ka-two", provider.attest(request(second, "n-2")))

        assertTrue(requests[0].contains("/v2/org.demo.wallet-provider/wallet-provider-api/units "))
        assertTrue(requests[1].contains(""""need":"ka""""))
        assertTrue(requests[2].contains("/refresh"))
        assertTrue(requests[2].contains(""""sign_attested_keys""""))
        assertEquals(verificationKey, provider.verificationKey)
    }

    @Test
    fun `refreshes the wallet instance attestation when the holder key changes`() = runTest {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val body = (request.body as TextContent).text
                    requests += "${request.url.encodedPath} $body"
                    val json = if (request.url.encodedPath.endsWith("/refresh")) {
                        """{"unit_id":"wu-1","state":"operational","wia":"wia-rotated"}"""
                    } else {
                        """{"unit_id":"wu-1","state":"operational","wia":"wia-first"}"""
                    }
                    respond(json, HttpStatusCode.OK)
                }
            }
        }
        val provider = provider(client, softwareKey("provider"))
        assertEquals("wia-first", provider.getAttestationJwt(publicKey("holder-1"), "wallet-client"))
        assertEquals("wia-rotated", provider.getAttestationJwt(publicKey("holder-2"), "wallet-client"))
        assertTrue(requests[1].contains("/refresh"))
        assertTrue(requests[1].contains(""""rotate":"wia""""))
    }

    @Test
    fun `a key attestation uses the wallet client id rather than the issuer`() = runTest {
        val requests = mutableListOf<String>()
        val provider = provider(recordingClient(requests), softwareKey("provider"))
        provider.attest(request(publicKey("holder-1"), "n-1"))
        val activation = requests.first()
        assertTrue(activation.contains(""""client_id":"wallet-client""""))
        assertTrue(!activation.contains("issuer.example"))
    }

    @Test
    fun `a key-only provider activates that composition`() = runTest {
        val requests = mutableListOf<String>()
        val provider = WalletProviderHttpClient(
            baseUrl = "http://enterprise.example",
            servicePath = "org.demo.wallet-provider",
            composition = "ka",
            httpClient = recordingClient(requests),
            verificationKeyFromJwt = { softwareKey("provider") },
        )
        provider.attest(request(publicKey("holder-1"), "n-1"))
        val body = requests.first()
        assertTrue(body.contains(""""composition":"ka""""))
        assertTrue(body.contains(""""mint":"ka""""))
        assertTrue(!body.contains("instance_jwk"))
        assertTrue(!body.contains("wia_ka"))
    }

    @Test
    fun providerFailuresOmitUnitReferencesAndResponseDetails() = runTest {
        val client = HttpClient(MockEngine) {
            expectSuccess = true
            engine {
                addHandler { respond("""{"unit_id":"private-unit","wia":"fixture-wia"}""") }
                addHandler { respond("private-rejection", HttpStatusCode.NotFound) }
                addHandler { respond("""{"private-body":""") }
                addHandler { request -> error("private-transport ${request.url}") }
            }
        }
        try {
            val provider = provider(client, softwareKey("provider"))
            val holder = publicKey("holder")
            assertEquals("fixture-wia", provider.getAttestationJwt(holder, "wallet-client"))
            for (expected in listOf("HTTP 404", "Invalid wallet provider response", "Could not contact wallet provider")) {
                val failure = assertFailsWith<IllegalStateException> { provider.getAttestationJwt(holder, "wallet-client") }
                assertTrue(expected in failure.message.orEmpty(), expected)
                assertFalse("private-" in failure.stackTraceToString())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `only mint and refresh conflicts identify a revoked unit`() = runTest {
        val holder = publicKey("holder")
        val replacement = publicKey("replacement")
        val paths = mutableListOf<String>()
        var status = HttpStatusCode.Conflict
        val provider = provider(HttpClient(MockEngine) {
            expectSuccess = true
            engine { addHandler { request ->
                paths += request.url.encodedPath
                if (status == HttpStatusCode.OK) {
                    respond("""{"unit_id":"private-unit-id","wia":"fixture-wia"}""")
                } else {
                    respond("private-unit-id private provider diagnostic", status)
                }
            } }
        }, softwareKey("provider"))

        val activation = assertFailsWith<IllegalStateException> {
            provider.getAttestationJwt(holder, "wallet-client")
        }
        assertEquals("Wallet provider returned HTTP 409", activation.message)

        status = HttpStatusCode.OK
        assertEquals("fixture-wia", provider.getAttestationJwt(holder, "wallet-client"))
        status = HttpStatusCode.Conflict
        val mint = assertFailsWith<WalletUnitRevokedException> {
            provider.getAttestationJwt(holder, "wallet-client")
        }
        val refresh = assertFailsWith<WalletUnitRevokedException> {
            provider.getAttestationJwt(replacement, "wallet-client")
        }
        for (error in listOf(mint, refresh)) {
            assertFalse(error.message.orEmpty().contains("private"))
        }

        for (denied in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)) {
            status = denied
            val error = assertFailsWith<WalletProviderAuthenticationException> {
                provider.getAttestationJwt(holder, "wallet-client")
            }
            assertTrue("Refresh the provider session" in error.message.orEmpty())
        }
        val root = "/v2/org.demo.wallet-provider/wallet-provider-api/units"
        assertEquals(listOf(root, root, "$root/private-unit-id/wua", "$root/private-unit-id/refresh",
            "$root/private-unit-id/wua", "$root/private-unit-id/wua"), paths)
    }

    private suspend fun softwareKey(id: String): Key = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
        GenerateSoftwareKeyRequest(KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
    )

    private suspend fun publicKey(id: String): EncodedKey.Jwk {
        val key = softwareKey(id)
        return requireNotNull(key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(key.spec)
    }

    private fun request(key: EncodedKey.Jwk, nonce: String) = KeyAttestationRequest(
        credentialIssuer = "https://issuer.example",
        proofKey = key,
        nonce = nonce,
        requirements = KeyAttestationsRequired(),
        clientId = "wallet-client",
    )

    private fun recordingClient(requests: MutableList<String>) = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                requests += (request.body as TextContent).text
                respond("""{"unit_id":"wu-1","state":"operational","ka":"ka-one","wia":"wia-one"}""", HttpStatusCode.OK)
            }
        }
    }

    private fun provider(httpClient: HttpClient, verificationKey: Key) = WalletProviderHttpClient(
        baseUrl = "http://enterprise.example",
        servicePath = "org.demo.wallet-provider",
        httpClient = httpClient,
        verificationKeyFromJwt = { verificationKey },
    )

}
