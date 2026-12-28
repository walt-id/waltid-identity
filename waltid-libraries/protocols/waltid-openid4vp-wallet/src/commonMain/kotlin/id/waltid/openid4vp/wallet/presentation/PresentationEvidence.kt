package id.waltid.openid4vp.wallet.presentation

import id.walt.dcql.DcqlMatcher
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest

/** Request-scoped observation at the point where the final VP has been constructed and transmission can begin. */
fun interface PresentationEvidence {
    suspend fun prepared(request: ResolvedAuthorizationRequest, vpToken: String,
                         selection: Map<String, List<DcqlMatcher.DcqlMatchResult>>)
}
