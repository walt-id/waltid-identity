import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * RSA public keys arrive in two ASN.1 shapes: bare PKCS#1 `RSAPublicKey` (did:key) and X.509
 * `SubjectPublicKeyInfo` (PEM "PUBLIC KEY", HashiCorp Vault, cloud KMS APIs). `importRawPublicKey`
 * must read both, or KMS-backed keys fail with "illegal object in getInstance: DLSequence".
 */
class RawRsaPublicKeyImportTest {

    // Fresh JDK key pair; `PublicKey.getEncoded()` is X.509 SubjectPublicKeyInfo by JCA contract.
    private val jdkKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pem =
        "-----BEGIN PUBLIC KEY-----\n${java.util.Base64.getMimeEncoder().encodeToString(jdkKey.public.encoded)}\n-----END PUBLIC KEY-----"

    @Test
    fun `imports an X509 SubjectPublicKeyInfo RSA key`() = runTest {
        val expectedModulus = JWKKey.importPEM(pem).getOrThrow()
        val key = JWKKey.importRawPublicKey(KeyType.RSA, jdkKey.public.encoded, null)

        assertEquals(
            expectedModulus.exportJWKObject().getValue("n").jsonPrimitive.content,
            key.exportJWKObject().getValue("n").jsonPrimitive.content,
        )
    }
}
