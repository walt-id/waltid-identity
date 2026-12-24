package id.walt.registration

import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.meta.MsoMdocMeta
import id.walt.dcql.models.meta.NoMeta
import id.walt.dcql.models.meta.SdJwtVcMeta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** ETSI TS 119 475 V1.2.1, Table 9: `claim` is singular and query IDs are not registry permissions. */
data class RegistrationCredential(val query: CredentialQuery) {
    init {
        require(query.meta !is NoMeta) { "Registration credentials must identify a credential type" }
        require(query.claimSets == null) { "Registration permissions cannot contain claim_sets" }
    }

    fun toJson(): JsonObject {
        val encoded = Json.encodeToJsonElement(query) as JsonObject
        return JsonObject(encoded.filterKeys { it in setOf("format", "meta") } +
            encoded["claims"]?.let { mapOf("claim" to it) }.orEmpty())
    }

    /** Every type and claim alternative requested must stay within one registered permission. */
    fun covers(request: CredentialQuery): Boolean {
        // A claim-limited query cannot limit what a non-selective presenter actually discloses.
        if (request.format !in setOf(CredentialFormat.DC_SD_JWT, CredentialFormat.MSO_MDOC)) return false
        if (request.format != query.format || !coversMeta(request)) return false
        // OpenID4VP 1.0 section 6.4.1: absent claims requests mandatory data only for SD formats.
        val requestedClaims = request.claims ?: return request.format in setOf(CredentialFormat.DC_SD_JWT, CredentialFormat.MSO_MDOC)
        if (requestedClaims.isEmpty()) return false
        return requestedClaims.all { requested -> query.claims.orEmpty().any { allowed -> coversClaim(allowed, requested) } }
    }

    private fun coversMeta(request: CredentialQuery): Boolean = when (val allowed = query.meta) {
        is SdJwtVcMeta -> (request.meta as? SdJwtVcMeta)?.vctValues?.all { it in allowed.vctValues } == true
        is MsoMdocMeta -> request.meta == allowed
        is JwtVcJsonMeta -> (request.meta as? JwtVcJsonMeta)?.typeValues?.all { requested ->
            allowed.typeValues.any { registered -> requested.containsAll(registered) }
        } == true
        else -> false
    }

    companion object {
        fun fromJson(value: JsonObject): RegistrationCredential {
            require(value.keys.all { it in setOf("format", "meta", "claim") }) {
                "Unsupported registration credential field"
            }
            val query = Json.decodeFromJsonElement<CredentialQuery>(JsonObject(
                value.filterKeys { it != "claim" } + ("id" to JsonPrimitive("registration")) +
                    value["claim"]?.let { mapOf("claims" to it) }.orEmpty()
            ))
            return RegistrationCredential(query)
        }

        private fun coversClaim(allowed: ClaimsQuery, requested: ClaimsQuery): Boolean =
            allowed.path.size == requested.path.size && allowed.path.zip(requested.path).all { (a, r) ->
                a == r || (a == JsonNull && r.isArrayIndex())
            } && (allowed.values?.let { permitted -> requested.values?.let { values ->
                values.isNotEmpty() && values.all { it in permitted }
            } == true } ?: true) && (allowed.intentToRetain != false || requested.intentToRetain == false)

        private fun JsonElement.isArrayIndex(): Boolean =
            this is JsonPrimitive && !isString && content.toIntOrNull()?.let { it >= 0 } == true
    }
}

/** Checks all queries, including optional credential/claim alternatives, before selection or disclosure. */
fun List<RegistrationCredential>.requireCovers(query: DcqlQuery) {
    query.precheck()
    require(query.credentials.all { requested ->
        val alternatives = when (val meta = requested.meta) {
            is SdJwtVcMeta -> meta.vctValues.map { requested.copy(meta = SdJwtVcMeta(listOf(it))) }
            is JwtVcJsonMeta -> meta.typeValues.map { requested.copy(meta = JwtVcJsonMeta(listOf(it))) }
            else -> listOf(requested)
        }
        alternatives.all { alternative ->
            val claims = alternative.claims
            if (claims == null) any { it.covers(alternative) }
            else claims.takeIf { it.isNotEmpty() }?.all { claim ->
                val values = claim.values
                if (values == null) any { it.covers(alternative.copy(claims = listOf(claim))) }
                else values.isNotEmpty() && values.all { value ->
                    any { it.covers(alternative.copy(claims = listOf(claim.copy(values = listOf(value))))) }
                }
            } == true
        }
    }) {
        "The authorization request exceeds the relying party's registered credential permissions"
    }
}
