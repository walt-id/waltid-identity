package id.walt.wallet2.mobile

import id.walt.wallet2.mobile.persistence.WalletPersistence
import id.walt.wallet2.mobile.digitalcredentials.DigitalCredentialsConfiguration
import id.walt.wallet2.mobile.identity.WalletKeyAuthorization
import id.walt.wallet2.mobile.identity.SigningIdentityConfiguration
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.presentation.PresentationConfiguration

/**
 * Configuration captured when a [Wallet] opens.
 *
 * @constructor Choose a stable, nonblank [walletId] per account. The default is `default`. Construction captures
 * locale and registration lists. The host owns the registered services. Storage opens when you call
 * `Wallet.open`.
 * @param signingIdentity Signing identity settings and the host's recovery and custody registrations.
 * @param preferredLocales Ordered BCP 47 languages captured from the device by default. An empty list
 * skips preferred-language lookup.
 */
public class WalletConfiguration(
    /**
     * Stable, opaque account identifier used in storage names. Choose a distinct value per account, such
     * as a random UUID, and persist it. Blank values, path separators and NUL are invalid. Reopen the
     * same account with the same ID, stores and key settings. Avoid names that differ only in case.
     */
    public val walletId: String = "default",
    /** Storage and encryption for wallet-local state. */
    public val persistence: WalletPersistence = WalletPersistence(),
    /** Default protection for new keys and prompt for protected operations. */
    public val keyAuthorization: WalletKeyAuthorization = WalletKeyAuthorization(),
    signingIdentity: SigningIdentityConfiguration = SigningIdentityConfiguration(),
    /** Issuer metadata and receipt trust settings, client authentication and attestation providers. */
    public val issuance: IssuanceConfiguration = IssuanceConfiguration(),
    /** Verifier authentication, transaction profiles and trusted payment issuers. */
    public val presentation: PresentationConfiguration = PresentationConfiguration(),
    /** Reader trust and optional shared storage. System picker registration is off unless a registry is selected. */
    public val digitalCredentials: DigitalCredentialsConfiguration = DigitalCredentialsConfiguration(),
    preferredLocales: List<String> = platformPreferredLocales(),
) {
    /** Captured registrations. The host continues to own each provider and custodian. */
    public val signingIdentity: SigningIdentityConfiguration = signingIdentity.copy(
        recoveryProviders = buildList { addAll(signingIdentity.recoveryProviders) },
        keyCustodians = buildList { addAll(signingIdentity.keyCustodians) },
        alternativeAuthorizations = buildList { addAll(signingIdentity.alternativeAuthorizations) },
    )

    /**
     * Ordered BCP 47 preferences, defaulting to the device languages. An explicit empty list skips
     * localized lookup. Display metadata can fall back to the first entry. Payment consent requires
     * a complete catalogue in a preferred exact or base language.
     */
    public val preferredLocales: List<String> = buildList { addAll(preferredLocales) }

    init {
        require(isValidWalletId(walletId)) { "Use a nonblank wallet ID without path separators or NUL" }
    }

    /**
     * Retains the captured languages, providers, callbacks and stores unless replaced. When switching accounts,
     * supply account-specific dependencies too. Changing [walletId] alone cannot rescope a shared service.
     */
    public fun copy(
        walletId: String = this.walletId,
        persistence: WalletPersistence = this.persistence,
        keyAuthorization: WalletKeyAuthorization = this.keyAuthorization,
        signingIdentity: SigningIdentityConfiguration = this.signingIdentity,
        issuance: IssuanceConfiguration = this.issuance,
        presentation: PresentationConfiguration = this.presentation,
        digitalCredentials: DigitalCredentialsConfiguration = this.digitalCredentials,
        preferredLocales: List<String> = this.preferredLocales,
    ): WalletConfiguration = WalletConfiguration(
        walletId, persistence, keyAuthorization, signingIdentity, issuance, presentation,
        digitalCredentials, preferredLocales,
    )
}

internal fun isValidWalletId(id: String): Boolean =
    id.isNotBlank() && id.none { it == '/' || it == '\\' || it == '\u0000' }

internal expect fun platformPreferredLocales(): List<String>
