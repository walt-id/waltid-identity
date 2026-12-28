package id.walt.trust.fetcher

import io.ktor.client.*
import kotlinx.coroutines.CancellationException

actual object SourceFetcher {

    actual var securityConfig: FetcherSecurityConfig = FetcherSecurityConfig()

    actual suspend fun fetch(url: String, config: FetcherSecurityConfig): FetchResult {
        val (validatedUrl, validationError) = SourceFetcherCommon.validateUrlBasic(url, config)
        if (validatedUrl == null) {
            return FetchResult(success = false, error = "URL validation failed: $validationError")
        }

        return try {
            HttpClient().use { client -> SourceFetcherCommon.get(client, validatedUrl.parsedUrl, config) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FetchResult(success = false, error = SourceFetcherCommon.errorText(e))
        }
    }

    actual fun detectFormat(contentType: String?, content: String): SourceFormat {
        return SourceFetcherCommon.detectSourceFormat(contentType, content)
    }
}
