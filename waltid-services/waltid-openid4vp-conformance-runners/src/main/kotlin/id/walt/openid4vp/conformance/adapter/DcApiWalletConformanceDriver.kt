package id.walt.openid4vp.conformance.adapter

import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.conformance.testplans.http.asConformanceFailure
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.PresentationCredentialSelection
import id.walt.wallet2.handlers.PreviewDcApiPresentationOutcome
import id.walt.wallet2.handlers.PreviewDcApiPresentationRequest
import id.walt.wallet2.handlers.SubmitDcApiPresentationRequest
import id.walt.wallet2.handlers.WalletPresentationHandler
import id.waltid.openid4vp.wallet.DcApiCredentialResponse
import id.waltid.openid4vp.wallet.DcApiOriginMismatchException
import id.waltid.openid4vp.wallet.DcApiRequestObjectTypeException
import id.waltid.openid4vp.wallet.DcApiRequestProtocol
import id.waltid.openid4vp.wallet.UnsupportedDcApiProtocolException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.InvalidRequestObjectTypeException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.SignedAuthorizationRequestValidationException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException
import kotlinx.serialization.json.JsonObject

sealed interface DcApiWalletOutcome {
    data object LocalAbort : DcApiWalletOutcome
    data object HolderInteractionRequired : DcApiWalletOutcome
    data object UnresolvedPreview : DcApiWalletOutcome
    class Fulfilled(val response: DcApiCredentialResponse) : DcApiWalletOutcome
}

/**
 * Runs the real Wallet2 DC API request/presentation handlers behind a simulated platform boundary.
 * The caller origin comes from the harness's suite configuration, never from the request payload.
 * This is SDK protocol evidence; it does not exercise a browser, OS picker or wallet UI.
 */
class DcApiWalletConformanceDriver(
    private val wallet: Wallet,
    private val trust: ClientIdTrustConfiguration,
    // Fixture-only opt-in for request errors independent of the wallet's contents. No consent is simulated.
    private val reportFixtureRequestErrors: Boolean = false,
) {
    private val transactionTypes = TransactionDataTypeRegistry()

    suspend fun present(protocol: String, data: JsonObject, origin: String): DcApiWalletOutcome {
        val preview = try {
            val outcome = WalletPresentationHandler.previewDcApiPresentationOutcome(
                wallet, PreviewDcApiPresentationRequest(protocol, data, origin),
                transactionDataTypeRegistry = transactionTypes,
                clientIdTrustConfiguration = trust,
            )
            when (outcome) {
                is PreviewDcApiPresentationOutcome.Ready -> outcome.preview
                PreviewDcApiPresentationOutcome.HolderInteractionRequired -> return DcApiWalletOutcome.HolderInteractionRequired
                is PreviewDcApiPresentationOutcome.RequestError -> {
                    if (!reportFixtureRequestErrors) return DcApiWalletOutcome.UnresolvedPreview
                    check(outcome.response.protocol == protocol && outcome.origin == origin)
                    check(outcome.responseMode == OpenID4VPResponseMode.DC_API_JWT)
                    return DcApiWalletOutcome.Fulfilled(outcome.response)
                }
            }
        } catch (e: UnsupportedDcApiProtocolException) {
            throw e
        } catch (e: DcApiRequestObjectTypeException) {
            // Only the platform relay can identify the original interaction.
            throw e
        } catch (_: InvalidRequestObjectTypeException) {
            // A malformed Request Object does not establish a trusted return channel.
            return DcApiWalletOutcome.UnresolvedPreview
        } catch (e: IllegalArgumentException) {
            // Only request authentication during signed preview can establish this local abort.
            // Ambiguous selection and storage failures may also throw generic exceptions.
            val signed = protocol == DcApiRequestProtocol.OPENID4VP_V1_SIGNED.value ||
                protocol == DcApiRequestProtocol.OPENID4VP_V1_MULTISIGNED.value
            if (signed && e.isAuthenticationRefusal()) {
                return DcApiWalletOutcome.LocalAbort
            }
            // Plain require() failures do not identify a protocol response or a user decision.
            if (e::class == IllegalArgumentException::class) return DcApiWalletOutcome.UnresolvedPreview
            throw e.asConformanceFailure("Wallet2 DC API preview failed")
        }
        val resolved = preview.resolvedRequest
        check(resolved.protocol.value == protocol && resolved.origin == origin)
        check(resolved.authorizationRequest.responseMode == OpenID4VPResponseMode.DC_API_JWT)
        // The SDK exercise only selects provisioned test credentials. It has no consent UI.
        check(preview.transactionData.isEmpty()) { "DC API transaction requires user interaction" }
        val available = preview.credentialOptions.groupBy { it.queryId }
        val requiredQueries = preview.credentialRequirements.flatMap { requirement ->
            requirement.options.firstOrNull { option -> option.all { it in available } }
                ?: error("Wallet preview has no satisfiable credential alternative")
        }.toSet()
        val selected = requiredQueries.ifEmpty { setOf(available.keys.first()) }.map { queryId ->
            PresentationCredentialSelection(queryId, available.getValue(queryId).first().credentialId)
        }
        val response = WalletPresentationHandler.submitDcApiPresentation(
            wallet, SubmitDcApiPresentationRequest(preview.requestId, selected),
            transactionDataTypeRegistry = transactionTypes,
        )
        return DcApiWalletOutcome.Fulfilled(response)
    }

    private fun IllegalArgumentException.isAuthenticationRefusal(): Boolean = when (this) {
        is UnsignedAuthorizationRequestNotAllowedException, is DcApiOriginMismatchException -> true
        is SignedAuthorizationRequestValidationException -> when (clientIdError) {
            ClientIdError.InvalidSignature, ClientIdError.InvalidJws, ClientIdError.X509HashMismatch,
            ClientIdError.DoesNotSupportSignature, is ClientIdError.UnsupportedPrefix -> true
            else -> false
        }
        else -> false
    }
}
