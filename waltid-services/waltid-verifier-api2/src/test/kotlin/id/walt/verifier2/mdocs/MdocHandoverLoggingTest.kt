package id.walt.verifier2.mdocs

import id.walt.mdoc.crypto.MdocCryptoHelper
import id.walt.mdoc.verification.MdocVerificationContext
import id.walt.verifier2.VerifierLogCapture
import id.walt.verifier2.assertOmits
import io.klogging.Level
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

class MdocHandoverLoggingTest {
    @Test
    fun `redirect and Annex C traces omit handover inputs and their CBOR bytes`() = runTest {
        val nonce = "private-redirect-nonce"
        val origin = "https://handover.example"
        val responseUri = "https://response.example/private"
        val encryptionInfo = "cHJpdmF0ZS1lbmNyeXB0aW9uLWluZm8"
        val context = MdocVerificationContext(nonce, origin, responseUri)

        val (_, logs) = VerifierLogCapture.record {
            MdocCryptoHelper.reconstructOid4vpSessionTranscript(context)
            MdocCryptoHelper.reconstructAnnexCSessionTranscript(context, encryptionInfo)
        }

        for (input in listOf(nonce, origin, responseUri, encryptionInfo)) {
            logs.assertOmits(input, input.encodeToByteArray().toHexString())
        }
        val traces = logs.filter { it.level == Level.TRACE && it.logger.endsWith("MdocCryptoHelper") }
        assertTrue(traces.any { "OpenID4VPHandover" in it.message })
        assertTrue(traces.any { "Annex C" in it.message })
    }
}
