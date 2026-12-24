package id.waltid.openid4vp.wallet.request

import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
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
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.trust.decision.TrustSubject
import id.walt.trust.model.AuthenticityState
import id.walt.trust.model.SourceAcceptancePolicy
import id.walt.trust.model.SourceLoadOptions
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.service.DefaultTrustRegistryService
import id.walt.trust.store.InMemoryTrustStore as RegistryStore
import id.walt.verifier.openid.models.authorization.ClientMetadata
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class RegistrationRegistryRequestTest {
    @Test
    fun `signed Annex G lists authorize only current registration issuance services`() = runTest {
        val fixture = registrationFixture()
        val root = fixture.root.encodedDer.toByteArray().encodeToBase64()
        val query = DcqlQuery(listOf(CredentialQuery("pid", CredentialFormat.DC_SD_JWT,
            meta = SdJwtVcMeta(listOf("pid")), claims = listOf(ClaimsQuery(pathStrings = listOf("age_over_18"))))))
        val token = RegistrationCertificate.generate(JsonObject(fixture.claims + (
            "credentials" to JsonArray(listOf(RegistrationCredential(query.credentials.single()).toJson()))
        )), fixture.key, listOf(fixture.leaf.encodedDer.toByteArray().encodeToBase64(), root))
        val secondRegistrar = registrationFixture()
        val secondRoot = secondRegistrar.root.encodedDer.toByteArray().encodeToBase64()
        val secondToken = RegistrationCertificate.generate(JsonObject(secondRegistrar.claims + (
            "credentials" to JsonArray(listOf(RegistrationCredential(query.credentials.single()).toJson()))
        )), secondRegistrar.key, listOf(secondRegistrar.leaf.encodedDer.toByteArray().encodeToBase64(), secondRoot))
        val requester = JWKKey.generate(KeyType.secp256r1)
        val metadata = ClientMetadata(
            jwks = ClientMetadata.Jwks(listOf(JsonObject(requester.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive("request"))))),
            redirectUris = listOf("https://verifier.example/response"),
        )
        suspend fun request(token: String) = requester.signJws(buildJsonObject {
            put("client_id", "verifier"); put("response_type", "vp_token"); put("response_mode", "direct_post")
            put("response_uri", "https://verifier.example/response"); put("nonce", "nonce")
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE); put("iat", Clock.System.now().epochSeconds)
            put("dcql_query", Json.encodeToJsonElement(DcqlQuery.serializer(), query))
            put("verifier_info", JsonArray(listOf(buildJsonObject { put("format", "registration_cert"); put("data", token) })))
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive("request")))
        val registry = DefaultTrustRegistryService(RegistryStore())
        val evaluator = TrustDecisionEvaluator { request ->
            assertEquals("http://uri.etsi.org/19602/SvcType/WRPRC/Issuance", request.expectedServiceType)
            registry.resolveCertificateChain((request.subject as TrustSubject.CertificateChain).pemOrDer,
                request.at, request.expectedEntityTypes.single(), request.expectedServiceType)
        }
        val trust = ClientIdTrustConfiguration(preRegisteredClients = mapOf("verifier" to metadata),
            registrationCertificates = RegistrationCertificateTrust(
                // A registry denial must remain authoritative even when this root is also pinned locally.
                anchors = InMemoryTrustStore(listOf(fixture.root)), subjects = mapOf("verifier" to "registered-party"),
                resolveRegistrarEvaluator = { evaluator },
            ))
        for ((serviceType, status, expected) in listOf(
            Triple("Issuance", null, TrustDecisionCode.TRUSTED),
            Triple("Revocation", null, TrustDecisionCode.NOT_TRUSTED),
            Triple("Issuance", "granted", TrustDecisionCode.TRUSTED),
            Triple("Revocation", "granted", TrustDecisionCode.NOT_TRUSTED),
            Triple("Issuance", "revoked", TrustDecisionCode.NOT_TRUSTED),
        )) {
            val now = Clock.System.now()
            val list = """
                {"LoTE":{
                  "ListAndSchemeInformation":{
                    "LoTEVersionIdentifier":1,"LoTESequenceNumber":1,
                    "LoTEType":"http://uri.etsi.org/19602/LoTEType/EUWRPRCProvidersList",
                    "StatusDeterminationApproach":"http://uri.etsi.org/19602/WRPRCrovidersList/StatusDetn/EU",
                    "SchemeOperatorName":[{"lang":"en","value":"Test operator"}],"SchemeTerritory":"EU",
                    "ListIssueDateTime":"${now - 1.hours}","NextUpdate":"${now + 30.days}"
                  },
                  "TrustedEntitiesList":[{
                    "TrustedEntityInformation":{
                      "TEName":[{"lang":"en","value":"Registrar"}],
                      "TEAddress":{"TEPostalAddress":[{"lang":"en","StreetAddress":"Test street","Locality":"Vienna","Country":"AT"}],
                        "TEElectronicAddress":[{"lang":"en","uriValue":"mailto:registrar.example"}]},
                      "TEInformationURI":[{"lang":"en","uriValue":"http://uri.etsi.org/19602/ListOfTrustedEntities/WRPRCProvider/AT"}]
                    },
                    "TrustedEntityServices":[{"ServiceInformation":{
                      "ServiceName":[{"lang":"en","value":"Registration $serviceType"}],
                      "ServiceTypeIdentifier":"http://uri.etsi.org/19602/SvcType/WRPRC/$serviceType",
                      ${status?.let { "\"ServiceStatus\":\"http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/$it\"," }.orEmpty()}
                      "ServiceDigitalIdentity":{"X509Certificates":[{"val":"$root"}]}
                    }}]
                  }]
                }}
            """.trimIndent()
            val document = Json.parseToJsonElement(list).jsonObject.getValue("LoTE").jsonObject
            val first = document.getValue("TrustedEntitiesList").jsonArray.single()
            val second = Json.parseToJsonElement(first.toString().replace(root, secondRoot))
            val twoRegistrars = buildJsonObject { put("LoTE", JsonObject(document + (
                "TrustedEntitiesList" to JsonArray(listOf(first, second))
            ))) }.toString()
            val signed = CompactJws.sign(twoRegistrars.encodeToByteArray(), fixture.rootKey, JwsAlgorithm.ES256,
                buildJsonObject { put("x5c", JsonArray(listOf(JsonPrimitive(root)))) })
            val loaded = registry.loadSourceFromContent("registrars", signed, options = SourceLoadOptions(
                acceptancePolicy = SourceAcceptancePolicy.REQUIRE_AUTHENTICATED, trustedSignerCertificates = listOf(root),
            ))
            assertTrue(loaded.success, loaded.error)
            val source = registry.listSources().single()
            assertEquals(AuthenticityState.AUTHENTICATED, source.assurance.authenticityState)
            assertTrue(source.assurance.accepted)
            for (registration in listOf(token, secondToken)) {
                if (expected == TrustDecisionCode.TRUSTED) {
                    assertEquals("verifier", AuthorizationRequestResolver.resolveInlineRequestObject(request(registration), trust).authorizationRequest.clientId)
                } else {
                    assertEquals("Registration certificate signer was rejected by the linked registrar registry",
                        assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(request(registration), trust) }.message)
                }
            }
        }
    }
}
