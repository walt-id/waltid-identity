package id.walt.wallet2.mobile.issuance

/**
 * OAuth registration used by the app when accepting a browser grant.
 *
 * @constructor Supply the registered nonblank client ID and exact redirect URI. Leading or trailing whitespace
 * in the URI is rejected.
 */
public data class IssuanceClientRegistration(
    /** Client identifier registered with the authorization server. */
    public val clientId: String,
    /** Exact callback URI registered for browser authorization. */
    public val redirectUri: String,
    /**
     * Set only for a redirect registered exclusively to this exact authorization server identifier.
     * The wallet checks the configured identifier against discovery before launching. Leave null
     * for a shared redirect, which requires a matching `iss` on every reply. A dedicated redirect
     * also requires `iss` when advertised and checks it whenever present.
     */
    public val dedicatedAuthorizationServer: String? = null,
) {
    init {
        require(clientId.isNotBlank()) { "Issuance client ID must not be blank" }
        require(redirectUri.isNotBlank() && redirectUri == redirectUri.trim()) { "Invalid registered redirect URI" }
    }
}
