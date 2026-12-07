package id.walt.webdatafetching

enum class WebDataFetcherId {
    DATA_FUNCTIONS,
    WELL_KNOWN_KEY_RESOLVER,
    SCHEMA_POLICY,
    WEBHOOK_POLICY,
    WEBHOOK_POLICY2,
    OPENID4VP_WALLET_RESOLVE_AUTHORIZATIONREQUEST,
    /** Posts the holder's response. Fetch defaults cannot enable redirects, logging, retries
     * or method overrides here. The wallet interprets the receiver's HTTP status itself.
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
