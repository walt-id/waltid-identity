// doc-snippet:start swift-open-wallet
import WalletSDK

func storedCards() async throws -> [CredentialSummary] {
    let wallet = try await Wallet()
    let cards: [CredentialSummary]
    do {
        cards = try await wallet.credentialSummaries()
    } catch {
        try? await Task { try await wallet.close() }.value
        throw error
    }
    try await Task { try await wallet.close() }.value
    return cards
}
// doc-snippet:end swift-open-wallet
