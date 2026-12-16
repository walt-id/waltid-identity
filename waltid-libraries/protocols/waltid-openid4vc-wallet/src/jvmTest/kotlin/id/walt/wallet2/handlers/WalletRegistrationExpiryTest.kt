package id.walt.wallet2.handlers

import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.credentials.CredentialParser
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.RegistrationCertificateTrust
import id.walt.registration.RegistrationCertificate
import id.walt.registration.RegistrationCredential
import id.walt.registration.registrationFixture
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.StoredCredential
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.http.Url
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Timeout(30)
class WalletRegistrationExpiryTest {
    private val query = DcqlQuery(listOf(CredentialQuery("identity", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("identity")))))
    private val registry = TransactionDataTypeRegistry()
    private val origin = "https://verifier.example"

    private suspend fun request(dcApi: Boolean, expiresAt: Instant): Pair<String, ClientIdTrustConfiguration> {
        val registrar = registrationFixture()
        val requester = JWKKey.generate(KeyType.Ed25519)
        val registration = RegistrationCertificate.generate(JsonObject(registrar.claims + buildJsonObject {
            put("exp", expiresAt.epochSeconds)
            put("credentials", JsonArray(listOf(RegistrationCredential(query.credentials.single()).toJson())))
        }), registrar.key, listOf(registrar.leaf.encodedDer.toByteArray().encodeToBase64()))
        val signed = requester.signJws(buildJsonObject {
            put("client_id", "verifier"); put("response_type", "vp_token")
            put("response_mode", if (dcApi) "dc_api" else "fragment")
            if (dcApi) put("expected_origins", JsonArray(listOf(JsonPrimitive(origin))))
            else put("redirect_uri", "$origin/response")
            put("nonce", "retained-registration")
            put("iat", Clock.System.now().epochSeconds)
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("dcql_query", Json.encodeToJsonElement(DcqlQuery.serializer(), query))
            put("verifier_info", JsonArray(listOf(buildJsonObject { put("format", "registration_cert"); put("data", registration) })))
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive("requester")))
        return signed to ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(
                jwks = ClientMetadata.Jwks(listOf(JsonObject(requester.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive("requester"))))),
                redirectUris = listOf("$origin/response"),
            )),
            registrationCertificates = RegistrationCertificateTrust(InMemoryTrustStore(listOf(registrar.root)),
                subjects = mapOf("verifier" to "registered-party")),
        )
    }

    private suspend fun fixture(): BatchTestFixture = batchTestFixture(true).also {
        it.store.addCredential(StoredCredential("resident", CredentialParser.detectAndParse(batchTestCredential(it.keys.first())).second))
    }

    private suspend fun awaitExpiry(deadline: Instant) {
        val remaining = deadline - Clock.System.now()
        if (remaining.isPositive()) delay(remaining.inWholeMilliseconds + 1)
    }

    @Test
    fun heldUrlPreviewCannotSubmitAfterRegistrationExpires(): Unit = runBlocking {
        val fixture = fixture()
        val deadline = Instant.fromEpochSeconds((Clock.System.now() + 4.seconds).epochSeconds)
        val (signed, trust) = request(false, deadline)
        suspend fun preview() = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
            fixture.wallet, PreviewPresentationRequest(Url("openid4vp://request")),
            executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
            resolveAuthorizationRequest = { AuthorizationRequestResolver.resolveInlineRequestObject(signed, trust) },
        ))
        val choices = listOf(PresentationCredentialSelection("identity", "resident"))
        val immediate = WalletPresentationHandler.submitPresentation(fixture.wallet,
            SubmitPresentationRequest(preview().handle, choices), transactionDataTypeRegistry = registry)
        assertContains(assertNotNull(immediate.getUrl), "vp_token=")
        val held = preview()
        awaitExpiry(deadline)
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.submitPresentation(fixture.wallet,
                SubmitPresentationRequest(held.handle, choices), transactionDataTypeRegistry = registry)
        }
        assertFailsWith<IllegalArgumentException> { preview() }
    }

    @Test
    fun heldDcApiPreviewAndRetriesCannotSubmitAfterRegistrationExpires(): Unit = runBlocking {
        val fixture = fixture()
        val deadline = Instant.fromEpochSeconds((Clock.System.now() + 4.seconds).epochSeconds)
        val (signed, trust) = request(true, deadline)
        suspend fun preview() = WalletPresentationHandler.previewDcApiPresentation(fixture.wallet,
            PreviewDcApiPresentationRequest("openid4vp-v1-signed", buildJsonObject { put("request", signed) }, origin),
            transactionDataTypeRegistry = registry, clientIdTrustConfiguration = trust)
        val choices = listOf(PresentationCredentialSelection("identity", "resident"))
        val immediate = WalletPresentationHandler.submitDcApiPresentation(fixture.wallet,
            SubmitDcApiPresentationRequest(preview().requestId, choices), transactionDataTypeRegistry = registry)
        assertNotNull(immediate.data["vp_token"])
        val held = preview()
        awaitExpiry(deadline)
        repeat(2) {
            assertFailsWith<IllegalArgumentException> {
                WalletPresentationHandler.submitDcApiPresentation(fixture.wallet,
                    SubmitDcApiPresentationRequest(held.requestId, choices), transactionDataTypeRegistry = registry)
            }
        }
        assertFailsWith<IllegalArgumentException> { preview() }
    }
}
