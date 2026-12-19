package id.walt.webdatafetching

import id.walt.webdatafetching.config.RequestConfiguration
import id.walt.webdatafetching.ssrf.directHttpClient
import id.walt.webdatafetching.ssrf.installPrivateNetworkGuard
import id.walt.webdatafetching.utils.UrlUtils
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.*
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException

private val UrlPolicyRevision = AttributeKey<() -> String>("WebDataFetcherUrlPolicyRevision")

/** Identifies the URL rules that apply to managed requests, for consumers that cache their responses. */
val HttpClient.webDataUrlPolicyRevision: String?
    get() = attributes.getOrNull(UrlPolicyRevision)?.invoke()

class WebDataFetcher private constructor(
    private val id: String,
    private val defaultConfiguration: WebDataFetchingConfiguration?,
    clientOverride: HttpClient?,
    private val directConnection: Boolean = WebDataFetcherId.entries.any { it.name == id && it.directConnection },
) : AutoCloseable {

    constructor(id: String, defaultConfiguration: WebDataFetchingConfiguration? = null) : this(
        id = id,
        defaultConfiguration = defaultConfiguration,
        clientOverride = null,
    )

    constructor(id: WebDataFetcherId, defaultConfiguration: WebDataFetchingConfiguration? = null) : this(
        id = id.name,
        defaultConfiguration = defaultConfiguration
    )

    val dataFetcherConfiguration = WebDataFetcherManager.getConfigurationForId(id, defaultConfiguration)

    val httpClient = clientOverride ?: buildHttpClient()

    private fun buildHttpClient(): HttpClient {
        val configure: HttpClientConfig<*>.() -> Unit = {
            // Ktor wire logging includes the entire URL and redirect Location, even at HEADERS.
            val configuration = if (directConnection) {
                dataFetcherConfiguration.copy(logging = dataFetcherConfiguration.logging.copy(enable = false))
            } else {
                dataFetcherConfiguration
            }
            configuration.applyConfigurationToHttpClient(this)
            install(UrlPolicyRevision.name) {
                attributes.put(UrlPolicyRevision) { urlPolicyRevision }
            }
            installPrivateNetworkGuard(directConnection, ::currentUrlPolicy)
            install(ContentNegotiation) { json() }
        }
        return if (directConnection) {
            dataFetcherConfiguration.directHttpClient(id, configure)
        } else {
            dataFetcherConfiguration.http.engineCreator().getHttpClient(configure)
        }
    }

    @PublishedApi
    internal val urlPolicyRevision: String get() = WebDataFetcherManager.urlPolicyRevision(id)

    private fun currentUrlPolicy() = WebDataFetcherManager.getConfigurationForId(id, defaultConfiguration).url

    @PublishedApi
    internal fun requireUrlAllowed(url: Url) {
        currentUrlPolicy()?.requireUrlAllowed(url)
    }

    companion object {
        /** Opt a custom fetcher ID into the same transport policy as status and issuer-key retrieval. */
        fun direct(id: String, defaultConfiguration: WebDataFetchingConfiguration? = null): WebDataFetcher =
            WebDataFetcher(id, defaultConfiguration, clientOverride = null, directConnection = true)

        /**
         * Build a [WebDataFetcher] backed by a caller-provided [HttpClient] instead of one created
         * from the configured engine. Use this only when you need engine-specific configuration the
         * [WebDataFetchingConfiguration] cannot express (e.g. a custom TLS trust manager in tests).
         * The caller is responsible for content negotiation and the engine's cache policy.
         * Clients carrying sensitive wallet data must disable automatic response caching;
         * on Darwin, configure the session with `URLCache = null`.
         */
        fun wrapping(
            client: HttpClient,
            id: String,
            defaultConfiguration: WebDataFetchingConfiguration? = null,
        ): WebDataFetcher = WebDataFetcher(id = id, defaultConfiguration = defaultConfiguration, clientOverride = client)
    }

    val cache = dataFetcherConfiguration.cache?.buildCache<WebDataFetchingResult<*>>()

    /**
     * Fetch data from a remote URL
     */
    suspend inline fun <reified Res : Any> fetch(urlString: String): WebDataFetchingResult<Res> = fetch<Res>(UrlUtils.parseUrl(urlString))

    /**
     * Fetch data from a remote URL
     */
    suspend inline fun <reified Res : Any> fetch(
        url: Url,
        useCache: Boolean = true,
        customRequestConfig: RequestConfiguration? = null,
        customRequest: HttpRequestBuilder.() -> Unit = {}
    ): WebDataFetchingResult<Res> {
        // Redirect destinations can have separate URL rules. Only reuse a response obtained
        // under the same URL policy revision, even when the original URL is still allowed.
        val cacheId = if (useCache && cache != null) {
            "$urlPolicyRevision#${customRequestConfig?.getCacheId()}#$url#${Res::class.simpleName}"
        } else ""

        requireUrlAllowed(url)

        val cachedValue = if (useCache) cache?.get(cacheId) else null

        if (cachedValue != null) {
            @Suppress("UNCHECKED_CAST")
            return cachedValue as WebDataFetchingResult<Res>
        }

        val defaultRequestConfig = dataFetcherConfiguration.request

        val httpResponseResult = runCatching {
            httpClient.request(url) {
                defaultRequestConfig?.applyConfiguration(this)
                customRequestConfig?.applyConfiguration(this)
                customRequest(this)
            }
        }

        val httpResponse = httpResponseResult.getOrElse { ex ->
            if (ex is CancellationException) throw ex
            throw DataFetchingException("Could not send request to: $url (${ex.message ?: "unknown error"})", ex)
        }

        if (defaultRequestConfig?.expectSuccess == true && !httpResponse.status.isSuccess()) {
            throw DataFetchingException("Response to http request was not successful, but success was expected", null)
        }

        val parsedResponse: Res = if (httpResponse.contentType()?.match(ContentType.Text.Plain) == true) {
            val body = httpResponse.bodyAsText()
            if (Res::class == String::class) {
                @Suppress("UNCHECKED_CAST")
                body as Res
            } else {
                runCatching {
                    dataFetcherConfiguration.decoding.json.decodeFromString<Res>(body)
                }.getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    throw DataFetchingException(
                        // The body is not included: the URL is often caller-supplied, and this message can reach
                        // client-facing errors and logs.
                        "Server answered request with non-/invalid JSON (to request to $url)",
                        cause = ex,
                    )
                }
            }
        } else {
            runCatching {
                httpResponse.body<Res>()
            }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                throw DataFetchingException("Failed to deserialize response from: $url", ex)
            }
        }

        val result = WebDataFetchingResult(
            body = parsedResponse,
            success = httpResponse.status.isSuccess(),
            status = httpResponse.status.value
        )

        if (useCache) {
            cache?.put(cacheId, result.copy(cached = true))
        }

        return result
    }

    /**
     * Raw fetching: Does not use certain WebDataFetcher features
     * Does not use:
     * - Caching
     * - Response deserialization
     */
    suspend inline fun rawFetch(url: Url, customRequest: HttpRequestBuilder.() -> Unit = {}): HttpResponse {
        requireUrlAllowed(url)
        val requestConfig = dataFetcherConfiguration.request

        val httpResponse = httpClient.request(url) {
            requestConfig?.applyConfiguration(this)
            customRequest(this)
        }

        if (dataFetcherConfiguration.request?.expectSuccess == true) {
            if (!httpResponse.status.isSuccess()) {
                // TODO: More detailed error message
                throw DataFetchingException("Response to http request was not successful, but success was expected", null)
            }
        }

        return httpResponse
    }

    suspend inline fun rawFetch(urlString: String): HttpResponse = rawFetch(UrlUtils.parseUrl(urlString))

    suspend inline fun rawFetch(urlString: String, customRequest: HttpRequestBuilder.() -> Unit): HttpResponse =
        rawFetch(UrlUtils.parseUrl(urlString), customRequest)

    /**
     * Send data to a remote URL
     */
    suspend inline fun <reified Req : Any, reified Res : Any> send(url: Url, req: Req, customRequestConfig: RequestConfiguration? = null) = fetch<Res>(url, useCache = false, customRequestConfig = customRequestConfig) {
        if (dataFetcherConfiguration.request?.method == null) {
            method = HttpMethod.Post
        }

        if (req !is String) {
            header(HttpHeaders.ContentType, ContentType.Application.Json)
        }
        setBody(req)
    }

    /**
     * Send data to a remote URL
     */
    suspend inline fun <reified Req : Any, reified Res : Any> send(urlString: String, req: Req, customRequestConfig: RequestConfiguration? = null) =
        send<Req, Res>(UrlUtils.parseUrl(urlString), req, customRequestConfig)

    suspend fun sendForm(url: String, parameters: Parameters, customRequest: HttpRequestBuilder.() -> Unit = {}): HttpResponse {
        requireUrlAllowed(UrlUtils.parseUrl(url))
        val requestConfig = dataFetcherConfiguration.request

        val httpResponse = httpClient.request(url) {
            method = HttpMethod.Post
            val form = FormDataContent(parameters)
            setBody(if (id == WebDataFetcherId.OPENID4VP_WALLET_POST_TOKEN.name) WalletResponseBody(form) else form)
            requestConfig?.applyConfiguration(this)
            customRequest(this)
        }

        if (dataFetcherConfiguration.request?.expectSuccess == true) {
            if (!httpResponse.status.isSuccess()) {
                // TODO: More detailed error message
                throw DataFetchingException("Response to http request was not successful, but success was expected", null)
            }
        }

        return httpResponse
    }

    override fun close() {
        httpClient.close()
    }

}

// Ktor maps channel bodies to one-shot requests in OkHttp. A byte-array form can be replayed
// on a 503 with Retry-After: 0 even when Ktor's retry plugin is absent.
private class WalletResponseBody(form: FormDataContent) : OutgoingContent.ReadChannelContent() {
    override val contentType = form.contentType
    override val contentLength = form.contentLength
    private val content = ByteReadChannel(form.bytes())

    override fun readFrom() = content
}
