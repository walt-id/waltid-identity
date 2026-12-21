import Foundation
import WalletSDK

/// One account and its eligible mdocs. An empty SDK selection would search the whole wallet.
struct ProviderDocuments: Equatable, Sendable {
    let walletID: String
    let entries: [String: String]

    init(_ projection: DesiredRegistrationProjection, supportedDocumentTypes: Set<String>) throws {
        guard case .published(let id, let registrations) = projection, !id.isEmpty else {
            throw IdentityDocumentSupportFailure.documentsChanged
        }
        var entries = [String: String]()
        for entry in registrations where supportedDocumentTypes.contains(entry.documentType) {
            guard !entry.documentIdentifier.isEmpty, entries[entry.documentIdentifier] == nil else {
                throw IdentityDocumentSupportFailure.documentsChanged
            }
            entries[entry.documentIdentifier] = entry.documentType
        }
        guard !entries.isEmpty else { throw IdentityDocumentSupportFailure.documentsChanged }
        self.walletID = id
        self.entries = entries
    }
}

extension IdentityDocumentNamespace {
    /// Opens host-owned wallet state for the provider without bootstrapping.
    ///
    /// Provider extensions must not create wallet state or republish the host's projection.
    ///
    /// - Parameter walletID: Wallet to open; defaults to the one the host published. There is no
    ///   `"default"` fallback, because opening the wrong database yields an empty picker rather than an
    ///   error the user can act on.
    public func providerWallet(walletID: String? = nil) async throws -> Wallet {
        let resolvedWalletID = try walletID ?? activeWalletID()
        return try await Wallet(configuration: try walletConfiguration(walletID: resolvedWalletID))
    }
}
