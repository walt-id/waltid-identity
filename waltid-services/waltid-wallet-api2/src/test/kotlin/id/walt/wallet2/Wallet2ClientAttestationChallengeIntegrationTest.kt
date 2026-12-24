@file:Suppress("DEPRECATION")

package id.walt.wallet2

import id.walt.commons.config.ConfigManager
import id.walt.commons.testing.AttestationChallengeGateway
import id.walt.commons.testing.E2ETest
import id.walt.commons.testing.LocalOAuthIdentityProvider
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.jose.CompactJws
import id.walt.did.dids.DidService
import id.walt.did.dids.registrar.dids.DidKeyCreateOptions
import id.walt.did.dids.registrar.local.key.DidKeyRegistrar
import id.walt.issuer2.application.Issuer2Module
import id.walt.issuer2.config.*
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.CryptographicBindingMethod
import id.walt.openid4vci.clientauth.ClientAuthenticationConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationMethodConfig
import id.walt.openid4vci.clientauth.attestation.ClientAttestationJwtTypes
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeConfig
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerificationMethod
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifierConfig
import id.walt.openid4vci.metadata.issuer.BatchCredentialIssuance
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.openid4vci.metadata.issuer.ProofTypeMetadata
import id.walt.openid4vci.metadata.oauth.AuthorizationServerMetadata
import id.walt.wallet2.data.WalletKeyInfo
import id.walt.wallet2.status.WalletCredentialMetadataResponse
import id.walt.wallet2.handlers.*
import id.walt.wallet2.server.models.ResolveOfferDetailedResponse
import id.walt.wallet2.server.handlers.CreateWalletRequest
import id.walt.wallet2.server.handlers.ImportKeyRequest
import id.walt.wallet2.server.handlers.WalletCreatedResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.application.install
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.uuid.Uuid
import java.util.concurrent.atomic.AtomicInteger

/** Real OSS wallet/issuer routes, with only the wallet provider replaced by a local test attester. */
class Wallet2ClientAttestationChallengeIntegrationTest {
    @Test fun `both grants with challenge endpoint`() = runFlow(responseOnly = false)
    @Test fun `both grants recover from issuer challenge errors`() = runFlow(responseOnly = true)
    @Test fun `manual exchanges require DPoP for unbound codes when configured`() =
        runFlow(responseOnly = false, requireDpop = true)

    @Test
    fun `malformed manual pairs return local HTTP 400 through OSS status pages`() {
        val port = freePort()
        val baseUrl = "http://127.0.0.1:$port"
        val issuerCalls = AtomicInteger()
        E2ETest("127.0.0.1", port, failEarly = true).testBlock(
            features = listOf(OSSWallet2FeatureCatalog),
            preload = { ConfigManager.preloadConfig("wallet-service", OSSWallet2ServiceConfig(publicBaseUrl = Url(baseUrl))) },
            init = {},
            module = {
                install(io.ktor.server.sse.SSE)
                wallet2Module(withPlugins = false)
                routing {
                    get("/.well-known/{path...}") {
                        issuerCalls.incrementAndGet()
                        call.respond(HttpStatusCode.InternalServerError)
                    }
                    post("/test-issuer/token") {
                        issuerCalls.incrementAndGet()
                        call.respond(HttpStatusCode.InternalServerError)
                    }
                }
            },
        ) {
            testAndReturn("OSS manual attestation validation") {
                testHttpClient().use { http ->
                    val wallet = http.post("/wallet") { setBody(CreateWalletRequest()) }
                        .body<WalletCreatedResponse>().walletId
                    try {
                        val malformed = listOf(
                            mapOf("OAuth-Client-Attestation" to "wia"),
                            mapOf("OAuth-Client-Attestation-PoP" to "pop"),
                            mapOf("OAuth-Client-Attestation" to "", "OAuth-Client-Attestation-PoP" to "pop"),
                            mapOf("OAuth-Client-Attestation" to "wia", "OAuth-Client-Attestation-PoP" to " "),
                            mapOf("OAuth-Client-Attestation" to "wia", "oauth-client-attestation" to "duplicate",
                                "OAuth-Client-Attestation-PoP" to "pop"),
                        )
                        for (authorized in listOf(false, true)) for (batch in listOf(false, true)) {
                            val route = if (authorized) "exchange-code" else "request-token"
                            for (headers in malformed) {
                                val response = http.post("/wallet/$wallet/credentials/receive/$route" + if (batch) "/batch" else "") {
                                    setBody(buildJsonObject {
                                        put("tokenRequestHeaders", Json.encodeToJsonElement(headers))
                                        if (authorized) {
                                            put("code", "code"); put("credentialIssuerBaseUrl", "$baseUrl/test-issuer")
                                        } else {
                                            put("preAuthorizedCode", "code"); put("tokenEndpoint", "$baseUrl/test-issuer/token")
                                            put("credentialIssuer", "$baseUrl/test-issuer")
                                        }
                                    })
                                }
                                assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                                assertEquals(0, issuerCalls.get())
                            }
                        }
                    } finally {
                        http.delete("/wallet/$wallet")
                    }
                }
            }
        }
    }

