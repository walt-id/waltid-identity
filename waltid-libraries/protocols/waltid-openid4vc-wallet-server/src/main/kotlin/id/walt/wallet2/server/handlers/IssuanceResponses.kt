package id.walt.wallet2.server.handlers

import id.walt.wallet2.handlers.CredentialIssuanceFailureReason
import id.walt.wallet2.handlers.CredentialIssuanceStage
import id.walt.wallet2.handlers.CredentialEndpointException
import id.walt.wallet2.handlers.FetchCredentialResult
import id.walt.wallet2.handlers.FetchCredentialsResult
import id.walt.wallet2.handlers.FetchCredentialRequest
import id.walt.wallet2.handlers.PollDeferredRequest
import id.walt.wallet2.handlers.CredentialHolderBinding
import id.walt.wallet2.handlers.PollDeferredResult
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.ReceiveCredentialResult
import id.walt.wallet2.handlers.ReceiveCredentialsResult
import id.walt.wallet2.handlers.CredentialReceiveException
import id.walt.wallet2.trust.IssuerNotTrustedException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

private val log = KotlinLogging.logger { }

/** Preserve committed progress in the response body even when a later target fails. */
suspend fun ApplicationCall.respondIssuanceResult(result: ReceiveCredentialResult) = respond(HttpStatusCode.OK, result)

suspend fun ApplicationCall.respondIssuanceResult(result: ReceiveCredentialsResult, legacy: Boolean = false) {
    if (legacy && result.failure == null) {
        val released = try { ReceiveCredentialResult(result) } catch (_: CredentialReceiveException) { null }
        if (released != null) respond(HttpStatusCode.OK, released)
        else respond(HttpStatusCode.Conflict, result)
        return
    }
    val failure = result.failure
    val status = when {
        failure == null -> HttpStatusCode.OK
        (result.credentialIds.isNotEmpty() || result.deferredCredentials.isNotEmpty() ||
            result.storageOutcome?.deferredCredentials?.isNotEmpty() == true) && !legacy -> HttpStatusCode.MultiStatus
        // The wallet refused the issuer: the request cannot succeed against it, unlike a failing issuer or trust source.
        failure.reason == CredentialIssuanceFailureReason.ISSUER_NOT_TRUSTED -> HttpStatusCode.UnprocessableEntity
        else -> when (failure.stage) {
            CredentialIssuanceStage.PROOF -> HttpStatusCode.UnprocessableEntity
            CredentialIssuanceStage.REQUEST, CredentialIssuanceStage.RESPONSE -> HttpStatusCode.BadGateway
            CredentialIssuanceStage.STORAGE, CredentialIssuanceStage.OBSERVER -> HttpStatusCode.InternalServerError
        }
    }
    respond(status, result)
}

/** Keep released success bodies for requests using only released fields. */
suspend fun ApplicationCall.respondFetchCredentialResult(result: FetchCredentialsResult, request: FetchCredentialRequest) {
    val legacy = request.proofs == null && request.credentialIdentifier == null &&
            request.holderBindings == listOf(CredentialHolderBinding()) &&
            request.tokenType.equals("Bearer", ignoreCase = true) && request.dpopKeyId == null
    if (legacy && result.deferredCredential == null && result.storageOutcome !is WalletIssuanceOutcome.Failed) {
        respond(HttpStatusCode.OK, FetchCredentialResult(result))
    } else {
        respond(if (legacy && result.deferredCredential != null) HttpStatusCode.Conflict
            else storageOutcomeStatus(result.storageOutcome, legacy), result)
    }
}

/** Wallet2 API policy: preserve structured issuer 4xx; leave other errors to existing handlers. */
suspend fun ApplicationCall.respondCredentialEndpointError(
    error: CredentialEndpointException,
) {
    val credentialError = error.credentialError
    if (error.statusCode !in 400..499 || credentialError == null) {
        throw error
    }
    respond(HttpStatusCode.fromValue(error.statusCode), credentialError)
}

/**
 * Body of an isolated fetch or deferred poll that the wallet's issuance trust stopped. No credentials from this
 * issuer response were stored, and the issuer was sent `credential_failure` if it advertises a notification endpoint
 * and returned a `notification_id`.
 */
@Serializable
data class IssuerTrustErrorResponse(
    val reason: CredentialIssuanceFailureReason,
    val message: String,
)

/**
 * Wallet2 API policy: a refused issuer is unprocessable (422). A trust source that is not linked, fails or gives
 * no answer is an upstream failure (502); its cause is logged, not returned.
 */
suspend fun ApplicationCall.respondIssuerNotTrusted(error: IssuerNotTrustedException) {
    if (error.trustSourceUnavailable) {
        log.warn(error) { "Issuance trust could not judge the credential issuer" }
        respond(HttpStatusCode.BadGateway, IssuerTrustErrorResponse(error.reason,
            "Issuer trust could not be established: the trust source is not configured, failed or gave no answer"))
    } else {
        respond(HttpStatusCode.UnprocessableEntity, IssuerTrustErrorResponse(error.reason,
            error.message ?: "The credential issuer is not trusted"))
    }
}

/** Preserve local recovery after an isolated deferred response was already received. */
suspend fun ApplicationCall.respondPollDeferredResult(result: PollDeferredResult, request: PollDeferredRequest) {
    val legacy = !request.proofRequired && request.credentialIdentifier == null &&
            request.holderBindings == listOf(CredentialHolderBinding()) &&
            request.tokenType.equals("Bearer", ignoreCase = true) && request.dpopKeyId == null
    if (legacy && result.pending == null && result.storageOutcome == null) {
        respond(HttpStatusCode.OK, ReceiveCredentialResult(result.credentialIds))
    } else {
        respond(if (legacy && result.pending != null) HttpStatusCode.Conflict
            else storageOutcomeStatus(result.storageOutcome, legacy), result)
    }
}

private fun storageOutcomeStatus(outcome: WalletIssuanceOutcome?, legacy: Boolean): HttpStatusCode {
    val failed = outcome as? WalletIssuanceOutcome.Failed ?: return HttpStatusCode.OK
    return if (!legacy && (failed.storedCredentialIds.isNotEmpty() || failed.deferredCredentials.isNotEmpty()))
        HttpStatusCode.MultiStatus else HttpStatusCode.InternalServerError
}
