// doc-snippet:start swift-open-wallet
import WalletSDK

func storedCredentials() async throws -> [Credential] {
    let wallet = try await Wallet()
    let credentials: [Credential]
    do {
        credentials = try await wallet.credentials()
    } catch {
        try? await Task { try await wallet.close() }.value
        throw error
    }
    try await Task { try await wallet.close() }.value
    return credentials
}
// doc-snippet:end swift-open-wallet
