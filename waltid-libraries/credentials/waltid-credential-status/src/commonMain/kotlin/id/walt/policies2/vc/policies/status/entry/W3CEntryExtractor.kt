package id.walt.policies2.vc.policies.status.entry

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.policies.status.Values
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject

class W3CEntryExtractor : EntryExtractor {
    override fun extract(data: DigitalCredential): JsonElement? {
        val claims = data.statusClaims()
        val status = ((claims["vc"] as? JsonObject) ?: claims)["credentialStatus"] ?: return null
        return if (status is JsonArray) JsonArray(status.map(::normalizeLegacyEntry)) else normalizeLegacyEntry(status)
    }
    /** The legacy profile has an implicit revocation purpose and its original field names. */
    private fun normalizeLegacyEntry(entry: JsonElement): JsonElement {
        if (entry !is JsonObject || entry["type"] != JsonPrimitive(Values.REVOCATION_LIST_2020_ENTRY)) return entry
        require(entry["statusPurpose"] == null || entry["statusPurpose"] == JsonPrimitive("revocation")) {
            "RevocationList2020 has an implicit revocation purpose"
        }
        return JsonObject((entry - setOf("revocationListIndex", "revocationListCredential")) + mapOf(
            "statusPurpose" to JsonPrimitive("revocation"),
            "statusListIndex" to requireNotNull(entry["revocationListIndex"]) { "Missing revocationListIndex" },
            "statusListCredential" to requireNotNull(entry["revocationListCredential"]) { "Missing revocationListCredential" },
        ))
    }
}
