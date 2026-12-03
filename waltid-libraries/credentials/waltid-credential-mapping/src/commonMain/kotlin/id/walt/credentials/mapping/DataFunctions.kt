package id.walt.credentials.mapping

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** Built-in expression functions shared by credential formats. */
fun mappingDataFunctions(clock: Clock): Map<String, suspend (FunctionCall) -> JsonElement> =
    mapOf(
        "timestamp-ebsi" to { JsonPrimitive(clock.now().toIso8681WithoutSubSecondPrecision()) },
        "timestamp-ebsi-in" to { JsonPrimitive((clock.now() + Duration.parse(it.args!!)).toIso8681WithoutSubSecondPrecision()) },

        "timestamp" to { JsonPrimitive(clock.now().toString()) },

        "timestamp-seconds" to { JsonPrimitive(clock.now().epochSeconds) },

        "timestamp-in" to { JsonPrimitive((clock.now() + Duration.parse(it.args!!)).toString()) },
        "timestamp-in-seconds" to { JsonPrimitive((clock.now() + Duration.parse(it.args!!)).epochSeconds) },

        "timestamp-before" to { JsonPrimitive((clock.now() - Duration.parse(it.args!!)).toString()) },
        "timestamp-before-seconds" to { JsonPrimitive((clock.now() - Duration.parse(it.args!!)).epochSeconds) },

        // Date-only functions (YYYY-MM-DD) for ISO 18013-5 full-date fields such as
        // issue_date and expiry_date. <timestamp> produces Instant strings that LocalDate.parse rejects.
        "date" to { JsonPrimitive(clock.now().toLocalDateTime(TimeZone.UTC).date.toString()) },
        "date-in" to { JsonPrimitive((clock.now() + Duration.parse(it.args!!)).toLocalDateTime(TimeZone.UTC).date.toString()) },
        "date-before" to { JsonPrimitive((clock.now() - Duration.parse(it.args!!)).toLocalDateTime(TimeZone.UTC).date.toString()) },
        "last" to {
            it.history?.get(it.args!!)
                ?: throw IllegalArgumentException("No such function in history or no history: ${it.args}")
        }
    )

private fun Instant.toIso8681WithoutSubSecondPrecision(): String =
    toString().substringBefore(".") + "Z"
