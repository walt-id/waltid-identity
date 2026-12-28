package id.walt.wallet2.history

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.*
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.*

class WalletReceiptTest {
    @Test fun independentlyVerifiesExactBytesWithAnEnrolledKey() = runTest {
        val runtime = CryptoRuntime(defaultSoftwareKeyProviders())
        suspend fun key(id: String) = runtime.generateSoftwareKey(GenerateSoftwareKeyRequest(KeyId(id),
            KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)))
        val signer = key("one")
        val record = HistoryEntry("synthetic-event", "2026-01-01T00:00:00Z", "Presentation", "NotCompleted",
            HistoryProvenance.Wallet, HistoryFacts(HistoryOutcome.Declined, HistoryReason.UserDeclined,
                requested = listOf(HistoryClaim("urn:example:pid", listOf("age_over_18"))),
                approvedPayment = mapOf("payee.name" to "private-merchant")),
            HistoryLinks(listOf("private-card-id"), credentialNames = mapOf("private-card-id" to "Private title")))
        val receipt = WalletReceiptSigner.sign(record, signer)
        val payload = WalletReceiptSigner.verify(receipt.jws, signer)
        val review = receipt.review()
        assertEquals(payload.toString(), review.signedJson)
        val fields = review.detail.sections.single { it.title == "urn:example:pid" }.rows
        assertEquals(listOf(HistoryDetailRow("Age over 18", "Declined")), fields)
        assertTrue(review.detail.sections.flatMap { it.rows }.none { it.value.contains("private-merchant") || it.value.contains("private-card-id") })
        assertEquals(record.id, payload["transactionIdentifier"]?.jsonPrimitive?.content)
        assertFalse("private-card-id" in payload.toString())
        assertFalse("Private title" in payload.toString())
        assertFalse("private-merchant" in payload.toString())
        assertFalse("private-merchant" in HistoryPage(listOf(record), null).toString())
        assertFalse("private-merchant" in record.facts.toString())
        assertFalse(receipt.jws in receipt.toString())
        assertFalse(review.signedJson in review.toString())
        val imported = record.copy(provenance = HistoryProvenance.Imported, facts = null,
            recordedDetails = mapOf("description" to listOf("unrelated")),
            recordedPresentation = RecordedPresentation(requested = listOf(HistoryClaim("PID", listOf("age_over_18")))))
        val sourceReceipt = WalletReceiptSigner.sign(imported, signer)
        val excerpt = WalletReceiptSigner.verify(sourceReceipt.jws, signer)
        assertEquals(listOf(HistorySection("PID", listOf(HistoryDetailRow("Age over 18", "Requested")), HistorySection.Kind.Claims)),
            sourceReceipt.review().detail.sections)
        assertEquals("Imported", excerpt.getValue("provenance").jsonPrimitive.content)
        assertEquals(imported.recordedPresentation, Json.decodeFromJsonElement<RecordedPresentation>(excerpt.getValue("sourceRecord")))
        assertFalse("unrelated" in excerpt.toString())
        val given = HistoryClaim("PID", listOf("givenName"))
        val alias = HistoryClaim("PID", listOf("given_name"))
        val completed = record.copy(result = "Completed", facts = HistoryFacts(HistoryOutcome.Completed,
            requested = listOf(given, alias), constructed = listOf(given), disclosed = listOf(given)))
        val sections = completed.details().sections
        assertEquals("private-card-id", sections.single { it.kind == HistorySection.Kind.Credentials }.rows.single().linkId)
        val rows = sections.single { it.kind == HistorySection.Kind.Claims }.rows
        assertEquals(listOf("Shared", "Not shared"), rows.map { it.value })
        assertTrue("givenName" in rows.first().label && "given_name" in rows.last().label)
        assertEquals(rows, WalletReceiptSigner.sign(completed, signer).review().detail.sections.single().rows)
        assertFails { WalletReceiptSigner.verify(receipt.jws, key("two")) }
        val parts = receipt.jws.split('.').toMutableList()
        parts[1] = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toString().replace("age_over_18", "birth_date").toByteArray())
        assertFails { WalletReceiptSigner.verify(parts.joinToString("."), signer) }
        // The QA verifier uses Node's independent JWS/P-256 implementation.
        val verifier = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("scripts/e2e/verify-wallet-receipt.mjs") }.first(Files::isRegularFile)
        val temp = Files.createTempDirectory("synthetic-wallet-receipt")
        try {
            Files.writeString(temp.resolve("trusted.jwk"), receipt.verificationKey.toString())
            for ((text, expected) in listOf(receipt.jws to 0, parts.joinToString(".") to 1)) {
                Files.writeString(temp.resolve("receipt"), text)
                val result = ProcessBuilder("node", verifier.toString(), temp.resolve("trusted.jwk").toString(),
                    temp.resolve("receipt").toString()).redirectErrorStream(true).start()
                val output = result.inputStream.bufferedReader().readText()
                assertEquals(expected, result.waitFor(), output)
            }
        } finally { temp.toFile().deleteRecursively() }
    }
}
