package id.walt.wallet2.handlers

import id.walt.cose.CoseHeaders
import id.walt.cose.CoseSign1
import id.walt.cose.CoseVerifier
import id.walt.credentials.formats.W3C11
import id.walt.credentials.signatures.JwtCredentialSignature
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.stores.inmemory.InMemoryCredentialStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@ResourceLock(Resources.SYSTEM_ERR)
class WalletPresentationLoggingTest {
    @Test
    fun matchingWithoutDisclosureKeepsCredentialAndRequestDataOutOfLogs() = runTest {
        val credential = W3C11(
            credentialData = buildJsonObject {
                put("@context", "https://private-context.example")
                put("type", "Card")
                put("privateClaim", "privateValue")
            },
            issuer = "https://private-issuer.example",
            subject = "did:example:holder",
            signature = JwtCredentialSignature("signature", buildJsonObject {}),
            signed = "issuer.jwt.signature",
        )
        val store = InMemoryCredentialStore().apply { addCredential(StoredCredential("privateCard", credential)) }
        val wallet = Wallet("wallet", credentialStores = listOf(store))
        val requested = CredentialQuery(
            "privateQuery", CredentialFormat.JWT_VC_JSON,
            // Try context expansion before matching the compact type.
            meta = JwtVcJsonMeta(listOf(listOf("https://example.org/Card"), listOf("Card"))),
            claims = listOf(ClaimsQuery(pathStrings = listOf("privateClaim"))),
        )
        val query = DcqlQuery(listOf(requested))
        val output = captureTrace("id.walt.dcql.DcqlMatcher", "id.walt.wallet2.handlers.WalletPresentationHandler") {
            val matches = WalletPresentationHandler.selectFromStores(wallet, query, useWalletCredentialIds = true)
            assertEquals("privateCard", matches.getValue("privateQuery").single().credential.id)
        }
        val markers = listOf("privateClaim", "privateValue", "private-issuer", "private-context", "privateCard", "privateQuery")
        for (marker in markers) {
            assertFalse(marker in output, "Logged $marker during matching")
        }
    }

    @Test
    fun attachedAndDetachedVerificationKeepPayloadBytesOutOfLogs() = runTest {
        val payload = "privatePayload".encodeToByteArray()
        val signed = CoseSign1(byteArrayOf(), CoseHeaders(), payload, byteArrayOf(1))
        val verifier = CoseVerifier { data, _ -> "privatePayload" in data.decodeToString() }
        val output = captureTrace("id.walt.cose") {
            assertTrue(signed.verify(verifier))
            assertTrue(signed.copy(payload = null).verifyDetached(verifier, payload))
        }
        for (marker in listOf("privatePayload", payload.toHexString(), payload.joinToString())) {
            assertFalse(output.contains(marker, ignoreCase = true), "Logged COSE payload material")
        }
    }

    private suspend fun captureTrace(vararg categories: String, action: suspend () -> Unit): String {
        val previous = System.err
        val bytes = ByteArrayOutputStream()
        PrintStream(bytes, true, Charsets.UTF_8).use { stream ->
            try {
                System.setErr(stream)
                categories.forEach { LoggerFactory.getLogger(it).trace("trace enabled for $it") }
                action()
            } finally {
                System.setErr(previous)
            }
        }
        return bytes.toString(Charsets.UTF_8).also { output ->
            categories.forEach { assertContains(output, "trace enabled for $it") }
        }
    }
}
