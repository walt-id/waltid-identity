package id.walt.openid4vp.conformance

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.JWSObjectJSON
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.conformance.adapter.DcApiWalletConformanceDriver
import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome
import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome.Fulfilled
import id.walt.openid4vp.conformance.adapter.WalletHolderInteraction
import id.walt.openid4vp.conformance.fixtures.IssuerTestPki
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunResult
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletCredentialFixture
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletVariant
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.wallet2.data.HolderKeyBindingException
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.ImportCredentialRequest
import id.walt.wallet2.handlers.WalletCredentialHandler
import id.walt.wallet2.handlers.resolvedSdJwtVcTypes
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.Base64
import kotlin.test.*
import kotlin.time.Instant

internal const val BROWSER_SUBMIT_PATH = "/browser_api/abcdefghijklmnopqrst"

internal class DcApiFixture {
    val recipient = ECKeyGenerator(Curve.P_256).keyID("recipient").generate()
    private val jwk = JsonObject(Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject +
        mapOf("use" to JsonPrimitive("enc"), "alg" to JsonPrimitive("ECDH-ES")))
    val data = Json.parseToJsonElement("""{
        "expected_origins":["https://untrusted.example"],"response_type":"vp_token","response_mode":"dc_api.jwt",
        "nonce":"example","dcql_query":${WalletCredentialFixture.SD_JWT_VC_DCQL},
        "client_metadata":{"jwks":{"keys":[$jwk]},"encrypted_response_enc_values_supported":["A256GCM"]}
    }""").jsonObject
}

internal class SignedDcApiFixture(fixture: DcApiFixture) {
    private val key = ECKeyGenerator(Curve.P_256).keyID("signer").generate()
    private val publicKey = Json.parseToJsonElement(key.toPublicJWK().toJSONString()).jsonObject
    private val metadata = ClientMetadata.fromJson(fixture.data.getValue("client_metadata")).getOrThrow()
    val trust = ClientIdTrustConfiguration(
        preRegisteredClients = mapOf("verifier2" to metadata.copy(
            jwks = ClientMetadata.Jwks(listOf(publicKey) + requireNotNull(metadata.jwks).keys),
        )),
    )

    fun signedRequest(
        data: JsonObject, origin: String? = "https://suite.example", signer: ECDSASigner = ECDSASigner(key),
        type: String? = "oauth-authz-req+jwt",
    ): JsonObject {
        val payload = buildJsonObject {
            // Pre-registered clients supply encryption metadata through their registration.
            (data - "client_metadata" - "expected_origins").forEach { (name, value) -> put(name, value) }
            put("aud", "https://self-issued.me/v2")
            put("client_id", "verifier2")
            if (origin != null) put("expected_origins", buildJsonArray { add(origin) })
        }
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID)
            .type(type?.let(::JOSEObjectType)).build()
        val jwt = JWSObject(header, Payload(payload.toString())).apply { sign(signer) }.serialize()
        return buildJsonObject { put("request", jwt) }
    }

    fun multisignedRequest(
        data: JsonObject, origin: String = "https://suite.example", validSecond: Boolean = true,
        type: String? = "oauth-authz-req+jwt",
    ): JsonObject {
        val payload = buildJsonObject {
            (data - "client_metadata" - "expected_origins").forEach { (name, value) -> put(name, value) }
            put("aud", "https://self-issued.me/v2")
            put("expected_origins", buildJsonArray { add(origin) })
        }
        val request = JWSObjectJSON(Payload(payload.toString()))
        // The first signature cannot authenticate this request. Only the second key is registered.
        val other = ECKeyGenerator(Curve.P_256).generate()
        fun sign(clientId: String, signer: ECDSASigner) {
            val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID)
                .type(type?.let(::JOSEObjectType)).customParam("client_id", clientId).build()
            request.sign(header, signer)
        }
        sign("verifier1", ECDSASigner(other))
        sign("verifier2", ECDSASigner(if (validSecond) key else other))
        return buildJsonObject { put("request", Json.parseToJsonElement(request.serializeGeneral())) }
    }
}

