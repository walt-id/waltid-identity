package id.walt.openid4vp.conformance

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.conformance.adapter.DcApiWalletConformanceDriver
import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome
import id.walt.openid4vp.conformance.adapter.DcApiWalletOutcome.Fulfilled
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunResult
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.Oid4vpWalletVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletCredentialFixture
import id.walt.openid4vp.conformance.testplans.plans.vp.wallet.WalletVariant
import id.walt.openid4vp.conformance.testplans.runner.WalletTestPlanRunner
import id.walt.openid4vp.conformance.wallet.WalletCredentialIssuer
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.ImportCredentialRequest
import id.walt.wallet2.handlers.WalletCredentialHandler
import id.walt.wallet2.handlers.resolvedSdJwtVcTypes
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import id.walt.wallet2.stores.inmemory.InMemoryKeyStore
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.UnsupportedDcApiProtocolException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.TextContent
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

class DcApiWalletRelayTest {
    private val created = CreateTestResponse("id", "module", "https://suite.example/test/a/alias")
    private val endpoint = created.url + BROWSER_SUBMIT_PATH
    private val unsigned = DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED.value
    private val signed = DcApiRequestProtocol.OPENID4VP_V1_SIGNED.value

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

    private fun runner(client: HttpClient, present: suspend (String, JsonObject, String) -> DcApiWalletOutcome) =
        WalletTestPlanRunner(Oid4vpWalletVariantPlan(
            WalletVariant("sd_jwt_vc", "x509_hash", "request_uri_signed", "dc_api.jwt", "haip"),
            "https://wallet.example", "suite.example", 443), client, "suite.example", 443, present)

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
            // Unsatisfied selection, missing nonce and unknown transaction type have no typed decision.
            val unknown = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"type":"unknown","credential_ids":["pid"]}""".encodeToByteArray(),
            )
            val transaction = JsonObject(fixture.data + ("transaction_data" to JsonArray(listOf(JsonPrimitive(unknown)))))
            for (data in listOf(fixture.data, JsonObject(fixture.data - "nonce"), transaction)) {
                assertEquals(DcApiWalletOutcome.UnresolvedPreview,
                    relay.deliverDcApiRequest(created, interaction(data = data), "request_uri_unsigned"))
                assertNull(posted)
            }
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
    fun realSignedRequestAuthenticationAbortNeverBecomesABrowserException() = runTest {
        val driver = DcApiWalletConformanceDriver(Wallet("example"), ClientIdTrustConfiguration())
        fun signedRequest(typ: String) = JWSObject(
            JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(typ)).build(),
            Payload("""{"aud":"https://self-issued.me/v2","client_id":"unknown_scheme:example"}"""),
        ).apply { sign(ECDSASigner(ECKeyGenerator(Curve.P_256).generate())) }.serialize()
        HttpClient(MockEngine { fail("Must not post") }).use { client ->
            val relay = runner(client, driver::present)
            for ((typ, expected) in listOf("oauth-authz-req+jwt" to DcApiWalletOutcome.LocalAbort,
                "other" to DcApiWalletOutcome.UnresolvedPreview)) {
                val run = interaction(protocol = signed, data = buildJsonObject { put("request", signedRequest(typ)) })
                assertEquals(expected, relay.deliverDcApiRequest(created, run, "request_uri_signed"))
            }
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
                val isSigned = protocol.value == signed
                val data = if (isSigned) buildJsonObject { put("request", "fixture") } else DcApiFixture().data
                val method = if (isSigned) "request_uri_signed" else "request_uri_unsigned"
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
            assertFailsWith<UnsupportedDcApiProtocolException> {
                runner(client, driver::present).deliverDcApiRequest(created, multi, "request_uri_multisigned")
            }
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
