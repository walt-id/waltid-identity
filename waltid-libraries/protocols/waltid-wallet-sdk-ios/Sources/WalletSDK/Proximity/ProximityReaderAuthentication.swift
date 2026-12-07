import Foundation

/// Portion of the device request covered by reader authentication.
public enum ProximityReaderAuthenticationScope: Sendable, Equatable {
    /// Authentication covers one document request.
    case document(ProximityDocumentRequestIndex)
    /// Authentication covers the whole device request.
    case wholeRequest

    /// Creates a document scope after validating its zero-based index.
    /// - Parameter index: Nonnegative document-request index.
    public static func document(index: Int) throws -> Self { .document(try ProximityDocumentRequestIndex(index)) }

    /// Document index carried by this scope, if it is document-scoped.
    public var documentRequestIndex: Int? {
        if case let .document(index) = self { Int(index.value) } else { nil }
    }
}

/// Validated zero-based index used by document-scoped reader authentication.
public struct ProximityDocumentRequestIndex: Sendable, Equatable {
    /// Nonnegative document-request index.
    public let value: Int32
    /// Creates a validated index.
    /// - Parameter value: Nonnegative document-request index.
    public init(_ value: Int) throws {
        guard value >= 0, let index = Int32(exactly: value) else {
            throw WalletError.invalidInput("Document request index must fit a nonnegative 32-bit integer")
        }
        self.value = index
    }
}

/// Structural and cryptographic validity of reader authentication.
public enum ProximityReaderAuthenticationValidity: Sendable, Equatable {
    /// No reader authentication was supplied.
    case absent
    /// Reader authentication could not be decoded.
    case malformed
    /// Reader authentication was decoded but did not verify.
    case invalid
    /// Reader authentication verified cryptographically.
    case valid
}

/// Application-owned trust result for a cryptographically valid reader.
public enum ProximityReaderTrustState: Sendable, Equatable {
    /// No application trust evaluator ran.
    case notEvaluated
    /// The reader authentication is valid but the application does not trust it.
    case validButUntrusted
    /// A certificate on the selected reader path was revoked. Either policy blocks disclosure.
    case revoked
    /// The application accepts the reader as trusted.
    case trusted
}

/// Certificate-path validation result kept separate from the trust decision.
public enum ProximityReaderCertificatePathState: Sendable, Equatable {
    /// Certificate-path validation was not performed.
    case notEvaluated
    /// The reader path is structurally valid, but no configured authority matches it.
    case unknownAuthority
    /// The certificate path is invalid.
    case invalid
    /// The certificate path is valid.
    case valid
}

/// Reader-certificate revocation result kept separate from the trust decision.
public enum ProximityReaderRevocationState: Sendable, Equatable {
    /// Status was unchecked. Policy may still establish trust.
    case notChecked
    /// Current evidence cleared the configured certificate scope only.
    case good
    /// Verified revocation in the selected reader path blocks disclosure.
    case revoked
    /// Required status was inconclusive. Trust is withheld. Permissive review may still proceed.
    case indeterminate
}

/// Optional RICAL evidence. A match is evidence and never establishes product trust by itself.
public enum ProximityRICALState: Sendable, Equatable {
    /// RICAL evaluation was not performed.
    case notEvaluated
    /// No RICAL source was available.
    case unavailable
    /// The available RICAL data was invalid.
    case invalid
    /// No authority matched the reader certificate.
    case noMatchingAuthority
    /// A RICAL authority matched the reader certificate.
    case matched
}

/// Exact verified reader evidence passed to an application-owned trust policy.
public struct ProximityReaderEvidence: Sendable, Equatable {
    /// Portion of the request authenticated by this evidence.
    public let scope: ProximityReaderAuthenticationScope
    /// Zero-based statement index within the authentication scope.
    public let authenticationIndex: Int32
    /// DER certificates in leaf-first order.
    public let certificateChainDER: [Data]

    /// Packages reader evidence. Direct construction does not verify a request signature.
    /// - Parameters:
    ///   - scope: Portion of the request covered by the authentication.
    ///   - certificateChainDER: Nonempty DER certificate chain in leaf-first order.
    ///   - authenticationIndex: Statement index within the authentication scope.
    public init(
        scope: ProximityReaderAuthenticationScope,
        certificateChainDER: [Data],
        authenticationIndex: Int = 0
    ) throws {
        guard !certificateChainDER.isEmpty && certificateChainDER.allSatisfy({ !$0.isEmpty }) else {
            throw WalletError.invalidInput("Verified reader evidence requires nonempty certificates")
        }
        guard authenticationIndex >= 0, let index = Int32(exactly: authenticationIndex) else {
            throw WalletError.invalidInput("Authentication index must fit a nonnegative 32-bit integer")
        }
        self.scope = scope
        self.authenticationIndex = index
        self.certificateChainDER = certificateChainDER
    }
}

/// Application trust decision with path, revocation, and RICAL facts kept separate.
public struct ProximityReaderTrustDecision: Sendable, Equatable {
    /// Final application trust state.
    public let state: ProximityReaderTrustState
    /// Independently reported certificate-path result.
    public let certificatePath: ProximityReaderCertificatePathState
    /// Independently reported revocation result.
    public let revocation: ProximityReaderRevocationState
    /// Independently reported RICAL evidence result.
    public let rical: ProximityRICALState
    /// Reader name supplied by policy. Use as identity only for a trusted statement.
    public let displayName: String?
    /// Matched authority label. A shared Reader CA cannot identify a particular reader.
    public let authorityName: String?
    /// Display-safe explanation supplied by the application.
    public let reason: String?

