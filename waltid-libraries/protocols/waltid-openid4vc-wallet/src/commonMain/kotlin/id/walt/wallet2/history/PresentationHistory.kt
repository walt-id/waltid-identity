package id.walt.wallet2.history

import id.walt.dcql.DcqlMatcher
import id.walt.dcql.models.CredentialFormat
import id.walt.mdoc.parser.MdocParser
import id.walt.sdjwt.SDJwt
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.presentation.PresentationEvidence
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import kotlinx.serialization.json.*

/** One operation owns the evidence across resolution, response construction and transport. */
internal class PresentationHistory(
    private val writer: WalletHistoryWriter,
    request: ResolvedAuthorizationRequest?,
) : PresentationEvidence {
    private var event = WalletHistoryEvent(type = "Presentation", facts = HistoryFacts(
        outcome = HistoryOutcome.Pending, reason = HistoryReason.Interrupted,
        relyingParty = request.historyParty(), requested = request?.authorizationRequest?.dcqlQuery.requestedHistoryPaths(),
    ))
    private var prepared: List<HistoryClaim> = emptyList()

    suspend fun begin() = writer.record(event)

    override suspend fun prepared(request: ResolvedAuthorizationRequest, vpToken: String,
                                  selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>) {
        val vp = Json.parseToJsonElement(vpToken).jsonObject
        val emitted = mutableListOf<HistoryClaim>()
        val inherent = mutableListOf<HistoryClaim>()
        val selected = mutableListOf<HistoryClaim>()
        for ((queryId, matches) in selection) {
            val values = vp[queryId]?.jsonArray ?: continue
            check(values.size == matches.size) { "Presentation does not match the selected credential count" }
            for ((token, match) in values.zip(matches)) {
                val query = match.originalQuery
                val type = query.meta.getTypeString() ?: query.format.id.first()
                val selectedPaths = match.selectedDisclosures?.keys.orEmpty()
                query.claims.orEmpty().filter { it.path.joinToString(".") in selectedPaths }.forEach {
                    selected += HistoryClaim(type, it.path.map { segment -> if (segment == JsonNull) "*" else segment.jsonPrimitive.content })
                }
                when (query.format) {
                    CredentialFormat.DC_SD_JWT -> {
                        val signed = token.jsonPrimitive.content
                        val sd = SDJwt.parse(signed)
                        emitted += subjectPaths(type, sd.fullPayload)
                        inherent += subjectPaths(type, sd.undisclosedPayload)
                    }
                    CredentialFormat.MSO_MDOC -> {
                        val doc = MdocParser.parseToDocument(token.jsonPrimitive.content)
                        doc.issuerSigned.namespaces.orEmpty().forEach { (namespace, items) ->
                            items.entries.forEach { emitted += HistoryClaim(doc.docType, listOf(namespace, it.value.elementIdentifier)) }
                        }
                    }
                    else -> Unit
                }
            }
        }
        prepared = emitted.distinct()
        event = event.copy(facts = event.facts.copy(outcome = HistoryOutcome.DeliveryUnconfirmed,
            reason = HistoryReason.DeliveryUnknown, requested = request.authorizationRequest.dcqlQuery.requestedHistoryPaths(),
            relyingParty = request.historyParty(), selected = selected.distinct(), unavoidable = inherent.distinct(),
            constructed = prepared))
        writer.record(event)
    }

    suspend fun finish(result: WalletPresentResult?) {
        val facts = when {
            result?.transmissionSuccess == true -> event.facts.copy(outcome = HistoryOutcome.Completed, reason = null, disclosed = prepared)
            result?.getUrl != null || result?.formPostHtml != null -> event.facts.copy(outcome = HistoryOutcome.Prepared,
                reason = HistoryReason.DeliveryUnknown)
            event.facts.outcome == HistoryOutcome.Pending -> event.facts.copy(outcome = HistoryOutcome.Failed,
                reason = HistoryReason.Interrupted)
            else -> event.facts
        }
        writer.record(event.copy(facts = facts))
    }
}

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
    payload.filterKeys { it !in setOf("iss", "iat", "exp", "nbf", "jti", "vct", "cnf", "status", "_sd", "_sd_alg") }
        .forEach { (name, value) -> visit(value, listOf(name)) }
}
