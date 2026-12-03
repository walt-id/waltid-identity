package id.walt.walletdemo.compose.logic

data class DemoWalletConfig(
    val walletId: String = "default",
    val attestationBaseUrl: String = DemoPublicBackendDefaults.attestationBaseUrl,
    val attestationAttesterPath: String = DemoPublicBackendDefaults.attestationAttesterPath,
    val attestationBearerToken: String = DemoPublicBackendDefaults.attestationBearerToken,
    val attestationHostHeader: String = DemoPublicBackendDefaults.attestationHostHeader,
    val walletProviderEnabled: Boolean = false,
    val walletProviderBaseUrl: String = DemoPublicBackendDefaults.walletProviderBaseUrl,
    val walletProviderServicePath: String = DemoPublicBackendDefaults.walletProviderServicePath,
    val walletProviderBearerToken: String = "",
    val transactionDataProfilesUrl: String = DemoPublicBackendDefaults.transactionDataProfilesUrl,
    /** Product constraint for runtime signing protection selection. */
    val signingProtectionMode: WalletDemoSigningProtectionMode = WalletDemoSigningProtectionMode.Optional,
    /** Independent issuer identifiers and public signing JWKs for payment consent verification. */
    val paymentCredentialIssuerKeys: Map<String, String> = emptyMap(),
    /** App-provisioned public issuer profiles, loaded at build or test launch. */
    val migrationProfilesJson: String? = null,
    val walletProviderDisplayName: String = "",
)

object DemoPublicBackendDefaults {
    const val attestationBaseUrl = ""
    const val attestationAttesterPath = ""
    const val attestationBearerToken = ""
    const val attestationHostHeader = ""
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
