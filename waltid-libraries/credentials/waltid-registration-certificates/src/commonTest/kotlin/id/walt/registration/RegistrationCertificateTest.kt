package id.walt.registration

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class RegistrationCertificateTest {
    @Test
    fun `registrar signature trust identity validity and status are independently required`() = runTest {
        val (key, root, leaf, claims) = registrationFixture()
        val chain = listOf(leaf.encodedDer.toByteArray().encodeToBase64())
        val now = Clock.System.now()
        val jwt = RegistrationCertificate.generate(claims, key, chain)
        val registration = RegistrationCertificate.parse(jwt)
        val trusted = InMemoryTrustStore(listOf(root))
        registration.validate(trusted, "registered-party", now)
        assertEquals(claims, registration.claims)
        assertFailsWith<IllegalArgumentException> { registration.validate(InMemoryTrustStore(), "registered-party", now) }
        assertFailsWith<IllegalArgumentException> { registration.validate(trusted, "another-party", now) }
        assertFailsWith<IllegalArgumentException> { registration.validate(trusted, "registered-party", now + 2.days) }
        assertFailsWith<IllegalArgumentException> { registration.validate(trusted, "registered-party", now - 2.days) }
        assertFailsWith<IllegalArgumentException> {
            RegistrationCertificate.generate(claims, JWKKey.generate(KeyType.secp256r1), chain)
        }
        val altered = jwt.split('.').let { parts -> parts[0] + "." + parts[1] + "." + (if (parts[2][0] == 'A') 'B' else 'A') + parts[2].drop(1) }
        assertFailsWith<IllegalArgumentException> { RegistrationCertificate.parse(altered).verifySignature() }

        val withStatus = RegistrationCertificate.parse(RegistrationCertificate.generate(JsonObject(claims + ("status" to buildJsonObject {
            put("status_list", buildJsonObject { put("idx", 0); put("uri", "https://registrar.example/status") })
        })), key, chain))
        assertFailsWith<IllegalArgumentException> { withStatus.validate(trusted, "registered-party", now) }
        var checked = false
        withStatus.validate(trusted, "registered-party", now) { checked = true }
        assertEquals(true, checked)
        assertFailsWith<IllegalArgumentException> {
            withStatus.validate(trusted, "registered-party", now) { require(false) { "revoked" } }
        }
    }
}

internal data class RegistrationFixture(val key: JWKKey, val root: X509Certificate, val leaf: X509Certificate, val claims: JsonObject)

internal suspend fun registrationFixture(): RegistrationFixture {
    val rootKey = JWKKey.generate(KeyType.secp256r1)
    val root = X509CertificateUtil.createSelfSignedCertificate(rootKey) { subjectDn = "CN=Registration Root" }
    val key = JWKKey.generate(KeyType.secp256r1)
    val leaf = X509CertificateUtil.createCertificate(rootKey, root) {
        subjectDn = "CN=Registrar"
        subjectPublicKey(key)
        extensionBasicConstraints { cA = false }
    }
    val now = Clock.System.now()
    val claims = buildJsonObject {
        put("sub", "registered-party")
        put("entitlements", JsonArray(listOf(JsonPrimitive(RegistrationCertificate.SERVICE_PROVIDER))))
        put("iat", (now - 1.days).epochSeconds)
        put("exp", (now + 1.days).epochSeconds)
    }
    return RegistrationFixture(key, root, leaf, claims)
}
