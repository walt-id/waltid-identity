package id.walt.wallet2.handlers

import id.walt.crypto2.keys.Key as Crypto2Key
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata
import id.walt.openid4vci.proofs.Proofs
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.waltid.openid4vci.wallet.credential.CredentialEncryption
import id.waltid.openid4vci.wallet.credential.CredentialIssuanceTarget
import id.waltid.openid4vci.wallet.credential.CredentialRequestBuilder
import id.waltid.openid4vci.wallet.credential.PreparedCredentialRequest
import id.waltid.openid4vci.wallet.credential.acceptCredentialResponse
import id.waltid.openid4vci.wallet.credential.isApplicationJwt
import id.waltid.openid4vci.wallet.credential.validateCredentialResponse
import id.waltid.openid4vci.wallet.dpop.DPOP_HEADER
import id.waltid.openid4vci.wallet.dpop.DPOP_NONCE_ATTEMPTS
import id.waltid.openid4vci.wallet.dpop.DPOP_NONCE_HEADER
import id.waltid.openid4vci.wallet.dpop.USE_DPOP_NONCE
import id.waltid.openid4vci.wallet.nonce.NonceRequestBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.retry
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

internal data class CredentialEndpointExchange(
    val response: CredentialResponse,
    val responseDecryptionKey: Crypto2Key? = null,
)

/**
 * Fetches a credential with a freshly generated proof, retrying once only when the issuer
 * explicitly rejects that proof with the OID4VCI `invalid_nonce` error.
 *
 * Isolated fetch callers deliberately do not use this helper: they own the separate
 * request-nonce and sign-proof steps and therefore must handle [CredentialEndpointException]
 * themselves.
 */
internal suspend fun exchangeCredentialWithNonceRetry(
    request: FetchCredentialRequest,
    nonceEndpoint: String?,
    httpClient: HttpClient,
    buildProof: (suspend (String?) -> Proofs?)?,
    onProofGenerated: suspend () -> Unit = {},
    onNonceRejected: suspend () -> Unit = {},
    dpop: DpopRequestContext? = null,
    issuerMetadata: CredentialIssuerMetadata? = null,
    onStage: suspend (CredentialIssuanceStage) -> Unit = {},
): CredentialEndpointExchange {
    suspend fun fetchWithFreshProof(): CredentialEndpointExchange {
        val proofs = buildProof?.let {
            val nonce = requestProofNonce(httpClient, nonceEndpoint)
            onStage(CredentialIssuanceStage.PROOF)
            it(nonce)
        }
        onProofGenerated()
        return requestCredential(request.copy(proofs = proofs), httpClient, dpop, issuerMetadata, onStage)
    }

    return try {
        fetchWithFreshProof()
    } catch (error: CredentialEndpointException) {
        if (!error.isInvalidNonce || buildProof == null || nonceEndpoint == null) {
            throw error
        }
        onNonceRejected()
        log.info { "Credential issuer rejected the proof nonce; obtaining a fresh nonce and retrying once" }
        fetchWithFreshProof()
    }
}

internal suspend fun requestCredential(
    request: FetchCredentialRequest,
    httpClient: HttpClient,
    dpop: DpopRequestContext? = null,
    issuerMetadata: CredentialIssuerMetadata? = null,
    onStage: suspend (CredentialIssuanceStage) -> Unit = {},
): CredentialEndpointExchange {
    val credentialRequestJson = CredentialRequestBuilder.build(
        CredentialIssuanceTarget(request.credentialConfigurationId, request.credentialIdentifier), request.effectiveProofs?.jwt)
    val prepared = CredentialEncryption.prepare(credentialRequestJson, issuerMetadata)
    val response = httpClient.requestCredentialResponse(
        endpoint = request.credentialEndpoint.toString(),
        accessToken = request.accessToken,
        prepared = prepared,
        dpop = dpop,
        onStage = onStage,
    )
    return CredentialEndpointExchange(response, prepared.responseDecryptionKey)
}

