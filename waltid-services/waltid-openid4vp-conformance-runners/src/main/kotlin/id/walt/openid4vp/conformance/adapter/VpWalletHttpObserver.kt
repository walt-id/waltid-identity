package id.walt.openid4vp.conformance.adapter

import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.conformance.adapter.HttpWalletOutcome.LocalRejection
import id.walt.openid4vp.conformance.config.ConformanceConfig
import id.walt.wallet2.handlers.PresentCredentialRequest
import id.waltid.openid4vp.wallet.ConflictingPresentationDestinationsException
import id.waltid.openid4vp.wallet.UnsafePresentationErrorResponseException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.InvalidTransactionDataException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.MissingNonceException
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2.WalletPresentResult
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.InvalidRequestObjectTypeException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.RequestObjectClientIdMismatchException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.ResponseDestinationMismatchException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.SignedAuthorizationRequestValidationException
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallFailed
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.util.AttributeKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val INVOCATION_HEADER = "X-Conformance-Wallet-Invocation"
internal fun presentationUrl(query: String) = "openid4vp://authorize?$query"

internal sealed interface HttpWalletOutcome {
    enum class LocalRejection : HttpWalletOutcome {
        INVALID_SIGNATURE, INVALID_TYPE, MISSING_TYPE, CLIENT_ID_MISMATCH, UNSUPPORTED_PREFIX, UNSIGNED_NOT_ALLOWED,
        MISSING_NONCE, INVALID_TRANSACTION_DATA, CONFLICTING_DESTINATIONS, DESTINATION_MISMATCH,
        REDIRECT_HOST_MISMATCH, OTHER
    }
    class Transmission(val result: WalletPresentResult) : HttpWalletOutcome
}

/**
 * Observe the in-process Wallet2 handler before HTTP serialization. Each handoff has a fresh
 * single-use ID and must reach Wallet2 as the same presentation request. Neither a response
 * header, an exception name in JSON nor a previous call can supply the product decision.
 */
class VpWalletHttpObserver(private val adapterPort: Int = ConformanceConfig.WALLET_ADAPTER_PORT) {
    internal class Invocation(val request: Url) {
        @Volatile
        var outcome: HttpWalletOutcome? = null
            private set

        fun returned(result: WalletPresentResult) {
            outcome = HttpWalletOutcome.Transmission(result)
        }

        fun failed(cause: Throwable) {
            // Only explicit request validation failures qualify. A missing trust source, bad input
            // to the HTTP API, generic IllegalArgumentException or storage error says nothing here.
            outcome = when (cause) {
                is MissingNonceException -> LocalRejection.MISSING_NONCE
                is InvalidTransactionDataException -> LocalRejection.INVALID_TRANSACTION_DATA
                is ConflictingPresentationDestinationsException -> LocalRejection.CONFLICTING_DESTINATIONS
                is ResponseDestinationMismatchException -> LocalRejection.DESTINATION_MISMATCH
                is InvalidRequestObjectTypeException ->
                    if (cause.missing) LocalRejection.MISSING_TYPE else LocalRejection.INVALID_TYPE
                is RequestObjectClientIdMismatchException -> LocalRejection.CLIENT_ID_MISMATCH
                is UnsafePresentationErrorResponseException -> LocalRejection.OTHER
                is UnsignedAuthorizationRequestNotAllowedException -> LocalRejection.UNSIGNED_NOT_ALLOWED
                is SignedAuthorizationRequestValidationException -> when (cause.clientIdError) {
                    ClientIdError.InvalidSignature -> LocalRejection.INVALID_SIGNATURE
                    is ClientIdError.UnsupportedPrefix -> LocalRejection.UNSUPPORTED_PREFIX
                    is ClientIdError.RedirectUriHostMismatch -> LocalRejection.REDIRECT_HOST_MISMATCH
                    ClientIdError.InvalidJws, ClientIdError.X509HashMismatch, ClientIdError.DoesNotSupportSignature ->
                        LocalRejection.OTHER
                    else -> null
                }
                else -> null
            }
        }
    }

    private val pending = ConcurrentHashMap<String, Invocation>()
    private val active = AttributeKey<Invocation>("VP wallet invocation")

    internal fun receive(id: String, request: PresentCredentialRequest): Invocation? =
        pending.remove(id)?.takeIf { request == PresentCredentialRequest(it.request) }

    internal val plugin = createApplicationPlugin("ObserveVpWallet") {
        onCallReceive { call, body ->
            val id = call.request.headers[INVOCATION_HEADER] ?: return@onCallReceive
            if (body is PresentCredentialRequest) {
                receive(id, body)?.let { call.attributes.put(active, it) }
            }
        }
        // ContentNegotiation is already installed in the service. Its Transform phase serializes
        // the result before an onCallRespond hook would see it.
        application.sendPipeline.intercept(ApplicationSendPipeline.Before) { body ->
            if (body is WalletPresentResult) context.attributes.getOrNull(active)?.returned(body)
        }
        on(CallFailed) { call, cause -> call.attributes.getOrNull(active)?.failed(cause) }
    }

    internal suspend fun deliver(client: HttpClient, requestUrl: String): HttpWalletOutcome? {
        val id = UUID.randomUUID().toString()
        val query = Url(requestUrl).encodedQuery
        val invocation = Invocation(Url(presentationUrl(query)))
        pending[id] = invocation
        try {
            // The public endpoint may be a tunnel. Pass the unchanged query over loopback so
            // the private correlation ID never leaves this process's two local HTTP servers.
            val endpoint = VpWalletConformanceAdapter.loopbackEndpoint(adapterPort)
            val response = client.get("$endpoint?$query") { header(INVOCATION_HEADER, id) }
            println("   Wallet (via adapter) responded: HTTP ${response.status.value}")
            val body = response.bodyAsText()
            return when (val outcome = invocation.outcome) {
                is LocalRejection -> outcome.takeIf { response.status == HttpStatusCode.BadRequest }
                is HttpWalletOutcome.Transmission -> outcome.takeIf {
                    response.status == HttpStatusCode.OK && runCatching {
                        val document = Json.parseToJsonElement(body).jsonObject
                        document["transmission_success"] == JsonPrimitive(it.result.transmissionSuccess) &&
                            Json.decodeFromJsonElement<WalletPresentResult>(document) == it.result
                    }.getOrDefault(false)
                }
                null -> null
            }
        } finally {
            pending.remove(id)
        }
    }
}
