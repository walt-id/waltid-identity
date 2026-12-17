package id.walt.registration

import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

class RegistrationCertificateTest {
    @Test
    fun `recognized roles are required while extension entitlements are preserved`() = runTest {
        val (key, root, leaf, claims) = registrationFixture()
        val chain = listOf(leaf.encodedDer.toByteArray().encodeToBase64())
        fun withRoles(vararg roles: String) = JsonObject(claims + ("entitlements" to JsonArray(roles.map(::JsonPrimitive))))
        val unknown = withRoles("urn:example:unknown-role")
        assertFailsWith<IllegalArgumentException> { RegistrationCertificate.generate(unknown, key, chain) }
        val signedUnknown = CompactJws.sign(unknown.toString().encodeToByteArray(), key, JwsAlgorithm.ES256,
            buildJsonObject {
                put("typ", RegistrationCertificate.TYPE)
                put("x5c", JsonArray(chain.map(::JsonPrimitive)))
            })
        assertFailsWith<IllegalArgumentException> { RegistrationCertificate.parse(signedUnknown) }
        val extended = withRoles(RegistrationCertificate.SERVICE_PROVIDER, "urn:example:extension")
        val registration = RegistrationCertificate.parse(RegistrationCertificate.generate(extended, key, chain))
        registration.validate(InMemoryTrustStore(listOf(root)), "registered-party")
        assertEquals(extended, registration.claims)
    }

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
            RegistrationCertificate.generate(claims, JWKKey.generate(KeyType.Ed25519), chain)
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