class DcApiWalletRelayTest {
    private val created = CreateTestResponse("id", "module", "https://suite.example/test/a/alias")
    private val endpoint = created.url + BROWSER_SUBMIT_PATH
    private val unsigned = DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED.value
    private val signed = DcApiRequestProtocol.OPENID4VP_V1_SIGNED.value
    private val multisigned = DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED.value

    private fun SignedDcApiFixture.requests(data: JsonObject) = listOf(
        Triple(unsigned, "request_uri_unsigned", data),
        Triple(signed, "request_uri_signed", signedRequest(data)),
        Triple(multisigned, "request_uri_multisigned", multisignedRequest(data)),
    )

    private fun interaction(
        submit: String = endpoint, protocol: String = unsigned, data: JsonElement = buildJsonObject { put("nonce", "example") },
    ): TestRunResult {
        val entry = Json.parseToJsonElement("""{
            "request":{"digital":{"requests":[{"protocol":"$protocol","data":$data}]}},
            "submitUrl":"$submit"
        }""")
        return TestRunResult("id", "module", Instant.fromEpochSeconds(0), Instant.fromEpochSeconds(0),
            TestRunResult.Owner("local", "test"), TestRunResult.Browser(listOf(entry), showQrCode = false),
            JsonObject(emptyMap()))
    }

    private fun runner(
        client: HttpClient, holder: WalletHolderInteraction? = null,
        present: suspend (String, JsonObject, String) -> DcApiWalletOutcome,
    ) =
        WalletTestPlanRunner(Oid4vpWalletVariantPlan(
            WalletVariant("sd_jwt_vc", "x509_hash", "request_uri_signed", "dc_api.jwt", "haip"),
            "https://wallet.example", "suite.example", 443), client, "suite.example", 443, present,
            conformance = ConformanceInterface("suite.example", 443, client), holder = holder)

