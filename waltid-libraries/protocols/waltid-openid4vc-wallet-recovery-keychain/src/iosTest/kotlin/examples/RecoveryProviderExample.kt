package examples

// doc-snippet:start kotlin-keychain
import id.walt.wallet2.mobile.WalletConfiguration
import id.walt.wallet2.mobile.identity.SigningIdentityConfiguration
import id.walt.wallet2.recovery.keychain.KeychainIdentityRecovery

fun accountConfig(account: String, group: String): WalletConfiguration {
    val provider = KeychainIdentityRecovery(namespace = account, accessGroup = group)
    return WalletConfiguration(
        walletId = account,
        signingIdentity = SigningIdentityConfiguration(recoveryProviders = listOf(provider)),
    )
}
// doc-snippet:end kotlin-keychain
