package id.waltid.openid4vci.wallet.offer

import id.walt.openid4vci.offers.CROSS_DEVICE_CREDENTIAL_OFFER_URL
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.offers.CredentialOfferRequest
import io.ktor.http.*
import kotlinx.serialization.json.Json

/**
 * Parser for OpenID4VCI credential offer URLs.
 * Implements §4.1 of OpenID4VCI 1.0 specification.
 * Parser exceptions can include the original offer in their causes. Keep them private.
 */
object CredentialOfferParser {

    private const val CREDENTIAL_OFFER = "credential_offer"
    private const val CREDENTIAL_OFFER_URI = "credential_offer_uri"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    /**
     * Parses a credential offer URL (openid-credential-offer://)
     * 
     * @param offerUrl The credential offer URL string
     * @return CredentialOfferRequest containing either inline offer or URI reference
     * @throws IllegalArgumentException if URL is malformed
     */
    fun parseCredentialOfferUrl(offerUrl: String): CredentialOfferRequest {
        require(offerUrl.isNotBlank()) { "Offer URL cannot be blank" }

        // Parse the URL
        val url = try {
            Url(offerUrl)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid credential offer URL", e)
        }

        // Validate scheme
        require(url.protocol.name.equals(CROSS_DEVICE_CREDENTIAL_OFFER_URL.removeSuffix("://"), ignoreCase = true)) {
            "Invalid credential offer URL scheme. Expected: $CROSS_DEVICE_CREDENTIAL_OFFER_URL"
        }

        return extractOfferRequest(url.parameters)
    }

    /**
     * Extracts credential offer from URL query parameters directly
     * Useful for parsing offers from HTTP URLs (e.g., same-device flow)
     * 
     * @param url The URL containing credential offer parameters
     * @return CredentialOfferRequest
     */
    fun parseFromQueryParams(url: String): CredentialOfferRequest {
        val parsedUrl = Url(url)
        return extractOfferRequest(parsedUrl.parameters)
    }

    /**
     * Extracts the credential offer from query parameters, enforcing OpenID4VCI 1.0 §4.1:
     * exactly one of `credential_offer` or `credential_offer_uri`, each at most once.
     * Ambiguous offers are rejected instead of silently preferring one parameter.
     */
    private fun extractOfferRequest(parameters: Parameters): CredentialOfferRequest {
        val inlineOffers = parameters.getAll(CREDENTIAL_OFFER).orEmpty()
        val offerUris = parameters.getAll(CREDENTIAL_OFFER_URI).orEmpty()

        require(inlineOffers.size <= 1 && offerUris.size <= 1) {
            "Malformed credential offer: '$CREDENTIAL_OFFER' and '$CREDENTIAL_OFFER_URI' must each appear at most once"
        }
        require(inlineOffers.isEmpty() || offerUris.isEmpty()) {
            "Malformed credential offer: '$CREDENTIAL_OFFER' and '$CREDENTIAL_OFFER_URI' must not both be present"
        }

        inlineOffers.singleOrNull()?.let { rawOffer ->
            val credentialOffer = try {
                json.decodeFromString<CredentialOffer>(rawOffer)
            } catch (e: Exception) {
                throw IllegalArgumentException("Failed to parse inline credential offer", e)
            }
            return CredentialOfferRequest(credentialOffer = credentialOffer, credentialOfferUri = null)
        }

        offerUris.singleOrNull()?.let { credentialOfferUri ->
            try {
                Url(credentialOfferUri)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid $CREDENTIAL_OFFER_URI", e)
            }
            return CredentialOfferRequest(credentialOffer = null, credentialOfferUri = credentialOfferUri)
        }

        throw IllegalArgumentException("Credential offer URL must contain either '$CREDENTIAL_OFFER' or '$CREDENTIAL_OFFER_URI' parameter")
    }

    /**
     * Checks if a URL is a valid credential offer URL
     * 
     * @param url The URL to check
     * @return true if the URL is a valid credential offer URL
     */
    fun isCredentialOfferUrl(url: String): Boolean {
        return try {
            val parsedUrl = Url(url)
            parsedUrl.protocol.name.equals(CROSS_DEVICE_CREDENTIAL_OFFER_URL.removeSuffix("://"), ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }
}
