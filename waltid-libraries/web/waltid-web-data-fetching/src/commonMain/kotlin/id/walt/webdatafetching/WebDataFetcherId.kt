package id.walt.webdatafetching

enum class WebDataFetcherId(val directConnection: Boolean = false) {
    DATA_FUNCTIONS,
    WELL_KNOWN_KEY_RESOLVER(directConnection = true),
    SCHEMA_POLICY,
    WEBHOOK_POLICY,
    WEBHOOK_POLICY2,
    OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST,
    /**
     * Wallet responses use POST without automatic retries, redirects or HTTP logging.
     * The verifier's HTTP status is available when the transport exposes it.
     * Browser Fetch exposes a redirect as an opaque response with status 0.
     */
    OPENID4VP_WALLET_POST_TOKEN,
    OPENID4VCI_ATTESTATION_STATUS,
    VCT_INTEGRITY_POLICY,
    VICAL_POLICY,
    CORE_WALLET_HTTP_CLIENT,
    WALLET_API_HTTP_CLIENT,
    WALLET2_ISSUANCE_HANDLER,
    WALLET2_PAYMENT_METADATA,
    TRUST_DECISION_RESOLVE,
    STATUS_POLICY(directConnection = true),
    STATUS_POLICY2(directConnection = true),
    JWKS_KEY_PROVIDER(directConnection = true)
}
