package id.walt.wallet2.server

import com.sun.net.httpserver.HttpServer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.KeyUsage
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.data.WalletCredentialStore
import id.walt.wallet2.data.resolveHolderKey
import id.walt.wallet2.handlers.*
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class WalletIssuanceStorageRecoveryTest {
    private enum class RequestKind { FETCH, POLL, PRE_AUTHORIZED, AUTHORIZED }
    @Test
    fun publicFetchReturnsPartialStorageAndResumesWithoutRefetching() = exerciseStorageRecovery(RequestKind.FETCH)

    @Test
    fun publicPollReturnsStorageRecoveryWithoutInventingAConfiguration() = exerciseStorageRecovery(RequestKind.POLL)

    @Test
    fun publicPreAuthorizedFlowRetainsTheBatchWhenNoWriteSucceeds() = exerciseStorageRecovery(RequestKind.PRE_AUTHORIZED)

    @Test
    fun publicAuthorizedFlowRetainsTheBatchWhenNoWriteSucceeds() = exerciseStorageRecovery(RequestKind.AUTHORIZED)

    @Test
    fun publicBatchRequestsEachGrantedDatasetWithTwoCopiesUsingOneToken() =
        exerciseStorageRecovery(RequestKind.PRE_AUTHORIZED, datasets = true)

    private fun exerciseStorageRecovery(kind: RequestKind, datasets: Boolean = false) = testApplication {
        val poll = kind == RequestKind.POLL
        val full = kind == RequestKind.PRE_AUTHORIZED || kind == RequestKind.AUTHORIZED
        val issuer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val issuerUrl = "http://127.0.0.1:${issuer.address.port}"
        val holders = List(2) { JWKKey.generate(KeyType.secp256r1) }
        val proofs = holders.map { key ->
            key.signJws("{}".encodeToByteArray(), mapOf(
                "typ" to JsonPrimitive("openid4vci-proof+jwt"),
                "jwk" to key.getPublicKey().exportJWKObject(),
            ))
        }
        val credentialGroups = List(if (datasets) 2 else 1) { dataset ->
            holders.map { key ->
                val publicJwk = key.getPublicKey().exportJWKObject()
                key.signJws(buildJsonObject {
                    put("iss", issuerUrl)
                    put("vct", "identity")
                    put("dataset", dataset)
                    putJsonObject("cnf") { put("jwk", publicJwk) }
                }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("dc+sd-jwt"))) + "~"
            }
        }
        val fetches = AtomicInteger()
        val tokens = AtomicInteger()
        val requestedDatasets = java.util.concurrent.CopyOnWriteArrayList<String>()
        issuer.createContext("/") { exchange ->
            val response = when (exchange.requestURI.path) {
                "/.well-known/openid-credential-issuer" -> """{
                  "credential_issuer":"$issuerUrl","credential_endpoint":"$issuerUrl/credential",
                  "batch_credential_issuance":{"batch_size":2},
                  "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity","scope":"identity",
                    "cryptographic_binding_methods_supported":["jwk"],
                    "proof_types_supported":{"jwt":{"proof_signing_alg_values_supported":["ES256"]}}}}}
                """
                "/.well-known/oauth-authorization-server" -> """{
                  "issuer":"$issuerUrl","token_endpoint":"$issuerUrl/token","authorization_endpoint":"$issuerUrl/authorize",
                  "response_types_supported":["code"],"authorization_details_types_supported":["openid_credential"]}"""
                "/token" -> {
                    exchange.requestBody.use { it.readBytes() }
                    tokens.incrementAndGet()
                    val grant = if (datasets) """, "authorization_details":[{"type":"openid_credential",
                      "credential_configuration_id":"identity","credential_identifiers":["dataset-a","dataset-b"]}]""" else ""
                    """{"access_token":"test-token","token_type":"Bearer"$grant}"""
                }
                "/credential", "/deferred" -> {
                    val index = fetches.getAndIncrement()
                    val body = exchange.requestBody.use { it.readBytes().decodeToString() }
                    if (datasets) {
                        val request = Json.parseToJsonElement(body).jsonObject
                        requestedDatasets.add(request.getValue("credential_identifier").jsonPrimitive.content)
                        assertEquals(2, request.getValue("proofs").jsonObject.getValue("jwt").jsonArray.size)
                        assertEquals("Bearer test-token", exchange.requestHeaders.getFirst("Authorization"))
                        assertFalse("credential_configuration_id" in request)
                    }
                    val credentials = credentialGroups[if (datasets) index else 0]
                    """{"credentials":[{"credential":"${credentials[0]}"},{"credential":"${credentials[1]}"}]}"""
                }
                else -> error("Unexpected issuer request ${exchange.requestURI.path}")
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        issuer.start()
        try {
            val keys = InMemoryKeyStore()
            val keyIds = holders.map { keys.addKey(it) }
            val keyId = keyIds.first()
            val saved = InMemoryCredentialStore()
            var writes = 0
            val failingStore = object : WalletCredentialStore by saved {
                override suspend fun addCredential(entry: StoredCredential) {
                    check(datasets || ++writes != if (full) 1 else 2) { "Credential write failed" }
                    saved.addCredential(entry)
                }
            }
            val wallet = Wallet("isolated-wallet", keyStores = listOf(keys), credentialStores = listOf(failingStore), defaultKeyId = keyId)
                .attachIssuanceSessionState(WalletIssuanceSessionState("isolated-wallet", InMemoryIssuanceSessionStore()))
            val wallets = InMemoryWalletStore().also { it.saveWallet(wallet) }
            val resolver = object : WalletResolver {
                override val publicBaseUrl = Url("https://wallet.example")
                override val walletStore = wallets
            }
            application {
                install(ContentNegotiation) { json() }
                routing { registerWallet2Routes(resolver) }
            }
            val path = "/wallet/${wallet.id}/credentials/receive"
            val verifier = if (kind == RequestKind.AUTHORIZED) {
                val launch = client.post("$path/authorization-url/batch") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"credentialIssuer":"$issuerUrl","credentialConfigurationIds":["identity"]}""")
                }
                assertEquals(HttpStatusCode.OK, launch.status, launch.bodyAsText())
                Json.parseToJsonElement(launch.bodyAsText()).jsonObject.getValue("codeVerifier").jsonPrimitive.content
            } else null
            val fetched = client.post(when (kind) {
                RequestKind.FETCH -> "$path/fetch-credential"
                RequestKind.POLL -> "$path/deferred"
                RequestKind.PRE_AUTHORIZED -> path
                RequestKind.AUTHORIZED -> "$path/authorized/batch"
            }) {
                contentType(ContentType.Application.Json)
                val selections = """[{"credentialConfigurationId":"identity","holderBindings":[{"keyId":"${keyIds[0]}"},{"keyId":"${keyIds[1]}"}]}]"""
                setBody(when (kind) {
                    RequestKind.FETCH -> """{"credentialEndpoint":"$issuerUrl/credential","accessToken":"test-token",
                      "credentialConfigurationId":"identity","credentialIdentifier":"dataset-a","storeInWallet":true,
                      "credentialIssuerBaseUrl":"$issuerUrl","proofs":{"jwt":${Json.encodeToString(proofs)}},
                      "holderBindings":[{"keyId":"${keyIds[0]}"},{"keyId":"${keyIds[1]}"}]}"""
                    RequestKind.POLL -> """{"deferredCredentialEndpoint":"$issuerUrl/deferred","accessToken":"test-token",
                      "transactionId":"transaction","proofRequired":true,
                      "holderBindings":[{"keyId":"${keyIds[0]}"},{"keyId":"${keyIds[1]}"}]}"""
                    RequestKind.PRE_AUTHORIZED -> """{"credentials":$selections,"offerJson":{
                      "credential_issuer":"$issuerUrl","credential_configuration_ids":["identity"],
                      "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"pre-code"}}}}"""
                    RequestKind.AUTHORIZED -> """{"credentials":$selections,"code":"code","codeVerifier":"$verifier",
                      "credentialIssuer":"$issuerUrl","credentialEndpoint":"$issuerUrl/credential"}"""
                })
            }
            if (datasets) {
                assertEquals(HttpStatusCode.OK, fetched.status, fetched.bodyAsText())
                val result = Json.decodeFromString<ReceiveCredentialsResult>(fetched.bodyAsText())
                assertEquals(4, result.credentialIds.distinct().size)
                assertNull(result.failure)
                assertEquals(listOf("dataset-a", "dataset-b"), requestedDatasets)
                assertEquals(1, tokens.get())
                assertEquals(2, fetches.get())
                for (keyId in keyIds) assertEquals(2, result.credentialIds.count {
                    wallet.resolveHolderKey(assertNotNull(saved.getCredential(it)), setOf(KeyUsage.SIGN)).keyMaterial.keyId == keyId
                })
                return@testApplication
            }
            assertEquals(HttpStatusCode.MultiStatus, fetched.status, fetched.bodyAsText())
            val failed = if (full) {
                val result = Json.decodeFromString<ReceiveCredentialsResult>(fetched.bodyAsText())
                assertTrue(result.credentialIds.isEmpty())
                assertTrue(result.deferredCredentials.isEmpty())
                assertEquals(CredentialIssuanceStage.STORAGE, assertNotNull(result.failure).stage)
                assertNotNull(result.storageOutcome)
            } else if (poll) {
                val result = Json.decodeFromString<PollDeferredResult>(fetched.bodyAsText())
                assertNull(result.pending)
                assertEquals(1, result.credentialIds.size)
                assertIs<WalletIssuanceOutcome.Failed>(result.storageOutcome)
            } else {
                val result = Json.decodeFromString<FetchCredentialsResult>(fetched.bodyAsText())
                assertEquals(2, result.rawCredentials.size)
                assertIs<WalletIssuanceOutcome.Failed>(result.storageOutcome)
            }
            assertEquals(WalletIssuanceErrorCode.STORAGE, failed.error.code)
            assertEquals(if (full) 0 else 1, failed.storedCredentialIds.size)
            val handle = failed.deferredCredentials.single()
            assertEquals(if (kind == RequestKind.FETCH) "dataset-a" else null, handle.credentialIdentifier)
            assertEquals(if (poll) null else "identity", handle.credentialConfigurationId)
            val listed = client.get("$path/deferred")
            assertEquals(listOf(handle), Json.decodeFromString<List<WalletIssuanceContinuation>>(listed.bodyAsText()))
            val resumed = client.post("$path/deferred/${handle.id}")
            assertEquals(HttpStatusCode.OK, resumed.status, resumed.bodyAsText())
            val stored = assertIs<WalletIssuanceOutcome.Stored>(Json.decodeFromString<WalletIssuanceOutcome>(resumed.bodyAsText()))
            assertEquals(2, stored.credentialIds.size)
            assertTrue(stored.credentialIds.containsAll(failed.storedCredentialIds))
            assertEquals(1, fetches.get())
            assertEquals("[]", client.get("$path/deferred").bodyAsText())
            assertFalse("test-token" in fetched.bodyAsText())
        } finally { issuer.stop(0) }
    }
}
