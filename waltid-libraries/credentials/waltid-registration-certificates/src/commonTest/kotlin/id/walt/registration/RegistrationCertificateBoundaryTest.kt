package id.walt.registration

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.KeyUsageExtension.KeyUsage
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.preferredJwsAlgorithm
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

class RegistrationCertificateBoundaryTest {
    private fun chain(vararg certificates: X509Certificate) = certificates.map { it.encodedDer.toByteArray().encodeToBase64() }

    private suspend fun unchecked(fixture: RegistrationFixture, certificates: List<String>, claims: JsonObject = fixture.claims): String =
        CompactJws.sign(claims.toString().encodeToByteArray(), fixture.key, fixture.key.preferredJwsAlgorithm(), buildJsonObject {
            put("typ", RegistrationCertificate.TYPE)
            put("x5c", JsonArray(certificates.map(::JsonPrimitive)))
        })

    @Test
    fun `only signing or unrestricted leaf keys can issue registrations`() = runTest {
        for (usage in listOf(null, KeyUsage.digitalSignature, KeyUsage.keyAgreement)) {
            val fixture = registrationFixture {
                usage?.let { extensionKeyUsage { critical = true; addKeyUsage(it) } }
            }
            val certificates = chain(fixture.leaf)
            val trust = InMemoryTrustStore(listOf(fixture.root))
            if (usage == KeyUsage.keyAgreement) {
                assertFailsWith<IllegalArgumentException> { RegistrationCertificate.generate(fixture.claims, fixture.key, certificates) }
                assertFailsWith<IllegalArgumentException> {
                    RegistrationCertificate.parse(unchecked(fixture, certificates)).validate(trust, "registered-party")
                }
            } else {
                RegistrationCertificate.parse(RegistrationCertificate.generate(fixture.claims, fixture.key, certificates))
                    .validate(trust, "registered-party")
            }
        }
    }

    @Test
    fun `original x5c order and uniqueness are required`() = runTest {
        val fixture = registrationFixture()
        val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
        val intermediate = X509CertificateUtil.createCertificate(fixture.rootKey, fixture.root, algorithm) {
            subjectDn = "CN=Intermediate Registrar"
            subjectPublicKey(fixture.key)
            extensionBasicConstraints { cA = true }
        }
        val leaf = X509CertificateUtil.createCertificate(fixture.key, intermediate, algorithm) {
            subjectDn = "CN=Registrar Leaf"
            subjectPublicKey(fixture.key)
            extensionBasicConstraints { cA = false }
        }
        val trusted = InMemoryTrustStore(listOf(fixture.root))
        for (certificates in listOf(chain(fixture.leaf), chain(leaf, intermediate), chain(leaf, intermediate, fixture.root))) {
            RegistrationCertificate.parse(RegistrationCertificate.generate(fixture.claims, fixture.key, certificates))
                .validate(trusted, "registered-party")
        }
        for (certificates in listOf(chain(fixture.leaf, fixture.leaf), chain(leaf, fixture.root, intermediate))) {
            assertFailsWith<IllegalArgumentException> { RegistrationCertificate.generate(fixture.claims, fixture.key, certificates) }
            assertFailsWith<IllegalArgumentException> {
                RegistrationCertificate.parse(unchecked(fixture, certificates)).validate(trusted, "registered-party")
            }
        }
    }

    @Test
    fun `expiration is optional but must follow issuance by at most twelve months`() = runTest {
        val fixture = registrationFixture()
        val issuedAt = Clock.System.now()
        val maximum = issuedAt.plus(1, DateTimeUnit.YEAR, TimeZone.UTC)
        for (expiration in listOf(null, issuedAt, maximum, maximum + 1.seconds)) {
            val claims = JsonObject((fixture.claims - "exp") + buildJsonObject {
                put("iat", issuedAt.epochSeconds)
                expiration?.let { put("exp", it.epochSeconds) }
            })
            val certificates = chain(fixture.leaf)
            if (expiration == issuedAt || expiration == maximum + 1.seconds) {
                assertFailsWith<IllegalArgumentException> { RegistrationCertificate.generate(claims, fixture.key, certificates) }
                assertFailsWith<IllegalArgumentException> { RegistrationCertificate.parse(unchecked(fixture, certificates, claims)) }
            } else {
                RegistrationCertificate.parse(RegistrationCertificate.generate(claims, fixture.key, certificates))
                    .validate(InMemoryTrustStore(listOf(fixture.root)), "registered-party", issuedAt)
            }
        }
    }

    @Test
    fun `chain validation uses the supplied evaluation time`() = runTest {
        val dayOne = Clock.System.now() + 10.days
        val fixture = registrationFixture { validity = X509Certificate.Validity(dayOne, dayOne + 3.days) }
        val claims = JsonObject(fixture.claims + buildJsonObject {
            put("iat", dayOne.epochSeconds)
            put("exp", (dayOne + 3.days).epochSeconds)
        })
        val registration = RegistrationCertificate.parse(RegistrationCertificate.generate(claims, fixture.key, chain(fixture.leaf)))
        val trust = InMemoryTrustStore(listOf(fixture.root))
        registration.validate(trust, "registered-party", dayOne + 1.days)
        assertFailsWith<IllegalArgumentException> { registration.validate(trust, "registered-party", dayOne - 1.seconds) }
        assertFailsWith<IllegalArgumentException> { registration.validate(trust, "registered-party", dayOne + 3.days) }
    }
}
