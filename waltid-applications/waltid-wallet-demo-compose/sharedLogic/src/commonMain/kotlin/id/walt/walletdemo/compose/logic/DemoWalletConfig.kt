package id.walt.walletdemo.compose.logic

data class DemoWalletConfig(
    val walletId: String = "default",
    val developmentHttpOrigins: Set<String> = emptySet(),
    val walletProviderBaseUrl: String = "",
    val walletProviderServicePath: String = "",
    val transactionDataProfilesUrl: String = DemoPublicBackendDefaults.transactionDataProfilesUrl,
    /** Product constraint for runtime signing protection selection. */
    val signingProtectionMode: WalletDemoSigningProtectionMode = WalletDemoSigningProtectionMode.Optional,
    /** Independent issuer identifiers and public signing JWKs for payment consent verification. */
    val paymentCredentialIssuerKeys: Map<String, String> = emptyMap(),
    /** App-provisioned public issuer profiles, loaded at build or test launch. */
    val migrationProfilesJson: String? = null,
    val walletProviderDisplayName: String = "",
    val historyTestCaPem: String? = null,
)

object DemoPublicBackendDefaults {
    const val transactionDataProfilesUrl = "https://wallet2.demo.walt.id/transaction-data-profiles"
    /**
     * Hosted Enterprise Stack demo. Keep these aligned with `EnterpriseDemoWalletProvider` in the
     * wallet library. This source set is also compiled for web, which does not depend on that
     * library. The wallet-provider service is not deployed or provisioned there yet, so sample
     * apps leave it disabled.
     */
    const val walletProviderBaseUrl = "https://org4.enterprise.demo.walt.id"
    const val walletProviderServicePath = "org4.demo.wallet-provider"
}
