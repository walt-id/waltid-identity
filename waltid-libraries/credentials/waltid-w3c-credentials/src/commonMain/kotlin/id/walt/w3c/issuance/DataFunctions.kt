package id.walt.w3c.issuance

import id.walt.crypto.utils.UuidUtils.randomUUID
import id.walt.w3c.utils.CredentialDataMergeUtils
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

private val webDataFetcher = WebDataFetcher(WebDataFetcherId.DATA_FUNCTIONS)

/** Use one issuance instant for all timestamps and full dates in this mapping. */
fun dataFunctionsAt(issuedAt: Instant) = dataFunctionsFor { issuedAt }

private fun dataFunctionsFor(now: () -> Instant) = mapOf<String, suspend (CredentialDataMergeUtils.FunctionCall) -> JsonElement>(
    "subjectDid" to { it.fromContext() },
    "issuerDid" to { it.fromContext() },
    "issuerId" to { it.fromContext() },
    "context" to { it.context[it.args!!]!! },
    "display" to {
        val context = it.context
        val displayList =
            context["display"]?.jsonArray ?: throw IllegalArgumentException("No display available for this credential")
        val displayJsonArray = JsonArray(
            displayList.map { entry ->
                val display = entry.jsonObject
                JsonObject(
                    buildMap {
                        put("name", display["name"]!!)
                        display["description"]?.let { put("description", it) }
                        display["locale"]?.let { put("locale", it) }
                        display["logo"]?.jsonObject?.let { logo ->
                            put(
                                "logo", buildJsonObject {
                                    // LogoProperties (id.walt.oid4vc) uses "url"; CredentialDisplayLogo uses "uri"
                                    put("url", (logo["url"] ?: logo["uri"])!!)
                                    logo["alt_text"]?.let { put("altText", it) }
                                }
                            )
                        }
                        display["background_color"]?.let { put("backgroundColor", it) }
                        display["text_color"]?.let { put("textColor", it) }
                        display["background_image"]?.jsonObject?.let { bgImage ->
                            put(
                                "backgroundImage", buildJsonObject {
                                    // LogoProperties uses "url"; CredentialDisplayBackgroundImage uses "uri"
                                    put("url", (bgImage["url"] ?: bgImage["uri"])!!)
                                    bgImage["alt_text"]?.let { put("altText", it) }
                                }
                            )
                        }
                        display["customParameters"]?.jsonObject?.get("secondary_image")?.jsonObject?.let { secImage ->
                            put(
                                "secondaryImage", JsonObject(
                                    mapOf(
                                        "url" to secImage["url"]!!,
                                        "altText" to secImage["alt_text"]!!,
                                    )
                                )
                            )
                        }
                    }
                )
            }
        )
        displayJsonArray
    },
    "timestamp-ebsi" to { JsonPrimitive(now().toIso8681WithoutSubSecondPrecision()) },
    "timestamp-ebsi-in" to { JsonPrimitive((now() + Duration.parse(it.args!!)).toIso8681WithoutSubSecondPrecision()) },

    "timestamp" to { JsonPrimitive(now().toString()) },

    "timestamp-seconds" to { JsonPrimitive(now().epochSeconds) },

    "timestamp-in" to { JsonPrimitive((now() + Duration.parse(it.args!!)).toString()) },
    "timestamp-in-seconds" to { JsonPrimitive((now() + Duration.parse(it.args!!)).epochSeconds) },

    "timestamp-before" to { JsonPrimitive((now() - Duration.parse(it.args!!)).toString()) },
    "timestamp-before-seconds" to { JsonPrimitive((now() - Duration.parse(it.args!!)).epochSeconds) },

    // Date-only functions (YYYY-MM-DD) for ISO 18013-5 full-date fields such as
    // issue_date and expiry_date. <timestamp> produces Instant strings that LocalDate.parse rejects.
    "date" to { JsonPrimitive(now().toLocalDateTime(TimeZone.UTC).date.toString()) },
    "date-in" to { JsonPrimitive((now() + Duration.parse(it.args!!)).toLocalDateTime(TimeZone.UTC).date.toString()) },
    "date-before" to { JsonPrimitive((now() - Duration.parse(it.args!!)).toLocalDateTime(TimeZone.UTC).date.toString()) },

    "uuid" to { JsonPrimitive("urn:uuid:${randomUUID()}") },
    "webhook" to { JsonPrimitive(webDataFetcher.fetch<String>(it.args!!).body) },
    "webhook-json" to { webDataFetcher.fetch<JsonElement>(it.args!!).body },

    "last" to {
        it.history?.get(it.args!!)
            ?: throw IllegalArgumentException("No such function in history or no history: ${it.args}")
    }
)

@OptIn(ExperimentalJsExport::class)
@JsExport
val dataFunctions = dataFunctionsFor(Clock.System::now)

private fun Instant.toIso8681WithoutSubSecondPrecision(): String =
    toString().substringBefore(".") + "Z"
