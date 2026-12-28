package id.walt.wallet2.history

import id.walt.dcql.DcqlMatcher
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import kotlinx.serialization.json.*

internal fun ResolvedAuthorizationRequest?.historyParty(): HistoryRelyingParty? =
    (this as? ResolvedAuthorizationRequest.AuthenticatedRequestObject)?.authentication?.relyingParty?.let {
        HistoryRelyingParty(it.legalName, it.identifier, it.memberState, it.certificateSha256, it.contacts)
    }

internal fun DcqlQuery?.requestedHistoryPaths(): List<HistoryClaim> =
    this?.credentials.orEmpty().flatMap { it.historyPaths().values }.distinct()

/** Keep the original selectors without values. Only the typed query can distinguish an array wildcard from a "*" key. */
internal fun CredentialQuery.historyPaths(
    type: String = meta.getTypeString() ?: format.id.first(),
    payload: JsonObject? = null,
    emitted: List<HistoryClaim> = emptyList(),
): Map<String, HistoryClaim> {
    val accepted = (meta as? SdJwtVcMeta)?.vctValues?.takeUnless { it.singleOrNull() == type }.orEmpty()
    return claims.orEmpty().associate { claim ->
        val path = claim.path.map { if (it == JsonNull) "*" else it.jsonPrimitive.content }
        val matches = payload?.let { DcqlMatcher.processClaimsPath(it, claim.path).getOrNull() }
        val covered = matches.orEmpty().any { (match, _) ->
            val prefix = match.map { it.jsonPrimitive.content }
            emitted.any { it.path != path && it.path.take(prefix.size) == prefix }
        }
        claim.path.joinToString(".") to HistoryClaim(type, path, accepted, covered)
    }
}
