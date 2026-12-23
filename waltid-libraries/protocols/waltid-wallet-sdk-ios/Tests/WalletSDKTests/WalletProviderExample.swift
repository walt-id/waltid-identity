// doc-snippet:start swift-wallet-provider
import WalletSDK

func openWithProvider(
    account: WalletConfiguration,
    currentSession: @escaping @Sendable () throws -> String?
) async throws -> Wallet {
    var config = account
    let provider = WalletProviderConfiguration(
        baseURL: "https://provider.example",
        servicePath: "org.tenant.wallet-provider",
        bearerToken: currentSession
    )
    config.issuance.walletProvider = { provider }
    return try await Wallet(configuration: config)
}
// doc-snippet:end swift-wallet-provider

// doc-snippet:start swift-wallet-provider-choice
func withProviderChoice(
    account: WalletConfiguration,
    selectedService: @escaping @Sendable () throws -> String?,
    readSession: @escaping @Sendable (String) throws -> String?
) -> WalletConfiguration {
    var config = account
    config.issuance.walletProvider = {
        guard let path = try selectedService() else { return nil }
        return WalletProviderConfiguration(
            baseURL: "https://provider.example",
            servicePath: path,
            bearerToken: { try readSession(path) }
        )
    }
    return config
}
// doc-snippet:end swift-wallet-provider-choice
