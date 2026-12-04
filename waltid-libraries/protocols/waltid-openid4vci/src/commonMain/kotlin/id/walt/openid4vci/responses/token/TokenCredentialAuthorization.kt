package id.walt.openid4vci.responses.token

import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.offers.CredentialOffer
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.openid4vci.requests.authorization.OPENID_CREDENTIAL_AUTHORIZATION_DETAIL_TYPE
import id.walt.openid4vci.requests.credential.CredentialAuthorization
import id.walt.openid4vci.requests.credential.toAuthorizationDetails
import id.walt.openid4vci.requests.token.AccessTokenRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Immutable permissions for one access token, separate from its refresh grant. */
data class TokenCredentialAuthorization(
    val authorizationDetails: List<AuthorizationDetail>,
    val includeInResponse: Boolean,
    /** Fixed deferred authorization deadline, supplied only by the resolved issuance session. */
    val issuanceDeadline: kotlin.time.Instant? = null,
    /** Optional access-token ceiling for an immediate pre-authorized issuance session. */
    val accessTokenDeadline: kotlin.time.Instant? = null,
) {
    val credentialIdentifiers: List<String>
        get() = authorizationDetails.flatMap { it.credentialIdentifiers.orEmpty() }

    fun tokenClaims(): Map<String, JsonElement> =
        mapOf("authorization_details" to Json.encodeToJsonElement(authorizationDetails))
}

class InvalidTokenCredentialAuthorization private constructor(val request: AccessTokenRequest, val error: OAuthError) :
    IllegalArgumentException(error.description) {
    constructor(request: AccessTokenRequest, message: String) :
        this(request, OAuthError(OAuthErrorCodes.INVALID_REQUEST, message))

    companion object {
        val inactiveSessionError = OAuthError(OAuthErrorCodes.INVALID_GRANT, "Issuance session is no longer active. Restart authorization.")

        fun invalidPreAuthorizedCode(request: AccessTokenRequest) = InvalidTokenCredentialAuthorization(
            request, OAuthError(OAuthErrorCodes.INVALID_GRANT, "Pre-authorized code is invalid"),
        )

        fun expiredSession(request: AccessTokenRequest) = InvalidTokenCredentialAuthorization(
            request, inactiveSessionError,
        )
    }
}

/** Apply a credential grant without treating a missing grant as an unrestricted grant. */
fun Collection<CredentialAuthorization>.withinAuthorizationDetails(
    details: List<AuthorizationDetail>,
): List<CredentialAuthorization> = filter { candidate ->
    details.any { detail ->
        detail.type == OPENID_CREDENTIAL_AUTHORIZATION_DETAIL_TYPE &&
                detail.credentialConfigurationId == candidate.credentialConfigurationId &&
                (detail.credentialIdentifiers == null || candidate.credentialIdentifier in detail.credentialIdentifiers)
    }
}

/** Only call after the provider has verified the access token, including its validity and binding. */
fun Collection<CredentialAuthorization>.authorizedByVerifiedToken(
    claims: JsonObject,
    establishedSelection: List<String>?,
    legacyScopeConfigurationIds: Set<String>,
): List<CredentialAuthorization> {
    val selected = filter { establishedSelection == null || it.credentialIdentifier in establishedSelection }
    val details = claims["authorization_details"]
    if (details != null) return selected.withinAuthorizationDetails(Json.decodeFromJsonElement(details))
    // Pre-batch pre-authorized tokens could omit scopes. Their correlated saved session
    // contained exactly one request. Empty scope is never a wildcard for a multi-offer.
    return if (legacyScopeConfigurationIds.isNotEmpty()) selected.filter { it.credentialConfigurationId in legacyScopeConfigurationIds }
    else selected.takeIf { size == 1 }.orEmpty()
}

/**
 * The embedding issuer supplies the configurations, scope mapping and [currentOffer] from the
 * same issuance-session snapshot. A pre-authorized exchange requires its current offer.
 */
fun resolveTokenCredentialAuthorization(
    request: AccessTokenRequest,
    candidates: List<CredentialAuthorization>,
    grantConfigurationIds: Set<String>,
    tokenScopeConfigurationIds: Set<String>,
    establishedSelection: List<String>?,
    refreshGrant: List<AuthorizationDetail>?,
    includeInResponse: Boolean,
    currentOffer: CredentialOffer?,
): TokenCredentialAuthorization {
    if (GrantType.PreAuthorizedCode.value in request.grantTypes) {
        val expectedCode = currentOffer?.grants?.preAuthorizedCode?.preAuthorizedCode
        if (expectedCode == null || expectedCode != request.requestForm["pre-authorized_code"]?.singleOrNull()) {
            throw InvalidTokenCredentialAuthorization.invalidPreAuthorizedCode(request)
        }
    }
    return resolveTokenCredentialAuthorization(
        request, candidates, grantConfigurationIds, tokenScopeConfigurationIds,
        establishedSelection, refreshGrant, includeInResponse,
    )
}

/** Apply an already validated credential grant, independently of offer resolution. */
fun resolveTokenCredentialAuthorization(
    request: AccessTokenRequest,
    candidates: List<CredentialAuthorization>,
    grantConfigurationIds: Set<String>,
    tokenScopeConfigurationIds: Set<String>,
    establishedSelection: List<String>?,
    refreshGrant: List<AuthorizationDetail>?,
    includeInResponse: Boolean,
): TokenCredentialAuthorization {
    var permitted = candidates.filter { it.credentialConfigurationId in grantConfigurationIds }
    establishedSelection?.let { selected -> permitted = permitted.filter { it.credentialIdentifier in selected } }
    refreshGrant?.let { permitted = permitted.withinAuthorizationDetails(it) }
    val requestedConfigurations = request.authorizationDetails
        .filter { it.type == OPENID_CREDENTIAL_AUTHORIZATION_DETAIL_TYPE }
        .map { it.credentialConfigurationId }.toSet()
    val selection = requestedConfigurations.ifEmpty { tokenScopeConfigurationIds }
    val explicitScope = "scope" in request.requestForm || request.requestedScopes.isNotEmpty()
    // Inherited OAuth scopes may cover more than the saved credential grant.
    // Only an explicit selector outside that grant is an invalid request.
    if ((requestedConfigurations.isNotEmpty() || explicitScope) &&
        selection.any { requested -> permitted.none { it.credentialConfigurationId == requested } }
    ) {
        throw InvalidTokenCredentialAuthorization(request, "Requested credentials exceed the authorized grant")
    }
    // No mapped credential scopes is not the same as no selector: an explicit
    // scope=openid (or another non-credential scope) must not restore the grant.
    val effective = if (selection.isEmpty() && !explicitScope) permitted
    else permitted.filter { it.credentialConfigurationId in selection }
    if (effective.isEmpty()) throw InvalidTokenCredentialAuthorization(request, "Token request selects no credentials")
    return TokenCredentialAuthorization(effective.toAuthorizationDetails(), includeInResponse)
}
