package id.walt.verifier.mobile

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class AndroidSignerTest {
    @Test
    fun rawSignatureVerifiesUsingIndependentJcaP1363Verifier() = runTest {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val identity = androidReaderIdentity(emptyList(), pair.private)
        val message = "synthetic reader authentication".encodeToByteArray()
        val signature = identity.sign(message)
        assertEquals(64, signature.size)
        assertTrue(Signature.getInstance("SHA256withECDSAinP1363Format").run {
            initVerify(pair.public)
            update(message)
            verify(signature)
        })
    }
}
