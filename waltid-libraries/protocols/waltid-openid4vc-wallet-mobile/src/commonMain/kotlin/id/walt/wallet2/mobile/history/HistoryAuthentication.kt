package id.walt.wallet2.mobile.history

import id.walt.wallet2.history.*
import kotlinx.serialization.json.*
import org.kotlincrypto.macs.hmac.sha2.HmacSHA256
import kotlin.time.Instant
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
        val intact = if (row.tag != null) row.tag == tag(row, row.links)
        else row.links == null && runCatching { "walletHistoryVersion" !in Json.parseToJsonElement(row.record).jsonObject }.getOrDefault(false)
        if (!intact) throw HistoryIntegrityFailure(row.id)
    }

    fun decode(row: Row): HistoryEntry {
        checkIntegrity(row)
        val json = Json.parseToJsonElement(row.record).jsonObject
        fun field(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (field("transactionIdentifier") != row.id) throw HistoryIntegrityFailure(row.id)
        val time = field("time")?.let { runCatching { Instant.parse(it) }.getOrNull()?.toString() }
        val provenance = when {
            row.tag == null -> HistoryProvenance.Legacy
            row.imported == 1L -> HistoryProvenance.Imported
            else -> HistoryProvenance.Wallet
        }
        val facts = if (json["walletHistoryVersion"] == JsonPrimitive(1)) json["walletHistory"]?.let {
            if (provenance == HistoryProvenance.Imported) runCatching { Json.decodeFromJsonElement<HistoryFacts>(it) }.getOrNull()
            else Json.decodeFromJsonElement<HistoryFacts>(it)
        } else null
        val links = row.links?.takeIf { provenance == HistoryProvenance.Wallet }?.let { Json.decodeFromString<HistoryLinks>(it) }
        val portableType = field("transactionType")?.takeIf { it.length in 1..80 } ?: "OtherTransaction"
        val kind = field("walletHistoryKind")?.takeIf {
            portableType == "OtherTransaction" && facts != null && it in setOf("KeyLifecycle", "StatusListSync", "SecurityException")
        } ?: portableType
        return HistoryEntry(row.id, time, kind,
            field("transactionResult")?.takeIf { it in setOf("Completed", "NotCompleted") } ?: "Unknown",
            provenance, facts, links ?: HistoryLinks(), if (facts == null) recordedDetails(portableType, json) else emptyList())
    }
}

/** Whitelisted TS10 facts are display values. Imported strings never become navigation or sharing destinations. */
private fun recordedDetails(type: String, document: JsonObject): List<HistoryDetailRow> {
    val field = when (type) {
        "Presentation" -> "presentation"
        "W2WPresentationRequest" -> "w2wPresentationRequest"
        "W2WPresentation" -> "w2wPresentation"
        "CredentialIssuance", "CredentialReissuance" -> "credentialIssuance"
        "CredentialDeletion" -> "credentialDeletion"
        "PseudonymGeneration" -> "pseudonymGeneration"
        "PseudonymDeletion" -> "pseudonymDeletion"
        "PseudonymPresentation" -> "pseudonymousAuthentication"
        "CertificateIssuance" -> "certificateIssuance"
        "CertificateDeletion" -> "certificateDeletion"
        "SigningSealing" -> "signingSealing"
        "DataDeletionRequest" -> "dataDeletionRequest"
        "DPAReport" -> "dpaReport"
        "OtherTransaction" -> "otherTransaction"
        else -> return emptyList()
    }
    val detail = document[field] as? JsonObject ?: return emptyList()
    fun text(value: JsonElement?): String? {
        val primitive = value as? JsonPrimitive ?: (value as? JsonObject)?.get("content") as? JsonPrimitive
        return primitive?.takeIf { it.isString }?.content?.takeIf {
            it.length in 1..256 && it.none(Char::isISOControl)
        }
    }
    return buildList {
        fun values(label: String, value: JsonElement?) {
            val items = value as? JsonArray ?: listOfNotNull(value)
            items.take(32).mapNotNull(::text).forEach { add(HistoryDetailRow(label, it)) }
        }
        fun count(label: String, key: String) {
            (detail[key] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }?.let { add(HistoryDetailRow(label, it.toString())) }
        }
        values("Recorded party name", detail["interactingPartyName"])
        values("Credential type", detail["credentialIdentifier"])
        values("Issuer", detail["credentialIssuerName"])
        values("Certificate issuer", detail["certificateIssuerName"])
        values("Purpose", detail["purpose"])
        values("Authority", detail["dpaName"])
        values("Authority country", detail["dpaCountry"])
        values("Document label", detail["fileName"])
        values("Alias", (detail["pseudonym"] as? JsonObject)?.get("alias"))
        values("Description", detail["description"])
        values("Recorded reason", detail["reasonOfNoncompletion"])
        count("Requested copies", "credentialNumberRequested")
        count("Issued copies", "credentialNumberIssued")
        for ((key, label) in mapOf("listOfClaimsRequested" to "Requested", "listOfClaimsPresented" to
            if (type == "W2WPresentationRequest") "Received" else "Shared", "listOfClaims" to "Erasure requested")) {
            (detail[key] as? JsonArray)?.take(32)?.filterIsInstance<JsonObject>()?.forEach { item ->
                val credential = text(item["credentialIdentifier"]) ?: return@forEach
                (item["claims"] as? JsonArray)?.take(32)?.mapNotNull(::text)?.forEach {
                    add(HistoryDetailRow(label, credential + " · " + it))
                }
            }
        }
    }
}
