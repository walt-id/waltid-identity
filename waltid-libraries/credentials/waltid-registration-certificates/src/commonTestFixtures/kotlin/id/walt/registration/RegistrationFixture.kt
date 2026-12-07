package id.walt.registration

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.algorithms.DigestAlgorithm
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toStoredSoftwareKey
import id.walt.crypto2.serialization.BinaryData
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

internal data class RegistrationFixture(val key: JWKKey, val root: X509Certificate, val leaf: X509Certificate, val claims: JsonObject)

internal suspend fun registrationFixture(): RegistrationFixture {
    val rootKey = JWKKey.generate(KeyType.secp256r1)
    val runtime = X509CertificateUtil.services.cryptoRuntime
    suspend fun JWKKey.certificateKey(id: String) = runtime.restore(
        EncodedKey.Jwk(BinaryData(exportJWK().encodeToByteArray()), privateMaterial = true)
            .toStoredSoftwareKey(KeyId(id), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))
    val algorithm = SignatureAlgorithm.Ecdsa(DigestAlgorithm.SHA_256, EcdsaSignatureEncoding.DER)
    val rootSigner = rootKey.certificateKey("registration-root")
    val root = X509CertificateUtil.createSelfSignedCertificate(rootSigner, algorithm) { subjectDn = "CN=Registration Root" }
    val key = JWKKey.generate(KeyType.secp256r1)
    val subjectKey = key.certificateKey("registrar")
    val leaf = X509CertificateUtil.createCertificate(rootSigner, root, algorithm) {
        subjectDn = "CN=Registrar"
        subjectPublicKey(subjectKey)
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
