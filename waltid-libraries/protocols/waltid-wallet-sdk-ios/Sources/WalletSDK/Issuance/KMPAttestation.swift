import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

final class KMPProviderSource: WalletBridgeProviderSource {
    private let select: @Sendable () throws -> WalletProviderConfiguration?

    init(_ select: @escaping @Sendable () throws -> WalletProviderConfiguration?) { self.select = select }

    func resolve() throws -> any WalletBridgeProvider {
        try Task.checkCancellation()
        return KMPProvider(try select())
    }
}

private final class KMPProvider: WalletBridgeProvider {
    private let selected: WalletProviderConfiguration?

    init(_ selected: WalletProviderConfiguration?) { self.selected = selected }

    var configuration: WalletBridgeProviderConfiguration? {
        guard let selected else { return nil }
        let choice: WalletProviderConfig.Composition
        switch selected.composition {
        case .walletInstance: choice = .walletInstance
        case .key: choice = .key
        case .walletInstanceAndKey: choice = .walletInstanceAndKey
        }
        return WalletBridgeProviderConfiguration(
            baseUrl: selected.baseURL,
            servicePath: selected.servicePath,
            hostHeader: selected.hostHeader,
            composition: choice
        )
    }

    func bearerToken() throws -> String {
        try Task.checkCancellation()
        return try selected?.bearerToken() ?? ""
    }
}

extension WalletAttestationConfiguration {
    func toKMPAttestationConfiguration() -> WalletAttestationConfig {
        WalletAttestationConfig(
            baseUrl: baseURL,
            attesterPath: attesterPath,
            bearerToken: bearerToken,
            hostHeader: hostHeader
        )
    }
}
#endif
