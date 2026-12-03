package id.waltid.openid4vci.wallet.offer

import id.walt.openid4vci.offers.CredentialOffer
import id.waltid.openid4vci.wallet.DiscoveryFailure
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

private val log = KotlinLogging.logger {}

/**
 * Resolves credential offer URIs by fetching them via HTTP.
 * Implements §4.2 of OpenID4VCI 1.0 specification (Credential Offer Endpoint).
 * 
 * @property httpClient The HTTP client to use for fetching offers
 */
class CredentialOfferResolver(
    private val httpClient: HttpClient,
) {

    /**
     * Resolves a credential offer URI to a CredentialOffer object
     * 
     * @param credentialOfferUri The URI to fetch the credential offer from
     * @return The resolved CredentialOffer
     * @throws IllegalArgumentException if URI is invalid
     * @throws Exception if HTTP request fails or response is invalid
     */
    suspend fun resolveCredentialOfferUri(credentialOfferUri: String): CredentialOffer {
        require(credentialOfferUri.isNotBlank()) { "Credential offer URI cannot be blank" }

        log.info { "Resolving credential offer from URI" }
        val url = try {
            Url(credentialOfferUri)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid credential offer URI", e)
        }

        val response: HttpResponse = try {
            httpClient.get(url) { expectSuccess = false }
        } catch (e: Exception) {
            throw DiscoveryFailure.request(e).exception("Failed to fetch credential offer from URI")
        }
        if (!response.status.isSuccess()) {
            throw DiscoveryFailure.Http(response).exception("Failed to fetch credential offer. HTTP ${response.status.value}")
        }

        return try {
            response.body<CredentialOffer>()
        } catch (e: Exception) {
            throw DiscoveryFailure.content(e).exception("Failed to read credential offer response")
        }
    }

    /**
     * Resolves a credential offer from either inline data or URI reference
     * 
     * @param credentialOffer The inline credential offer (if present)
     * @param credentialOfferUri The credential offer URI (if present)
     * @return The resolved CredentialOffer
     * @throws IllegalArgumentException if both parameters are null or both are provided
     */
    suspend fun resolveCredentialOffer(
        credentialOffer: CredentialOffer?,
        credentialOfferUri: String?,
    ): CredentialOffer {
        log.trace { "Resolving credential offer - Inline: ${credentialOffer != null}, URI: ${credentialOfferUri != null}" }
        
        return when {
            credentialOffer != null && credentialOfferUri == null -> {
                log.info { "Using inline credential offer" }
                log.trace { "Inline offer credentials: ${credentialOffer.credentialConfigurationIds.size}" }
                credentialOffer
            }

            credentialOffer == null && credentialOfferUri != null -> {
                log.info { "Resolving credential offer from URI reference" }
                resolveCredentialOfferUri(credentialOfferUri)
            }

            credentialOffer != null && credentialOfferUri != null -> {
                log.error { "Invalid credential offer request: both inline offer and URI provided" }
                throw IllegalArgumentException("Cannot provide both inline credential offer and URI")
            }

            else -> {
                log.error { "Invalid credential offer request: neither inline offer nor URI provided" }
                throw IllegalArgumentException("Must provide either inline credential offer or URI")
            }
        }
    }
}
