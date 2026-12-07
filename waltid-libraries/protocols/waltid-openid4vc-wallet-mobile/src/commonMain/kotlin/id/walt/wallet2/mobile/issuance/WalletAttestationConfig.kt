package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.data.Wallet

/**
 * OAuth 2.0 client-attestation configuration used during mobile issuance.
 *
 * The wallet uses this configuration to request a client attestation JWT from the
 * enterprise client-attester service and attach the resulting proof to token requests.
 *
 * @constructor Supply the deployment and relative attester path. Leave the token and host override empty when
 * unused.
 */
public data class WalletAttestationConfig(
    /** Base URL of the deployment that hosts the attester service. */
    public val baseUrl: String,
    /** Path to the attester endpoint, relative to [baseUrl][WalletAttestationConfig.baseUrl]. */
    public val attesterPath: String,
    /** Optional bearer token for protected attester endpoints. */
    public val bearerToken: String = "",
    /** Optional `Host` header override for tunneled local tests. */
    public val hostHeader: String = "",
) {
    /** Redacts deployment credentials from log output. */
    override fun toString(): String = "WalletAttestationConfig(<redacted>)"
}

/**
 * Opt-in Enterprise Wallet Provider used for wallet instance and key attestations.
 * The app supplies current service credentials on each open. The provider client keeps one unit
 * binding for the current wallet OAuth client ID. Reopening or changing IDs can activate another unit.
 * For key attestation it sends public proof material, issuer and any nonce to the configured service.
 * Local verification uses the leaf key returned in `x5c`, so trust this service independently.
 * An issuer-specific resolver takes precedence for proof keys and supplies its own verification key.
 *
 * @constructor Choose the provider target and a composition it supports. The default requests both
 * wallet-instance and holder-key attestations.
 */
public data class WalletProviderConfig(
    /** Origin of the Enterprise API, without a service path. */
    public val baseUrl: String,
    /** Wallet-provider target, `organization.tenant.service`. */
    public val servicePath: String,
    /** Optional bearer token for the wallet-provider API. Empty sends no Authorization header. */
    public val bearerToken: String = "",
    /** Optional `Host` header override for tunneled local tests. */
    public val hostHeader: String = "",
    /** `wia`, `ka`, or `wia_ka`. Must match a composition that provider is configured to mint. */
    public val composition: Composition = Composition.WalletInstanceAndKey,
) {
    /** Attestations to obtain from this deployment. */
    public enum class Composition(internal val wireValue: String) {
        /** Wallet instance attestation for authorization-server authentication. */
        WalletInstance("wia"),
        /** Credential holder key attestation. */
        Key("ka"),
        /** Both wallet instance and key attestations. */
        WalletInstanceAndKey("wia_ka"),
    }

    /** Identifies the selected attestation composition without exposing service credentials. */
    override fun toString(): String = "WalletProviderConfig(composition=$composition)"
}
