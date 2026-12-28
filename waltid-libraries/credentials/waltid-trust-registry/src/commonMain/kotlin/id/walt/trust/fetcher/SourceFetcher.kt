package id.walt.trust.fetcher

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.charset
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.charsets.decode
import io.ktor.utils.io.readBuffer

/**
 * Configuration for URL validation to prevent SSRF attacks.
 */
data class FetcherSecurityConfig(
    /**
     * If non-empty, only URLs with hostnames in this list are allowed.
     * Use this for strict allow-listing of trusted trust list providers.
     */
    val allowedHosts: Set<String> = emptySet(),

    /**
     * Block requests to private/internal IP ranges (10.x, 172.16-31.x, 192.168.x, IPv6 ULA).
     * Enabled by default to prevent SSRF attacks. On the JVM, the deployment's
     * `PrivateNetworkGuardSettings` (`network-fetch-guard.conf`) can still allow them.
     */
    val blockPrivateIPs: Boolean = true,

    /**
     * Block requests to link-local addresses (169.254.x.x) including cloud metadata endpoints.
     * Enabled by default to prevent SSRF attacks against cloud metadata services.
     */
    val blockLinkLocal: Boolean = true,

    /**
     * Block requests to loopback addresses (127.x.x.x, ::1) and the unspecified addresses
     * (0.0.0.0, ::), which reach the local host on Linux.
     * Enabled by default to prevent SSRF attacks against localhost services. On the JVM, the
     * deployment's `PrivateNetworkGuardSettings` can still allow loopback, never the unspecified addresses.
     */
    val blockLoopback: Boolean = true,

    /**
     * Allowed URL schemes. Defaults to HTTPS and HTTP for trust lists.
     */
    val allowedSchemes: Set<String> = setOf("https", "http"),

    /**
     * The largest response body accepted, in bytes after any transfer decoding. A larger one fails the fetch before it
     * is read in full, also when the response does not declare its size.
     */
    val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES
) {
    init {
        require(maxResponseBytes in 1..<Int.MAX_VALUE) { "maxResponseBytes must be between 1 and ${Int.MAX_VALUE - 1}" }
    }

    companion object {
        /** 16 MiB. A caller that fetches a larger list passes a higher [maxResponseBytes]. */
        const val DEFAULT_MAX_RESPONSE_BYTES: Long = 16L * 1024 * 1024
    }
}

data class FetchResult(
    val success: Boolean,
    val content: String? = null,
    val contentType: String? = null,
    val statusCode: Int? = null,
    val error: String? = null
)

enum class SourceFormat { JSON, XML, UNKNOWN }

internal data class BasicValidatedUrl(
    val parsedUrl: Url,
    val normalizedHost: String,
)

internal object SourceFetcherCommon {
    fun detectSourceFormat(contentType: String?, content: String): SourceFormat {
        contentType?.let {
            if ("json" in it.lowercase()) return SourceFormat.JSON
            if ("xml" in it.lowercase()) return SourceFormat.XML
        }
        val trimmed = content.trimStart()
        return when {
            trimmed.startsWith("{") || trimmed.startsWith("[") -> SourceFormat.JSON
            trimmed.startsWith("<?xml") || trimmed.startsWith("<") -> SourceFormat.XML
            else -> SourceFormat.UNKNOWN
        }
    }

    fun validateUrlBasic(
        url: String,
        config: FetcherSecurityConfig,
    ): Pair<BasicValidatedUrl?, String?> {
        val parsedUrl = try {
            Url(url)
        } catch (e: Exception) {
            return null to "Invalid URL format: ${errorText(e)}"
        }

        val scheme = parsedUrl.protocol.name.lowercase()
        if (scheme !in config.allowedSchemes) {
            return null to "Scheme '$scheme' not allowed. Allowed: ${config.allowedSchemes}"
        }

        val host = parsedUrl.host.lowercase()
        if (host.isBlank()) {
            return null to "No host specified in URL"
        }

        val allowedHosts = config.allowedHosts.map { it.lowercase() }.toSet()
        if (allowedHosts.isNotEmpty() && host !in allowedHosts) {
            return null to "Host '$host' not in allowed hosts list"
        }

        return BasicValidatedUrl(parsedUrl = parsedUrl, normalizedHost = host) to null
    }

    /**
     * GETs [url] with [client] and reads at most [FetcherSecurityConfig.maxResponseBytes] of the body, streaming it so
     * that a larger one is never buffered whole. Exceptions are left to the platform caller.
     */
    suspend fun get(client: HttpClient, url: Url, config: FetcherSecurityConfig): FetchResult =
        client.prepareGet(url).execute { response ->
            if (!response.status.isSuccess()) {
                return@execute FetchResult(
                    success = false,
                    statusCode = response.status.value,
                    error = "HTTP ${response.status.value}: ${response.status.description}"
                )
            }
            val content = response.readTextAtMost(config.maxResponseBytes)
                ?: return@execute FetchResult(
                    success = false,
                    statusCode = response.status.value,
                    error = "Response exceeds the maximum size of ${config.maxResponseBytes} bytes"
                )
            FetchResult(
                success = true,
                content = content,
                contentType = response.contentType()?.toString(),
                statusCode = response.status.value
            )
        }

    /** The text of an exception, for a [FetchResult] error: Ktor and HTTP engines can quote the requested URL. */
    fun errorText(e: Throwable): String = SourceUrlRedaction.redactUrlsIn(e.message ?: e::class.simpleName ?: "Unknown error")

    /** The body decoded as [bodyAsText] would, or null when it has more than [maxBytes] bytes. */
    private suspend fun HttpResponse.readTextAtMost(maxBytes: Long): String? {
        val declared = contentLength()
        if (declared != null && declared > maxBytes) return null
        val body = bodyAsChannel().readBuffer(maxBytes + 1)
        if (body.size > maxBytes) {
            body.clear()
            return null
        }
        return (charset() ?: Charsets.UTF_8).newDecoder().decode(body)
    }
}

/**
 * Fetches trust source documents from remote URLs with SSRF protection.
 *
 * The JVM implementation uses OkHttp with a custom DNS resolver for DNS-pinning
 * to prevent DNS rebinding attacks. Other platforms should provide their own
 * platform-appropriate implementation.
 */
expect object SourceFetcher {
    var securityConfig: FetcherSecurityConfig

    suspend fun fetch(url: String, config: FetcherSecurityConfig = securityConfig): FetchResult

    fun detectFormat(contentType: String?, content: String): SourceFormat
}
