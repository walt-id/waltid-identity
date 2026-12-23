package id.walt.wallet2.mobile.issuance

import id.walt.wallet2.handlers.KeyAttestationProvider
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.crypto.utils.requireEndpointHost
import id.walt.crypto.utils.requireHttpEndpoint
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import io.ktor.http.Url

/**
 * Issuer trust and attestation services.
 *
 * @constructor By default no attestation service, signed metadata resolver or receipt trust profile is
 * configured. Service configurations validate their destinations when constructed.
 */
public data class IssuanceConfiguration(
    /**
     * Separate client attester for authorization servers that require it. A [walletProvider][IssuanceConfiguration.walletProvider]
     * configured for wallet instances takes precedence. A failed request never switches services.
     */
    public val attestation: WalletAttestationConfig? = null,
    /**
     * Selects the Enterprise service on first issuance. Return a fixed [WalletProviderConfig] or read
     * the choice made during setup. The first successful result, including null for explicit opt-out,
     * lasts until close. Throw if setup is incomplete so the next attempt can retry. Local wallet
     * opening and listing pending deliveries do not need a choice. Keep this synchronous lookup short.
     */
    public val walletProvider: (() -> WalletProviderConfig?)? = null,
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
     * Selects the proof-key attester for the exact credential issuer when a chosen credential needs
     * one. Reattach this policy after reopening, including for browser and signing continuations.
     * Without a policy the wallet uses a key-capable [walletProvider][IssuanceConfiguration.walletProvider]. Wallet-instance authentication
     * is independent. A rejection or exception never delegates to another provider.
     */
    public val keyAttestation: (suspend (credentialIssuer: String) -> KeyAttestationDecision)? = null,
    /**
     * Exact HTTP origins for controlled local development, for example `http://127.0.0.1:33334`.
     * Supply only the scheme, host and optional port. Never derive exceptions from an offer or
     * metadata. Leave empty in production to require HTTPS for discovery and issuer endpoints.
     * Supply the same exceptions on reopen to continue a local test.
     * This setting does not override platform transport policy or the Android client's separate
     * loopback guard. See [local test setup](https://docs.walt.id/community-stack/mobile-wallet/receive-credentials).
     */
    public val developmentHttpOrigins: Set<String> = emptySet(),
    /** Issuer-provisioned legal identities, receipt keys and portability permissions. */
    public val migrationProfiles: List<id.walt.wallet2.mobile.migration.MigrationCredentialProfile> = emptyList(),
) {
    init {
        attestation?.let { requireServiceEndpoint(it.baseUrl, it.attesterPath, it.hostHeader) }
    }
}

/** How to satisfy an issuer's proof-key attestation requirement. */
public sealed interface KeyAttestationDecision {
    /**
     * Use an independently trusted proof-key attester for the current exchange.
     *
     * @constructor Supply a [provider] you trust for the issuer passed to
     * [IssuanceConfiguration.keyAttestation]. This choice leaves wallet-instance authentication unchanged.
     */
    public class Custom(
        /** Signs and verifies the attestation for the selected proof key. */
        public val provider: KeyAttestationProvider,
    ) : KeyAttestationDecision

    /** Delegate to the configured Wallet Provider. Issuance stops if it cannot attest keys. */
    public data object WalletProvider : KeyAttestationDecision

    /** Decline this issuer even when a Wallet Provider is configured. */
    public data object Reject : KeyAttestationDecision
}

internal fun requireServiceEndpoint(baseUrl: String, path: String, hostHeader: String) {
    requireHttpEndpoint(baseUrl, "Attestation service")
    require(baseUrl.none(Char::isWhitespace)) { "Attestation service URL cannot contain whitespace" }
    require(runCatching { Url(baseUrl).port in 1..65535 }.getOrDefault(false)) { "Invalid attestation service URL or port" }
    require(path.trim('/').isNotBlank() && path.none { it.isWhitespace() || it in "?#" } &&
        "://" !in path && path.split('/').none { it == "." || it == ".." }) { "Invalid attestation service path" }
    if (hostHeader.isNotEmpty()) requireEndpointHost(hostHeader, "Attestation service host override")
}
