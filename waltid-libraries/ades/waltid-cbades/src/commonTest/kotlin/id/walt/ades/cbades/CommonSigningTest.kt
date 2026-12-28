package id.walt.ades.cbades

import id.walt.ades.model.SignaturePolicyIdentifier
import id.walt.ades.transport.AdesTransport
import id.walt.ades.test.CommonSigningFixture
import id.walt.ades.validation.AdesValidationPolicy
import id.walt.ades.validation.Indication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class CommonSigningTest {
    @Test
    fun softwareKeyRoundTrip() = runTest {
        val payload = "portable signing test".encodeToByteArray()
        val signed = CbAdesSigner().signSign1(payload, CommonSigningFixture.credentials())
        val validator = CbAdesValidator(AdesValidationPolicy(trustAnchors = listOf(CommonSigningFixture.certificate)))
        assertEquals(Indication.TOTAL_PASSED, validator.validate(signed.encode()).indication)
        assertFalse(validator.validate(CoseMessage.Sign1(signed.headers, "tampered".encodeToByteArray(), signed.signature, signed.tagged).encode()).indication == Indication.TOTAL_PASSED)
    }
    @Test
    fun cancelledPolicyRetrievalDoesNotReturnValidationResult() = runTest {
        val policyDocument = "policy".encodeToByteArray()
        val signaturePolicy = SignaturePolicyIdentifier.forDocument("https://example.org/policy", policyDocument)
        val signed = CbAdesSigner().signSign1(
            "payload".encodeToByteArray(), CommonSigningFixture.credentials(),
            CbAdesSignatureParameters(signaturePolicy = signaturePolicy),
        )
        val transport = object : AdesTransport {
            override suspend fun get(url: String): ByteArray = throw CancellationException("cancelled")
            override suspend fun post(url: String, contentType: String, body: ByteArray, headers: Map<String, String>): ByteArray =
                error("Unexpected POST")
        }
        val validator = CbAdesValidator(AdesValidationPolicy(
            trustAnchors = listOf(CommonSigningFixture.certificate), transport = transport,
        ))
        assertFailsWith<CancellationException> { validator.validate(signed.encode()) }
    }

}
