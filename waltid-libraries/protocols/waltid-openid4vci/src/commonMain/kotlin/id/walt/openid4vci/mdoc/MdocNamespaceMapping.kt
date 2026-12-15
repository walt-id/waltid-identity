package id.walt.openid4vci.mdoc

import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.w3c.issuance.dataFunctionsFor
import id.walt.w3c.utils.CredentialDataMergeUtils.FunctionCall
import id.walt.w3c.utils.CredentialDataMergeUtils.getTemplateData
import id.walt.w3c.utils.CredentialDataMergeUtils.isTemplate
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import kotlin.time.Duration
import kotlin.time.Instant

private val log = KotlinLogging.logger {}

internal fun JsonObject.mdocNamespaceMapping(credentialData: JsonObject): JsonObject? {
    val applied = filter { (namespace, value) -> credentialData[namespace] is JsonObject && value is JsonObject }
    val ignored = keys - applied.keys
    if (ignored.isNotEmpty()) {
        log.warn { "Ignoring mdoc mapping keys that are not namespace objects in credentialData: $ignored" }
    }
    return JsonObject(applied).takeIf { it.isNotEmpty() }
}

internal suspend fun JsonObject.mergeMdocPayloadWithMapping(
    mapping: JsonObject,
    context: Map<String, JsonElement>,
    issuedAt: Instant,
    display: List<CredentialDisplay>? = null,
): JsonObject {
    fun Instant.fullDate() = JsonPrimitive(toLocalDateTime(TimeZone.UTC).date.toString())

    val functions = dataFunctionsFor { issuedAt } + mapOf<String, suspend (FunctionCall) -> JsonElement>(
        "date" to { issuedAt.fullDate() },
        "date-in" to { (issuedAt + Duration.parse(requireNotNull(it.args))).fullDate() },
        "date-before" to { (issuedAt - Duration.parse(requireNotNull(it.args))).fullDate() },
        "display" to {
            require(!display.isNullOrEmpty()) { "No display available for this credential" }
            JsonArray(display.map { it.toMdocDisplay() })
        },
    )
    val history = mutableMapOf<String, JsonElement>()

    suspend fun resolve(original: JsonElement?, value: JsonElement): JsonElement = when (value) {
        is JsonPrimitive -> if (value.isString && value.content.isNotEmpty() && value.isTemplate()) {
            getTemplateData(value.content, functions, context, history)
        } else value
        is JsonArray -> JsonArray(value.map { resolve(null, it) })
        is JsonObject -> buildJsonObject {
            val fields = original as? JsonObject
            fields?.forEach { (key, element) -> put(key, element) }
            for ((key, element) in value) put(key, resolve(fields?.get(key), element))
        }
    }

    return resolve(this, mapping).jsonObject
}

private fun CredentialDisplay.toMdocDisplay() = buildJsonObject {
    put("name", name)
    description?.let { put("description", it) }
    locale?.let { put("locale", it) }
    logo?.let { image ->
        putJsonObject("logo") {
            put("url", image.uri)
            image.altText?.let { put("altText", it) }
        }
    }
    backgroundColor?.let { put("backgroundColor", it) }
    textColor?.let { put("textColor", it) }
    backgroundImage?.let { image -> putJsonObject("backgroundImage") { put("url", image.uri) } }
}