    private inner class WaitingSuite {
        lateinit var current: TestRunResult
        var status = "WAITING"
        val posts = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/runner/id" -> Json.encodeToString(current)
                "/api/info/id" -> Json.encodeToString(TestRunInfo(
                    "id", "id", current.name, JsonObject(emptyMap()), current.created, JsonObject(emptyMap()),
                    owner = TestRunInfo.Owner("local", "test"), planId = "plan", status = status, result = null, version = "5.3.4",
                ))
                else -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(endpoint, request.url.toString())
                    posts += (request.body as TextContent).text
                    "{}"
                }
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }
    }

    @Test
    fun realWallet2PresentationIsEncryptedAndRelayedUnchangedWithConfiguredOrigin() = runTest {
        val fixture = DcApiFixture()
        val issuer = WalletCredentialIssuer()
        val wallet = Wallet("example", keyStores = listOf(InMemoryKeyStore().apply { addCrypto2Key(issuer.holderCrypto2Key()) }),
            credentialStores = listOf(InMemoryCredentialStore()))
        val driver = DcApiWalletConformanceDriver(wallet, ClientIdTrustConfiguration())
        var posted: String? = null
        HttpClient(MockEngine { request ->
            assertEquals(endpoint, request.url.toString())
            assertNull(posted)
            posted = (request.body as TextContent).text
            respond("ok")
        }).use { client ->
            val relay = runner(client) { protocol, data, origin ->
                assertEquals("https://suite.example", origin)
                driver.present(protocol, data, origin)
            }
            // Without the test fixture opt-in the driver never reports structural errors.
            val unknown = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"type":"unknown","credential_ids":["pid"]}""".encodeToByteArray(),
            )
            val transaction = JsonObject(fixture.data + ("transaction_data" to JsonArray(listOf(JsonPrimitive(unknown)))))
            for (data in listOf(JsonObject(fixture.data - "nonce"), transaction)) {
                assertEquals(DcApiWalletOutcome.UnresolvedPreview,
                    relay.deliverDcApiRequest(created, interaction(data = data), "request_uri_unsigned"))
                assertNull(posted)
            }
            assertEquals(DcApiWalletOutcome.HolderInteractionRequired,
                relay.deliverDcApiRequest(created, interaction(data = fixture.data), "request_uri_unsigned"))
            assertNull(posted)
            val imported = WalletCredentialHandler.importCredential(wallet, ImportCredentialRequest(issuer.issueSdJwtVc()))
            WalletCredentialFixture.cacheSdJwtVcType(wallet, imported.id)
            val outcome = relay.deliverDcApiRequest(created, interaction(data = fixture.data), "request_uri_unsigned")
            val result = assertIs<Fulfilled>(outcome).response
            assertEquals(DcApiWallet.encodeResponse(result), posted)
            val encrypted = JWEObject.parse(result.data.getValue("response").jsonPrimitive.content)
            encrypted.decrypt(ECDHDecrypter(fixture.recipient))
            assertTrue(Json.parseToJsonElement(encrypted.payload.toString()).jsonObject.getValue("vp_token").jsonObject.isNotEmpty())
        }
    }

    @Test
    fun sdJwtFixtureRequiresTheSignedDocumentToEstablishItsTypeChainOffline() = runTest {
        val issuer = WalletCredentialIssuer()
        val wallet = Wallet("example", keyStores = listOf(InMemoryKeyStore().apply { addCrypto2Key(issuer.holderCrypto2Key()) }),
            credentialStores = listOf(InMemoryCredentialStore()))
        val raw = issuer.issueSdJwtVc()
        val payload = Json.parseToJsonElement(JWSObject.parse(raw.substringBefore('~')).payload.toString()).jsonObject
        assertEquals(WalletCredentialFixture.typeIntegrity, payload.getValue("vct#integrity").jsonPrimitive.content)
        val imported = WalletCredentialHandler.importCredential(wallet, ImportCredentialRequest(raw))
        assertTrue(imported.resolvedSdJwtVcTypes().isEmpty())

        WalletCredentialFixture.cacheSdJwtVcType(wallet, imported.id)
        val cached = assertNotNull(wallet.findCredential(imported.id))
        val vct = WalletCredentialFixture.SD_JWT_VC_VCT
        assertTrue(imported == cached.copy(metadata = imported.metadata), "Caching must preserve the bound credential")
        assertEquals(listOf(vct), cached.resolvedSdJwtVcTypes())

        // Even a well-formed replacement for the same VCT must match the signed pin.
        val changed = """{"vct":"$vct","name":"Changed"}""".encodeToByteArray()
        val tampered = buildJsonObject {
            putJsonObject("sdJwtVcTypeMetadata") {
                put("version", 1)
                putJsonObject("documents") { put(vct, Base64.getEncoder().encodeToString(changed)) }
            }
        }
        assertTrue(cached.copy(metadata = tampered).resolvedSdJwtVcTypes().isEmpty())
    }

    @Test
    fun realWalletKeepsUnmetRequiredQueriesLocalEvenWithFixtureErrorsEnabled() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val issuer = WalletCredentialIssuer()
        val keys = InMemoryKeyStore()
        val keyId = keys.addCrypto2Key(issuer.holderCrypto2Key())
        val wallet = Wallet("example", keyStores = listOf(keys), credentialStores = listOf(InMemoryCredentialStore()))
        val driver = DcApiWalletConformanceDriver(wallet, signing.trust, reportFixtureRequestErrors = true)
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client, present = driver::present)
            suspend fun requiresInteraction(query: JsonObject) {
                val data = JsonObject(fixture.data + ("dcql_query" to query))
                for ((protocol, method, payload) in signing.requests(data)) {
                    val result = relay.deliverDcApiRequest(created, interaction(protocol = protocol, data = payload), method)
                    assertEquals(DcApiWalletOutcome.HolderInteractionRequired, result)
                }
            }
            val sdJwt = WalletCredentialFixture.SD_JWT_VC_DCQL
            val mdl = WalletCredentialFixture.MDOC_DCQL
            requiresInteraction(sdJwt)
            requiresInteraction(mdl)

            val imported = WalletCredentialHandler.importCredential(wallet, ImportCredentialRequest(issuer.issueSdJwtVc()))
            WalletCredentialFixture.cacheSdJwtVcType(wallet, imported.id)
            val certificate = IssuerTestPki("https://fixture.example/issuer.crl").signerCertificate
            WalletCredentialHandler.importCredential(wallet, ImportCredentialRequest(issuer.issueMdl(certificate)))
            // Stock OIDF adds a second required set even though the original credential still matches.
            val pid = sdJwt.getValue("credentials").jsonArray.single()
            requiresInteraction(Json.parseToJsonElement("""{
                "credentials":[$pid,{"id":"nonexistent_credential","format":"dc+sd-jwt",
                    "meta":{"vct_values":["urn:conformance-suite:nonexistent:credential:1"]},
                    "claims":[{"path":["nonexistent_claim"]}]}],
                "credential_sets":[{"options":[["pid"]],"required":true},
                    {"options":[["nonexistent_credential"]],"required":true}]
            }""").jsonObject)
            for (query in listOf(sdJwt, mdl)) {
                val credential = query.getValue("credentials").jsonArray.single().jsonObject
                val path = buildJsonArray {
                    if (query == mdl) add(WalletCredentialFixture.MDOC_NAMESPACE)
                    add("missing_claim")
                }
                val claims = buildJsonArray { add(buildJsonObject { put("path", path) }) }
                val missing = JsonObject(credential + ("claims" to claims))
                requiresInteraction(buildJsonObject { put("credentials", JsonArray(listOf(missing))) })
            }

            // A present mDL with an unavailable device key is a binding failure.
            keys.removeKey(keyId)
            val data = JsonObject(fixture.data + ("dcql_query" to mdl))
            assertFailsWith<HolderKeyBindingException> {
                relay.deliverDcApiRequest(created, interaction(data = data), "request_uri_unsigned")
            }
        }
    }

    @Test
    fun onlyAHolderChoiceForTheCurrentUnmetQuerySendsAccessDenied() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val wallet = Wallet("example", keyStores = listOf(InMemoryKeyStore().apply {
            addCrypto2Key(WalletCredentialIssuer().holderCrypto2Key())
        }), credentialStores = listOf(InMemoryCredentialStore()))
        val driver = DcApiWalletConformanceDriver(wallet, signing.trust, reportFixtureRequestErrors = true)
        var notify = false
        var prompts = 0
        val holder = WalletHolderInteraction(wallet, signing.trust) { testId, mode, error ->
            assertEquals(created.id, testId)
            assertEquals("dc_api.jwt", mode)
            assertEquals(OID4VPErrorCode.ACCESS_DENIED, error)
            prompts++
            notify
        }
        val suite = WaitingSuite()
        suite.client.use { client ->
            val relay = runner(client, holder, driver::present)
            for ((protocol, method, payload) in signing.requests(fixture.data)) {
                val run = interaction(protocol = protocol, data = payload)
                val test = created.copy(name = "oid4vp-1final-wallet-negative-test-claim-not-in-credential")
                val current = run.copy(name = test.name)
                assertEquals(DcApiWalletOutcome.HolderInteractionRequired, relay.deliverDcApiRequest(created, run, method))
                assertEquals(0, prompts)
                notify = false
                assertEquals(DcApiWalletOutcome.HolderInteractionRequired, relay.deliverDcApiRequest(test, current, method))
                assertTrue(suite.posts.isEmpty())
                assertEquals(1, prompts)
                notify = true
                suite.current = interaction(protocol = protocol, data = JsonObject(payload + ("nonce" to JsonPrimitive("changed"))))
                    .copy(name = test.name)
                assertEquals(DcApiWalletOutcome.UnresolvedPreview, relay.deliverDcApiRequest(test, current, method))
                assertTrue(suite.posts.isEmpty())
                suite.current = current
                val outcome = assertIs<Fulfilled>(relay.deliverDcApiRequest(test, current, method))
                assertEquals(3, prompts)
                assertEquals(protocol, outcome.response.protocol)
                assertEquals(buildJsonObject { put("error", "access_denied") }, outcome.response.data)
                assertEquals(DcApiWallet.encodeResponse(outcome.response), suite.posts.single())
                suite.posts.clear()
                prompts = 0
            }
            val test = created.copy(name = "oid4vp-1final-wallet-negative-test-required-non-matching-credential")
            val wrongOrigin = signing.signedRequest(fixture.data, origin = "https://other.example")
            val run = interaction(protocol = signed, data = wrongOrigin).copy(name = test.name)
            assertEquals(DcApiWalletOutcome.LocalAbort, relay.deliverDcApiRequest(test, run, "request_uri_signed"))
            assertTrue(suite.posts.isEmpty())
            assertEquals(0, prompts)
        }
    }

    @Test
    fun realWalletReportsOnlyRequestErrorsInOptedInFixture() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val driver = DcApiWalletConformanceDriver(Wallet("empty"), signing.trust, reportFixtureRequestErrors = true)
        val posted = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            assertEquals(endpoint, request.url.toString())
            posted += (request.body as TextContent).text
            respond("ok")
        }).use { client ->
            val relay = runner(client, present = driver::present)
            for (query in listOf(WalletCredentialFixture.SD_JWT_VC_DCQL, WalletCredentialFixture.MDOC_DCQL)) {
                val data = JsonObject(fixture.data + ("dcql_query" to query))
                val id = query.getValue("credentials").jsonArray.single().jsonObject.getValue("id")
                val unknown = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    """{"type":"unknown","credential_ids":[$id]}""".encodeToByteArray(),
                )
                val transaction = JsonObject(data + ("transaction_data" to JsonArray(listOf(JsonPrimitive(unknown)))))
                for ((invalid, code) in listOf(
                    JsonObject(data - "nonce") to "invalid_request",
                    transaction to "invalid_transaction_data",
                )) {
                    for ((protocol, method, payload) in signing.requests(invalid)) {
                        val outcome = relay.deliverDcApiRequest(created, interaction(protocol = protocol, data = payload), method)
                        val response = assertIs<Fulfilled>(outcome).response
                        assertEquals(protocol, response.protocol)
                        assertEquals(buildJsonObject { put("error", code) }, response.data)
                        assertEquals(DcApiWallet.encodeResponse(response), posted.single())
                        posted.clear()
                    }
                }
            }
        }
    }

    @Test
    fun missingNonceCannotOverrideSignedRequestAuthenticationOrOrigin() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val driver = DcApiWalletConformanceDriver(Wallet("empty"), signing.trust, reportFixtureRequestErrors = true)
        val data = JsonObject(fixture.data - "nonce")
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client, present = driver::present)
            for (payload in listOf(
                signing.signedRequest(data, origin = "https://other.example"),
                signing.signedRequest(data, signer = ECDSASigner(ECKeyGenerator(Curve.P_256).generate())),
            )) {
                val run = interaction(protocol = signed, data = payload)
                assertEquals(DcApiWalletOutcome.LocalAbort, relay.deliverDcApiRequest(created, run, "request_uri_signed"))
            }
        }
    }

    @Test
    fun onlyAHolderDecisionOnTheSameWaitingInteractionCanReportARejectedRequestType() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val wallet = Wallet("example")
        val driver = DcApiWalletConformanceDriver(wallet, signing.trust, reportFixtureRequestErrors = true)
        var notify = false
        var prompts = 0
        val holder = WalletHolderInteraction(wallet, signing.trust) { testId, mode, error ->
            assertEquals(created.id, testId)
            assertEquals("dc_api.jwt", mode)
            assertEquals(OID4VPErrorCode.INVALID_REQUEST, error)
            prompts++
            notify
        }
        val suite = WaitingSuite()
        suite.client.use { client ->
            val relay = runner(client, holder, driver::present)
            val unattended = runner(client, present = driver::present)
            for ((defect, type) in listOf("missing" to null, "invalid" to "jwt")) {
                val test = created.copy(name = "oid4vp-1final-wallet-negative-test-$defect-request-object-typ")
                for ((protocol, method, data) in listOf(
                    Triple(signed, "request_uri_signed", signing.signedRequest(fixture.data, type = type)),
                    Triple(multisigned, "request_uri_multisigned", signing.multisignedRequest(fixture.data, type = type)),
                )) {
                    val run = interaction(protocol = protocol, data = data).copy(name = test.name)
                    val other = created.copy(name = test.name.replace(defect, if (type == null) "invalid" else "missing"))
                    val waiting = DcApiWalletOutcome.HolderInteractionRequired
                    val unresolved = DcApiWalletOutcome.UnresolvedPreview
                    prompts = 0
                    notify = false
                    assertEquals(unresolved, relay.deliverDcApiRequest(other, run.copy(name = other.name), method))
                    val extra = JsonObject(data + ("nonce" to JsonPrimitive("changed")))
                    val changed = interaction(protocol = protocol, data = extra).copy(name = test.name)
                    assertEquals(unresolved, relay.deliverDcApiRequest(test, changed, method))
                    assertEquals(waiting, unattended.deliverDcApiRequest(test, run, method))
                    assertEquals(0, prompts)
                    assertEquals(waiting, relay.deliverDcApiRequest(test, run, method))
                    assertEquals(1, prompts)
                    notify = true
                    suite.current = run.copy(id = "different")
                    assertEquals(unresolved, relay.deliverDcApiRequest(test, run, method))
                    suite.current = interaction(endpoint.dropLast(1) + "0", protocol, data).copy(name = test.name)
                    assertEquals(unresolved, relay.deliverDcApiRequest(test, run, method))
                    suite.current = changed
                    assertEquals(unresolved, relay.deliverDcApiRequest(test, run, method))
                    suite.current = run
                    suite.status = "INTERRUPTED"
                    assertEquals(unresolved, relay.deliverDcApiRequest(test, run, method))
                    assertTrue(suite.posts.isEmpty())
                    suite.status = "WAITING"
                    val response = assertIs<Fulfilled>(relay.deliverDcApiRequest(test, run, method)).response
                    assertEquals(protocol, response.protocol)
                    assertEquals(buildJsonObject { put("error", "invalid_request") }, response.data)
                    assertEquals(DcApiWallet.encodeResponse(response), suite.posts.single())
                    suite.posts.clear()
                }
            }
        }
    }

    @Test
    fun realSignedRequestAuthenticationAbortNeverBecomesABrowserException() = runTest {
        val driver = DcApiWalletConformanceDriver(Wallet("example"), ClientIdTrustConfiguration(), reportFixtureRequestErrors = true)
        fun signedRequest(typ: String) = JWSObject(
            JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(typ)).build(),
            Payload("""{"aud":"https://self-issued.me/v2","client_id":"unknown_scheme:example"}"""),
        ).apply { sign(ECDSASigner(ECKeyGenerator(Curve.P_256).generate())) }.serialize()
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client, present = driver::present)
            for ((typ, expected) in listOf("oauth-authz-req+jwt" to DcApiWalletOutcome.LocalAbort,
                "other" to DcApiWalletOutcome.UnresolvedPreview)) {
                val run = interaction(protocol = signed, data = buildJsonObject { put("request", signedRequest(typ)) })
                assertEquals(expected, relay.deliverDcApiRequest(created, run, "request_uri_signed"))
            }
        }
    }

    @Test
    fun multisignedRequestUsesTheAuthenticatedSignatureAndRetainsTheProtocol() = runTest {
        val fixture = DcApiFixture()
        val signing = SignedDcApiFixture(fixture)
        val driver = DcApiWalletConformanceDriver(Wallet("empty"), signing.trust, reportFixtureRequestErrors = true)
        val data = JsonObject(fixture.data - "nonce")
        val posted = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            posted += (request.body as TextContent).text
            respond("ok")
        }).use { client ->
            val relay = runner(client, present = driver::present)
            suspend fun deliver(request: JsonObject) = relay.deliverDcApiRequest(
                created, interaction(protocol = multisigned, data = request), "request_uri_multisigned",
            )
            assertFailsWith<IllegalArgumentException> { deliver(signing.signedRequest(data)) }
            assertEquals(DcApiWalletOutcome.LocalAbort, deliver(signing.multisignedRequest(data, validSecond = false)))
            assertEquals(DcApiWalletOutcome.LocalAbort, deliver(signing.multisignedRequest(data, origin = "https://other.example")))
            assertTrue(posted.isEmpty())
            val response = assertIs<Fulfilled>(deliver(signing.multisignedRequest(data))).response
            assertEquals(multisigned, response.protocol)
            assertEquals(buildJsonObject { put("error", "invalid_request") }, response.data)
            assertEquals(DcApiWallet.encodeResponse(response), posted.single())
        }
    }

    @Test
    fun typedSdkErrorsUseFulfilledResponsesWithNoToken() = runTest {
        val posted = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            posted += (request.body as TextContent).text
            respond("ok")
        }).use { client ->
            for (protocol in DcApiRequestProtocol.entries) {
                val (method, data) = when (protocol) {
                    DcApiRequestProtocol.OPENID4VP_V1_SIGNED -> "request_uri_signed" to buildJsonObject { put("request", "fixture") }
                    DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED -> "request_uri_unsigned" to DcApiFixture().data
                    DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED -> "request_uri_multisigned" to buildJsonObject {
                        put("request", buildJsonObject {})
                    }
                }
                for (error in listOf(OID4VPErrorCode.ACCESS_DENIED, OID4VPErrorCode.INVALID_REQUEST, OID4VPErrorCode.INVALID_TRANSACTION_DATA)) {
                    // The builder is used only as a test fixture for a returned SDK response.
                    val response = DcApiWallet.buildErrorResponse(protocol, error)
                    val run = interaction(protocol = protocol.value, data = data)
                    runner(client) { _, _, _ -> Fulfilled(response) }.deliverDcApiRequest(created, run, method)
                    assertEquals(DcApiWallet.encodeResponse(response), posted.single())
                    assertEquals(setOf("error"), response.data.keys)
                    posted.clear()
                }
            }
        }
    }

    @Test
    fun unrelatedTasksUnsafeDestinationsAndMalformedEnvelopesFailBeforeInvokingWallet() = runTest {
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client) { _, _, _ -> fail("Must not invoke SDK") }
            val run = interaction()
            val invalid = listOf(
                run.copy(id = "another"), run.copy(name = "another"),
                interaction(endpoint.replace("suite.example", "foreign.example")),
                interaction(endpoint.replace("suite.example", "user@suite.example")),
                interaction(endpoint.replace("/alias/", "/other/")),
                interaction("$endpoint?other=1"), interaction("$endpoint#other"),
                interaction(data = JsonNull), interaction(data = buildJsonObject {}),
                run.copy(browser = run.browser.copy(browserApiRequests = run.browser.browserApiRequests + run.browser.browserApiRequests)),
            )
            for (case in invalid) {
                assertFailsWith<Exception> { relay.deliverDcApiRequest(created, case, "request_uri_unsigned") }
            }
        }
    }

    @Test
    fun driverSelectionStorageAndCancellationFailuresAreNeverWalletResponses() = runTest {
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            for (failure in listOf(IllegalStateException("no selection"), IllegalArgumentException("invalid_request"),
                IOException("storage unavailable"), CancellationException("parent"))) {
                val observed = assertFailsWith<Exception> {
                    runner(client) { _, _, _ -> throw failure }
                        .deliverDcApiRequest(created, interaction(), "request_uri_unsigned")
                }
                assertSame(failure, observed)
            }
            val driver = DcApiWalletConformanceDriver(Wallet("example"), ClientIdTrustConfiguration())
            val multi = interaction(protocol = "openid4vp-v1-multisigned", data = buildJsonObject { put("request", buildJsonObject {}) })
            assertEquals(DcApiWalletOutcome.UnresolvedPreview,
                runner(client, present = driver::present).deliverDcApiRequest(created, multi, "request_uri_multisigned"))
        }
    }

    @Test
    fun invalidOrConflictingWalletPayloadsAreNeverSent() = runTest {
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            for (invalid in listOf("{}", """{"response":"bad"}""", """{"error":42}""", """{"error":"unknown"}""",
                """{"error":"access_denied","vp_token":{}}""", """{"error":"access_denied","response":"jwe"}""")) {
                assertFailsWith<Exception> {
                    runner(client) { protocol, _, _ -> Fulfilled(DcApiCredentialResponse(protocol, Json.parseToJsonElement(invalid).jsonObject)) }
                        .deliverDcApiRequest(created, interaction(), "request_uri_unsigned")
                }
            }
        }
    }

    @Test
    fun protocolMustMatchBothTheOfferedGroupAndTheSdkResponse() = runTest {
        var invocations = 0
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client) { _, _, _ ->
                invocations++
                Fulfilled(DcApiWallet.buildErrorResponse(DcApiRequestProtocol.OPENID4VP_V1_SIGNED, OID4VPErrorCode.ACCESS_DENIED))
            }
            for (method in listOf("request_uri_signed", "request_uri_multisigned")) {
                assertFailsWith<IllegalStateException> { relay.deliverDcApiRequest(created, interaction(), method) }
            }
            assertEquals(0, invocations)
            assertFailsWith<IllegalStateException> { relay.deliverDcApiRequest(created, interaction(), "request_uri_unsigned") }
            assertEquals(1, invocations)
        }
    }
}
