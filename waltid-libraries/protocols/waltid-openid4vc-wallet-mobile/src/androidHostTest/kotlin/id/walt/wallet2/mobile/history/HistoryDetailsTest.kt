package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import kotlinx.serialization.json.*
import kotlin.test.*

class HistoryDetailsTest {
    @Test
    fun authorizedImportUsesTheFamilyTemplateAndNeverAcquiresLocalActions() {
        val auth = HistoryAuthentication("destination", ByteArray(32) { 7 })
        data class Example(val kind: String, val wire: String, val title: String, val key: String, val label: String)
        val examples = listOf(
            Example("Presentation", "presentation", "Sharing details", "purpose", "Purpose"),
            Example("CredentialIssuance", "credentialIssuance", "Issuance details", "credentialIssuerName", "Issuer"),
            Example("CredentialReissuance", "credentialIssuance", "Issuance details", "credentialIssuerName", "Issuer"),
            Example("CredentialDeletion", "credentialDeletion", "Credential removed", "credentialIdentifier", "Credential type"),
            Example("W2WPresentation", "w2wPresentation", "Shared with another wallet", "listOfClaimsPresented", "Shared"),
            Example("W2WPresentationRequest", "w2wPresentationRequest", "Requested from another wallet", "listOfClaimsPresented", "Received"),
            Example("PseudonymGeneration", "pseudonymGeneration", "Pseudonym created", "pseudonym", "Alias"),
            Example("PseudonymDeletion", "pseudonymDeletion", "Pseudonym removal", "pseudonym", "Alias"),
            Example("PseudonymPresentation", "pseudonymousAuthentication", "Pseudonymous sign-in", "interactingPartyName", "Recorded party name"),
            Example("CertificateIssuance", "certificateIssuance", "Certificate issuance", "certificateIssuerName", "Certificate issuer"),
            Example("CertificateDeletion", "certificateDeletion", "Certificate removal", "certificateIssuerName", "Certificate issuer"),
            Example("SigningSealing", "signingSealing", "Document signing or sealing", "fileName", "Document label"),
            Example("DataDeletionRequest", "dataDeletionRequest", "Erasure request", "listOfClaims", "Erasure requested"),
            Example("DPAReport", "dpaReport", "Report to a data protection authority", "dpaName", "Authority"),
            Example("OtherTransaction", "otherTransaction", "Transaction details", "description", "Description"),
        )
        for (sample in examples) {
            val value = when (sample.key) {
                "pseudonym" -> buildJsonObject { put("alias", "test") }
                "listOfClaimsPresented", "listOfClaims" -> buildJsonArray {
                    add(buildJsonObject { put("credentialIdentifier", "PID"); put("claims", JsonArray(listOf(JsonPrimitive("age_over_18")))) })
                }
                else -> JsonPrimitive("test")
            }
            val json = buildJsonObject {
                put("transactionIdentifier", "entry")
                put("transactionType", sample.kind)
                put("transactionResult", "Completed")
                put("time", "2026-11-29T02:00:00+01:00")
                put(sample.wire, buildJsonObject {
                    put(sample.key, value)
                    if (sample.kind == "PseudonymPresentation") {
                        // This type has no claim groups. Ignore unrecognised extensions.
                        putJsonArray("listOfClaimsPresented") { add("private-marker") }
                    }
                    if (sample.kind == "DataDeletionRequest") put("interactingPartyName", "Example City")
                    put("credentialData", "private-marker")
                })
            }
            val raw = HistoryAuthentication.Row(1, "entry", json.toString(), 1, """{"credentialIds":["replacement"]}""", null)
            val entry = auth.decode(raw.copy(tag = auth.tag(raw, raw.links)))
            val detail = entry.details()
            assertEquals(sample.title, detail.title)
            assertEquals("2026-11-29T02:00:00+01:00", entry.time)
            when (sample.key) {
                "listOfClaimsPresented" -> assertTrue(HistoryDetailRow("Age over 18", sample.label) in detail.rows)
                "listOfClaims" -> assertTrue(HistoryDetailRow(sample.label, "PID · age_over_18") in detail.rows)
                else -> assertTrue(HistoryDetailRow(sample.label, "test") in detail.rows)
            }
            assertEquals(HistoryProvenance.Imported, entry.provenance)
            assertEquals(HistoryLinks(), entry.links)
            assertEquals(sample.kind in setOf("Presentation", "PseudonymPresentation", "W2WPresentation"), detail.reportable)
            assertTrue(detail.rows.none { it.value == "private-marker" })
            if (sample.kind == "PseudonymPresentation") {
                assertEquals(RecordedPresentation(listOf("test")), entry.recordedPresentation)
            }
            if (sample.kind == "DataDeletionRequest") {
                assertEquals("Example City", detail.identity?.name)
                assertEquals("Example City", entry.summary().name)
            }
            if (sample.kind == "PseudonymGeneration" || sample.kind == "DPAReport") {
                val failed = entry.copy(result = "NotCompleted")
                assertFalse(failed.summary().action in setOf("Pseudonym created", "Report prepared"))
                assertEquals("Not completed", failed.details().outcome)
            }
        }
        auth.close()
    }

