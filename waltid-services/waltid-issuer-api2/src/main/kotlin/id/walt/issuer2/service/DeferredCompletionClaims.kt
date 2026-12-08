package id.walt.issuer2.service

import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.issuer2.domain.CredentialStatusConfiguration
import id.walt.webdatafetching.BoundedDocumentSession
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.SchemaType
import kotlinx.serialization.json.*
import java.net.URI

private val schemaFetcher by lazy { WebDataFetcher(WebDataFetcherId.SCHEMA_POLICY) }

private suspend fun fetchSchemaDocument(url: String): JsonObject {
    val document = BoundedDocumentSession(schemaFetcher).use { it.read(url) }
    return Json.parseToJsonElement(document.decodeToString()).jsonObject
}

private fun JsonObject.schemaReferences(): List<JsonObject> = when (val value = this["credentialSchema"]) {
    null -> emptyList()
    is JsonObject -> listOf(value)
    is JsonArray -> value.map { it.jsonObject }
    else -> throw IllegalArgumentException("Invalid credentialSchema")
}

internal suspend fun validateCompletionClaims(
    saved: IssuanceRequest, request: IssuanceRequest, configuration: CredentialConfiguration, metadata: MetadataService,
    pendingLoginDestinations: Collection<String>,
    explicitClaims: JsonObject?,
) {
    val original = saved.credentialData.schemaReferences()
    val final = request.credentialData.schemaReferences()
    for (reference in (original + final).distinct()) {
        val draft = when (reference["type"]?.jsonPrimitive?.content) {
            "JsonSchemaValidator2018" -> SchemaType.DRAFT_7
            "1EdTechJsonSchemaValidator2019", "JsonSchemaValidator2019" -> SchemaType.DRAFT_2019_09
            "JsonSchema" -> SchemaType.DRAFT_2020_12
            else -> throw IllegalArgumentException("Unknown credential schema type")
        }
        val schema = fetchSchemaDocument(reference.getValue("id").jsonPrimitive.content)
        require(JsonSchema.fromDefinition(schema.toString(), draft).validate(request.credentialData) {}) { "Claims violate credentialSchema" }
    }
    metadata.validateIssuanceInput(request, configuration, pendingLoginDestinations, explicitClaims)
    if (!CredentialStatusConfiguration.isPreallocated(request.credentialStatus)) {
        request.effectiveCredentialStatus(configuration.format)?.let { validateEmbeddedStatus(it, configuration.format) }
    }
}

internal val CredentialFormat.statusClaimName: String?
    get() = when (this) {
        CredentialFormat.JWT_VC, CredentialFormat.JWT_VC_JSON, CredentialFormat.JWT_VC_JSON_LD -> "credentialStatus"
        CredentialFormat.SD_JWT_VC -> "status"
        else -> null
    }

internal fun IssuanceRequest.effectiveCredentialStatus(format: CredentialFormat): JsonElement? =
    credentialStatus ?: format.statusClaimName?.let(credentialData::get)

// OSS embeds a status entry supplied by the backend. Its list and signing keys are managed externally.
private fun validateEmbeddedStatus(status: JsonElement, format: CredentialFormat) {
    fun absoluteUri(value: JsonElement?) = value is JsonPrimitive && value.isString && URI(value.content).isAbsolute
    when (format) {
        CredentialFormat.JWT_VC, CredentialFormat.JWT_VC_JSON -> {
            val entries = if (status is JsonArray) status else listOf(status)
            require(entries.isNotEmpty())
            for (entry in entries) {
                val fields = entry.jsonObject
                val type = fields.getValue("type").jsonPrimitive
                require(type.isString && type.content.isNotBlank())
                fields["id"]?.let { require(absoluteUri(it)) }
                if (type.content in setOf("StatusList2021Entry", "BitstringStatusListEntry")) {
                    require(absoluteUri(fields["statusListCredential"]))
                    require(fields["statusListIndex"]?.jsonPrimitive?.content?.toBigIntegerOrNull()?.signum() in setOf(0, 1))
                    require(!fields["statusPurpose"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
                }
            }
        }
        CredentialFormat.MSO_MDOC, CredentialFormat.SD_JWT_VC -> {
            val fields = status.jsonObject
            val list = (fields["status_list"] ?: fields["statusList"]?.takeIf { format == CredentialFormat.MSO_MDOC })?.jsonObject
            requireNotNull(list)
            val index = list["idx"] ?: list["index"]?.takeIf { format == CredentialFormat.MSO_MDOC }
            require(index is JsonPrimitive && !index.isString && (index.longOrNull ?: -1) >= 0)
            require(absoluteUri(list["uri"]))
        }
        else -> throw IllegalArgumentException("Unsupported credential status format")
    }
}
