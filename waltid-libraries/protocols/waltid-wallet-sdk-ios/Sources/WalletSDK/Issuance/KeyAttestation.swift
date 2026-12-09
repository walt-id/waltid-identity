import Foundation

/// An app-supplied attester for an OpenID4VCI credential proof key.
///
/// Return this implementation from ``WalletConfiguration/Issuance/keyAttestation`` using
/// ``KeyAttestationDecision/custom(_:)``. Restore the policy whenever you reopen the wallet.
/// The wallet verifies the signed JWT against your public key. Your integration must establish
/// trust in the signer and substantiate each assurance claim.
public protocol KeyAttestationProvider: Sendable {
    /// Independently obtained public JWK used to verify the provider's signed attestations.
    var verificationPublicJWK: String { get }

    /// Returns a signed key-attestation JWT for the selected proof key and current issuer nonce.
    /// - Parameter request: The actual proof key, issuer nonce and advertised constraints.
    /// - Returns: The compact key-attestation JWT to validate before embedding in the proof.
    /// - Throws: Throw if you cannot attest the requested key or meet the issuer’s constraints.
    ///   The wallet stops the operation without delegating to another attester.
    func attest(_ request: KeyAttestationRequest) async throws -> String
}

/// How to obtain a required proof-key attestation for one credential issuer.
///
/// This choice is independent of wallet-instance authentication.
public enum KeyAttestationDecision: Sendable {
    /// Use the app's attester and its independently supplied verification key.
    case custom(any KeyAttestationProvider)
    /// Delegate to the selected Wallet Provider. Fails if it cannot attest proof keys.
    case walletProvider
    /// Refuse required key attestation for this issuer, even with a Wallet Provider configured.
    case reject
}

/// The selected credential proof key and the requirements advertised by its issuer.
/// Custom Swift attesters that need a wallet client ID must obtain it through their own integration.
public struct KeyAttestationRequest: Sendable {
    /// Credential issuer requesting the proof.
    public let credentialIssuer: String
    /// Selected proof key encoded as a public JWK JSON object.
    public let proofKeyJWK: String
    /// Fresh issuer nonce, when supplied.
    public let nonce: String?
    /// Accepted key-storage values; `nil` means no advertised constraint.
    public let requiredKeyStorage: [String]?
    /// Accepted user-authentication values; `nil` means no advertised constraint.
    public let requiredUserAuthentication: [String]?
}