    /// Creates a coherent application-owned reader-trust decision.
    /// - Throws: `WalletError.invalidInput` if the values violate the model contract.
    /// - Parameters:
    ///   - state: Final trust state.
    ///   - certificatePath: Certificate-path result.
    ///   - revocation: Revocation result.
    ///   - rical: RICAL evidence result.
    ///   - displayName: Optional display-safe reader name.
    ///   - reason: Optional display-safe explanation.
    ///   - authorityName: Optional label of the direct or list authority.
    public init(
        state: ProximityReaderTrustState,
        certificatePath: ProximityReaderCertificatePathState = .notEvaluated,
        revocation: ProximityReaderRevocationState = .notChecked,
        rical: ProximityRICALState = .notEvaluated,
        displayName: String? = nil,
        reason: String? = nil,
        authorityName: String? = nil
    ) throws {
        try requireProximityInput(state != .notEvaluated, "A trust evaluator must return an evaluated state")
        try requireProximityInput(state != .revoked || revocation == .revoked)
        try requireProximityInput(revocation != .revoked || state == .revoked)
        try requireProximityInput(state != .trusted || certificatePath == .valid)
        try requireProximityInput(state != .revoked || certificatePath == .valid)
        try requireProximityInput(certificatePath != .unknownAuthority || state == .validButUntrusted)
        try requireProximityInput(certificatePath != .invalid || state == .validButUntrusted)
        try requireProximityInput(certificatePath != .invalid || revocation == .notChecked)
        try requireProximityInput(state != .trusted || revocation != .indeterminate)
        try requireProximityInput(rical != .matched || certificatePath == .valid)
        try requireProximityInput(displayName.map(isProximityNonBlank) ?? true)
        try requireProximityInput(authorityName.map(isProximityNonBlank) ?? true)
        try requireProximityInput(reason.map(isProximityNonBlank) ?? true)
        self.state = state
        self.certificatePath = certificatePath
        self.revocation = revocation
        self.rical = rical
        self.authorityName = authorityName
        self.displayName = displayName
        self.reason = reason
    }
}

/// Explicit Swift-owned trust boundary. The SDK performs no network lookup implicitly.
public protocol ProximityReaderTrustEvaluator: Sendable {
    /// Own the checks behind the decision, including independent anchors, certificate profile
    /// and any required status. Calls may repeat before consent or delivery. Bound I/O and
    /// propagate cancellation. Return untrusted with a safe explanation for insufficient evidence.
    /// A thrown policy error stops proximity review.
    /// - Parameter evidence: Verified reader evidence for one authentication scope.
    /// - Returns: The application's coherent trust decision.
    func evaluate(_ evidence: ProximityReaderEvidence) async throws -> ProximityReaderTrustDecision
}

/// Review-safe reader-authentication result for one request scope.
public struct ProximityReaderAuthentication: Sendable, Equatable {
    /// Portion of the request covered by the result.
    public let scope: ProximityReaderAuthenticationScope
    /// Only verified authentication carries evaluated trust facts.
    public let outcome: ProximityReaderAuthenticationOutcome
    /// Zero-based statement index within the scope.
    public let authenticationIndex: Int
    /// Zero-based signing certificate identifier within this request, or nil when unknown.
    /// Use it to distinguish equal names. Never compare indices across requests.
    public let readerIndex: Int?
    /// Structural and cryptographic validity derived from the outcome.
    public var validity: ProximityReaderAuthenticationValidity {
        switch outcome {
        case .absent: .absent
        case .malformed: .malformed
        case .invalid: .invalid
        case .valid: .valid
        }
    }
    /// Application trust state when evaluated.
    public var trust: ProximityReaderTrustState { decision?.state ?? .notEvaluated }
    /// Independently evaluated certificate-path fact.
    public var certificatePath: ProximityReaderCertificatePathState { decision?.certificatePath ?? .notEvaluated }
    /// Independently evaluated revocation fact.
    public var revocation: ProximityReaderRevocationState { decision?.revocation ?? .notChecked }
    /// Independently evaluated RICAL fact.
    public var rical: ProximityRICALState { decision?.rical ?? .notEvaluated }
    /// Reader name only for a trusted statement in this scope.
    public var displayName: String? { trust == .trusted ? decision?.displayName : nil }
    /// Label of the matched authority, separate from the reader's identity.
    public var authorityName: String? { decision?.authorityName }
    /// Display-safe authentication or trust explanation.
    public var reason: String? {
        switch outcome {
        case .absent: nil
        case let .malformed(reason), let .invalid(reason): reason
        case let .valid(trust): trust.reason
        }
    }
    private var decision: ProximityReaderTrustDecision? {
        if case let .valid(value) = outcome { value } else { nil }
    }
}

/// Authentication outcome with trust facts confined to verified authentication.
public enum ProximityReaderAuthenticationOutcome: Sendable, Equatable {
    /// No authentication statement was provided.
    case absent
    /// Authentication could not be parsed.
    case malformed(reason: String)
    /// Cryptographic verification failed.
    case invalid(reason: String)
    /// Verified authentication and independently evaluated trust facts.
    case valid(ProximityReaderTrustDecision)
}

/// Request-wide coverage and trust computed by the shared wallet SDK.
public enum ProximityReaderAuthenticationSummary: Sendable, Equatable {
    /// No reader authentication was supplied.
    case absent
    /// At least one authentication is malformed.
    case malformed
    /// At least one authentication is invalid.
    case invalid
    /// At least one authenticated reader is revoked.
    case revoked
    /// Valid authentication does not cover every requested document.
    case partial
    /// Coverage is complete, but at least one document lacks trusted authentication.
    case validButUntrusted
    /// Every document is covered by trusted authentication.
    case trusted
}
