package id.waltid.openid4vp.wallet.request

import kotlinx.coroutines.CancellationException

import id.walt.trust.model.TrustDecisionCode

import id.walt.trust.model.TrustDecision

import id.walt.trust.decision.TrustDecisionEvaluator

import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.CredentialStatusException
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.jose.CompactJws
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.walt.dcql.models.ClaimsQuery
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
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Clock

class RegistrationCertificateRequestTest {
    private val query = DcqlQuery(listOf(CredentialQuery(
        id = "pid", format = CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("pid")),
        claims = listOf(ClaimsQuery(pathStrings = listOf("age_over_18"))),
    )))

    @Test
    fun `signed registrations restrict inline URI and DC API requests`() = runTest {
        val fixture = registrationFixture()
        val requester = JWKKey.generate(KeyType.Ed25519)
        val publicKey = requester.getPublicKey().exportJWKObject()
        var statusChecks = 0
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(
                jwks = ClientMetadata.Jwks(listOf(JsonObject(publicKey + ("kid" to JsonPrimitive("request-key"))))),
                redirectUris = listOf("https://verifier.example/response"),
            )),
            registrationCertificates = RegistrationCertificateTrust(
                InMemoryTrustStore(listOf(fixture.root)), subjects = mapOf("verifier" to "registered-party"),
                checkStatus = { statusChecks++ },
            ),
        )
        val registryValues = JsonObject(fixture.claims + mapOf(
            "credentials" to JsonArray(listOf(RegistrationCredential(query.credentials.single()).toJson())),
            "status" to buildJsonObject { put("status_list", buildJsonObject { put("idx", 0); put("uri", "https://registrar.example/status") }) },
        ))
        val certificate = RegistrationCertificate.generate(registryValues, fixture.key, listOf(fixture.leaf.encodedDer.toByteArray().encodeToBase64()))
        suspend fun request(requested: DcqlQuery = query, token: String? = certificate, ids: JsonArray? = null, additionalToken: String? = null, dcApi: Boolean = false): String = requester.signJws(
            buildJsonObject {
                put("client_id", "verifier"); put("response_type", "vp_token"); put("response_mode", if (dcApi) "dc_api" else "direct_post")
                put("response_uri", "https://verifier.example/response"); put("nonce", "nonce")
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE); put("iat", Clock.System.now().epochSeconds)
                put("dcql_query", Json.encodeToJsonElement(DcqlQuery.serializer(), requested))
                if (dcApi) put("expected_origins", JsonArray(listOf(JsonPrimitive("https://verifier.example"))))
                if (token != null) put("verifier_info", JsonArray(listOfNotNull(token, additionalToken).map { registration -> buildJsonObject {
                    put("format", "registration_cert"); put("data", registration)
                    ids?.let { put("credential_ids", it) }
                } }))
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive("request-key")),
        )
        val good = request()
        assertEquals("verifier", AuthorizationRequestResolver.resolveInlineRequestObject(good, trust).authorizationRequest.clientId)
        val configuredRegistrar = requireNotNull(trust.registrationCertificates)
        for (resolveRegistry in listOf<suspend () -> TrustDecisionEvaluator?>(
            { throw IllegalStateException("registry lookup failed") },
            { TrustDecisionEvaluator { throw IllegalStateException("registry unavailable") } },
            { TrustDecisionEvaluator { TrustDecision(TrustDecisionCode.UNKNOWN) } },
        )) {
            val unavailableTrust = trust.copy(registrationCertificates = configuredRegistrar.copy(resolveRegistrarEvaluator = resolveRegistry))
            val failure = assertFailsWith<RegistrationTrustUnavailableException> {
                AuthorizationRequestResolver.resolveInlineRequestObject(good, unavailableTrust)
            }
            assertEquals(503, failure.status)
        }
        val deniedTrust = trust.copy(registrationCertificates = configuredRegistrar.copy(resolveRegistrarEvaluator = {
            TrustDecisionEvaluator { TrustDecision(TrustDecisionCode.NOT_TRUSTED) }
        }))
        val denied = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolveInlineRequestObject(good, deniedTrust)
        }
        assertEquals("Registration certificate signer was rejected by the linked registrar registry", denied.message)
        val cancelledTrust = trust.copy(registrationCertificates = configuredRegistrar.copy(resolveRegistrarEvaluator = {
            throw CancellationException("cancelled registrar lookup")
        }))
        assertFailsWith<CancellationException> { AuthorizationRequestResolver.resolveInlineRequestObject(good, cancelledTrust) }

        for (reference in listOf(false, true)) {
            val url = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier")
                parameters.append(if (reference) "request_uri" else "request", if (reference) "https://verifier.example/request" else good)
            }.build()
            AuthorizationRequestResolver.resolve(url, fetchRequestUri = { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(HttpStatusCode.OK, ContentType("application", "oauth-authz-req+jwt"), good)
            }, trustConfiguration = trust)
        }
        assertEquals(3, statusChecks)
        val overAsking = query.copy(credentials = listOf(query.credentials.single().copy(claims = listOf(ClaimsQuery(pathStrings = listOf("name"))))))
        assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(request(overAsking), trust) }
        assertEquals(3, statusChecks, "An over-asking request must not trigger status traffic")
        for (invalidTrust in listOf(
            trust.copy(registrationCertificates = null),
            trust.copy(registrationCertificates = trust.registrationCertificates!!.copy(anchors = InMemoryTrustStore())),
            trust.copy(registrationCertificates = trust.registrationCertificates!!.copy(subjects = mapOf("verifier" to "another-party"))),
        )) assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(good, invalidTrust) }
        assertEquals(3, statusChecks)
        for (invalidIds in listOf(emptyList(), listOf("unknown"), listOf("pid", "pid"))) {
            assertFailsWith<IllegalArgumentException> {
                AuthorizationRequestResolver.resolveInlineRequestObject(request(ids = JsonArray(invalidIds.map(::JsonPrimitive))), trust)
            }
        }
        AuthorizationRequestResolver.resolveInlineRequestObject(request(token = null), trust.copy(registrationCertificates = null))
        assertEquals(3, statusChecks)
        val twoQueries = query.copy(credentials = query.credentials + query.credentials.single().copy(id = "other"))
        val beforeCoverageFailure = statusChecks
        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolveInlineRequestObject(
                request(twoQueries, ids = JsonArray(listOf(JsonPrimitive("pid")))), trust,
            )
        }
        assertEquals(beforeCoverageFailure, statusChecks)
        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolveInlineRequestObject(request(additionalToken = "invalid"), trust)
        }
        assertEquals(beforeCoverageFailure, statusChecks)
        val signedDc = request(dcApi = true)
        assertFailsWith<IllegalArgumentException> {
            DcApiWallet.resolveRequest(DcApiRequestProtocol.OPENID4VP_V1_SIGNED.value,
                buildJsonObject { put("request", signedDc) }, "https://different.example", trust)
        }
        assertEquals(beforeCoverageFailure, statusChecks)
        DcApiWallet.resolveRequest(DcApiRequestProtocol.OPENID4VP_V1_SIGNED.value,
            buildJsonObject { put("request", signedDc) }, "https://verifier.example", trust)
        val unsignedData = Json.parseToJsonElement(CompactJws.decodeUnverified(signedDc).payload.decodeToString()) as JsonObject
        val shared = JsonObject(unsignedData - "client_id" - "verifier_info").toString().encodeToByteArray()
        suspend fun signature(info: JsonArray?): JsonObject {
            val header = buildJsonObject {
                put("typ", "oauth-authz-req+jwt")
                put("kid", "request-key")
                put("client_id", "verifier")
                if (info != null) put("verifier_info", info)
            }
            val (encodedHeader, _, signature) = requester.signJws(shared, header).split('.')
            return buildJsonObject { put("protected", encodedHeader); put("signature", signature) }
        }
        val registered = signature(unsignedData.getValue("verifier_info") as JsonArray)
        val withoutRegistration = signature(null)
        fun multisigned(first: JsonObject) = buildJsonObject {
            put("request", buildJsonObject {
                put("payload", shared.encodeToBase64Url())
                put("signatures", JsonArray(listOf(first, withoutRegistration)))
            })
        }
        suspend fun resolveMulti(config: ClientIdTrustConfiguration, origin: String = "https://verifier.example", first: JsonObject = registered) =
            DcApiWallet.resolveRequest(DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED.value, multisigned(first), origin, config)
        val beforeMulti = statusChecks
        assertFailsWith<IllegalArgumentException> { resolveMulti(trust, "https://different.example") }
        // A second valid signature without verifier_info must not bypass a rejected registration.
        assertFailsWith<IllegalArgumentException> { resolveMulti(trust.copy(registrationCertificates = null)) }
        val malformed = signature(JsonArray(listOf(buildJsonObject { put("format", "registration_cert") })))
        assertFailsWith<IllegalArgumentException> { resolveMulti(trust, first = malformed) }
        assertEquals(beforeMulti, statusChecks)
        val resolvedMulti = resolveMulti(trust)
        assertNotNull(resolvedMulti.registrationExpiresAt)
        assertEquals(beforeMulti + 1, statusChecks)
        assertNotNull(resolvedMulti.recheckRegistrationStatus).invoke()
        assertEquals(beforeMulti + 2, statusChecks)
        AuthorizationRequestResolver.resolveInlineRequestObject(request(token = certificate.encodeToByteArray().encodeToBase64Url()), trust)
        val beforeInvalidWrapping = statusChecks
        for (invalid in listOf("not!base64", "not-a-jwt".encodeToByteArray().encodeToBase64Url(),
            certificate.split('.').let { parts -> parts[0] + "." + parts[1] + "." +
                parts[2].take(5) + (if (parts[2][5] == 'A') 'B' else 'A') + parts[2].drop(6) }
                .encodeToByteArray().encodeToBase64Url())) {
            assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(request(token = invalid), trust) }
        }
        assertEquals(beforeInvalidWrapping, statusChecks)
        DcApiWallet.resolveRequest(DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED.value,
            JsonObject(unsignedData - "verifier_info"), "https://verifier.example", trust)
        assertFailsWith<IllegalArgumentException> {
            DcApiWallet.resolveRequest(DcApiRequestProtocol.OPENID4VP_V1_UNSIGNED.value,
                unsignedData, "https://verifier.example", trust)
        }
        assertEquals(beforeInvalidWrapping, statusChecks)
        val temporary = trust.copy(registrationCertificates = trust.registrationCertificates!!.copy(
            checkStatus = { throw CredentialStatusException(CheckFailure.Reason.TRANSPORT) },
        ))
        assertEquals(503, assertFailsWith<RegistrationStatusUnavailableException> {
            AuthorizationRequestResolver.resolveInlineRequestObject(good, temporary)
        }.status)
        for (failure in listOf(IllegalArgumentException("revoked"), IllegalStateException("invalid list"))) {
            val invalid = trust.copy(registrationCertificates = trust.registrationCertificates!!.copy(checkStatus = { throw failure }))
            assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(good, invalid) }
        }
        AuthorizationRequestResolver.resolveInlineRequestObject(request(twoQueries), trust)
    }

    @Test
    fun `unsigned requests cannot borrow a registration identity`() = runTest {
        val url = Url("openid4vp://authorize?client_id=redirect_uri%3Ahttps%3A%2F%2Fverifier.example%2Fresponse&nonce=nonce&response_type=vp_token&response_mode=direct_post&verifier_info=%5B%7B%22format%22%3A%22registration_cert%22%2C%22data%22%3A%22not-a-certificate%22%7D%5D")
        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(url) { _, _ -> error("No fetch expected") }
        }
    }
}
