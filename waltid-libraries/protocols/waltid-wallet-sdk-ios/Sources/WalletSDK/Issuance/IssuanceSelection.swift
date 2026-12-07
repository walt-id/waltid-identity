import Foundation

/// One requested credential instance and its existing wallet holder key.
public struct IssuanceHolderBinding: Equatable, Sendable {
    /// Identifier of the wallet key that will sign the credential proof.
    public let keyID: String
    /// Holder DID when the issuer requires DID binding.
    public let did: String?

    /// Creates a holder binding without generating a key.
    /// - Parameters:
    ///   - keyID: Existing wallet signing key identifier.
    ///   - did: Optional DID associated with that key.
    public init(keyID: String, did: String? = nil) {
        self.keyID = keyID
        self.did = did
    }
}

/// Existing keys or an explicit number of keys prepared within session acceptance.
public enum IssuanceCredentialHolders: Equatable, Sendable {
    /// Uses one existing wallet holder key per requested credential copy.
    case existing([IssuanceHolderBinding])
    /// Prepares new holder keys during acceptance with the active signing identity's authorization
    /// policy, or the configured default for wallets without identity management. Requires
    /// a general-purpose request. Repeating the choice on retry reuses the accepted keys.
    case newKeys(count: Int)
}

/// An accepted credential configuration and the explicit copies requested for it.
public struct IssuanceCredentialSelection: Equatable, Sendable {
    /// Configuration identifier from the reviewed offer.
    public let configurationID: String
    /// Issuer-granted dataset identifier, when known; never invent a dataset identifier.
    public let credentialIdentifier: String?
    /// One entry per requested copy; the issuer's batch limit does not create copies automatically.
    public let holders: IssuanceCredentialHolders

    /// Creates an explicit selection for either issuance grant.
    /// - Parameters:
    ///   - configurationID: Offered credential configuration identifier.
    ///   - holders: Existing keys or a count of new keys, validated against issuer capabilities by the core.
    ///   - credentialIdentifier: Optional identifier granted by the issuer.
    /// - Throws: ``WalletError`` for an empty selection, blank identifier, or invalid count.
    public init(configurationID: String, holders: IssuanceCredentialHolders, credentialIdentifier: String? = nil) throws {
        func isBlank(_ value: String) -> Bool { value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        guard !isBlank(configurationID), credentialIdentifier.map({ !isBlank($0) }) ?? true else {
            throw WalletError.invalidInput("Credential identifiers must not be blank")
        }
        switch holders {
        case .existing(let bindings):
            guard !bindings.isEmpty, bindings.allSatisfy({ !isBlank($0.keyID) && ($0.did.map({ !isBlank($0) }) ?? true) }) else {
                throw WalletError.invalidInput("Supply at least one holder binding with nonblank identifiers")
            }
        case .newKeys(let count):
            guard count > 0, Int32(exactly: count) != nil else {
                throw WalletError.invalidInput("Holder-key count must be a positive 32-bit integer")
            }
        }
        self.configurationID = configurationID
        self.credentialIdentifier = credentialIdentifier
        self.holders = holders
    }
}

/// One configuration or issuer-granted dataset addressed by a credential request.
public struct IssuanceCredentialTarget: Equatable, Sendable {
    /// Credential configuration identifier.
    public let configurationID: String
    /// Issuer-granted dataset identifier, if the token granted one.
    public let credentialIdentifier: String?

    /// Creates a target descriptor.
    /// - Parameters:
    ///   - configurationID: Credential configuration identifier.
    ///   - credentialIdentifier: Optional issuer-granted dataset identifier.
    public init(configurationID: String, credentialIdentifier: String? = nil) {
        self.configurationID = configurationID
        self.credentialIdentifier = credentialIdentifier
    }
}

/// Stage at which processing a credential target stopped.
public enum IssuanceFailureStage: Equatable, Sendable {
    /// Holder proof creation failed.
    case proof
    /// The request failed; a transport failure may leave the issuer's processing status unknown.
    case request
    /// The issuer response could not be accepted.
    case response
    /// Credential or continuation persistence failed.
    case storage
    /// A required persistence observer failed after a write.
    case observer
}

/// Sanitized target failure and the remaining targets that were not attempted.
public struct IssuanceTargetFailure: Equatable, Sendable {
    /// Target whose processing stopped.
    public let target: IssuanceCredentialTarget
    /// Stage where processing stopped.
    public let stage: IssuanceFailureStage
    /// Remaining targets, in request order; retrying must not redeem the original grant again.
    public let notAttempted: [IssuanceCredentialTarget]

    /// Creates a target failure without protocol secrets or issuer response bodies.
    /// - Parameters:
    ///   - target: Failed target.
    ///   - stage: Failed processing stage.
    ///   - notAttempted: Targets not requested after the failure.
    public init(target: IssuanceCredentialTarget, stage: IssuanceFailureStage, notAttempted: [IssuanceCredentialTarget]) {
        self.target = target
        self.stage = stage
        self.notAttempted = notAttempted
    }
}
