package id.walt.policies2.vc.policies.status.entry

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.policies.status.Values
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject

class W3CEntryExtractor : EntryExtractor {
    override fun extract(data: DigitalCredential): JsonElement? {
        val status = extractRaw(data) ?: return null
        return if (status is JsonArray) JsonArray(status.map(::normalizeLegacyEntry)) else normalizeLegacyEntry(status)
    }

    /** Wallet discovery classifies signed entries separately, including unsupported legacy profiles. */
    internal fun extractRaw(data: DigitalCredential): JsonElement? {
        val claims = data.statusClaims()
        return ((claims["vc"] as? JsonObject) ?: claims)["credentialStatus"]
    }
    /** The legacy profile has an implicit revocation purpose and its original field names. */
    private fun normalizeLegacyEntry(entry: JsonElement): JsonElement {
        if (entry !is JsonObject || entry["type"] != JsonPrimitive(Values.REVOCATION_LIST_2020_ENTRY)) return entry
        require(entry["statusPurpose"] == null || entry["statusPurpose"] == JsonPrimitive("revocation")) {
            "RevocationList2020 has an implicit revocation purpose"
        }
        fun field(original: String, alias: String): JsonElement {
            val originalValue = entry[original]
            val aliasValue = entry[alias]
            require(originalValue == null || aliasValue == null || originalValue == aliasValue) {
                "Conflicting $original and $alias"
            }
            return requireNotNull(originalValue ?: aliasValue) { "Missing $original" }
        }
        // Previously issued credentials used the later profile's aliases; keep those signed references readable.
        return JsonObject((entry - setOf("revocationListIndex", "revocationListCredential")) + mapOf(
            "statusPurpose" to JsonPrimitive("revocation"),
            "statusListIndex" to field("revocationListIndex", "statusListIndex"),
            "statusListCredential" to field("revocationListCredential", "statusListCredential"),
        ))
    }
}
