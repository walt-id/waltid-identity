package id.walt.openid4vp.conformance.adapter

import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestResponse
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.PreviewPresentationRequest
import id.walt.wallet2.handlers.PreviewPresentationResult
import id.walt.wallet2.handlers.RejectPresentationRequest
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import id.waltid.openid4vp.wallet.DcApiWallet
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.OID4VPErrorCode
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.UnsignedRequestObjectPolicy
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.Url
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/** Optional local holder interaction. No request or preview handle is exposed to the prompt. */
class WalletHolderInteraction(
    private val wallet: Wallet,
    private val trust: ClientIdTrustConfiguration,
    private val prompt: HolderPrompt,
) {
    internal fun handlesHttp(module: String) = module == MISSING_NONCE || module == UNKNOWN_TRANSACTION

    /** Keep the original signed request in Wallet2. The stateless HTTP reject route would fetch it again. */
    internal suspend fun reviewHttp(created: CreateTestResponse, query: String): HttpWalletOutcome? {
        val request = Url(presentationUrl(query))
        val uri = request.parameters.getAll("request_uri")?.singleOrNull() ?: return null
        // Stock 5.3.4 creates these two paths under the current test's base URL (possibly a plan alias).
        val prefix = "${created.url}/requesturi/"
        if (request.parameters["request"] != null || !uri.startsWith(prefix) ||
            !uri.substring(prefix.length).matches(Regex("[a-zA-Z0-9]{64}"))) return null

        val preview = WalletPresentationHandler.previewPresentationWithTrust(
            wallet, PreviewPresentationRequest(request),
            transactionDataTypeRegistry = TransactionDataTypeRegistry(),
            clientIdTrustConfiguration = trust,
            unsignedRequestObjectPolicy = UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
        )
        var consumed = false
        try {
            if (preview !is PreviewPresentationResult.Invalid) return null
            val resolved = preview.resolvedAuthorizationRequest as? ResolvedAuthorizationRequest.AuthenticatedRequestObject
                ?: return null
            val auth = resolved.authorizationRequest
            if (auth.responseMode != OpenID4VPResponseMode.DIRECT_POST_JWT || auth.redirectUri != null ||
                !resolved.client.responseDestinationAuthenticated || resolved.client.boundResponseDestination != auth.responseUri ||
                auth.responseUri != "${created.url}/responseuri") return null

            val code = preview.error.code
            val matches = when (created.name) {
                MISSING_NONCE -> code == OID4VPErrorCode.INVALID_REQUEST && auth.nonce.isNullOrBlank()
                UNKNOWN_TRANSACTION -> code == OID4VPErrorCode.INVALID_TRANSACTION_DATA && !auth.transactionData.isNullOrEmpty()
                else -> false
            }
            if (!matches || !prompt.notifyVerifier(created.id, "direct_post.jwt", code)) return null
            currentCoroutineContext().ensureActive()
            consumed = true
            val result = WalletPresentationHandler.rejectPresentation(wallet, RejectPresentationRequest(preview.handle))
            return HttpWalletOutcome.Transmission(result)
        } finally {
            if (!consumed) withContext(NonCancellable) {
                WalletPresentationHandler.discardPreview(wallet, preview.handle)
            }
        }
    }

    /** The rejected object cannot supply any claims, including a return address. */
    internal suspend fun reviewRequestType(
        testId: String, failure: DcApiRequestObjectTypeException,
    ): DcApiWalletOutcome {
        val error = OID4VPErrorCode.INVALID_REQUEST
        if (!prompt.notifyVerifier(testId, "dc_api.jwt", error)) return DcApiWalletOutcome.HolderInteractionRequired
        currentCoroutineContext().ensureActive()
        return DcApiWalletOutcome.Fulfilled(DcApiWallet.buildErrorResponse(failure.protocol, error))
    }

    /** Only the SDK's complete discovery result can authorize asking about an unmet requirement. */
    internal suspend fun reviewDcApi(
        created: CreateTestResponse, outcome: DcApiWalletOutcome, protocol: String, data: JsonObject, origin: String,
    ): DcApiWalletOutcome {
        if (outcome != DcApiWalletOutcome.HolderInteractionRequired ||
            created.name !in setOf(MISSING_CLAIM, MISSING_CREDENTIAL)) return outcome

        // This SDK outcome carries no mode or preview handle. Check the same inline data, without any URI fetch.
        val resolved = DcApiWallet.resolveRequest(protocol, data, origin, trust)
        if (resolved.origin != origin || resolved.authorizationRequest.responseMode != OpenID4VPResponseMode.DC_API_JWT) return outcome
        val error = OID4VPErrorCode.ACCESS_DENIED
        if (!prompt.notifyVerifier(created.id, "dc_api.jwt", error)) return outcome
        currentCoroutineContext().ensureActive()
        val now = Clock.System.now().epochSeconds
        if (resolved.authorizationRequest.expiresAt?.let { now >= it } == true ||
            resolved.authorizationRequest.notBefore?.let { now < it } == true) return outcome
        return DcApiWalletOutcome.Fulfilled(DcApiWallet.buildErrorResponse(resolved.protocol, error))
    }

    private companion object {
        const val MISSING_NONCE = "oid4vp-1final-wallet-negative-test-missing-nonce"
        const val UNKNOWN_TRANSACTION = "oid4vp-1final-wallet-negative-test-unknown-transaction-data-type"
        const val MISSING_CLAIM = "oid4vp-1final-wallet-negative-test-claim-not-in-credential"
        const val MISSING_CREDENTIAL = "oid4vp-1final-wallet-negative-test-required-non-matching-credential"
    }
}
