package id.walt.wallet2.history

import id.walt.credentials.display.CredentialTitles
import id.walt.credentials.display.DisplayLocales
import id.walt.credentials.utils.JwtUtils
import id.walt.dcql.DcqlMatcher
import id.walt.dcql.models.CredentialFormat
import id.walt.mdoc.parser.MdocParser
import id.walt.sdjwt.SDJwt
import id.walt.wallet2.consent.PaymentConsent
import id.walt.wallet2.consent.PaymentFieldPlacement
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.data.credentialTypeMetadata
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.presentation.PresentationEvidence
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import kotlinx.serialization.json.*

internal val paymentHistoryLabels = mapOf(
    "payee.name" to "Payee", "amount" to "Amount", "currency" to "Currency", "execution_date" to "Execution date",
    "amount_estimated" to "Estimated amount", "amount_earmarked" to "Amount earmarked", "sct_inst" to "Instant transfer",
    "recurrence.frequency" to "Frequency", "recurrence.start_date" to "Starts", "recurrence.end_date" to "Ends",
    "recurrence.number" to "Number of payments", "recurrence.mit_options.min_amount" to "Minimum amount",
    "recurrence.mit_options.max_amount" to "Maximum amount", "recurrence.mit_options.total_amount" to "Total amount",
    "recurrence.mit_options.initial_amount" to "Initial amount", "recurrence.mit_options.amount_variable" to "Variable amount",
)

private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject?.localName(locales: List<String>): String? {
    val selected = when (val value = this?.get("credentialDisplay")) {
        is JsonObject -> value
        is JsonArray -> DisplayLocales.select(value.filterIsInstance<JsonObject>(), locales) { it.text("locale") }
        else -> null
    }
    return selected?.text("name")
}

/** Pin the chosen copies and, for local stores, remember their review names. */
fun WalletHistoryStore.presentationLinks(records: Collection<StoredCredential>): HistoryLinks {
    val links = HistoryLinks().withCredentials(records)
    val locales = displayLocales ?: return links
    val names = mutableMapOf<String, String>()
    val copies = mutableMapOf<String, MutableList<String>>()
    for (record in records) {
        val format = record.credential.format
        val name = record.metadata.localName(locales).historyName()
        val hints = if (records.size > 1 || name == null) record.credential.credentialData.credentialTypeMetadata() else null
        val title = CredentialTitles.fromPayload(format, hints?.toString(), name, record.label).historyName()
        if (title != null) names[record.id] = title
        // Never attribute a disclosure group to one of several cards of the same type.
        if (hints == null || records.size < 2) continue
        val type = if (format == "mso_mdoc") hints["docType"] ?: hints["doctype"] ?: hints["doc_type"] else hints["vct"]
        val key = type?.jsonPrimitive?.content?.takeIf { it.length in 1..256 } ?: continue
        copies.getOrPut(key) { mutableListOf() }.add(record.id)
    }
    val unambiguous = copies.filterValues { it.size == 1 }.mapValues { it.value.single() }
    return links.copy(credentialNames = names, cardByType = unambiguous)
}

internal fun WalletHistoryEvent.withReview(consent: PaymentConsent?, links: HistoryLinks): WalletHistoryEvent {
    val terms = consent?.fields.orEmpty().mapNotNull { field ->
        val name = field.path.joinToString(".")
        if (name in paymentHistoryLabels && field.placement != PaymentFieldPlacement.OMITTED &&
            field.value.length in 1..256 && field.value.none(Char::isISOControl)) name to field.value else null
    }.toMap()
    return copy(facts = facts.copy(approvedPayment = terms), links = links)
}

internal fun presentationAttempt(request: ResolvedAuthorizationRequest?) = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(
        outcome = HistoryOutcome.Pending, reason = HistoryReason.Interrupted,
        relyingParty = request.historyParty(), requested = request?.authorizationRequest?.dcqlQuery.requestedHistoryPaths(),
    ))

