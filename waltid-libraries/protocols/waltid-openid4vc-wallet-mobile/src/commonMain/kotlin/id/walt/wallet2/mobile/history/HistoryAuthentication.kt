package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import kotlinx.serialization.json.*
import org.kotlincrypto.macs.hmac.sha2.HmacSHA256
import id.walt.wallet2.mobile.migration.migrationDetails
import kotlinx.coroutines.CancellationException
import org.kotlincrypto.hash.sha2.SHA256

/** Compare the selected entry and commit its prepared-report record in one storage transaction. */
internal interface ProtectedWalletHistory : WalletHistoryStore {
    suspend fun recordPreparedReport(source: HistoryEntry, report: WalletHistoryEvent)
}

internal class HistoryIntegrityFailure(val entryId: String) : IllegalStateException("Wallet history integrity check failed")

/** Persist an incident after the rejected read has left its original transaction. */
internal suspend fun <T> WalletHistoryStore.integrityChecked(read: suspend () -> T): T = try {
    read()
} catch (failure: HistoryIntegrityFailure) {
    val id = SHA256().digest(("walt.id/history/integrity/" + failure.entryId).encodeToByteArray()).toHexString()
    try {
        if (get(id) == null) record(WalletHistoryEvent(id = id, type = "SecurityException", facts = HistoryFacts(
            HistoryOutcome.Failed, HistoryReason.IntegrityFailure, operation = "Reading protected history")))
    } catch (cancelled: CancellationException) { throw cancelled } catch (unavailable: Exception) {
        failure.addSuppressed(unavailable)
    }
    throw failure
}

internal class HistoryAuthentication(walletId: String, databaseKey: ByteArray) {
    private val key = try {
        HmacSHA256(databaseKey).doFinal(("walt.id/wallet-history/v1/" + walletId).encodeToByteArray())
    } finally { databaseKey.fill(0) }

    data class Row(val sequence: Long, val id: String, val record: String, val imported: Long,
                           val links: String?, val tag: String?)
    fun mac(vararg fields: String): String = HmacSHA256(key).doFinal(
        JsonArray(fields.map(::JsonPrimitive)).toString().encodeToByteArray()
    ).toHexString()

    fun tag(row: Row, links: String?) = mac("record", row.sequence.toString(), row.id, row.record,
        row.imported.toString(), links.orEmpty())

    fun close() { key.fill(0) }

    fun cursorFor(sequence: Long, type: String?) =
        sequence.toString() + "." + mac("cursor", type.orEmpty(), sequence.toString())

    fun checkIntegrity(row: Row) {
        if (row.tag == null || row.tag != tag(row, row.links)) throw HistoryIntegrityFailure(row.id)
    }

    fun decode(row: Row): HistoryEntry {
        checkIntegrity(row)
        val json = Json.parseToJsonElement(row.record).jsonObject
        fun field(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (field("transactionIdentifier") != row.id) throw HistoryIntegrityFailure(row.id)
        val time = field("time")
        val provenance = if (row.imported == 1L) HistoryProvenance.Imported else HistoryProvenance.Wallet
        val facts = if (field("transactionType") == "OtherTransaction" && json["walletHistoryVersion"] == JsonPrimitive(1)) json["walletHistory"]?.let {
            if (provenance == HistoryProvenance.Imported) runCatching { Json.decodeFromJsonElement<HistoryFacts>(it) }.getOrNull()
            else Json.decodeFromJsonElement<HistoryFacts>(it)
        } else null
        val links = row.links?.takeIf { provenance == HistoryProvenance.Wallet }?.let { Json.decodeFromString<HistoryLinks>(it) }
        val portableType = field("transactionType")?.takeIf { it.length in 1..80 } ?: "OtherTransaction"
        val kind = field("walletHistoryKind")?.takeIf {
            portableType == "OtherTransaction" && facts != null && it in setOf(
                "KeyLifecycle", "StatusListSync", "SecurityException", "CredentialIssuance", "CredentialReissuance",
                "CredentialDeletion", "Presentation", "DPAReport",
            )
        } ?: portableType
        val source = if (facts == null) runCatching { json.migrationDetails(portableType).second }.getOrNull() else null
        return HistoryEntry(row.id, time, kind,
            field("transactionResult")?.takeIf { it in setOf("Completed", "NotCompleted") } ?: "Unknown",
            provenance, if (row.imported == 1L) facts?.portableFacts(kind) else facts, links ?: HistoryLinks(),
            recordedDetails = source?.let(::recordedDetails).orEmpty(),
            erasureClaims = if (kind == "DataDeletionRequest") source?.claims("listOfClaims").orEmpty() else emptyList(),
            recordedPresentation = source?.let { detail ->
                when (kind) {
                    "Presentation", "W2WPresentation", "W2WPresentationRequest" -> recordedPresentation(detail)
                    "PseudonymPresentation" -> RecordedPresentation(detail["interactingPartyName"].texts())
                    else -> null
                }
            })
    }
}

// Project only named fields. The file reader already bounds the input. A display limit here would
// silently change the evidence signed for an imported request.
private fun JsonElement?.texts(): List<String> {
    val items = this as? JsonArray ?: listOfNotNull(this)
    return items.mapNotNull {
        val value = (it as? JsonObject)?.get("content") ?: it
        (value as? JsonPrimitive)?.takeIf { primitive -> primitive.isString }?.content
    }
}

private fun JsonObject.claims(key: String): List<HistoryClaim> = buildList {
    (get(key) as? JsonArray)?.forEach { group ->
        val item = group.jsonObject
        val credential = item.getValue("credentialIdentifier").jsonPrimitive.content
        item.getValue("claims").jsonArray.forEach { add(HistoryClaim(credential, listOf(it.jsonPrimitive.content))) }
    }
}

private fun recordedPresentation(detail: JsonObject) = RecordedPresentation(
    detail["interactingPartyName"].texts(), detail.claims("listOfClaimsRequested"), detail.claims("listOfClaimsPresented"),
)

private fun recordedDetails(detail: JsonObject): Map<String, List<String>> = buildMap {
    for (field in listOf("credentialIdentifier", "credentialIssuerName", "certificateIssuerName",
        "interactingPartyName", "purpose", "dpaName", "dpaCountry", "fileName", "description", "reasonOfNoncompletion")) {
        val values = detail[field].texts()
        if (values.isNotEmpty()) put(field, values)
    }
    (detail["pseudonym"] as? JsonObject)?.get("alias")?.texts()?.let { put("alias", it) }
    for (field in listOf("credentialNumberRequested", "credentialNumberIssued")) {
        (detail[field] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }?.let { put(field, listOf(it.toString())) }
    }
}
