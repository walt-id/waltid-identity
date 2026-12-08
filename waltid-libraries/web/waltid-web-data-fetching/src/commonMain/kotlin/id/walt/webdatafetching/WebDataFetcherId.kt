package id.walt.webdatafetching

enum class WebDataFetcherId {
    DATA_FUNCTIONS,
    WELL_KNOWN_KEY_RESOLVER,
    SCHEMA_POLICY,
    WEBHOOK_POLICY,
    WEBHOOK_POLICY2,
    OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST,
    /**
     * Wallet responses use POST without automatic retries, redirects or HTTP logging.
     * The wallet handles the verifier's HTTP status directly.
     */
    OPENID4VP_WALLET_POST_TOKEN,
    OPENID4VCI_ATTESTATION_STATUS,
    VCT_INTEGRITY_POLICY,
    VICAL_POLICY,
    CORE_WALLET_HTTP_CLIENT,
    WALLET_API_HTTP_CLIENT,
    WALLET2_ISSUANCE_HANDLER,
    WALLET2_PAYMENT_METADATA,
    TRUST_DECISION_RESOLVE
}