    private fun runFlow(responseOnly: Boolean, requireDpop: Boolean = false) {
        val port = freePort()
        val baseUrl = "http://127.0.0.1:$port"
        AttestationChallengeGateway(baseUrl, responseOnly).use { gateway ->
        LocalOAuthIdentityProvider().use { identityProvider ->
        HttpClient().use { oauthClient ->
        val redirectUri = "openid://challenge-callback"
        val issuerKey = runBlocking { JWKKey.generate(KeyType.secp256r1) }
        val attesterKey = runBlocking { JWKKey.generate(KeyType.secp256r1) }
        val configurationId = "challenge-identity"
        val clientId = "challenge-wallet"
        val issuer = Issuer2Module(
            Issuer2ServiceConfig(
                baseUrl = gateway.baseUrl,
                enforcePushedAuthorizationRequests = true,
                requireDpop = requireDpop,
                batchCredentialIssuance = BatchCredentialIssuance(batchSize = 2),
                clientAuthenticationConfig = ClientAuthenticationConfig(listOf(
                    ClientAuthenticationMethodConfig.ClientAttestation(
                        config = ClientAttestationVerifierConfig(ClientAttestationVerificationMethod.StaticJwk(
                            runBlocking { attesterKey.getPublicKey().exportJWKObject() },
                        )),
                        challenge = AttestationChallengeConfig(),
                    ),
                )),
            ),
            Issuer2MetadataConfig(credentialConfigurations = mapOf(configurationId to Json.encodeToJsonElement(
                CredentialConfiguration(
                    format = CredentialFormat.SD_JWT_VC, vct = "https://credentials.example/challenge-identity",
                    scope = configurationId, cryptographicBindingMethodsSupported = setOf(CryptographicBindingMethod.Jwk),
                    proofTypesSupported = mapOf("jwt" to ProofTypeMetadata(proofSigningAlgValuesSupported = setOf("ES256"))),
                ),
            ))),
            Issuer2ProfilesConfig(profiles = mapOf("identity" to CredentialProfileConfig(
                name = "Identity", credentialConfigurationId = configurationId,
                issuerKey = Json.parseToJsonElement(KeySerialization.serializeKey(issuerKey)).jsonObject,
                issuerDid = runBlocking { DidKeyRegistrar().registerByKey(issuerKey, DidKeyCreateOptions()).did },
                credentialData = buildJsonObject { put("given_name", "Alice") },
            ))),
        )
        var attesterCalls = 0
        suspend fun attest(publicJwk: JsonObject): String = attesterKey.signJws(
            buildJsonObject {
                put("sub", clientId)
                put("iat", Clock.System.now().epochSeconds)
                put("exp", Clock.System.now().epochSeconds + 300)
                putJsonObject("cnf") { put("jwk", publicJwk) }
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive(ClientAttestationJwtTypes.CLIENT_ATTESTATION)),
        )
        E2ETest("127.0.0.1", port, failEarly = true).testBlock(
            features = listOf(OSSWallet2FeatureCatalog),
            preload = {
                ConfigManager.preloadConfig("wallet-service", OSSWallet2ServiceConfig(
                    publicBaseUrl = Url(baseUrl),
                    attestationConfig = WalletAttestationConfig("$baseUrl/test-attester", buildJsonObject {
                        put("jwk", "{{public_jwk}}")
                    }),
                ))
            },
            init = { DidService.minimalInit() },
            module = {
                install(io.ktor.server.sse.SSE)
                wallet2Module(withPlugins = false)
                install(CallId) { generate { Uuid.random().toString() } }
                authentication {
                    oauth("auth-oauth") {
                        client = oauthClient
                        urlProvider = { "${gateway.baseUrl}/openid4vci/external/oauth/callback" }
                        providerLookup = { OAuthServerSettings.OAuth2ServerSettings(
                            name = "challenge-test-idp", authorizeUrl = "${identityProvider.baseUrl}/authorize",
                            accessTokenUrl = "${identityProvider.baseUrl}/token", requestMethod = HttpMethod.Post,
                            clientId = "local-issuer", clientSecret = "local-test-only", defaultScopes = listOf("openid"),
                        ) }
                    }
                }
                routing {
                    issuer.managementController.register(this)
                    issuer.openId4VciController.register(this)
                    post("/test-attester") {
                        attesterCalls++
                        val jwk = call.receive<JsonObject>().getValue("jwk").jsonObject
                        assertFalse("d" in jwk)
                        call.respond(buildJsonObject { put("walletInstanceAttestation", attest(jwk)) })
                    }
                }
            },
        ) {
            testAndReturn("Challenge-enabled OSS Wallet2 to issuer2") {
                testHttpClient(doFollowRedirects = false).use { http ->
                    val metadata = http.get("${gateway.baseUrl}/.well-known/oauth-authorization-server/openid4vci")
                        .body<AuthorizationServerMetadata>()
                    assertEquals(if (responseOnly) null else "${gateway.baseUrl}/openid4vci/challenge", metadata.challengeEndpoint)
                    assertTrue("attest_jwt_client_auth" in metadata.tokenEndpointAuthMethodsSupported.orEmpty())
                    val walletId = http.post("/wallet") { setBody(CreateWalletRequest()) }
                        .also { assertEquals(HttpStatusCode.Created, it.status, it.bodyAsText()) }
                        .body<WalletCreatedResponse>().walletId
                    val path = "/wallet/$walletId"
                    try {
                        suspend fun importKey(key: JWKKey): String = http.post("$path/keys/import") {
                            setBody(ImportKeyRequest(Json.parseToJsonElement(KeySerialization.serializeKey(key)).jsonObject))
                        }.also { assertEquals(HttpStatusCode.Created, it.status, it.bodyAsText()) }
                            .body<WalletKeyInfo>().keyId

                        val walletKey = JWKKey.generate(KeyType.secp256r1)
                        val keyId = importKey(walletKey)
                        http.put("$path/keys/$keyId/set-default")
                            .also { assertEquals(HttpStatusCode.NoContent, it.status, it.bodyAsText()) }
                        val walletThumbprint = walletKey.getThumbprint()
                        val receivePath = "$path/credentials/receive"

                        suspend fun offer(authMethod: String): Url = http.post("/issuer2/credential-offers") {
                            setBody(buildJsonObject {
                                put("profileId", "identity"); put("authMethod", authMethod); put("valueMode", "BY_VALUE")
                            })
                        }.also { assertEquals(HttpStatusCode.Created, it.status, it.bodyAsText()) }
                            .body<JsonObject>().getValue("credentialOffer").jsonPrimitive.content.let(::Url)

                        suspend fun authorize(offer: Url, batch: Boolean, useDpop: Boolean): Pair<String, String> {
                            val suffix = if (batch) "/batch" else ""
                            val authorization = http.post("$receivePath/authorization-url$suffix") {
                                setBody(buildJsonObject {
                                    put("offerUrl", offer.toString())
                                    put("clientId", clientId)
                                    put("redirectUri", redirectUri)
                                    if (useDpop) put("useDpop", true)
                                })
                            }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }.body<JsonObject>()
                            var callback = Url(authorization.getValue("authorizationUrl").jsonPrimitive.content)
                            assertEquals(setOf("client_id", "request_uri"), callback.parameters.names())
                            repeat(8) {
                                if (callback.toString().startsWith("$redirectUri?")) {
                                    assertEquals(redirectUri, callback.toString().substringBefore('?'))
                                    assertEquals(authorization["state"]?.jsonPrimitive?.content, callback.parameters.getAll("state")?.single())
                                    assertEquals(metadata.issuer, callback.parameters.getAll("iss")?.single())
                                    return assertNotNull(callback.parameters["code"]) to
                                        authorization.getValue("codeVerifier").jsonPrimitive.content
                                }
                                val response = http.get(callback)
                                assertTrue(response.status in listOf(HttpStatusCode.Found, HttpStatusCode.SeeOther), response.bodyAsText())
                                callback = Url(assertNotNull(response.headers[HttpHeaders.Location]))
                            }
                            error("External login did not return to the wallet callback")
                        }

                        val receivedIds = mutableSetOf<String>()
                        val receiveCases = if (requireDpop) emptyList() else listOf(
                            ReceiveCase("PRE_AUTHORIZED"), ReceiveCase("PRE_AUTHORIZED"),
                            ReceiveCase("AUTHORIZED"), ReceiveCase("AUTHORIZED", batch = true),
                            ReceiveCase("AUTHORIZED", useDpop = true),
                            ReceiveCase("AUTHORIZED", useDpop = true, batch = true),
                        )
                        for ((grant, useDpop, batch) in receiveCases) {
                            val before = gateway.exchanges.size
                            val offer = offer(grant)
                            val received = if (grant == "PRE_AUTHORIZED") {
                                http.post(receivePath) {
                                    setBody(ReceiveCredentialRequest(offerUrl = offer, clientId = clientId))
                                }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
                                    .body<ReceiveCredentialResult>().credentialIds
                            } else {
                                val (code, codeVerifier) = authorize(offer, batch, useDpop)
                                val resolved = http.post("$receivePath/resolve-offer") {
                                    setBody(ResolveOfferRequest(offer))
                                }.body<ResolveOfferDetailedResponse>()
                                if (batch) {
                                    val bindings = if (useDpop) listOf(
                                        CredentialHolderBinding(keyId = keyId),
                                        CredentialHolderBinding(keyId = importKey(JWKKey.generate(KeyType.secp256r1))),
                                    ) else listOf(CredentialHolderBinding(keyId = keyId))
                                    http.post("$receivePath/authorized/batch") {
                                        setBody(ReceiveAuthorizedCredentialsRequest(
                                            credentials = listOf(WalletCredentialSelection(configurationId, holderBindings = bindings)),
                                            code = code, codeVerifier = codeVerifier,
                                            credentialIssuer = resolved.credentialIssuer,
                                            credentialEndpoint = resolved.credentialEndpoint,
                                            nonceEndpoint = resolved.nonceEndpoint,
                                            clientId = clientId, redirectUri = Url(redirectUri), useDpop = useDpop,
                                        ))
                                    }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
                                        .body<ReceiveCredentialsResult>().credentialIds
                                } else {
                                    http.post("$receivePath/authorized") {
                                        setBody(ReceiveAuthorizedCredentialRequest(
                                            code = code, codeVerifier = codeVerifier,
                                            credentialIssuer = resolved.credentialIssuer,
                                            credentialEndpoint = resolved.credentialEndpoint,
                                            nonceEndpoint = resolved.nonceEndpoint,
                                            credentialConfigurationId = configurationId,
                                            clientId = clientId, redirectUri = Url(redirectUri), useDpop = useDpop,
                                        ))
                                    }.also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
                                        .body<ReceiveCredentialResult>().credentialIds
                                }
                            }
                            assertEquals(if (batch && useDpop) 2 else 1, received.size)
                            receivedIds.addAll(received)
                            assertEquals(receivedIds, http.get("$path/credentials")
                                .body<List<WalletCredentialMetadataResponse>>().map { it.id }.toSet())
                            val exchanges = gateway.exchanges.drop(before)
                            val thumbprint = walletThumbprint.takeIf { useDpop }
                            exchanges.filter { it.path.endsWith("/par") }.forEach {
                                assertEquals(thumbprint, parseQueryString(it.form)["dpop_jkt"])
                            }
                            if (grant == "AUTHORIZED") {
                                exchanges.filter { it.path.endsWith("/token") }.forEach { exchange ->
                                    assertEquals(thumbprint, exchange.dpop?.let { proofThumbprint(it) })
                                }
                            }
                            val challengeCalls = exchanges.filter { it.path.endsWith("/challenge") }
                            assertEquals(if (responseOnly) 0 else 1, challengeCalls.size)
                            challengeCalls.forEach { assertEquals("no-store", it.cacheControl) }
                            for (endpoint in if (grant == "AUTHORIZED") listOf("par", "token") else listOf("token")) {
                                val attempts = exchanges.filter { it.path.endsWith("/$endpoint") }
                                assertEquals(if (responseOnly) 2 else 1, attempts.size, endpoint)
                                assertEquals(if (endpoint == "par") 201 else 200, attempts.last().status)
                                assertEquals(1, attempts.map { it.form }.distinct().size, "Grant and PKCE parameters must be preserved")
                                assertEquals(1, attempts.map { it.attestation }.distinct().size)
                                assertEquals(attempts.size, attempts.map { it.pop }.distinct().size)
                                if (responseOnly) {
                                    assertEquals(400, attempts.first().status)
                                    assertEquals("use_attestation_challenge", attempts.first().error)
                                    val replacement = assertNotNull(attempts.first().challenge)
                                    val payload = Json.parseToJsonElement(String(java.util.Base64.getUrlDecoder().decode(attempts.last().pop!!.split('.')[1]))).jsonObject
                                    assertEquals(replacement, payload["challenge"]?.jsonPrimitive?.content)
                                    assertEquals(metadata.issuer, payload["aud"]?.jsonPrimitive?.content)
                                }
                            }
                        }
                        if (!responseOnly) {
                            val tokenEndpoint = assertNotNull(metadata.tokenEndpoint)
                            val wrongKey = JWKKey.generate(KeyType.secp256r1)
                            val cases = listOf(null to "invalid_dpop_proof", walletKey to null) +
                                if (requireDpop) emptyList() else listOf(wrongKey to "invalid_grant")
                            for (batch in listOf(false, true)) for ((proofKey, expectedError) in cases) {
                                val before = gateway.exchanges.size
                                val (code, codeVerifier) = authorize(offer("AUTHORIZED"), batch, useDpop = !requireDpop)
                                val proof = proofKey?.let { tokenProof(it, tokenEndpoint) }
                                val suffix = if (batch) "/batch" else ""
                                val response = http.post("$receivePath/exchange-code$suffix") {
                                    setBody(ExchangeCodeRequest(
                                        code = code, codeVerifier = codeVerifier,
                                        credentialIssuerBaseUrl = metadata.issuer,
                                        clientId = clientId, redirectUri = Url(redirectUri),
                                        tokenRequestHeaders = proof?.let { mapOf("DPoP" to it) }.orEmpty(),
                                    ))
                                }
                                val exchanges = gateway.exchanges.drop(before)
                                val par = exchanges.single { it.path.endsWith("/par") }
                                assertEquals(walletThumbprint.takeUnless { requireDpop }, parseQueryString(par.form)["dpop_jkt"])
                                val tokens = exchanges.filter { it.path.endsWith("/token") }
                                if (!requireDpop && expectedError != null) {
                                    // A known PAR binding must reject missing and foreign proofs locally.
                                    assertTrue(tokens.isEmpty())
                                } else {
                                    val token = tokens.single()
                                    assertEquals(proof, token.dpop)
                                    assertEquals(expectedError, token.error)
                                }
                                assertEquals(if (expectedError == null) HttpStatusCode.OK else HttpStatusCode.BadRequest,
                                    response.status, response.bodyAsText())
                                if (expectedError == null) assertEquals("DPoP", response.body<JsonObject>()["tokenType"]?.jsonPrimitive?.content)
                            }
                        }
                    } finally {
                        http.delete(path)
                    }
                }
            }
        }
        }
        }
        }
    }

    private data class ReceiveCase(val grant: String, val useDpop: Boolean = false, val batch: Boolean = false)

    private suspend fun proofThumbprint(proof: String): String {
        val jwk = CompactJws.decodeUnverified(proof).protectedHeader.getValue("jwk")
        return JWKKey.importJWK(jwk.toString()).getOrThrow().getThumbprint()
    }

    private suspend fun tokenProof(key: JWKKey, tokenEndpoint: String): String = key.signJws(
        buildJsonObject {
            put("jti", Uuid.random().toString())
            put("htm", "POST")
            put("htu", tokenEndpoint)
            put("iat", Clock.System.now().epochSeconds)
        }.toString().encodeToByteArray(),
        mapOf("typ" to JsonPrimitive("dpop+jwt"), "jwk" to key.getPublicKey().exportJWKObject()),
    )
}
