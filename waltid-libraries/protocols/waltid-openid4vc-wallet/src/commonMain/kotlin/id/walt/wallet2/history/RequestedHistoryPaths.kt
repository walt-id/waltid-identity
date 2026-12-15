package id.walt.wallet2.history

import id.walt.dcql.models.DcqlQuery
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Preserve the credential namespace and each DCQL path segment. No claim filters or values are retained. */
internal fun id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest?.historyParty(): HistoryRelyingParty? =
    (this as? id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest.AuthenticatedRequestObject)?.authentication?.relyingParty?.let {
        HistoryRelyingParty(it.legalName, it.identifier, it.memberState, it.certificateSha256, it.contacts)
    }

internal fun DcqlQuery?.requestedHistoryPaths(): List<HistoryClaim> = this?.credentials.orEmpty().flatMap { query ->
    val credential = query.meta.getTypeString() ?: query.format.id.first()
    query.claims.orEmpty().map { claim ->
        HistoryClaim(credential, claim.path.map { step ->
            if (step == JsonNull) "*" else (step as JsonPrimitive).content
        })
    }
}.distinct()
