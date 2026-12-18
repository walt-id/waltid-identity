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
        assertEquals(historyFilters.keys, examples.map { it.kind }.toSet() + setOf("KeyLifecycle", "StatusListSync", "SecurityException"))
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
            val rows = detail.sections.flatMap { it.rows } + detail.identity?.rows.orEmpty()
            val summary = entry.summary()
            assertEquals(when (sample.kind) {
                "Presentation", "W2WPresentation", "PseudonymPresentation" -> "Sharing request"
                "CredentialIssuance", "CredentialReissuance" -> "Received credentials"
                else -> sample.title
            }, summary.action, sample.kind)
            if (sample.key in setOf("credentialIssuerName", "certificateIssuerName", "dpaName")) assertEquals("test", summary.name)
            when (sample.key) {
                "listOfClaimsPresented" -> assertTrue(HistoryDetailRow("Age over 18", sample.label) in rows)
                "listOfClaims" -> assertTrue(HistoryDetailRow(sample.label, "PID · age_over_18") in rows)
                else -> assertTrue(HistoryDetailRow(sample.label, "test") in rows)
            }
            assertEquals(HistoryProvenance.Imported, entry.provenance)
            assertEquals(HistoryLinks(), entry.links)
            assertEquals(sample.kind in setOf("Presentation", "PseudonymPresentation", "W2WPresentation"), detail.reportable)
            assertTrue(rows.none { it.value == "private-marker" })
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
    fun summariesUseTheLastObservedStage() {
        val issue = HistoryEntry("issue", null, "CredentialIssuance", "NotCompleted", HistoryProvenance.Wallet,
            HistoryFacts(HistoryOutcome.Pending, HistoryReason.PendingIssuance))
        assertEquals("Waiting for issuer", issue.summary().action)
        assertEquals("Some credentials still pending", issue.copy(links = HistoryLinks(
            credentialIds = listOf("saved"), pendingIds = listOf("pending"))).summary().action)
        val failed = HistoryFacts(HistoryOutcome.Failed, operation = "Generation")
        for ((type, action) in mapOf("KeyLifecycle" to "Key generation failed", "StatusListSync" to "Status update failed",
            "SecurityException" to "Security incident")) {
            assertEquals(action, issue.copy(type = type, facts = failed).summary().action)
        }
    }

    @Test
    fun issuanceRowsIdentifyOnlyTheCopiesOfEachConfiguration() {
        val issue = HistoryIssuance(offered = listOf("PID", "Badge"), selectedCopies = mapOf("PID" to 2, "Badge" to 1),
            copiesRequested = 3, copiesSaved = 2)
        val mixed = HistoryEntry("event", null, "CredentialIssuance", "NotCompleted", HistoryProvenance.Wallet,
            HistoryFacts(HistoryOutcome.Pending, HistoryReason.PendingIssuance, issuance = issue),
            HistoryLinks(credentialIds = listOf("p1", "b"), pendingIds = listOf("p2"),
                configurationById = mapOf("p1" to "PID", "b" to "Badge", "p2" to "PID"),
                credentialNames = mapOf("PID" to "Identity card")))
        assertEquals(listOf(
            HistoryDetailRow("Identity card", "Saved · 1 of 2", "p1"),
            HistoryDetailRow("Identity card", "Pending issuance · 2 of 2", "p2"),
            HistoryDetailRow("Badge", "Saved", "b"),
        ), mixed.details().sections.single().rows)
        val partial = mixed.copy(facts = HistoryFacts(HistoryOutcome.Failed, issuance = issue),
            links = mixed.links.copy(pendingIds = emptyList()))
        assertEquals(listOf(
            HistoryDetailRow("Identity card", "Selected × 2"),
            HistoryDetailRow("Identity card", "Saved", "p1"),
            HistoryDetailRow("Badge", "Saved", "b"),
        ), partial.details().sections.first().rows)
        val imported = mixed.copy(provenance = HistoryProvenance.Imported).details()
        assertEquals("PID", imported.sections.first().rows.first().label)
        assertTrue(imported.sections.flatMap { it.rows }.all { it.linkId == null })
        assertEquals(listOf("3", "2"), imported.sections.last().rows.map { it.value })
    }

    @Test
    fun disclosureTitlesFollowTheirCredentialTypeEvenWhenTheSelectionOrderDiffers() {
        val claims = listOf("urn:pid", "urn:staff").map { HistoryClaim(it, listOf("name")) }
        val links = HistoryLinks(listOf("b", "a"), credentialNames = mapOf("a" to "ID", "b" to "Badge"),
            cardByType = mapOf("urn:staff" to "b", "urn:pid" to "a"))
        fun titles(local: HistoryLinks) = HistoryEntry("event", null, "Presentation", "Completed",
            HistoryProvenance.Wallet, HistoryFacts(HistoryOutcome.Completed, disclosed = claims), local)
            .details().sections.filter { it.kind == HistorySection.Kind.Claims }.map { it.title }
        assertEquals(listOf("ID", "Badge"), titles(links))
        assertEquals(listOf("urn:pid", "urn:staff"), titles(links.copy(credentialNames = mapOf("a" to "ID", "b" to "ID"))))
    }

    @Test
    fun offlineDetailsDistinguishDeclinedUncertainAndInformationalRecords() {
        val auth = HistoryAuthentication("owner", ByteArray(32) { 4 })
        for ((kind, title) in mapOf("KeyLifecycle" to "Key event", "StatusListSync" to "Status-list sync", "SecurityException" to "Security event")) {
            val event = WalletHistoryEvent(type = kind, facts = HistoryFacts(HistoryOutcome.Failed, HistoryReason.KeyUnavailable, operation = "Test operation"))
            val raw = HistoryAuthentication.Row(1, event.id, event.portable().toString(), 0, null, null)
            val entry = auth.decode(raw.copy(tag = auth.tag(raw, null)))
            assertNull(entry.summary().name)
            val detail = entry.details()
            assertEquals(title, detail.title)
            assertFalse(detail.reportable)
            assertTrue(HistoryDetailRow("Reason", "Key unavailable") in detail.sections.single().rows)
        }
        for ((outcome, text) in mapOf(HistoryOutcome.Declined to "Declined before sharing", HistoryOutcome.DeliveryUnconfirmed to "Delivery unconfirmed")) {
            val event = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(outcome))
            val raw = HistoryAuthentication.Row(1, event.id, event.portable().toString(), 0, null, null)
            val detail = auth.decode(raw.copy(tag = auth.tag(raw, null))).details()
            assertTrue(detail.reportable)
            assertEquals(text, detail.outcome)
            assertEquals("Authenticated identity unavailable", detail.identity?.name)
            assertTrue(detail.sections.flatMap { it.rows }.none { it.value.startsWith("Shared") })
        }
        val raw = HistoryAuthentication.Row(1, "old", """{"transactionIdentifier":"old","transactionType":"FutureEvent"}""", 0, null, null)
        assertFailsWith<HistoryIntegrityFailure> { auth.decode(raw) }
        auth.close()
    }
}
