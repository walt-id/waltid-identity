import Foundation

/// Enterprise Wallet Provider used for wallet instance and key attestations.
///
/// Supply a trusted destination and a thread-safe session lookup. The client keeps one unit
/// binding for the current wallet OAuth client ID. Reopening or changing IDs can activate
/// another unit. For key attestation it sends the public proof key, issuer and any nonce.
/// Local verification uses the leaf key returned in `x5c`, so trust this service independently.
/// Use ``WalletConfiguration/Issuance/keyAttestation`` to select an attester by issuer.
public struct WalletProviderConfiguration: Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    /// Attestations to obtain from this deployment.
    public enum Composition: Equatable, Sendable {
        /// Wallet instance attestation for authorization-server authentication.
        case walletInstance
        /// Credential holder key attestation.
        case key
        /// Both wallet instance and key attestations.
        case walletInstanceAndKey
    }

    /// Log-safe summary of the selected attestations.
    public var description: String { "WalletProviderConfiguration(\(composition))" }

    /// Redacted debugger representation.
    public var debugDescription: String { description }

    /// Origin of the Enterprise API, without a service path.
    public var baseURL: String
    /// Wallet-provider target, `organization.tenant.service`.
    public var servicePath: String
    /// Optional `Host` header override for tunneled local tests.
    public var hostHeader: String
    /// `wia`, `ka`, or `wia_ka`. Must match a composition that provider is configured to mint.
    public var composition: Composition
    /// Reads the current session before each provider request. Return `nil` for an anonymous
    /// request. Throw if a required session is unavailable to stop the request.
    public var bearerToken: @Sendable () throws -> String?

    /// Creates wallet-provider settings.
    ///
    /// - Parameters:
    ///   - baseURL: Origin of the Enterprise API, without a service path.
    ///   - servicePath: Wallet-provider target, `organization.tenant.service`.
    ///   - hostHeader: Optional `Host` header override for tunneled local tests.
    ///   - composition: Which attestations the service supplies. Defaults to both.
    ///   - bearerToken: Thread-safe lookup for this destination. Defaults to no Authorization header.
    public init(
        baseURL: String,
        servicePath: String,
        hostHeader: String = "",
        composition: Composition = .walletInstanceAndKey,
        bearerToken: @escaping @Sendable () throws -> String? = { nil }
    ) {
        self.baseURL = baseURL
        self.servicePath = servicePath
        self.bearerToken = bearerToken
        self.hostHeader = hostHeader
        self.composition = composition
    }
}

/// A separate client attester for use without a wallet-instance provider.
///
/// See ``WalletConfiguration/Issuance/attestation`` for service selection.
public struct WalletAttestationConfiguration: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    /// Log-safe description of the configured service.
    public var description: String { "WalletAttestationConfiguration(<redacted>)" }

    /// Redacted debugger representation.
    public var debugDescription: String { description }

    /// Attestation API base URL.
    public var baseURL: String

    /// Service resource path inserted into `/v1/{attesterPath}/client-attester-api/attest`.
    public var attesterPath: String

    /// Fixed bearer token. Leave empty for anonymous requests. Reopen the wallet to replace it.
    public var bearerToken: String

    /// Optional host header override for attestation requests.
    public var hostHeader: String

    /// Configures a separate client attester.
    ///
    /// - Parameters:
    ///   - baseURL: Base URL of the attestation service.
    ///   - attesterPath: Service resource path in `/v1/{attesterPath}/client-attester-api/attest`.
    ///   - bearerToken: Fixed token for this wallet handle. Leave empty for anonymous requests.
    ///   - hostHeader: Optional host header override for attestation requests.
    public init(
        baseURL: String,
        attesterPath: String,
        bearerToken: String = "",
        hostHeader: String = ""
    ) {
        self.baseURL = baseURL
        self.attesterPath = attesterPath
        self.bearerToken = bearerToken
        self.hostHeader = hostHeader
    }
}
