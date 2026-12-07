// doc-snippet:start swift-wallet-provider
import WalletSDK

func openWithProvider(
    account: WalletConfiguration,
    enterpriseSessionToken: String
) async throws -> Wallet {
    var config = account
    config.issuance.walletProvider = WalletProviderConfiguration(
        baseURL: "https://org.enterprise-sandbox.waltid.dev",
        servicePath: "org.tenant.wallet-provider",
        bearerToken: enterpriseSessionToken
    )
    return try await Wallet(configuration: config)
}
// doc-snippet:end swift-wallet-provider
