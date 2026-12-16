package id.waltid.openid4vp.wallet.request

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.RegistrationCertificateTrust
import id.walt.openid4vp.clientidprefix.prefixes.X509Hash
import id.walt.registration.RegistrationCertificate
import id.walt.registration.RegistrationCredential
import id.walt.registration.registrationFixture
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
import kotlin.time.Clock

class RegistrationAccessCertificateTest {
    @Test
    fun `registration binds to the authenticated access certificate identity and service name`() = runTest {
        val registry = registrationFixture()
        val rootKey = JWKKey.generate(KeyType.secp256r1)
        val root = X509CertificateUtil.createSelfSignedCertificate(rootKey) { subjectDn = "CN=Access Root" }
        val requester = JWKKey.generate(KeyType.secp256r1)
        val access = X509CertificateUtil.createCertificate(rootKey, root) {
            subjectPublicKey(requester)
            subjectDn = "CN=Verifier,organizationIdentifier=registered-party"
            extensionBasicConstraints { cA = false }
        }
        val clientId = X509Hash.clientIdForCertificate(access.encodedDer.toByteArray())
        val query = DcqlQuery(listOf(CredentialQuery("pid", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("pid")),
            claims = listOf(ClaimsQuery(pathStrings = listOf("age_over_18"))))))
        val values = JsonObject(registry.claims + mapOf(
            "name" to JsonPrimitive("Verifier"),
            "credentials" to JsonArray(listOf(RegistrationCredential(query.credentials.single()).toJson())),
        ))
        suspend fun request(claims: JsonObject, wrapped: Boolean = false): String {
            val registration = RegistrationCertificate.generate(claims, registry.key, listOf(registry.leaf.encodedDer.toByteArray().encodeToBase64()))
            return requester.signJws(buildJsonObject {
                put("client_id", clientId); put("response_type", "vp_token"); put("response_mode", "direct_post")
                put("response_uri", "https://verifier.example/response"); put("nonce", "nonce")
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE); put("iat", Clock.System.now().epochSeconds)
                put("client_metadata", buildJsonObject {})
                put("dcql_query", Json.encodeToJsonElement(DcqlQuery.serializer(), query))
                put("verifier_info", JsonArray(listOf(buildJsonObject { put("format", "registration_cert"); put("data", if (wrapped) registration.encodeToByteArray().encodeToBase64Url() else registration) })))
            }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"),
                "x5c" to JsonArray(listOf(JsonPrimitive(access.encodedDer.toByteArray().encodeToBase64())))))
        }
        val trust = ClientIdTrustConfiguration(x509TrustAnchors = InMemoryTrustStore(listOf(root)),
            registrationCertificates = RegistrationCertificateTrust(InMemoryTrustStore(listOf(registry.root))))
        for (wrapped in listOf(false, true)) {
            assertEquals(clientId, AuthorizationRequestResolver.resolveInlineRequestObject(request(values, wrapped), trust).authorizationRequest.clientId)
        }
        for (invalid in listOf(
            JsonObject(values + ("sub" to JsonPrimitive("another-party"))),
            JsonObject(values + ("name" to JsonPrimitive("Another Service"))),
        )) assertFailsWith<IllegalArgumentException> { AuthorizationRequestResolver.resolveInlineRequestObject(request(invalid), trust) }
        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolveInlineRequestObject(request(values), trust.copy(
                registrationCertificates = RegistrationCertificateTrust(InMemoryTrustStore(listOf(root)))))
        }
    }
}
