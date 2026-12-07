package id.waltid.openid4vci.wallet.offer

import id.walt.openid4vci.offers.CredentialOffer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Resolves inline and referenced OpenID4VCI credential offers.
 *
 * @property httpClient Client configured to decode [CredentialOffer]. Keep request and response
 * logging disabled on this client. Both the reference and the returned offer can grant access.
 */
class CredentialOfferResolver(
    private val httpClient: HttpClient,
) {
    /**
     * Fetches the offer at [credentialOfferUri]. Failures identify the step and, when available,
     * the HTTP status. Transport and decoder exceptions can contain the offer and are omitted.
     *
     * @throws IllegalArgumentException if the reference is blank or malformed.
     * @throws CancellationException if the caller cancels discovery.
     * @throws Exception if fetching or decoding fails.
     */
    suspend fun resolveCredentialOfferUri(credentialOfferUri: String): CredentialOffer {
        require(credentialOfferUri.isNotBlank()) { "Credential offer URI cannot be blank" }
        val url = try {
            Url(credentialOfferUri)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid credential offer URI")
        }
        val response = try {
            httpClient.get(url) { expectSuccess = false }
        } catch (error: Exception) {
            failDiscovery(error, "Failed to fetch credential offer")
        }
        if (!response.status.isSuccess()) {
            throw Exception("Failed to fetch credential offer (HTTP ${response.status.value})")
        }
        return try {
            response.body<CredentialOffer>()
        } catch (error: Exception) {
            failDiscovery(error, "Failed to parse credential offer response")
        }
    }

    private suspend fun failDiscovery(error: Exception, message: String): Nothing {
        // A transport timeout can expire while the caller is still active.
        currentCoroutineContext().ensureActive()
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        throw Exception(message)
    }

    /**
     * Returns [credentialOffer] as supplied or fetches [credentialOfferUri] with [resolveCredentialOfferUri].
     *
     * @throws IllegalArgumentException unless exactly one input is supplied.
     */
    suspend fun resolveCredentialOffer(
        credentialOffer: CredentialOffer?,
        credentialOfferUri: String?,
    ): CredentialOffer = when {
        credentialOffer != null && credentialOfferUri != null ->
            throw IllegalArgumentException("Cannot provide both inline credential offer and URI")
        credentialOffer != null -> credentialOffer
        credentialOfferUri != null -> resolveCredentialOfferUri(credentialOfferUri)
        else -> throw IllegalArgumentException("Must provide either inline credential offer or URI")
    }
}
