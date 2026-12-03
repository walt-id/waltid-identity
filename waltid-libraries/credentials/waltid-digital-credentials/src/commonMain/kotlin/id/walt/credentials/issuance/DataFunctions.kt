package id.walt.credentials.issuance

import id.walt.credentials.mapping.FunctionCall
import id.walt.credentials.mapping.MappingExpressionEvaluator
import id.walt.credentials.mapping.mappingDataFunctions
import id.walt.crypto.utils.UuidUtils.randomUUID
import id.walt.crypto2.keys.Key
import id.walt.did.dids.Crypto2DidService
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetcherId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport
import kotlin.time.Clock
import kotlin.time.Instant

private val webDataFetcher = WebDataFetcher(WebDataFetcherId.DATA_FUNCTIONS)

class InstantClock(private val instant: Instant) : Clock {
    override fun now(): Instant = instant
}

class IssuanceClock(val clock: Clock) : AbstractCoroutineContextElement(IssuanceClock) {
    constructor(instant: Instant) : this(InstantClock(instant))

    companion object Key : CoroutineContext.Key<IssuanceClock>
}

/** The verified holder key selected for one credential. Mappings may request a DID for this key. */
class IssuanceHolderKey(private val holderKey: Key) : AbstractCoroutineContextElement(IssuanceHolderKey) {
    companion object : CoroutineContext.Key<IssuanceHolderKey>

    internal suspend fun deriveSubjectDid(): JsonPrimitive = try {
        JsonPrimitive(Crypto2DidService.registerByKey(method = "jwk", key = holderKey).did)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw IllegalArgumentException("Cannot find in context: subjectDid", e)
    }
}

suspend fun currentIssuanceClock(): Clock =
    currentCoroutineContext()[IssuanceClock]?.clock ?: Clock.System

/**
 * The data functions for the issuance under way: every timestamp function reads the issuance clock set with
 * [IssuanceClock], falling back to the system clock. Use this rather than [dataFunctions], whose clock is always the
 * system clock. A scoped [IssuanceHolderKey] also supplies a fallback for a requested `subjectDid`.
 */
suspend fun issuanceDataFunctions(): Map<String, suspend (call: CredentialDataMergeUtils.FunctionCall) -> JsonElement> =
    dataFunctionsFor(currentIssuanceClock(), currentCoroutineContext()[IssuanceHolderKey])

fun dataFunctionsFor(clock: Clock) = dataFunctionsFor(clock, holderKey = null)

/** Compose the shared evaluator with the issuance integrations. */
fun issuanceMappingEvaluator(
    clock: Clock,
    context: Map<String, JsonElement> = emptyMap(),
): suspend (String) -> JsonElement = issuanceMappingEvaluator(clock, context, holderKey = null)

suspend fun currentIssuanceMappingEvaluator(context: Map<String, JsonElement>): suspend (String) -> JsonElement =
    issuanceMappingEvaluator(currentIssuanceClock(), context, currentCoroutineContext()[IssuanceHolderKey])

private fun issuanceMappingEvaluator(
    clock: Clock,
    context: Map<String, JsonElement>,
    holderKey: IssuanceHolderKey?,
): suspend (String) -> JsonElement = MappingExpressionEvaluator(
    mappingDataFunctions(clock) + CredentialDataMergeUtils.mappingFunctions(issuanceIntegrationFunctions(holderKey)),
    CredentialDataMergeUtils.MergeContext(context),
)::evaluate

@OptIn(ExperimentalJsExport::class)
private fun dataFunctionsFor(
    clock: Clock,
    holderKey: IssuanceHolderKey?,
): Map<String, suspend (call: CredentialDataMergeUtils.FunctionCall) -> JsonElement> {
    val builtIns: Map<String, suspend (CredentialDataMergeUtils.FunctionCall) -> JsonElement> =
        mappingDataFunctions(clock).mapValues { (_, function) ->
            { call -> function(FunctionCall(call.func, call.history, call.context, call.args)) }
        }
    return builtIns + issuanceIntegrationFunctions(holderKey)
}

private fun issuanceIntegrationFunctions(
    holderKey: IssuanceHolderKey?,
): Map<String, suspend (CredentialDataMergeUtils.FunctionCall) -> JsonElement> =
    mapOf(
        "subjectDid" to { if (holderKey != null) it.subjectDid(holderKey) else it.fromContext() },
        "issuerDid" to { it.fromContext() },
        "issuerId" to { it.fromContext() },
        "context" to {
            if (it.args == "subjectDid" && holderKey != null) it.subjectDid(holderKey)
            else it.context[it.args!!]!!
        },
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
        "uuid" to { JsonPrimitive("urn:uuid:${randomUUID()}") },
        "webhook" to { JsonPrimitive(webDataFetcher.fetch<String>(it.args!!).body) },
        "webhook-json" to { webDataFetcher.fetch<JsonElement>(it.args!!).body },
    )

@OptIn(ExperimentalJsExport::class)
@JsExport
val dataFunctions = dataFunctionsFor(Clock.System)
