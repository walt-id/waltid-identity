package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import kotlinx.serialization.json.*
import org.kotlincrypto.macs.hmac.sha2.HmacSHA256
import kotlin.time.Instant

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
        if (row.tag != null) check(row.tag == tag(row, row.links)) { "Wallet history integrity check failed" }
        else check(row.links == null && "walletHistoryVersion" !in Json.parseToJsonElement(row.record).jsonObject) {
            "Wallet history authentication missing"
        }
    }

    fun decode(row: Row): HistoryEntry {
        checkIntegrity(row)
        val json = Json.parseToJsonElement(row.record).jsonObject
        fun field(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        check(field("transactionIdentifier") == row.id) { "Wallet history identifier mismatch" }
        val time = field("time")?.let { runCatching { Instant.parse(it) }.getOrNull()?.toString() }
        val provenance = when {
            row.imported == 1L -> HistoryProvenance.Imported
            row.tag == null -> HistoryProvenance.Legacy
            else -> HistoryProvenance.Wallet
        }
        val facts = if (json["walletHistoryVersion"] == JsonPrimitive(1)) json["walletHistory"]?.let {
            if (provenance == HistoryProvenance.Imported) runCatching { Json.decodeFromJsonElement<HistoryFacts>(it) }.getOrNull()
            else Json.decodeFromJsonElement<HistoryFacts>(it)
        } else null
        val links = row.links?.takeIf { provenance == HistoryProvenance.Wallet }?.let { Json.decodeFromString<HistoryLinks>(it) }
        return HistoryEntry(row.id, time, field("transactionType")?.takeIf { it.length <= 80 } ?: "OtherTransaction",
            field("transactionResult")?.takeIf { it in setOf("Completed", "NotCompleted") } ?: "Unknown",
            provenance, facts, links ?: HistoryLinks())
    }
}
