package id.walt.registration

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.keys.Key
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

internal data class RegistrationFixture(val key: Key, val root: X509Certificate, val leaf: X509Certificate, val claims: JsonObject, val rootKey: Key)

internal suspend fun registrationFixture(configureLeaf: suspend X509CertificateDataBuilder.() -> Unit = {}): RegistrationFixture {
    val runtime = X509CertificateUtil.services.cryptoRuntime
    // Software signing keeps native fixtures independent of an application keychain.
    suspend fun key(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(
        KeyId(id), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY),
    ))
    val rootSigner = key("registration-root")
    val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    val root = X509CertificateUtil.createSelfSignedCertificate(rootSigner, algorithm) { subjectDn = "CN=Registration Root" }
    val key = key("registrar")
    val subjectKey = key
    val leaf = X509CertificateUtil.createCertificate(rootSigner, root, algorithm) {
        subjectDn = "CN=Registrar"
        subjectPublicKey(subjectKey)
        extensionBasicConstraints { cA = false }
        configureLeaf()
    }
    val now = Clock.System.now()
    val claims = buildJsonObject {
        put("sub", "registered-party")
        put("entitlements", JsonArray(listOf(JsonPrimitive(RegistrationCertificate.SERVICE_PROVIDER))))
        put("iat", (now - 1.days).epochSeconds)
        put("exp", (now + 1.days).epochSeconds)
    }
    return RegistrationFixture(key, root, leaf, claims, rootSigner)
}
