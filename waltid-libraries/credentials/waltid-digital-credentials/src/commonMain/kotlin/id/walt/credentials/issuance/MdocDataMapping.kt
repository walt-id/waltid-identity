package id.walt.credentials.issuance

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Instant

@Deprecated("Use id.walt.mdoc.issuance.MdocDataMapping")
object MdocDataMapping {
    suspend fun resolve(
        credentialData: JsonObject,
        dataMapping: JsonObject?,
        docType: String,
        validFrom: Instant,
        clock: Clock,
        mdlBirthYear: id.walt.mdoc.issuance.MdlBirthYear? = null,
        context: () -> Map<String, JsonElement>,
    ): JsonObject {
        val evaluator by lazy { issuanceMappingEvaluator(clock, context()) }
        return id.walt.mdoc.issuance.MdocDataMapping.resolve(
            credentialData, dataMapping, docType, validFrom, mdlBirthYear,
        ) { evaluator(it) }
    }
}
