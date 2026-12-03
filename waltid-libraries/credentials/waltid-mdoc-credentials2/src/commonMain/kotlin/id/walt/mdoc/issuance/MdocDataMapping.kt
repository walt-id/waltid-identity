package id.walt.mdoc.issuance

import id.walt.credentials.mapping.JsonCredentialMapping
import id.walt.credentials.mapping.MappingExpressionEvaluator
import id.walt.credentials.mapping.isVcOnlyTimestampFunction
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

class UnsupportedMdocMappingFunctionException(name: String) :
    IllegalArgumentException("Unsupported mdoc mapping function '$name'. Use <timestamp> or <timestamp-in:1d>.")

/** Resolves mdoc namespace mappings before JSON-to-CBOR conversion. */
object MdocDataMapping {
    suspend fun resolve(
        credentialData: JsonObject,
        dataMapping: JsonObject?,
        docType: String,
        validFrom: Instant,
        mdlBirthYear: MdlBirthYear? = null,
        evaluate: suspend (String) -> JsonElement,
    ): JsonObject {
        val mappedData = dataMapping?.let { namespaceMapping(it, credentialData) }
            ?.let { mergeNamespaceData(credentialData, it, evaluate) } ?: credentialData
        if (docType != MdlAge.DOC_TYPE) return mappedData
        val namespace = mappedData[MdlAge.NAMESPACE] as? JsonObject ?: return mappedData
        val path = "credentialData.${MdlAge.NAMESPACE}"
        val finalNamespace = when (mdlBirthYear) {
            MdlBirthYear.Inherited -> {
                val birthDate = MdlAge.parseBirthDate(namespace[MdlAge.BIRTH_DATE], "$path.${MdlAge.BIRTH_DATE}")
                JsonObject(namespace + (MdlAge.AGE_BIRTH_YEAR to JsonPrimitive(birthDate.year)))
            }
            is MdlBirthYear.Explicit -> {
                val birthDate = MdlAge.parseBirthDate(namespace[MdlAge.BIRTH_DATE], "$path.${MdlAge.BIRTH_DATE}")
                val yearPath = "$path.${MdlAge.AGE_BIRTH_YEAR}"
                MdlAge.requireMatchesBirthYear(MdlAge.parseBirthYear(mdlBirthYear.value, yearPath), birthDate, yearPath)
                namespace
            }
            null -> namespace
        }
        MdlAge.validate(finalNamespace, validFrom, path)
        return if (finalNamespace === namespace) mappedData
        else JsonObject(mappedData + (MdlAge.NAMESPACE to finalNamespace))
    }

    internal fun requireSupportedTemplate(value: String?) {
        if (value == null || !JsonCredentialMapping.isTemplate(value)) return
        val name = MappingExpressionEvaluator.functionName(value)
        if (isVcOnlyTimestampFunction(name)) throw UnsupportedMdocMappingFunctionException(name)
    }

    private fun validateTemplates(value: JsonElement) {
        when (value) {
            is JsonObject -> value.values.forEach(::validateTemplates)
            is JsonArray -> value.forEach(::validateTemplates)
            is JsonPrimitive -> if (value.isString) requireSupportedTemplate(value.content)
        }
    }

    /** Validate namespace mapping configuration before the credential data is populated. */
    fun validateNamespaceMappingShape(mapping: JsonObject) {
        mapping.forEach { (key, value) ->
            require(key != "validFrom" && key != "validUntil" && key != "expectedUpdate") {
                "mapping.$key is not an mdoc namespace object; set msoData.$key for MSO validity"
            }
            require(value is JsonObject) {
                "mapping.$key must be a JSON object of element mappings"
            }
            validateTemplates(value)
        }
    }

    /** Resolve the mapping against the final [credentialData], including claims supplied during authorization. */
    fun namespaceMapping(mapping: JsonObject, credentialData: JsonObject): JsonObject? {
        if (mapping.isEmpty()) return null
        validateNamespaceMappingShape(mapping)
        mapping.keys.forEach { key ->
            val credentialValue = requireNotNull(credentialData[key]) {
                "mapping.$key does not match a credentialData namespace object"
            }
            require(credentialValue is JsonObject) {
                "mapping.$key requires credentialData.$key to be a JSON object of namespace claims"
            }
        }
        return mapping
    }


    /** Applies replacement semantics to mdoc arrays, including nested template values. */
    suspend fun mergeNamespaceData(
        credentialData: JsonObject,
        mapping: JsonObject,
        evaluate: suspend (String) -> JsonElement,
    ): JsonObject {
        val merge = JsonCredentialMapping(
            appendArrays = false,
            evaluateTemplatesInArrays = true,
            objectReplacesNonObject = true,
            emptyObjectSetsKey = true,
            evaluate = { expression ->
                requireSupportedTemplate(expression)
                evaluate(expression)
            },
        )
        val result = credentialData.toMutableMap()
        mapping.forEach { (key, value) -> merge.mergeInto(result, key, value) }
        return JsonObject(result)
    }
}
