package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.KeyAttestationProviderResolver
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.crypto.utils.requireEndpointHost
import id.walt.crypto.utils.requireHttpEndpoint
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import io.ktor.http.Url

/**
 * Issuer trust and attestation services.
 *
 * @constructor By default no attestation service, signed metadata resolver or receipt trust profile is
 * configured. Construction checks configured service URLs, paths and host overrides.
 */
public data class IssuanceConfiguration(
    /** Optional client-attestation service for issuers that require it. */
    public val attestation: WalletAttestationConfig? = null,
    /** Enterprise service supplying wallet-instance or holder-key attestations. */
    public val walletProvider: WalletProviderConfig? = null,
    /**
     * Verifier for signed Credential Issuer Metadata. When absent, the wallet neither requests nor accepts
     * signed metadata. A configured resolver still permits unsigned JSON. Check the offer’s metadata
     * provenance before accepting if your deployment requires a signature.
     */
    public val metadataTrustResolver: CredentialIssuerMetadataTrustResolver? = null,
    /**
     * Issuer keys to require at receipt and system registration. Null skips this profile.
     * An empty profile rejects every receipt. Supply the current keys each time the wallet opens.
     * A session or delivery that requires verification pauses when reopened without a profile. Even
     * an early deferred poll can establish this requirement. A replacement profile
     * verifies against its own keys, so allow an overlap when rotating a document signer.
     */
    public val receiptTrust: CredentialReceiptTrust? = null,
    /**
     * Selects the trusted key attester for each issuer. Returning null rejects a required attestation,
     * even with an Enterprise provider configured. Supply the resolver again when reopening the wallet.
     * Omit it to use a key-capable [walletProvider][IssuanceConfiguration.walletProvider]. Wallet-instance authentication is independent.
     */
    public val keyAttestationProviderResolver: KeyAttestationProviderResolver? = null,
    /**
     * Exact HTTP origins for controlled local development, for example `http://127.0.0.1:33334`.
     * Supply only the scheme, host and optional port. Never derive exceptions from an offer or
     * metadata. Leave empty in production to require HTTPS for discovery and issuer endpoints.
     * Supply the same exceptions on reopen to continue a local test.
     * This setting does not override platform transport policy or the Android client's separate
     * loopback guard. See [local test setup](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials).
     */
    public val developmentHttpOrigins: Set<String> = emptySet(),
) {
    init {
        attestation?.let { requireServiceEndpoint(it.baseUrl, it.attesterPath, it.hostHeader) }
        walletProvider?.let { requireServiceEndpoint(it.baseUrl, it.servicePath, it.hostHeader) }
    }
}

private fun requireServiceEndpoint(baseUrl: String, path: String, hostHeader: String) {
    requireHttpEndpoint(baseUrl, "Attestation service")
    require(baseUrl.none(Char::isWhitespace)) { "Attestation service URL cannot contain whitespace" }
    require(runCatching { Url(baseUrl).port in 1..65535 }.getOrDefault(false)) { "Invalid attestation service URL or port" }
    require(path.trim('/').isNotBlank() && path.none { it.isWhitespace() || it in "?#" } &&
        "://" !in path && path.split('/').none { it == "." || it == ".." }) { "Invalid attestation service path" }
    if (hostHeader.isNotEmpty()) requireEndpointHost(hostHeader, "Attestation service host override")
}
