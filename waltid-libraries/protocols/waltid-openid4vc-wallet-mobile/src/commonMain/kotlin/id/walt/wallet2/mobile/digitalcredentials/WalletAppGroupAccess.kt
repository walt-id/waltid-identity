package id.walt.wallet2.mobile.digitalcredentials

/**
 * Cross-process wallet access required by native document-provider extensions.
 *
 * @constructor Use the same App Group and Keychain access group in the app and provider extension. Both
 * identifiers must be nonblank when configuring the wallet.
 */
public data class WalletAppGroupAccess(
    /** Apple App Group used to share wallet state with the extension. */
    public val appGroupIdentifier: String,
    /** Keychain access group shared by the app and extension. */
    public val keychainAccessGroup: String,
)
