package id.walt.wallet2.history

import id.walt.credentials.CredentialDetectorTypes
import id.walt.credentials.formats.SdJwtCredential
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.handlers.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

private val withDefaults = Json { encodeDefaults = true }

class HistoryDetailsTest {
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

    private fun card(id: String, type: String, name: String) = StoredCredential(id,
        SdJwtCredential(CredentialDetectorTypes.SDJWTVCSubType.sdjwtvc,
            credentialData = buildJsonObject { put("vct", type) }, signature = null, signed = id),
        metadata = buildJsonObject { putJsonObject("credentialDisplay") { put("name", name) } })

    @Test
    fun onlyAmbiguousTitlesFallBackToIdentifiersRegardlessOfSelectionOrder() {
        val cards = listOf(card("a", "urn:one", "ID"), card("b", "urn:two", "ID"), card("c", "urn:three", "Staff badge"))
        val claims = listOf("urn:one", "urn:two", "urn:three").map { HistoryClaim(it, listOf("name")) }
        val entry = HistoryEntry("event", null, "Presentation", "Completed", HistoryProvenance.Wallet,
            HistoryFacts(HistoryOutcome.Completed, disclosed = claims),
            RecordingHistory(emptyList()).presentationLinks(cards.reversed()))
        val sections = entry.details().sections
        assertEquals(listOf("urn:one", "urn:two", "Staff badge"),
            sections.filter { it.kind == HistorySection.Kind.Claims }.map { it.title })
        assertEquals(listOf(
            HistoryDetailRow("Staff badge", "Selected for sharing", "c"),
            HistoryDetailRow("ID", "Selected for sharing · 1 of 2", "b"),
            HistoryDetailRow("ID", "Selected for sharing · 2 of 2", "a"),
        ), sections.first().rows)
    }

    @Test
    fun reviewUsesOnlyUnambiguousTypesAndBoundedNames() {
        val records = listOf(card("a", "urn:one", "First"), card("b", "urn:one", "Second"),
            card("c", "urn:visitor", "x".repeat(129)), card("d", "urn:staff", "bad\nname"))
        val links = RecordingHistory(emptyList()).presentationLinks(records)
        assertEquals(mapOf("urn:visitor" to "c", "urn:staff" to "d"), links.cardByType)
        assertEquals(listOf("First", "Second", "Visitor", "Staff"), records.map { links.credentialNames[it.id] })
        val plain = RecordingHistory().presentationLinks(records)
        assertTrue(records.all(plain::matches))
        val encoded = withDefaults.encodeToJsonElement(HistoryLinks.serializer(), plain)
        assertTrue(encoded.jsonObject.keys.intersect(setOf("issuerName", "credentialNames", "cardByType")).isEmpty())
    }

    @Test
    fun offersKeepUniqueNamesAndDisambiguateFallbacks() = runTest {
        val history = RecordingHistory(emptyList())
        val id = issuanceHistoryId("test")
        history.record(WalletHistoryEvent(id, type = "CredentialIssuance", facts = HistoryFacts(HistoryOutcome.Pending)))
        fun offer(key: String, name: String?) = WalletIssuanceCredentialPreview(key, "dc+sd-jwt", name, null, null)
        history.recordOffer("test", WalletIssuanceOfferPreview(WalletIssuanceGrant.PRE_AUTHORIZED_CODE,
            WalletIssuanceIssuerPreview("https://city.example", "City", null, null, null, WalletIssuanceMetadataProvenance.Unsigned),
            listOf(offer("one", "ID"), offer("two", "ID"), offer("three", "one"), offer("four", "Staff badge"), offer("staff", "four"),
                offer("five", null), offer("six", null).copy(format = "mso_mdoc", doctype = "org.iso.18013.5.1.mDL")), null))
        assertEquals(listOf("one", "two", "three", "Staff badge", "four", "dc+sd-jwt", "Mobile Driving Licence"),
            assertNotNull(history.get(id)).details().sections.single().rows.map { it.label })
    }
}
