package id.walt.openid4vci.tokens.access

import kotlinx.serialization.json.JsonObject

/**
 * Minimal contract for verifying access tokens.
 * Implementations may verify JWTs locally or call an introspection endpoint.
 */
interface AccessTokenVerifier {
    /** Return the authenticated `walt_authorization_grant_id` unchanged when present so protected endpoints can check revocation. */
    suspend fun verify(
        token: String,
        expectedIssuer: String? = null,
        expectedAudience: String? = null,
    ): JsonObject
}