    @Test
    fun issuanceShowsTheIssuerHostAndKeepsTheFullAddressInDetails() {
        for ((address, host) in mapOf(
            "http://127.0.0.1:33334/issuer" to "127.0.0.1:33334",
            "https://issuer.example/tenant" to "issuer.example",
        )) {
            val entry = HistoryEntry("id", null, "CredentialIssuance", "Completed", HistoryProvenance.Wallet,
                HistoryFacts(HistoryOutcome.Completed, issuance = HistoryIssuance(issuer = address)))
            assertEquals(host, entry.summary().name)
            val issuer = assertNotNull(entry.details().identity)
            assertEquals(host, issuer.name)
            assertTrue(HistoryDetailRow("Issuer address", address) in issuer.rows)
        }
    }

    @Test
    fun offlineDetailsDistinguishDeclinedUncertainAndInformationalRecords() {
        val auth = HistoryAuthentication("owner", ByteArray(32) { 4 })
        for ((kind, title) in mapOf("KeyLifecycle" to "Key event", "StatusListSync" to "Status-list sync", "SecurityException" to "Security event")) {
            val event = WalletHistoryEvent(type = kind, facts = HistoryFacts(HistoryOutcome.Failed, HistoryReason.KeyUnavailable, operation = "Test operation"))
            val raw = HistoryAuthentication.Row(1, event.id, event.portable().toString(), 0, null, null)
            val detail = auth.decode(raw.copy(tag = auth.tag(raw, null))).details()
            assertEquals(title, detail.title)
            assertFalse(detail.reportable)
            assertTrue(HistoryDetailRow("Reason", "Key unavailable") in detail.rows)
        }
        for ((outcome, text) in mapOf(HistoryOutcome.Declined to "Declined before sharing", HistoryOutcome.DeliveryUnconfirmed to "Delivery unconfirmed")) {
            val event = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(outcome))
            val raw = HistoryAuthentication.Row(1, event.id, event.portable().toString(), 0, null, null)
            val detail = auth.decode(raw.copy(tag = auth.tag(raw, null))).details()
            assertTrue(detail.reportable)
            assertTrue(HistoryDetailRow("Outcome", text) in detail.rows)
            assertTrue(HistoryDetailRow("Relying party", "Authenticated identity unavailable") in detail.rows)
            assertTrue(detail.rows.none { it.value.startsWith("Shared") })
        }
        val raw = HistoryAuthentication.Row(1, "old", """{"transactionIdentifier":"old","transactionType":"FutureEvent"}""", 0, null, null)
        assertFailsWith<HistoryIntegrityFailure> { auth.decode(raw) }
        auth.close()
    }
}
