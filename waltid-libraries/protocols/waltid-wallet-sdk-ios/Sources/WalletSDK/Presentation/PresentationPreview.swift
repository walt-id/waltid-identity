import Foundation

/// Result of resolving and validating an OpenID4VP request for presentation preview.
public enum PresentationPreviewResult: Equatable, Sendable {
    /// Choose cards and review the resulting disclosure, send an explicit refusal, or dismiss locally.
    case ready(PresentationPreview)

    /// The request cannot be fulfilled, but its protocol error can be returned after user interaction.
    case invalid(PresentationPreviewError)
}

/// Protocol error detected while previewing a presentation request.
public struct PresentationPreviewError: Equatable, Sendable {
    /// Opaque handle required to reject or discard this reviewed request.
    public let previewHandle: PresentationPreviewHandle

    /// Validated response destination and partial request context to show before returning the error.
    public let request: PartialPresentationRequest

    /// OpenID4VP or OAuth authorization error code selected by the wallet.
    public let code: PresentationErrorCode

    /// Local diagnostic for the wallet UI. The wallet does not send this text automatically.
    public let message: String

    /// Creates a presentation preview error.
    ///
    /// - Parameters:
    ///   - previewHandle: Opaque handle required to reject or discard this reviewed request.
    ///   - request: Validated response destination and request context shown before responding.
    ///   - code: OpenID4VP or OAuth authorization error code selected by the wallet.
    ///   - message: Local diagnostic that is not sent to the verifier automatically.
    public init(
        previewHandle: PresentationPreviewHandle,
        request: PartialPresentationRequest,
        code: PresentationErrorCode,
        message: String
    ) {
        self.previewHandle = previewHandle
        self.request = request
        self.code = code
        self.message = message
    }
}

/// Opaque handle for one request retained by the open wallet.
public struct PresentationPreviewHandle: Equatable, Sendable, CustomStringConvertible {
    /// Creates a handle for bridge adapters and test fixtures. Production handles come from preview operations.
    ///
    /// - Parameters:
    ///   - value: Nonempty opaque handle value supplied by wallet core.
    ///   - historyEntryID: Local history reference, when this preview was recorded.
    public init(value: String, historyEntryID: String? = nil) throws {
        guard isPresentationIdentifierNonBlank(value) else {
            throw WalletError.invalidInput("A presentation preview handle must contain a non-blank value.")
        }
        self.value = value
        self.historyEntryID = historyEntryID
    }

    /// Retained wallet history entry for a request received through the SDK.
    public let historyEntryID: String?

    /// Redacted representation that does not expose the opaque handle value.
    public var description: String { "PresentationPreviewHandle(<redacted>)" }

    let value: String
}

/// Resolved OpenID4VP request and choices. Prepare the exact disclosure before asking the holder to approve it.
///
/// See [choosing cards and claims](https://docs.walt.id/community-stack/mobile-wallet/present-credentials#choose-cards-and-claims) and the [OpenID4VP selection rules](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-6.4).
public struct PresentationPreview: Equatable, Sendable {
    /// Use this handle to review, refuse or dismiss. Submit the wallet-issued ``PresentationReview`` after approval.
    public let previewHandle: PresentationPreviewHandle

    /// Verifier/request information shown to the user.
    public let request: PresentationRequest

    /// Credentials that satisfy the request's DCQL queries.
    public let credentialOptions: [PresentationCredentialOption]

    /// DCQL credential sets. Satisfy every required set and omit or complete each optional one.
    public let credentialRequirements: [PresentationCredentialRequirement]

    /// Creates a presentation preview.
    ///
    /// - Parameters:
    ///   - previewHandle: Opaque handle required to act on this reviewed request.
    ///   - request: Verifier and request metadata extracted from the
    ///     presentation request.
    ///   - credentialOptions: Wallet credentials that can satisfy the
    ///     requested credential queries.
    ///   - credentialRequirements: Required and optional DCQL credential sets.
    public init(
        previewHandle: PresentationPreviewHandle,
        request: PresentationRequest,
        credentialOptions: [PresentationCredentialOption],
        credentialRequirements: [PresentationCredentialRequirement] = []
    ) {
        self.previewHandle = previewHandle
        self.request = request
        self.credentialOptions = credentialOptions
        self.credentialRequirements = credentialRequirements
    }
}

/// A DCQL credential set with alternative combinations of queries.
public struct PresentationCredentialRequirement: Equatable, Sendable {
    /// Alternative query-id combinations that can satisfy this requirement.
    ///
    /// Select all query IDs in an option together. Complete at least one option for each
    /// required set. A query can contribute to several sets.
    public let options: [[String]]

    /// Whether the holder must satisfy this set. False lets the holder skip the whole set.
    public let required: Bool

    /// Creates a credential set.
    ///
    /// - Parameters:
    ///   - options: Alternative query ID combinations that can satisfy this set.
    ///   - required: Whether the holder must satisfy this set.
    public init(options: [[String]], required: Bool = true) throws {
        guard Self.hasValidOptions(options) else {
            throw WalletError.invalidInput("A presentation credential requirement must contain non-empty options with non-blank query IDs.")
        }
        self.options = options
        self.required = required
    }

    static func hasValidOptions(_ options: [[String]]) -> Bool {
        !options.isEmpty && options.allSatisfy { option in
            !option.isEmpty && option.allSatisfy(isPresentationIdentifierNonBlank)
        }
    }
}