internal suspend fun HttpClient.requestCredentialResponse(
    endpoint: String,
    accessToken: String,
    prepared: PreparedCredentialRequest,
    dpop: DpopRequestContext?,
    expectedTransactionId: String? = null,
    onStage: suspend (CredentialIssuanceStage) -> Unit = {},
): CredentialResponse {
    val scheme = if (dpop != null) "DPoP" else "Bearer"
    var dpopNonce: String? = dpop?.nonce

    repeat(DPOP_NONCE_ATTEMPTS) { attempt ->
        val proof = dpop?.let {
            onStage(CredentialIssuanceStage.PROOF)
            buildDpopProof(
                keyMaterial = it.keyMaterial,
                algorithms = it.algorithms,
                endpoint = endpoint,
                accessToken = accessToken,
                nonce = dpopNonce,
            )
        }
        onStage(CredentialIssuanceStage.REQUEST)
        val response = postCredential(endpoint, prepared, allowBearerRedirect = proof == null) {
            header(HttpHeaders.Authorization, "$scheme ${accessToken}")
            proof?.let { header(DPOP_HEADER, it) }
        }
        dpop?.nonce = response.headers[DPOP_NONCE_HEADER] ?: dpopNonce
        if (response.status.isSuccess()) {
            onStage(CredentialIssuanceStage.RESPONSE)
            val credentialResponse = response.readCredentialResponse(prepared.responseDecryptionKey)
            return credentialResponse.validateCredentialResponse(response.status.value, expectedTransactionId)
        }

        // Read the DPoP signals before the body: oauthErrorCode() consumes it.
        val suppliedNonce = response.headers[DPOP_NONCE_HEADER]
        val oauthError = response.oauthErrorCode()
        if (
            attempt == 0 &&
            proof != null &&
            response.status == HttpStatusCode.Unauthorized &&
            oauthError == USE_DPOP_NONCE &&
            !suppliedNonce.isNullOrBlank()
        ) {
            log.debug { "Credential endpoint demanded a DPoP nonce; retrying once with it" }
            dpopNonce = suppliedNonce
            return@repeat
        }

        // Retain draft-15 §9.3 pending responses accepted by the released polling API.
        if (expectedTransactionId != null && response.status == HttpStatusCode.BadRequest && oauthError == "issuance_pending") {
            onStage(CredentialIssuanceStage.RESPONSE)
            return endpointJson.decodeFromString<CredentialResponse>(response.bodyAsText())
                .validateLegacyDeferredPendingResponse(expectedTransactionId)
        }

        // try-catch rather than runCatching: the body read suspends, and runCatching would
        // swallow CancellationException.
        val credentialError = try {
            endpointJson.decodeFromString<CredentialError>(response.bodyAsText())
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        throw CredentialEndpointException(
            statusCode = response.status.value,
            credentialError = credentialError ?: when (response.status) {
                HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> oauthError?.let { CredentialError(it) }
                else -> null
            },
        )
    }
    error("DPoP nonce retry exhausted for the credential endpoint")
}

internal suspend fun HttpResponse.readCredentialResponse(decryptionKey: Crypto2Key?): CredentialResponse {
    if (decryptionKey == null) return body()
    require(contentType().isApplicationJwt()) { "Encrypted credential response must use application/jwt" }
    return endpointJson.decodeFromString(CredentialEncryption.decryptResponse(bodyAsText(), decryptionKey))
}

internal suspend fun requestProofNonce(
    httpClient: HttpClient,
    nonceEndpoint: String?,
): String? = nonceEndpoint?.let {
    NonceRequestBuilder(httpClient).requestNonce(it).cNonce
}

// Draft-15 §9.3: preserve the released polling contract, including its default interval.
internal fun CredentialResponse.validateLegacyDeferredPendingResponse(transactionId: String): CredentialResponse =
    copy(transactionId = this.transactionId ?: transactionId, interval = interval ?: 5)
        .validateCredentialResponse(HttpStatusCode.Accepted.value, transactionId)

/** Existing redirect handling for credential endpoint POSTs; nonce requests never use this path. */
private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

private val endpointJson = Json { ignoreUnknownKeys = true }

private val log = KotlinLogging.logger {}

// Even an injected redirect plugin configured for POST must yield to protocol decisions.
// The derived client shares the engine and post() buffers the response before it closes.
internal suspend fun HttpClient.postCredential(
    url: String,
    prepared: PreparedCredentialRequest,
    allowBearerRedirect: Boolean = false,
    block: HttpRequestBuilder.() -> Unit
): HttpResponse {
    suspend fun HttpClient.sendOnce(endpoint: String) = post(endpoint) {
        expectSuccess = false
        retry { noRetry() }
        block()
        if (prepared.contentType.isApplicationJwt()) acceptCredentialResponse()
        // Ktor retry settings do not cover OkHttp's own retries. A channel body is one-shot there.
        val bytes = prepared.body.encodeToByteArray()
        setBody(object : OutgoingContent.ReadChannelContent() {
            override val contentType = prepared.contentType
            override val contentLength = bytes.size.toLong()
            override fun readFrom() = ByteReadChannel(bytes)
        })
    }
    suspend fun send(endpoint: String) = if (pluginOrNull(HttpRedirect) == null) sendOnce(endpoint)
        else config { install(HttpRedirect) { checkHttpMethod = true } }.use { it.sendOnce(endpoint) }

    var response = send(url)
    if (allowBearerRedirect && response.status.value in REDIRECT_STATUS_CODES) {
        val location = response.headers[HttpHeaders.Location]
        if (location != null) {
            check(isSameOrigin(url, location)) {
                "Cross-origin redirect is not supported for wallet POST requests"
            }
            response = send(location)
        }
    }
    return response
}

private fun isSameOrigin(source: String, target: String): Boolean {
    val sourceUrl = Url(source)
    val targetUrl = Url(target)
    return sourceUrl.protocol == targetUrl.protocol &&
            sourceUrl.host == targetUrl.host &&
            sourceUrl.port == targetUrl.port
}
