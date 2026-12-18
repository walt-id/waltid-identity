package id.walt.wallet2.data

import id.walt.credentials.display.DisplayLocales
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A list row without the signed payload. Do not use its display fields to authorize a presentation.
 *
 * @constructor Keep the original ID and format with display hints from the same stored record.
 */
data class WalletCredentialSummary(
    /** Wallet-local record ID. Scope it to the owning wallet and store. */
    val id: String,
    /** Credential format identifier, for example `dc+sd-jwt`. */
    val format: String,
    /** Issuer identifier when available. Displaying it does not establish trust. */
    val issuer: String?,
    /** Credential subject identifier, if available. Treat it as personal data. */
    val subject: String?,
    /** Optional display label. Labels can repeat or change. */
    val label: String?,
    /** Time the wallet stored this record, if known. */
    val addedAt: String?,
    /** Short JSON type hints such as `vct`, `docType`, `type` and `vc.type`. Use an empty object when absent. */
    val typeMetadataJson: String,
    /** Optional stored metadata JSON. It can include localized displays, claim descriptions and app fields. */
    val metadataJson: String?,
)

/** Optional capability for stores that can read a wallet inventory without loading signed credentials. */
interface WalletCredentialInventory {
    /**
     * Return one row per visible record in [WalletCredentialStore.listCredentials] order. Keep the index
     * consistent on replacement and deletion. Propagate read or backfill failures.
     */
    suspend fun credentialSummaries(): List<WalletCredentialSummary>
}

/**
 * Use the optional inventory or enumerate and project every full record. Both paths preserve store order and
 * may perform blocking storage work.
 */
suspend fun WalletCredentialStore.readCredentialSummaries(): List<WalletCredentialSummary> =
    if (this is WalletCredentialInventory) credentialSummaries()
    else listCredentials().map { it.toCredentialSummary() }.toList()

/** Extract local display hints from an already loaded record. No issuer requests or signature checks are made. */
fun StoredCredential.toCredentialSummary(): WalletCredentialSummary = WalletCredentialSummary(
    id, credential.format, credential.issuer, credential.subject, label, addedAt?.toString(),
    credential.credentialData.credentialTypeMetadata().toString(), metadata?.toString(),
)

/** Selects the type hints recognized by credential title renderers. */
fun JsonObject.credentialTypeMetadata(): JsonObject {
    val payload = this
    fun JsonElement?.typeValue(): JsonElement? = when (this) {
        is JsonPrimitive -> takeIf { it.isString }
        is JsonArray -> JsonArray(filterIsInstance<JsonPrimitive>().filter { it.isString })
        else -> null
    }
    return buildJsonObject {
        for (key in listOf("vct", "docType", "doctype", "doc_type")) {
            (payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { put(key, it) }
        }
        payload["type"].typeValue()?.let { put("type", it) }
        (payload["vc"] as? JsonObject)?.get("type").typeValue()?.let {
            put("vc", JsonObject(mapOf("type" to it)))
        }
    }
}

/** Stored issuer or credential display metadata may be a single entry or an array. */
fun JsonObject?.displayObjects(key: String): List<JsonObject> = when (val value = this?.get(key)) {
    is JsonArray -> value.filterIsInstance<JsonObject>()
    is JsonObject -> listOf(value)
    else -> emptyList()
}

/** Select one stored display entry using the same locale fallback as the offer review. */
fun List<JsonObject>.preferredDisplay(locales: List<String>): JsonObject? =
    DisplayLocales.select(this, locales) { display ->
        (display["locale"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
