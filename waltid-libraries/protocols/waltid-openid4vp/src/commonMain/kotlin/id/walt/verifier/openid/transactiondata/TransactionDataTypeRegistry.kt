package id.walt.verifier.openid.transactiondata

import io.github.optimumcode.json.schema.ExperimentalApi
import io.github.optimumcode.json.schema.FormatBehavior
import io.github.optimumcode.json.schema.JsonSchemaLoader
import io.github.optimumcode.json.schema.SchemaOption
import io.github.optimumcode.json.schema.SchemaType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Registered wire names and optional local schemas for type-specific details.
 * Use a trusted, self-contained schema for each custom type that needs validation.
 * The loader has no network resolver. The built-in payment rules always apply.
 */
data class TransactionDataTypeRegistry(val types: Set<String>, private val detailsSchemas: Map<String, String>) {
    constructor(types: Set<String>) : this(types, emptyMap())
    constructor(vararg types: String) : this(types.toSet())

    /** Preserve the published one-argument copy operation, including configured validation rules. */
    fun copy(types: Set<String> = this.types): TransactionDataTypeRegistry =
        TransactionDataTypeRegistry(types, detailsSchemas.filterKeys { it in types })

    @OptIn(ExperimentalApi::class)
    private val validators = detailsSchemas.mapValues { (type, schema) ->
        try {
            JsonSchemaLoader.create()
                .withSchemaOption(SchemaOption.FORMAT_BEHAVIOR_OPTION, FormatBehavior.ANNOTATION_AND_ASSERTION)
                .fromJsonElement(Json.parseToJsonElement(schema).jsonObject, SchemaType.DRAFT_2020_12)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalArgumentException("Invalid local transaction_data schema for $type", failure)
        }
    }

    fun requireKnown(type: String) = require(type in types) { "Unsupported transaction_data type: $type" }

    internal fun validate(item: DecodedTransactionData) {
        val type = item.transactionData.type
        requireKnown(type)
        validators[type]?.validate(item.details) {
            throw IllegalArgumentException("Invalid transaction_data details for $type")
        }
    }
}