/** One operation owns the evidence across resolution, response construction and transport. */
internal class PresentationHistory(
    private val writer: WalletHistoryWriter,
    request: ResolvedAuthorizationRequest?,
    retainedEvent: WalletHistoryEvent? = null,
) : PresentationEvidence {
    private var event = retainedEvent ?: presentationAttempt(request)

    suspend fun begin() = writer.record(event)

    override suspend fun prepared(request: ResolvedAuthorizationRequest, vpToken: String,
                                  selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>) =
        recordResponse(request, vpToken, selection)

    // A separate send supplies the signed response without the wallet's original selection.
    suspend fun recordResponse(
        request: ResolvedAuthorizationRequest,
        vpToken: String,
        selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>? = null,
    ) {
        val vp = Json.parseToJsonElement(vpToken).jsonObject
        val emitted = mutableListOf<HistoryClaim>()
        val inherent = mutableListOf<HistoryClaim>()
        val selected = mutableListOf<HistoryClaim>()
        val requested = mutableListOf<HistoryClaim>()
        for (query in request.authorizationRequest.dcqlQuery?.credentials.orEmpty()) {
            val matches = selection?.let { it[query.id].orEmpty() }
            val values = vp[query.id]?.jsonArray
            if (values == null) {
                requested += query.historyPaths().values
                continue
            }
            check(matches == null || values.size == matches.size) { "Presentation does not match the selected credential count" }
            for ((index, token) in values.withIndex()) {
                val match = matches?.get(index)
                val paths = when (query.format) {
                    CredentialFormat.DC_SD_JWT -> {
                        val sd = SDJwt.parse(token.jsonPrimitive.content)
                        val payload = sd.fullPayload
                        val type = payload.getValue("vct")
                        check(type is JsonPrimitive && type.isString && (match == null || type == match.credential.data["vct"])) {
                            "Presentation credential type differs from selection"
                        }
                        val fields = subjectPaths(type.content, payload)
                        emitted += fields
                        inherent += subjectPaths(type.content, sd.undisclosedPayload)
                        query.historyPaths(type.content, payload, fields)
                    }
                    CredentialFormat.JWT_VC_JSON -> {
                        // W3CPresenter emits either a single VC inside a VP JWT or the selective VC itself.
                        val jwt = token.jsonPrimitive.content
                        val sd = if ('~' in jwt) SDJwt.parse(jwt) else null
                        val payload = sd?.fullPayload ?: run {
                            val vp = JwtUtils.parseJwt(jwt).second.getValue("vp").jsonObject
                            JwtUtils.parseJwt(vp.getValue("verifiableCredential").jsonArray.single().jsonPrimitive.content).second
                        }
                        val vc = payload.credentialBody()
                        val type = when (val types = vc["type"]) {
                            is JsonArray -> types.lastOrNull()?.jsonPrimitive?.contentOrNull
                            else -> vc.text("type")
                        } ?: query.format.id.first()
                        val fields = vc.subjectFields(type)
                        emitted += fields
                        inherent += sd?.undisclosedPayload?.credentialBody()?.subjectFields(type) ?: fields
                        query.historyPaths(type, vc, fields)
                    }
                    CredentialFormat.MSO_MDOC -> {
                        val doc = MdocParser.parseToDocument(token.jsonPrimitive.content)
                        emitted += doc.disclosedHistoryPaths()
                        query.historyPaths(doc.docType)
                    }
                    else -> query.historyPaths()
                }
                requested += paths.values
                match?.selectedDisclosures?.keys.orEmpty().mapNotNullTo(selected) { key ->
                    paths[key]?.copy(acceptedTypes = emptyList())
                }
            }
        }
        event = event.copy(facts = event.facts.copy(outcome = HistoryOutcome.DeliveryUnconfirmed,
            reason = HistoryReason.DeliveryUnknown, requested = requested.distinct(),
            relyingParty = request.historyParty(), selected = selected.distinct(), unavoidable = inherent.distinct(),
            constructed = emitted.distinct()))
        writer.record(event)
    }

    // A DC API result is returned to its platform caller. There is no verifier acknowledgement here.
    suspend fun preparedForHost() = writer.record(event.copy(facts = event.facts.copy(
        outcome = HistoryOutcome.Prepared, reason = HistoryReason.DeliveryUnknown, disclosed = emptyList(),
    )))

    suspend fun retryableFailure() = writer.record(event.copy(facts = event.facts.copy(
        outcome = HistoryOutcome.Pending, reason = HistoryReason.ProtocolFailure, disclosed = emptyList(),
    )))

    suspend fun finish(result: WalletPresentResult?) {
        val facts = when {
            result?.transmissionSuccess == true -> event.facts.copy(outcome = HistoryOutcome.Completed, reason = null, disclosed = event.facts.constructed)
            result?.getUrl != null || result?.formPostHtml != null -> event.facts.copy(outcome = HistoryOutcome.Prepared,
                reason = HistoryReason.DeliveryUnknown)
            event.facts.outcome == HistoryOutcome.Pending -> event.facts.copy(outcome = HistoryOutcome.Failed,
                reason = HistoryReason.Interrupted)
            else -> event.facts
        }
        writer.record(event.copy(facts = facts))
    }
}

private fun JsonObject.credentialBody() = this["vc"] as? JsonObject ?: this

private fun JsonObject.subjectFields(type: String) =
    subjectPaths(type, JsonObject(filterKeys { it == "credentialSubject" }))

/** Walk the decoded signed payload. Protocol claims describe the envelope and are excluded from the subject path list. */
internal fun subjectPaths(type: String, payload: JsonObject): List<HistoryClaim> = buildList {
    fun visit(value: JsonElement, path: List<String>) {
        when (value) {
            is JsonObject -> value.forEach { (name, child) ->
                if (name !in setOf("_sd", "_sd_alg", "...")) visit(child, path + name)
            }
            is JsonArray -> value.forEachIndexed { index, child -> visit(child, path + index.toString()) }
            else -> add(HistoryClaim(type, path))
        }
    }
    val envelope = setOf("iss", "iat", "exp", "nbf", "jti", "vct", "vct#integrity", "aka_vcts", "cnf", "status", "_sd", "_sd_alg")
    payload.filterKeys { it !in envelope }
        .forEach { (name, value) -> visit(value, listOf(name)) }
}


/** Field identifiers present in the constructed ISO response, including device-signed elements. */
fun id.walt.mdoc.objects.document.Document.disclosedHistoryPaths(): List<HistoryClaim> = buildList {
    issuerSigned.namespaces.orEmpty().forEach { (namespace, items) ->
        items.entries.forEach { add(HistoryClaim(docType, listOf(namespace, it.value.elementIdentifier))) }
    }
    deviceSigned?.namespaces?.value?.entries.orEmpty().forEach { (namespace, items) ->
        items.entries.forEach { add(HistoryClaim(docType, listOf(namespace, it.key))) }
    }
}.distinct()
